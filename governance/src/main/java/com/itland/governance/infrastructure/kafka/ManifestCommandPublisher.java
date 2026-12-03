package com.itland.governance.infrastructure.kafka;

import com.itland.governance.application.submission.ManifestMapper;
import com.itland.governance.configuration.GovernanceProperties;
import com.itland.governance.domain.decision.PolicyViolation;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.ProposedPlan;
import com.itland.governance.infrastructure.persistence.OutboxRepository;
import com.itland.orchestrator.avro.RepoDesired;
import com.itland.platform.avro.AuthorizePlanPayload;
import com.itland.platform.avro.ManifestCommand;
import com.itland.platform.avro.ManifestCommandType;
import com.itland.platform.avro.RejectPlanPayload;
import com.itland.platform.avro.SubmitManifestPayload;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Builds Governance -> Orchestrator commands and stores them in the transactional outbox (same transaction as the
 * request state change). The {@link OutboxRelay} publishes them to requests.manifest keyed by teamId.
 */
@Component
public class ManifestCommandPublisher {

  /** Commands are sent in contract version 2: update actions, plan facts, state token, fencing, plan status. */
  public static final int CONTRACT_VERSION = 2;

  private final OutboxRepository outbox;
  private final GovernanceProperties.Kafka kafka;
  private final GovernanceProperties.Workflow workflow;
  private final Clock clock;

  public ManifestCommandPublisher(OutboxRepository outbox, GovernanceProperties properties, Clock clock) {
    this.outbox = outbox;
    this.kafka = properties.kafka();
    this.workflow = properties.workflow();
    this.clock = clock;
  }

  public String enqueueSubmit(ManifestRequest request) {
    RepoDesired desired = ManifestMapper.toAvro(request.manifest());
    ManifestCommand cmd = base(request, ManifestCommandType.SUBMIT_MANIFEST, null, null, null).setContractVersion(CONTRACT_VERSION)
        .setPayload(SubmitManifestPayload.newBuilder().setManifest(desired).setManifestDigest(request.manifestDigest()).setDryRun(request.dryRun()).build())
        .build();
    return enqueue(cmd, request.id());
  }

  /** A stored command: the logical identity the receiver deduplicates on, and the outbox row that carries it. */
  public record Sent(String commandId, String outboxId) {}

  /**
   * The execution command of one authorization (contract version 2): the exact plan by id and digest, the state token
   * it was computed against, the generation of the team slot, the instant after which the backend must refuse it, and
   * the authorization id for correlation. The backend needs nothing else from Governance to execute.
   */
  public Sent enqueueAuthorize(ManifestRequest request, ProposedPlan plan, String decisionId, String authorizationId, long teamFencingToken, Instant notAfter) {
    ManifestCommand cmd = base(request, ManifestCommandType.AUTHORIZE_PLAN, plan.planId(), plan.planDigest(), decisionId).setContractVersion(CONTRACT_VERSION)
        .setPayload(AuthorizePlanPayload.newBuilder().setStateVersion(plan.stateVersion()).setAuthorizationExpiresAt(notAfter)
            .setExpectedStateToken(plan.stateToken()).setTeamFencingToken(teamFencingToken).setAuthorizationReference(authorizationId).build())
        .build();
    return new Sent(cmd.getCommandId(), enqueue(cmd, request.id()));
  }

  /** Asks what became of a plan and of the execution command sent for it. A query: it changes nothing at the backend. */
  public String enqueuePlanStatus(ManifestRequest request, String planId, String planDigest, String executeCommandId) {
    ManifestCommand cmd = base(request, ManifestCommandType.GET_PLAN_STATUS, planId, planDigest, null).setContractVersion(CONTRACT_VERSION)
        .setPayload(com.itland.platform.avro.GetPlanStatusPayload.newBuilder().setExecuteCommandId(executeCommandId).build())
        .build();
    return enqueue(cmd, request.id());
  }

  public String enqueueReject(ManifestRequest request, String planId, String planDigest, String decisionId, String reasonCode, List<PolicyViolation> violations) {
    ManifestCommand cmd = base(request, ManifestCommandType.REJECT_PLAN, planId, planDigest, decisionId).setContractVersion(CONTRACT_VERSION)
        .setPayload(RejectPlanPayload.newBuilder().setReasonCode(reasonCode)
            .setViolations(violations.stream().map(v -> com.itland.platform.avro.PolicyViolation.newBuilder()
                .setPolicyId(v.policyId()).setSeverity(v.severity()).setMessage(v.message() == null ? "" : v.message())
                .setResourceType(v.resourceType()).setResourceName(v.resourceName()).build()).toList())
            .build())
        .build();
    return enqueue(cmd, request.id());
  }

  /** Team identity and general metadata only: prefixes, quotas and exceptions stay in Governance. Contract version 2. */
  public String enqueueRegisterTeam(ManifestRequest request, String displayName, Map<String, String> metadata) {
    ManifestCommand cmd = base(request, ManifestCommandType.REGISTER_TEAM, null, null, null).setContractVersion(2)
        .setPayload(com.itland.platform.avro.RegisterTeamPayload.newBuilder().setDisplayName(displayName == null ? "" : displayName)
            .setMetadata(metadata == null ? Map.of() : metadata).build())
        .build();
    return enqueue(cmd, request.id());
  }

  /** Withdraws the commands of a request that were stored but not published yet; returns how many. */
  public int cancelUnpublished(String requestId) {
    return outbox.cancelPending(requestId);
  }

  private ManifestCommand.Builder base(ManifestRequest r, ManifestCommandType type, String planId, String planDigest, String decisionId) {
    return ManifestCommand.newBuilder()
        .setCommandId(UUID.randomUUID().toString())
        .setCommandType(type)
        .setRequestId(r.id()).setTeamId(r.teamId()).setRepositoryId(r.repositoryId()).setEnvironment(r.environment())
        .setPlanId(planId).setPlanDigest(planDigest).setDecisionId(decisionId)
        .setOccurredAt(clock.instant());
  }

  private String enqueue(ManifestCommand cmd, String requestId) {
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("requestId", cmd.getRequestId());
    headers.put("commandType", cmd.getCommandType().name());
    if (cmd.getPlanId() != null) headers.put("planId", cmd.getPlanId());
    String id = "out-" + UUID.randomUUID();
    outbox.enqueue(id, cmd.getCommandId(), kafka.requestsTopic(), cmd.getTeamId(), ManifestCommand.class.getName(), AvroJson.encode(cmd), headers, requestId, clock.instant());
    return id;
  }
}
