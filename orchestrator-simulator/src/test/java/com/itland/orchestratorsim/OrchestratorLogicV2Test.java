package com.itland.orchestratorsim;

import com.itland.orchestrator.avro.Action;
import com.itland.orchestrator.avro.PoolSpec;
import com.itland.orchestrator.avro.ProcStatus;
import com.itland.orchestrator.avro.RbacSpec;
import com.itland.orchestrator.avro.RepoDesired;
import com.itland.orchestrator.avro.TopicSpec;
import com.itland.platform.avro.ActionResult;
import com.itland.platform.avro.AuthorizePlanPayload;
import com.itland.platform.avro.ContextResultPayload;
import com.itland.platform.avro.GetContextPayload;
import com.itland.platform.avro.GetPlanStatusPayload;
import com.itland.platform.avro.ManifestCommand;
import com.itland.platform.avro.ManifestCommandType;
import com.itland.platform.avro.ManifestCompletedPayload;
import com.itland.platform.avro.ManifestEvent;
import com.itland.platform.avro.ManifestEventType;
import com.itland.platform.avro.ManifestRejectedPayload;
import com.itland.platform.avro.PlanProposedPayload;
import com.itland.platform.avro.PlanStalePayload;
import com.itland.platform.avro.PlanStatusPayload;
import com.itland.platform.avro.PlannedAction;
import com.itland.platform.avro.RegisterTeamPayload;
import com.itland.platform.avro.SubmitManifestPayload;
import com.itland.platform.avro.TeamRegisteredPayload;
import com.itland.platform.avro.UsageFact;
import com.itland.platform.contracts.Digests;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Contract version 2: what the target architecture requires from the backend. Each test names the acceptance scenario
 * of docs/libre-service-governance-data-model.md it stands for where there is one.
 */
class OrchestratorLogicV2Test {

  private static final Instant NOW = Instant.parse("2026-12-02T10:00:00Z");
  private final OrchestratorLogic logic = new OrchestratorLogic("response.manifest", "teams.changes");

  @Test
  void planCarriesActionsWithAVerbAndAPayloadAndSeparateFacts() {
    ManifestEvent e = propose("req-1", "repo-1", topic("orders", 6, Map.of("retention.ms", "604800000")));
    PlanProposedPayload p = (PlanProposedPayload) e.getPayload();
    PlannedAction a = p.getActions().get(0);
    assertThat(a.getOperation()).isEqualTo("CREATE");
    assertThat(a.getResourceKey()).isEqualTo("development/orders");
    assertThat(a.getIncarnationId()).as("a new resource has no earlier lifetime").isNull();
    assertThat(p.getCanonicalizationVersion()).isEqualTo(2);
    assertThat(e.getPlanDigest()).isEqualTo(Digests.planDigestV2(p.getActions(), p.getManifestDigest(), p.getStateToken()));
    assertThat(p.getFacts().getComplete()).isTrue();
    // The payload names the resource type and carries what the action sets; no state of the resource comes with it.
    assertThat(a.getPayload()).containsExactlyInAnyOrderEntriesOf(
        Map.of("resourceType", "TOPIC", "name", "orders", "partitions", "6", "config.retention.ms", "604800000"));
    assertThat(a.getResourceType()).as("the type is not repeated beside the payload").isEmpty();
    UsageFact usage = p.getFacts().getUsage().get("TOPIC_PARTITIONS");
    assertThat(List.of(usage.getBefore(), usage.getAfter(), usage.getExecutionPeak())).containsExactly(0L, 6L, 6L);
    assertThat(usage.getScope()).isEqualTo("ENV:development");
    assertThat(e.getContractVersion()).isEqualTo(2);
    assertThat(e.getCausationId()).isNotNull();
    assertThat(e.getSequence()).isEqualTo(1L);
  }

