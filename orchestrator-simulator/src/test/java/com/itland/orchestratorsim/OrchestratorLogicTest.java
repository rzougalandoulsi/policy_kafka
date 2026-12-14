package com.itland.orchestratorsim;

import com.itland.orchestrator.avro.Action;
import com.itland.orchestrator.avro.EndOfBatch;
import com.itland.orchestrator.avro.ProcStatus;
import com.itland.orchestrator.avro.RepoConfirmed;
import com.itland.orchestrator.avro.RepoDesired;
import com.itland.orchestrator.avro.TopicSpec;
import com.itland.platform.avro.AuthorizePlanPayload;
import com.itland.platform.avro.ManifestCommand;
import com.itland.platform.avro.ManifestCommandType;
import com.itland.platform.avro.ManifestEvent;
import com.itland.platform.avro.ManifestEventType;
import com.itland.platform.avro.ManifestRejectedPayload;
import com.itland.platform.avro.PlanProposedPayload;
import com.itland.platform.avro.RejectPlanPayload;
import com.itland.platform.avro.SubmitManifestPayload;
import com.itland.platform.contracts.Digests;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The contract behaviour the real Orchestrator must honour, exercised against the stand-in's logic. */
class OrchestratorLogicTest {

  private static final Instant NOW = Instant.parse("2026-10-31T10:00:00Z");
  private final OrchestratorLogic logic = new OrchestratorLogic("response.manifest", "teams.changes");

  @Test
  void submitProposesPlanAndNothingReachesTheProcessor() {
    List<OrchestratorLogic.Emitted> out = logic.onCommand(submit("req-1", manifest("orders", "payments")), NOW.toEpochMilli());
    assertThat(out).hasSize(1);
    ManifestEvent e = (ManifestEvent) out.get(0).value();
    assertThat(out.get(0).topic()).isEqualTo("response.manifest");
    assertThat(out.get(0).key()).isEqualTo("team-a");
    assertThat(e.getEventType()).isEqualTo(ManifestEventType.PLAN_PROPOSED);
    PlanProposedPayload p = (PlanProposedPayload) e.getPayload();
    assertThat(p.getActions()).extracting(a -> a.getActionType()).containsExactly("TOPIC_CREATE", "TOPIC_CREATE");
    assertThat(e.getPlanDigest()).isEqualTo(Digests.planDigest(p.getActions(), p.getManifestDigest(), 0));
  }

  @Test
  void duplicateSubmitReProposesTheSamePlan() {
    ManifestEvent a = (ManifestEvent) logic.onCommand(submit("req-1", manifest("orders")), NOW.toEpochMilli()).get(0).value();
    ManifestEvent b = (ManifestEvent) logic.onCommand(submit("req-1", manifest("orders")), NOW.toEpochMilli()).get(0).value();
    assertThat(a.getPlanId()).isEqualTo(b.getPlanId());
  }

  @Test
  void authorizeReleasesOnceThenCompletionReconciles() {
    ManifestEvent proposed = (ManifestEvent) logic.onCommand(submit("req-1", manifest("orders", "payments")), NOW.toEpochMilli()).get(0).value();
    List<OrchestratorLogic.Emitted> released = logic.onCommand(authorize(proposed, "dec-1"), NOW.toEpochMilli());
    assertThat(released).hasSize(3);
    assertThat(released.get(0).value()).isInstanceOf(Action.class);
    assertThat(released.get(0).headers()).containsEntry("intendedFor", "processor");
    EndOfBatch eob = (EndOfBatch) released.get(2).value();
    assertThat(eob.getExpectedCount()).isEqualTo(2);
    assertThat(eob.getRequestId()).isEqualTo("req-1");
    assertThat(logic.onCommand(authorize(proposed, "dec-1"), NOW.toEpochMilli())).as("duplicate authorization is a no-op").isEmpty();

    assertThat(logic.onStatus(status(proposed.getPlanId(), "orders", true))).isEmpty();
    assertThat(logic.onStatus(status(proposed.getPlanId(), "orders", true))).as("duplicate status does not complete early").isEmpty();
    List<OrchestratorLogic.Emitted> done = logic.onStatus(status(proposed.getPlanId(), "payments", true));
    // Confirmed state goes out first (compacted teams.repo.manifest, keyed per ADR 0005), then the terminal event.
    assertThat(done).hasSize(2);
    assertThat(done.get(0).topic()).isEqualTo("teams.repo.manifest");
    assertThat(done.get(0).key()).isEqualTo("team-a|repo-1|development");
    RepoConfirmed confirmed = (RepoConfirmed) done.get(0).value();
    assertThat(confirmed.getTopics()).containsExactly("orders", "payments");
    assertThat(confirmed.getStateVersion()).isEqualTo(1L);
    ManifestEvent completed = terminalEvent(done);
    assertThat(completed.getEventType()).isEqualTo(ManifestEventType.MANIFEST_COMPLETED);
    assertThat(completed.getStateVersion()).isEqualTo(1L);
    assertThat(completed.getDecisionId()).isEqualTo("dec-1");

    ManifestEvent late = (ManifestEvent) logic.onCommand(authorize(proposed, "dec-1"), NOW.toEpochMilli()).get(0).value();
    assertThat(((ManifestRejectedPayload) late.getPayload()).getReasonCode()).isEqualTo("UNKNOWN_PLAN");
  }

