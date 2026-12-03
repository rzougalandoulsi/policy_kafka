package com.itland.governance.application.submission;

import com.itland.governance.configuration.Json;
import com.itland.governance.domain.request.RequestArtifact;
import com.itland.governance.domain.request.RequestMode;
import com.itland.governance.domain.request.WorkItem;
import com.itland.governance.infrastructure.persistence.RequestArtifactRepository;
import com.itland.governance.infrastructure.persistence.WorkItemRepository;
import java.util.Set;
import com.itland.governance.application.approvals.workflow.ApprovalWorkflowService;
import com.itland.governance.application.audit.AuditService;
import com.itland.governance.application.evaluation.PolicyEvaluationService;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.decision.DecisionType;
import com.itland.governance.domain.decision.GovernanceDecision;
import com.itland.governance.domain.decision.GovernanceStage;
import com.itland.governance.domain.manifest.Manifest;
import com.itland.governance.domain.manifest.ManifestValidator;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.RequestLifecycle;
import com.itland.governance.domain.request.RequestStatus;
import com.itland.governance.infrastructure.kafka.ManifestCommandPublisher;
import com.itland.governance.infrastructure.persistence.DecisionRepository;
import com.itland.governance.infrastructure.persistence.ManifestRequestRepository;
import com.itland.governance.infrastructure.security.CallerContext;
import com.itland.governance.infrastructure.security.TeamAuthorization;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Stage 1: authenticate (done upstream), authorize team/environment, validate structure, persist the request,
 * evaluate with OPA, persist the decision and either reject, open an approval, or hand over to the Orchestrator
 * through the outbox. Governance never computes the diff.
 */
@Service
public class ManifestSubmissionService {

  private static final Logger log = LoggerFactory.getLogger(ManifestSubmissionService.class);

  public record Outcome(ManifestRequest request, GovernanceDecision decision, boolean replayed) {}

  private final ManifestRequestRepository requests;
  private final DecisionRepository decisions;
  private final PolicyEvaluationService evaluation;
  private final ApprovalWorkflowService approvals;
  private final ManifestCommandPublisher publisher;
  private final TeamAuthorization authorization;
  private final AuditService audit;
  private final Blocking blocking;
  private final Clock clock;
  private final RequestArtifactRepository artifacts;
  private final com.itland.governance.configuration.GovernanceLimits limits;
  private final com.itland.governance.infrastructure.observability.GovernanceMetrics metrics;
  private final WorkItemRepository work;
  private final Json json;

  private static final java.time.Duration ADMISSION_TIMEOUT = java.time.Duration.ofSeconds(30);

  private final com.itland.governance.application.teams.TeamGovernanceService teams;
  private final com.itland.governance.application.exceptions.GrantFreshnessGuard grantGuard;
  private final com.itland.governance.application.execution.ExecutionCoordinator execution;

  public ManifestSubmissionService(ManifestRequestRepository requests, DecisionRepository decisions, PolicyEvaluationService evaluation,
                                   ApprovalWorkflowService approvals, ManifestCommandPublisher publisher, TeamAuthorization authorization,
                                   AuditService audit, Blocking blocking, Clock clock,
                                   RequestArtifactRepository artifacts, WorkItemRepository work, Json json,
                                   com.itland.governance.application.teams.TeamGovernanceService teams,
                                   com.itland.governance.application.exceptions.GrantFreshnessGuard grantGuard,
                                   com.itland.governance.application.execution.ExecutionCoordinator execution,
                                   com.itland.governance.configuration.GovernanceLimits limits,
                                   com.itland.governance.infrastructure.observability.GovernanceMetrics metrics) {
    this.limits = limits;
    this.metrics = metrics;
    this.execution = execution;
    this.teams = teams;
    this.grantGuard = grantGuard;
    this.requests = requests;
    this.decisions = decisions;
    this.evaluation = evaluation;
    this.approvals = approvals;
    this.publisher = publisher;
    this.authorization = authorization;
    this.audit = audit;
    this.blocking = blocking;
    this.clock = clock;
    this.artifacts = artifacts;
    this.work = work;
    this.json = json;
  }

  /** A submission stored durably; {@code replayed} when the idempotency key had already been used with the same content. */
  public record Accepted(ManifestRequest request, boolean replayed) {}