  /** A25: an update payload is a patch: the resource type and what changes, nothing of the unchanged properties. */
  @Test
  void updateIsAPatchOfWhatChanges() {
    ManifestEvent created = execute(propose("req-1", "repo-1", topic("orders", 6, Map.of("retention.ms", "604800000"))), 1);
    ActionResult result = ((ManifestCompletedPayload) created.getPayload()).getResults().get(0);
    assertThat(result.getStatus()).isEqualTo("SUCCEEDED");
    assertThat(result.getIncarnationId()).as("a create reports the incarnation it produced").startsWith("inc-");

    ManifestEvent e = propose("req-2", "repo-1", topic("orders", 6, Map.of("retention.ms", "259200000")));
    PlanProposedPayload p = (PlanProposedPayload) e.getPayload();
    assertThat(p.getActions()).hasSize(1);
    PlannedAction update = p.getActions().get(0);
    assertThat(update.getActionType()).isEqualTo("TOPIC_UPDATE");
    assertThat(update.getOperation()).isEqualTo("UPDATE");
    assertThat(update.getIncarnationId()).isEqualTo(result.getIncarnationId());
    assertThat(update.getPayload()).containsExactlyInAnyOrderEntriesOf(Map.of("resourceType", "TOPIC", "name", "orders", "config.retention.ms", "259200000"));
    UsageFact usage = p.getFacts().getUsage().get("TOPIC_PARTITIONS");
    assertThat(List.of(usage.getBefore(), usage.getAfter(), usage.getExecutionPeak())).containsExactly(6L, 6L, 6L);
  }

  /** A19: the same execute command delivered twice starts one execution. */
  @Test
  void executeCommandIsAcceptedOnceAndReplayReturnsTheSameOutcome() {
    ManifestEvent proposed = propose("req-1", "repo-1", topic("orders", 6, Map.of()));
    ManifestCommand authorize = authorize(proposed, 1);
    List<OrchestratorLogic.Emitted> first = logic.onCommand(authorize, NOW.toEpochMilli());
    assertThat(((ManifestEvent) first.get(0).value()).getEventType()).isEqualTo(ManifestEventType.EXECUTION_STARTED);
    assertThat(first.stream().filter(x -> x.value() instanceof Action)).hasSize(1);

    List<OrchestratorLogic.Emitted> replay = logic.onCommand(authorize, NOW.toEpochMilli());
    assertThat(replay).as("the earlier outcome, and nothing for the Processor").hasSize(1);
    assertThat(((ManifestEvent) replay.get(0).value()).getEventId()).isEqualTo(((ManifestEvent) first.get(0).value()).getEventId());
  }

  /** A10: a plan computed before another repository of the same team was applied is refused before dispatch. */
  @Test
  void planIsStaleOnceAnotherRepositoryOfTheTeamChanged() {
    ManifestEvent a = propose("req-a", "repo-1", topic("orders", 8, Map.of()));
    ManifestEvent b = propose("req-b", "repo-2", topic("payments", 8, Map.of()));
    execute(a, 81);

    List<OrchestratorLogic.Emitted> out = logic.onCommand(authorize(b, 82), NOW.toEpochMilli());
    assertThat(out).hasSize(1);
    ManifestEvent stale = (ManifestEvent) out.get(0).value();
    assertThat(stale.getEventType()).isEqualTo(ManifestEventType.PLAN_STALE);
    PlanStalePayload payload = (PlanStalePayload) stale.getPayload();
    assertThat(payload.getReasonCode()).isEqualTo("STATE_CHANGED");

    ManifestEvent replanned = propose("req-b", "repo-2", topic("payments", 8, Map.of()));
    PlanProposedPayload p = (PlanProposedPayload) replanned.getPayload();
    assertThat(replanned.getPlanId()).isNotEqualTo(b.getPlanId());
    assertThat(p.getStateToken()).isEqualTo(payload.getCurrentStateToken());
    UsageFact usage = p.getFacts().getUsage().get("TOPIC_PARTITIONS");
    assertThat(List.of(usage.getBefore(), usage.getAfter())).as("usage spans the repositories of the team").containsExactly(8L, 16L);
  }