  @Test
  void integrityAndFreshnessChecks() {
    ManifestEvent proposed = (ManifestEvent) logic.onCommand(submit("req-1", manifest("orders")), NOW.toEpochMilli()).get(0).value();
    ManifestCommand tampered = authorize(proposed, "dec-1");
    tampered.setPlanDigest("deadbeef");
    assertThat(reason(logic.onCommand(tampered, NOW.toEpochMilli()))).isEqualTo("DIGEST_MISMATCH");
    ManifestCommand noDecision = authorize(proposed, "dec-1");
    noDecision.setDecisionId(null);
    assertThat(reason(logic.onCommand(noDecision, NOW.toEpochMilli()))).isEqualTo("MISSING_DECISION");
    assertThat(reason(logic.onCommand(authorize(proposed, "dec-1"), NOW.plusSeconds(7200).toEpochMilli()))).isEqualTo("AUTHORIZATION_EXPIRED");
    logic.seed(RepoConfirmed.newBuilder().setTeamId("team-a").setRepoId("repo-1").setEnvironment("development").setTopics(List.of("other")).setStateVersion(7L).build());
    assertThat(reason(logic.onCommand(authorize(proposed, "dec-1"), NOW.toEpochMilli()))).isEqualTo("STALE_PLAN");
  }

  @Test
  void rejectDropsPlanAndDeletesAreReconciled() {
    ManifestEvent proposed = (ManifestEvent) logic.onCommand(submit("req-1", manifest("orders")), NOW.toEpochMilli()).get(0).value();
    assertThat(logic.onCommand(reject(proposed), NOW.toEpochMilli())).isEmpty();
    assertThat(reason(logic.onCommand(authorize(proposed, "dec-1"), NOW.toEpochMilli()))).isEqualTo("UNKNOWN_PLAN");

    logic.seed(RepoConfirmed.newBuilder().setTeamId("team-a").setRepoId("repo-1").setEnvironment("development").setTopics(List.of("orders", "legacy")).setStateVersion(3L).build());
    ManifestEvent p2 = (ManifestEvent) logic.onCommand(submit("req-2", manifest("orders")), NOW.toEpochMilli()).get(0).value();
    assertThat(((PlanProposedPayload) p2.getPayload()).getActions()).extracting(a -> a.getActionType()).containsExactly("TOPIC_DELETE");
    assertThat(logic.onCommand(authorize(p2, "dec-2"), NOW.toEpochMilli())).hasSize(2);
    ManifestEvent done = terminalEvent(logic.onStatus(status(p2.getPlanId(), "legacy", true)));
    assertThat(done.getEventType()).isEqualTo(ManifestEventType.MANIFEST_COMPLETED);
    assertThat(done.getStateVersion()).isEqualTo(4L);
    // Next plan sees the removal: nothing to do, completes immediately on authorization.
    ManifestEvent p3 = (ManifestEvent) logic.onCommand(submit("req-3", manifest("orders")), NOW.toEpochMilli()).get(0).value();
    assertThat(((PlanProposedPayload) p3.getPayload()).getActions()).isEmpty();
    assertThat(((ManifestEvent) logic.onCommand(authorize(p3, "dec-3"), NOW.toEpochMilli()).get(0).value()).getEventType()).isEqualTo(ManifestEventType.MANIFEST_COMPLETED);
  }