  /** Synchronous admission (API v1): the stage 1 decision is part of the HTTP exchange. */
  public Mono<Outcome> submit(CallerContext caller, Manifest manifest, String idempotencyKey) {
    validateAndAuthorize(caller, manifest);
    String key = idempotencyKey == null || idempotencyKey.isBlank() ? "auto-" + UUID.randomUUID() : idempotencyKey;
    return blocking.inTransaction(() -> accept(caller, manifest, key, RequestMode.APPLY, null, false))
        .flatMap(start -> {
          // A request whose evaluation failed is evaluated again on the next call with the same key.
          if (start.replayed() && start.request().status() != RequestStatus.EVALUATION_ERROR) {
            return blocking.call(() -> new Outcome(start.request(), latestDecision(start.request().id()), true));
          }
          return evaluation.evaluate(GovernanceStage.REQUEST, start.request(), caller.roles(), null)
              .flatMap(decision -> blocking.inTransaction(() -> apply(start.request().id(), decision, caller.principalId())))
              // The ERROR decision and EVALUATION_ERROR state are committed above; only now fail the HTTP call (503).
              .flatMap(outcome -> {
                if (outcome.decision().type() != DecisionType.ERROR) return Mono.just(outcome);
                String refused = com.itland.governance.application.evaluation.EvaluationErrors.permanentCode(outcome.decision());
                if (refused == null) return Mono.<Outcome>error(new SubmissionExceptions.EvaluationUnavailableException(outcome.decision()));
                // Past a size limit another attempt gives the same answer: the request ends now (422), nothing to retry.
                return blocking.call(() -> {
                  admissionExhausted(start.request().id(), refused, outcome.decision().errorMessage());
                  return outcome;
                }).flatMap(o -> Mono.<Outcome>error(new SubmissionExceptions.EvaluationRefusedException(o.decision(), refused)));
              });
        });
  }

  /**
   * Asynchronous admission (API v2): the request, its submission artifact and the admission work item commit in one
   * transaction and the call returns. A crash after the commit loses nothing: the work item is picked up again.
   */
  public Mono<Accepted> submitAsync(CallerContext caller, Manifest manifest, String idempotencyKey, RequestMode mode, String sourceCommit) {
    if (idempotencyKey == null || idempotencyKey.isBlank()) {
      return Mono.error(new SubmissionExceptions.MissingIdempotencyKeyException());
    }
    validateAndAuthorize(caller, manifest);
    return blocking.inTransaction(() -> accept(caller, manifest, idempotencyKey, mode == null ? RequestMode.APPLY : mode, sourceCommit, true));
  }

  private void validateAndAuthorize(CallerContext caller, Manifest manifest) {
    long size = json.write(manifest).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    if (size > limits.maxManifestBytes()) {
      metrics.recordLimitExceeded("manifest");
      throw new SubmissionExceptions.ManifestTooLargeException(size, limits.maxManifestBytes());
    }
    List<String> errors = ManifestValidator.validate(manifest);
    if (!errors.isEmpty()) {
      throw new SubmissionExceptions.ManifestValidationException(errors);
    }
    authorization.requireSubmit(caller, manifest.teamId(), manifest.environment());
  }

  /** Runs inside a transaction. */
  private Accepted accept(CallerContext caller, Manifest manifest, String key, RequestMode mode, String sourceCommit, boolean scheduleAdmission) {
    Instant now = clock.instant();
    ManifestRequest created = new ManifestRequest("req-" + UUID.randomUUID(), caller.principalId(), key, manifest.teamId(),
        manifest.repositoryId(), manifest.environment(), manifest, ManifestMapper.digest(manifest), RequestStatus.RECEIVED, null, null, null, null, 0, now, now, null,
        mode, sourceCommit, null, null);
    String digest = ManifestRequestRepository.requestDigest(created);
    Optional<ManifestRequest> existing = requests.findByIdempotency(caller.principalId(), key);
    if (existing.isEmpty()) {
      // A suspended, disabled or not yet registered team gets no new request; a replay of an earlier one is still answered.
      teams.requireAcceptsRequests(manifest.teamId());
      try {
        requests.insert(created);
      } catch (DuplicateKeyException race) {
        existing = requests.findByIdempotency(caller.principalId(), key);
      }
    }
    if (existing.isPresent()) {
      // Same key, same operation: the original request. Same key, other manifest or other mode: a conflict.
      ManifestRequest r = existing.get();
      if (!ManifestRequestRepository.requestDigest(r).equals(digest)) throw new SubmissionExceptions.IdempotencyConflictException(r.id());
      return new Accepted(r, true);
    }
    String artifactId = artifacts.insert(created.id(), RequestArtifact.Type.SUBMISSION, "governance.manifest", 1, 1, created.manifestDigest(), json.write(manifest), now);
    requests.linkSubmission(created.id(), artifactId);
    if (scheduleAdmission) {
      work.enqueue("EVALUATE_MANIFEST:" + created.id(), created.id(), WorkItem.Type.EVALUATE_MANIFEST,
          Map.of("actor", caller.principalId(), "roles", List.copyOf(caller.roles())), now);
    }
    audit.record(caller.principalId(), "MANIFEST_SUBMITTED", "manifest_request", created.id(), created.id(),
        Map.of("teamId", manifest.teamId(), "repositoryId", manifest.repositoryId(), "environment", manifest.environment(),
            "manifestDigest", created.manifestDigest(), "mode", mode.name()));
    return new Accepted(created, false);
  }