  @Test
  void commandFromAnOlderSlotGenerationIsFenced() {
    execute(propose("req-1", "repo-1", topic("orders", 1, Map.of())), 82);
    ManifestEvent next = propose("req-2", "repo-1", topic("orders", 1, Map.of()), topic("payments", 1, Map.of()));
    ManifestEvent refused = (ManifestEvent) logic.onCommand(authorize(next, 81), NOW.toEpochMilli()).get(0).value();
    assertThat(((PlanStalePayload) refused.getPayload()).getReasonCode()).isEqualTo("FENCED");
  }

  /** A27: an execute command naming a digest other than the stored plan's is refused. */
  @Test
  void digestDifferingFromTheStoredPlanIsRefused() {
    ManifestEvent proposed = propose("req-1", "repo-1", topic("orders", 6, Map.of()));
    ManifestCommand tampered = ManifestCommand.newBuilder(authorize(proposed, 1)).setCommandId(UUID.randomUUID().toString()).setPlanDigest("0".repeat(64)).build();
    ManifestEvent refused = (ManifestEvent) logic.onCommand(tampered, NOW.toEpochMilli()).get(0).value();
    assertThat(((ManifestRejectedPayload) refused.getPayload()).getReasonCode()).isEqualTo("DIGEST_MISMATCH");
  }

  /** A24: a dry-run plan reports and can never be executed. */
  @Test
  void dryRunPlanCannotBeExecuted() {
    ManifestEvent proposed = (ManifestEvent) logic.onCommand(submit("req-1", "repo-1", true, topic("orders", 6, Map.of())), NOW.toEpochMilli()).get(0).value();
    assertThat(((PlanProposedPayload) proposed.getPayload()).getDryRun()).isTrue();
    ManifestEvent refused = (ManifestEvent) logic.onCommand(authorize(proposed, 1), NOW.toEpochMilli()).get(0).value();
    assertThat(((ManifestRejectedPayload) refused.getPayload()).getReasonCode()).isEqualTo("DRY_RUN_PLAN");
  }

  /** A28: a plan without actions completes without anything reaching the Processor. */
  @Test
  void emptyPlanCompletesWithoutDispatch() {
    execute(propose("req-1", "repo-1", topic("orders", 6, Map.of())), 1);
    ManifestEvent empty = propose("req-2", "repo-1", topic("orders", 6, Map.of()));
    assertThat(((PlanProposedPayload) empty.getPayload()).getActions()).isEmpty();
    List<OrchestratorLogic.Emitted> out = logic.onCommand(authorize(empty, 2), NOW.toEpochMilli());
    assertThat(out).hasSize(1);
    assertThat(((ManifestEvent) out.get(0).value()).getEventType()).isEqualTo(ManifestEventType.MANIFEST_COMPLETED);
  }

  /** A20: the outcome of a plan can be recovered by its identity after the terminal event was lost. */
  @Test
  void planStatusIsRecoverable() {
    assertThat(status("req-x", "no-such-plan").getStatus()).isEqualTo("UNKNOWN_PLAN");

    ManifestEvent proposed = propose("req-1", "repo-1", topic("orders", 6, Map.of()));
    PlanStatusPayload pending = status("req-1", proposed.getPlanId());
    assertThat(pending.getStatus()).isEqualTo("PROPOSED");
    assertThat(pending.getFresh()).isTrue();

    ManifestCommand authorize = authorize(proposed, 1);
    logic.onCommand(authorize, NOW.toEpochMilli());
    assertThat(status("req-1", proposed.getPlanId()).getStatus()).isEqualTo("EXECUTING");
    logic.onStatus(processorStatus(proposed.getPlanId(), "orders", true));

    PlanStatusPayload done = status("req-1", proposed.getPlanId());
    assertThat(done.getStatus()).isEqualTo("COMPLETED");
    assertThat(done.getExecuteCommandId()).isEqualTo(authorize.getCommandId());
    assertThat(done.getResults()).extracting(ActionResult::getStatus).containsExactly("SUCCEEDED");
  }

