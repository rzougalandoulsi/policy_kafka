package com.itland.governance.application.tracking;

import com.itland.governance.domain.request.RequestPlan;
import com.itland.governance.infrastructure.persistence.RequestPlanRepository;
import com.itland.governance.application.policy.NotFoundException;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.decision.GovernanceDecision;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.ProposedPlan;
import com.itland.governance.domain.request.RequestProjection;
import com.itland.governance.domain.request.RequestStatus;
import com.itland.governance.infrastructure.persistence.DecisionRepository;
import com.itland.governance.infrastructure.persistence.ManifestRequestRepository;
import com.itland.governance.infrastructure.persistence.ProposedPlanRepository;
import com.itland.governance.infrastructure.security.CallerContext;
import com.itland.governance.infrastructure.security.TeamAuthorization;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;

@Service
public class RequestTrackingService {

  public record RequestView(ManifestRequest request, List<ManifestRequestRepository.HistoryEntry> history) {}

  private final ManifestRequestRepository requests;
  private final DecisionRepository decisions;
  private final ProposedPlanRepository plans;
  private final TeamAuthorization authorization;
  private final Blocking blocking;
  private final RequestPlanRepository requestPlans;

  public RequestTrackingService(ManifestRequestRepository requests, DecisionRepository decisions, ProposedPlanRepository plans,
                                TeamAuthorization authorization, Blocking blocking, RequestPlanRepository requestPlans) {
    this.requests = requests;
    this.decisions = decisions;
    this.plans = plans;
    this.authorization = authorization;
    this.blocking = blocking;
    this.requestPlans = requestPlans;
  }

  public Mono<RequestView> get(CallerContext caller, String requestId) {
    return blocking.call(() -> new RequestView(authorized(caller, requestId), requests.history(requestId)));
  }

  public Mono<List<GovernanceDecision>> decisions(CallerContext caller, String requestId) {
    return blocking.call(() -> {
      authorized(caller, requestId);
      return decisions.findByRequest(requestId);
    });
  }

  public Mono<Optional<ProposedPlan>> plan(CallerContext caller, String requestId) {
    return blocking.call(() -> {
      ManifestRequest r = authorized(caller, requestId);
      return r.planId() == null ? plans.findLatestByRequest(requestId) : plans.findByPlanId(r.planId());
    });
  }

  /** The request with the plan attempt it currently points to, for the v2 status view. */
  public record Current(ManifestRequest request, Optional<RequestPlan> plan) {}

  public Mono<Current> current(CallerContext caller, String requestId) {
    return blocking.call(() -> {
      ManifestRequest r = authorized(caller, requestId);
      return new Current(r, r.currentPlanId() == null ? Optional.empty() : requestPlans.findById(r.currentPlanId()));
    });
  }

  public Mono<List<RequestPlan>> planAttempts(CallerContext caller, String requestId) {
    return blocking.call(() -> {
      authorized(caller, requestId);
      return requestPlans.findByRequest(requestId);
    });
  }

  /** Findings of the evaluation the request currently stands on: its most recent decision. */
  public Mono<Optional<GovernanceDecision>> latestDecision(CallerContext caller, String requestId) {
    return blocking.call(() -> {
      authorized(caller, requestId);
      List<GovernanceDecision> all = decisions.findByRequest(requestId);
      return all.isEmpty() ? Optional.<GovernanceDecision>empty() : Optional.of(all.get(all.size() - 1));
    });
  }

  public record ListQuery(String teamId, String environment, String repositoryId, RequestProjection.Status status, Boolean open,
                          java.time.Instant beforeCreatedAt, String beforeId, int limit) {}

  /**
   * Requests, newest first. Administrators, auditors and approvers see every team; anyone else names one of their
   * teams. {@code status} filters on the status the API shows; {@code open} on whether the request has ended.
   */
  public Mono<List<ManifestRequestRepository.Summary>> list(CallerContext caller, ListQuery q) {
    return blocking.call(() -> {
      boolean privileged = authorization.isAuditor(caller) || authorization.isApprover(caller);
      if (!privileged && (q.teamId() == null || !caller.memberOf(q.teamId()))) {
        throw new org.springframework.security.access.AccessDeniedException("Specify one of your teams with ?teamId= to list its requests");
      }
      java.util.Set<RequestStatus> statuses = null;
      boolean errorsWithoutPlan = false;
      boolean errorsWithPlan = false;
      if (q.status() != null) {
        statuses = RequestProjection.internalOf(q.status());
        errorsWithoutPlan = q.status() == RequestProjection.Status.VALIDATING_MANIFEST;
        errorsWithPlan = q.status() == RequestProjection.Status.VALIDATING_PLAN;
      } else if (q.open() != null) {
        statuses = java.util.EnumSet.noneOf(RequestStatus.class);
        for (RequestStatus s : RequestStatus.values()) {
          if (s != RequestStatus.EVALUATION_ERROR && s.terminal() != q.open()) statuses.add(s);
        }
        errorsWithoutPlan = errorsWithPlan = q.open();
      }
      return requests.list(q.teamId(), q.environment(), q.repositoryId(), statuses, errorsWithoutPlan, errorsWithPlan,
          q.beforeCreatedAt(), q.beforeId(), q.limit());
    });
  }

  private ManifestRequest authorized(CallerContext caller, String requestId) {
    ManifestRequest r = requests.findById(requestId).orElseThrow(() -> new NotFoundException("Request " + requestId + " not found"));
    authorization.requireView(caller, r.principalId(), r.teamId());
    return r;
  }
}