  /**
   * Admission of a stored request, run from its work item. The OPA call happens outside any transaction; the decision
   * and its consequences commit together afterwards. Returns the decision so the caller can decide to retry.
   */
  public GovernanceDecision admit(String requestId, String actor, Set<String> roles) {
    ManifestRequest request = requests.findById(requestId).orElseThrow();
    if (request.status() != RequestStatus.RECEIVED && request.status() != RequestStatus.EVALUATION_ERROR) {
      return null; // already admitted, rejected or cancelled: nothing left to do
    }
    GovernanceDecision decision = evaluation.evaluate(GovernanceStage.REQUEST, request, roles, null).block(ADMISSION_TIMEOUT);
    if (decision == null) throw new IllegalStateException("Admission evaluation produced no decision for " + requestId);
    blocking.transactional(() -> apply(requestId, decision, actor));
    return decision;
  }

  /** Admission could not be evaluated within the retry budget: the request ends as a technical failure, never as an approval. */
  public void admissionExhausted(String requestId, String code, String error) {
    blocking.transactionalVoid(() -> {
      ManifestRequest request = requests.findById(requestId).orElseThrow();
      if (!RequestLifecycle.canTransition(request.status(), RequestStatus.FAILED)) return;
      requests.transition(requestId, request.version(), request.status(), RequestStatus.FAILED, com.itland.governance.application.evaluation.EvaluationErrors.detail(code, error), null, null, null, null, clock.instant());
      requests.reasonCode(requestId, com.itland.governance.application.evaluation.EvaluationErrors.reasonCode(code));
      audit.record("system", "ADMISSION_EVALUATION_EXHAUSTED", "manifest_request", requestId, requestId, Map.of("code", String.valueOf(code), "error", error == null ? "" : error));
    });
  }

  private Outcome apply(String requestId, GovernanceDecision decision, String actor) {
    ManifestRequest request = requests.findById(requestId).orElseThrow();
    decisions.insert(decision);
    Instant now = clock.instant();
    RequestStatus target = switch (decision.type()) {
      case DENY -> RequestStatus.STAGE1_DENIED;
      // A dry run reports the approval it would need; it never opens an approval task.
      case REQUIRE_APPROVAL -> request.dryRun() ? RequestStatus.DRY_RUN_COMPLETED : RequestStatus.PENDING_APPROVAL_STAGE1;
      case ALLOW -> RequestStatus.SUBMITTED;
      case ERROR -> RequestStatus.EVALUATION_ERROR;
    };
    if (decision.type() == DecisionType.ERROR && request.status() == RequestStatus.EVALUATION_ERROR) {
      return new Outcome(request, decision, false); // still failing: stays retryable; caller fails closed
    }
    if (!RequestLifecycle.canTransition(request.status(), target)) {
      log.warn("Request {} is {} and cannot move to {}; decision {} recorded only", requestId, request.status(), target, decision.id());
      return new Outcome(request, decision, false);
    }
    String reason = switch (decision.type()) {
      case DENY -> "Denied by policy: " + decision.blockingViolations().stream().map(v -> v.policyId()).distinct().toList();
      case REQUIRE_APPROVAL -> (request.dryRun() ? "Dry run: approval would be required: " : "Approval required: ")
          + decision.enforcedApprovals().stream().map(a -> a.policyId()).distinct().toList();
      case ALLOW -> request.dryRun() ? "Admitted for read-only planning (dry run)" : "Stage 1 allowed; submitted to orchestrator";
      case ERROR -> decision.errorMessage();
    };
    if (!requests.transition(requestId, request.version(), request.status(), target, reason, null, null, null, null, now)) {
      throw new IllegalStateException("Concurrent modification of request " + requestId);
    }
    switch (decision.type()) {
      case ALLOW -> execution.requestPlan(request);
      case REQUIRE_APPROVAL -> {
        if (request.dryRun()) {
          requests.reasonCode(requestId, "MANIFEST_APPROVAL_REQUIRED");
        } else {
          approvals.open(request, decision, GovernanceStage.REQUEST, null);
        }
      }
      default -> { }
    }
    audit.record(actor, "STAGE1_DECISION", "manifest_request", requestId, requestId,
        Map.of("decisionId", decision.id(), "type", decision.type().name(), "policyRevision", decision.policyRevision(),
            "configurationVersion", decision.configurationVersion(), "violations", decision.violations().size(),
            "shadowFindings", decision.shadowViolations().size() + decision.shadowApprovals().size()));
    return new Outcome(requests.findById(requestId).orElseThrow(), decision, false);
  }