  @Test
  void contextQueryReturnsUsageAndOwnershipWithoutPlanning() {
    execute(propose("req-1", "repo-1", topic("orders", 6, Map.of())), 1);
    ManifestCommand query = command("req-q", "repo-1", ManifestCommandType.GET_CONTEXT)
        .setPayload(GetContextPayload.newBuilder().setQueryId("q-1").setScopes(List.of("USAGE", "OWNERSHIP")).build()).build();
    ManifestEvent e = (ManifestEvent) logic.onCommand(query, NOW.toEpochMilli()).get(0).value();
    assertThat(e.getEventType()).isEqualTo(ManifestEventType.CONTEXT_RESULT);
    ContextResultPayload p = (ContextResultPayload) e.getPayload();
    assertThat(p.getQueryId()).isEqualTo("q-1");
    assertThat(p.getFacts().getUsage().get("TOPIC_PARTITIONS").getBefore()).isEqualTo(6L);
    assertThat(p.getFacts().getOwnership().getOwnerTeamId()).isEqualTo("team-a");
    assertThat(p.getFacts().getUnchangedResources()).containsKey("TOPIC:development/orders");
  }

  /** A23: registering the same team again succeeds. */
  @Test
  void teamRegistrationIsIdempotent() {
    for (String expected : List.of("registered", "already registered")) {
      ManifestCommand register = command("req-t", "", ManifestCommandType.REGISTER_TEAM)
          .setPayload(RegisterTeamPayload.newBuilder().setDisplayName("Team A").setMetadata(Map.of("costCenter", "cc-1")).build()).build();
      TeamRegisteredPayload p = (TeamRegisteredPayload) ((ManifestEvent) logic.onCommand(register, NOW.toEpochMilli()).get(0).value()).getPayload();
      assertThat(p.getSuccess()).isTrue();
      assertThat(p.getMessage()).isEqualTo(expected);
    }
  }

  @Test
  void bindingWaitsForThePoolCreatedByTheSamePlan() {
    RbacSpec binding = RbacSpec.newBuilder().setPrincipal("pool-1").setResource("orders").setRole("DeveloperRead").build();
    RepoDesired desired = RepoDesired.newBuilder().setTeamId("team-a").setRepoId("repo-1").setEnvironment("development").setTopics(List.of())
        .setIdentityPools(List.of(PoolSpec.newBuilder().setName("pool-1").setPrincipals(List.of("sa-1")).setRbacs(List.of(binding)).build())).build();
    ManifestCommand submit = command("req-1", "repo-1", ManifestCommandType.SUBMIT_MANIFEST)
        .setPayload(SubmitManifestPayload.newBuilder().setManifest(desired).setManifestDigest(Digests.manifestDigest(desired)).build()).build();
    PlanProposedPayload p = (PlanProposedPayload) ((ManifestEvent) logic.onCommand(submit, NOW.toEpochMilli()).get(0).value()).getPayload();
    PlannedAction pool = p.getActions().stream().filter(a -> a.getActionType().equals("IDENTITY_POOL_CREATE")).findFirst().orElseThrow();
    PlannedAction assign = p.getActions().stream().filter(a -> a.getActionType().equals("RBAC_ASSIGN")).findFirst().orElseThrow();
    assertThat(assign.getDependsOn()).containsExactly(pool.getActionId());
    assertThat(p.getFacts().getPrincipals()).extracting(f -> f.getType()).containsExactly("IDENTITY_POOL");
  }

  // ---- helpers ----