  @Test
  void partialFailureKeepsOnlySuccesses() {
    ManifestEvent proposed = (ManifestEvent) logic.onCommand(submit("req-1", manifest("orders", "payments")), NOW.toEpochMilli()).get(0).value();
    logic.onCommand(authorize(proposed, "dec-1"), NOW.toEpochMilli());
    logic.onStatus(status(proposed.getPlanId(), "orders", true));
    List<OrchestratorLogic.Emitted> out = logic.onStatus(status(proposed.getPlanId(), "payments", false));
    ManifestEvent failed = terminalEvent(out);
    assertThat(failed.getEventType()).isEqualTo(ManifestEventType.MANIFEST_FAILED);
    assertThat(((RepoConfirmed) out.get(0).value()).getTopics()).as("only successes are confirmed").containsExactly("orders");
    ManifestEvent next = (ManifestEvent) logic.onCommand(submit("req-2", manifest("orders", "payments")), NOW.toEpochMilli()).get(0).value();
    assertThat(((PlanProposedPayload) next.getPayload()).getActions()).extracting(a -> a.getResourceName()).containsExactly("payments");
  }

  // ---- helpers ----

  private static ManifestEvent terminalEvent(List<OrchestratorLogic.Emitted> out) {
    return out.stream().map(OrchestratorLogic.Emitted::value).filter(ManifestEvent.class::isInstance).map(ManifestEvent.class::cast).findFirst().orElseThrow();
  }

  private static String reason(List<OrchestratorLogic.Emitted> out) {
    return ((ManifestRejectedPayload) ((ManifestEvent) out.get(0).value()).getPayload()).getReasonCode();
  }

  private static RepoDesired manifest(String... topics) {
    return RepoDesired.newBuilder().setTeamId("team-a").setRepoId("repo-1").setEnvironment("development")
        .setTopics(Arrays.stream(topics).map(n -> TopicSpec.newBuilder().setName(n).setPartitions(6).setConfig(Map.of()).build()).toList()).build();
  }

  private static ManifestCommand.Builder base(String requestId, ManifestCommandType type) {
    return ManifestCommand.newBuilder().setCommandId(UUID.randomUUID().toString()).setCommandType(type).setRequestId(requestId)
        .setTeamId("team-a").setRepositoryId("repo-1").setEnvironment("development").setOccurredAt(NOW);
  }

  private static ManifestCommand submit(String requestId, RepoDesired m) {
    return base(requestId, ManifestCommandType.SUBMIT_MANIFEST)
        .setPayload(SubmitManifestPayload.newBuilder().setManifest(m).setManifestDigest(Digests.manifestDigest(m)).build()).build();
  }

  private static ManifestCommand authorize(ManifestEvent proposed, String decisionId) {
    return base(proposed.getRequestId(), ManifestCommandType.AUTHORIZE_PLAN).setPlanId(proposed.getPlanId()).setPlanDigest(proposed.getPlanDigest())
        .setDecisionId(decisionId)
        .setPayload(AuthorizePlanPayload.newBuilder().setStateVersion(proposed.getStateVersion()).setAuthorizationExpiresAt(NOW.plusSeconds(3600)).build()).build();
  }

  private static ManifestCommand reject(ManifestEvent proposed) {
    return base(proposed.getRequestId(), ManifestCommandType.REJECT_PLAN).setPlanId(proposed.getPlanId()).setPlanDigest(proposed.getPlanDigest())
        .setDecisionId("dec-x").setPayload(RejectPlanPayload.newBuilder().setReasonCode("POLICY_DENIED").setViolations(List.of()).build()).build();
  }

  private static ProcStatus status(String correlationId, String topic, boolean ok) {
    return ProcStatus.newBuilder().setCorrelationId(correlationId).setTeamId("team-a").setResourceType("TOPIC").setResourceName(topic)
        .setSuccess(ok).setPayload(ok ? Map.of() : Map.of("error", "boom")).build();
  }
}