  /**
   * The re-evaluation that follows an approved stage 1 case, applied in one transaction. The evaluation ran with the
   * approval evidence, so its outcome is the policies' answer: submit, deny, or one more approval round for whatever is
   * still outstanding (a requirement the evidence does not cover, or evidence the policies no longer accept).
   * Returns false when a grant used by the decision changed meanwhile and the evaluation must run again.
   */
  public boolean applyAfterApproval(String requestId, String approvalId, GovernanceDecision decision, String actor) {
    ManifestRequest request = requests.findById(requestId).orElseThrow();
    if (request.status() != RequestStatus.PENDING_APPROVAL_STAGE1) {
      log.info("Request {} is {} after approval {}; decision {} recorded only", requestId, request.status(), approvalId, decision.id());
      decisions.insert(decision);
      return true;
    }
    if (decision.type() == DecisionType.ERROR) {
      requests.reasonCode(requestId, "POLICY_EVALUATION_RETRY");
      return true;
    }
    if (grantGuard.firstStale(decision, clock.instant()).isPresent()) return false;
    decisions.insert(decision);
    requests.reasonCode(requestId, null);
    Instant now = clock.instant();
    String outboxId = null;
    switch (decision.type()) {
      case ALLOW -> {
        move(request, RequestStatus.SUBMITTED, "Approved; submitted to orchestrator", now);
        outboxId = execution.requestPlan(request);
      }
      case DENY -> move(request, RequestStatus.STAGE1_DENIED, "Denied on re-evaluation after approval: "
          + decision.blockingViolations().stream().map(v -> v.policyId()).distinct().toList(), now);
      case REQUIRE_APPROVAL -> {
        requests.reasonCode(requestId, "APPROVAL_REQUIRED_AGAIN");
        approvals.open(request, decision, GovernanceStage.REQUEST, null);
      }
      default -> throw new IllegalStateException("Unexpected decision type " + decision.type());
    }
    Map<String, Object> details = new java.util.LinkedHashMap<>();
    details.put("approvalId", approvalId);
    details.put("decisionId", decision.id());
    details.put("result", decision.type().name());
    if (outboxId != null) details.put("outboxId", outboxId);
    audit.record(actor, "APPROVAL_RELEASE_STAGE1", "manifest_request", requestId, requestId, details);
    return true;
  }

  /** The re-evaluation after an approval could not be obtained within the retry budget: a technical failure, never a release. */
  public void revalidationExhausted(String requestId, String approvalId, String code, String error) {
    blocking.transactionalVoid(() -> {
      ManifestRequest request = requests.findById(requestId).orElseThrow();
      if (request.status() != RequestStatus.PENDING_APPROVAL_STAGE1) return;
      move(request, RequestStatus.FAILED, com.itland.governance.application.evaluation.EvaluationErrors.detail(code, error), clock.instant());
      requests.reasonCode(requestId, com.itland.governance.application.evaluation.EvaluationErrors.reasonCode(code));
      audit.record("system", "APPROVAL_REVALIDATION_EXHAUSTED", "manifest_request", requestId, requestId,
          Map.of("approvalId", approvalId, "code", String.valueOf(code), "error", error == null ? "" : error));
    });
  }

  private void move(ManifestRequest request, RequestStatus target, String reason, Instant now) {
    if (!requests.transition(request.id(), request.version(), request.status(), target, reason, null, null, null, null, now)) {
      throw new IllegalStateException("Concurrent modification of request " + request.id());
    }
    log.info("Request {} {} -> {} ({})", request.id(), request.status(), target, reason);
  }

  private GovernanceDecision latestDecision(String requestId) {
    List<GovernanceDecision> list = decisions.findByRequest(requestId);
    return list.isEmpty() ? null : list.get(list.size() - 1);
  }
}