  private ManifestEvent propose(String requestId, String repositoryId, TopicSpec... topics) {
    return (ManifestEvent) logic.onCommand(submit(requestId, repositoryId, false, topics), NOW.toEpochMilli()).get(0).value();
  }

  /** Authorizes the plan and reports every action as succeeded; returns the terminal event. */
  private ManifestEvent execute(ManifestEvent proposed, long fencingToken) {
    logic.onCommand(authorize(proposed, fencingToken), NOW.toEpochMilli());
    ManifestEvent terminal = null;
    for (PlannedAction a : ((PlanProposedPayload) proposed.getPayload()).getActions()) {
      for (OrchestratorLogic.Emitted e : logic.onStatus(processorStatus(proposed.getPlanId(), a.getResourceName(), true))) {
        if (e.value() instanceof ManifestEvent event) terminal = event;
      }
    }
    assertThat(terminal).as("terminal event").isNotNull();
    assertThat(terminal.getEventType()).isEqualTo(ManifestEventType.MANIFEST_COMPLETED);
    return terminal;
  }

  private PlanStatusPayload status(String requestId, String planId) {
    ManifestCommand query = command(requestId, "repo-1", ManifestCommandType.GET_PLAN_STATUS).setPlanId(planId)
        .setPayload(GetPlanStatusPayload.newBuilder().build()).build();
    ManifestEvent e = (ManifestEvent) logic.onCommand(query, NOW.toEpochMilli()).get(0).value();
    assertThat(e.getEventType()).isEqualTo(ManifestEventType.PLAN_STATUS);
    return (PlanStatusPayload) e.getPayload();
  }

  private static TopicSpec topic(String name, int partitions, Map<String, String> config) {
    return TopicSpec.newBuilder().setName(name).setPartitions(partitions).setConfig(config).build();
  }

  private static ManifestCommand.Builder command(String requestId, String repositoryId, ManifestCommandType type) {
    return ManifestCommand.newBuilder().setCommandId(UUID.randomUUID().toString()).setCommandType(type).setRequestId(requestId)
        .setTeamId("team-a").setRepositoryId(repositoryId).setEnvironment("development").setOccurredAt(NOW).setContractVersion(2);
  }

  private static ManifestCommand submit(String requestId, String repositoryId, boolean dryRun, TopicSpec... topics) {
    RepoDesired m = RepoDesired.newBuilder().setTeamId("team-a").setRepoId(repositoryId).setEnvironment("development").setTopics(List.of(topics)).build();
    return command(requestId, repositoryId, ManifestCommandType.SUBMIT_MANIFEST)
        .setPayload(SubmitManifestPayload.newBuilder().setManifest(m).setManifestDigest(Digests.manifestDigest(m)).setDryRun(dryRun).build()).build();
  }

  private static ManifestCommand authorize(ManifestEvent proposed, long fencingToken) {
    PlanProposedPayload p = (PlanProposedPayload) proposed.getPayload();
    return command(proposed.getRequestId(), proposed.getRepositoryId(), ManifestCommandType.AUTHORIZE_PLAN)
        .setPlanId(proposed.getPlanId()).setPlanDigest(proposed.getPlanDigest()).setDecisionId("authorization-" + fencingToken)
        .setPayload(AuthorizePlanPayload.newBuilder().setStateVersion(proposed.getStateVersion()).setAuthorizationExpiresAt(NOW.plusSeconds(300))
            .setExpectedStateToken(p.getStateToken()).setTeamFencingToken(fencingToken).setAuthorizationReference("authorization-" + fencingToken).build()).build();
  }

  private static ProcStatus processorStatus(String correlationId, String resourceName, boolean ok) {
    return ProcStatus.newBuilder().setCorrelationId(correlationId).setTeamId("team-a").setResourceType("TOPIC").setResourceName(resourceName)
        .setSuccess(ok).setPayload(ok ? Map.of() : Map.of("error", "boom")).build();
  }
}
