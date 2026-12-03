package com.itland.governance.execution;

import com.itland.governance.application.approvals.workflow.ApprovalWorkflowService;
import com.itland.governance.application.evaluation.PolicyEvaluationService;
import com.itland.governance.application.execution.ExecutionRecoveryJob;
import com.itland.governance.application.lifecycle.ManifestEventHandler;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.approval.ApprovalVerdict;
import com.itland.governance.domain.decision.DecisionType;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.RequestStatus;
import com.itland.governance.infrastructure.persistence.DecisionRepository;
import com.itland.governance.infrastructure.persistence.ManifestRequestRepository;
import com.itland.governance.infrastructure.persistence.OutboxRepository;
import com.itland.governance.infrastructure.persistence.ProposedPlanRepository;
import com.itland.governance.support.TestSecurityConfig;
import com.itland.governance.support.WorkflowFixtures;
import com.itland.platform.avro.ExecutionStartedPayload;
import com.itland.platform.avro.ManifestCompletedPayload;
import com.itland.platform.avro.ManifestEvent;
import com.itland.platform.avro.ManifestEventType;
import com.itland.platform.avro.ManifestFailedPayload;
import com.itland.platform.avro.PlanStalePayload;
import com.itland.platform.avro.PlanStatusPayload;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.itland.governance.support.WorkflowFixtures.APPROVER_1;
import static com.itland.governance.support.WorkflowFixtures.TEAM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * What Governance does around a dispatched execution command when the backend's answer is late, missing or reports a
 * stale plan: the authorization ledger, the team slot and the status query, against a real PostgreSQL. No backend runs
 * here; its events are handed to the event handler directly, exactly as the inbox work would after receiving them.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "governance.kafka.consumer-enabled=false",
    "governance.kafka.usage-consumer-enabled=false",
    "governance.outbox.poll-interval=1h",
    "governance.opa.max-retries=0",
    "governance.opa.revision-check-interval=1h",
    "governance.work.retry-backoff=1s",
    "governance.execution.recovery-interval=1h",
    "governance.execution.acceptance-grace=0s",
    "governance.execution.execution-timeout=0s",
    "governance.execution.status-query-interval=0s",
    "logging.structured.format.console=",
    "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://test-issuer"})
@Import(TestSecurityConfig.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ExecutionRecoveryIT {

  static final PostgreSQLContainer POSTGRES = WorkflowFixtures.postgres();

  static {
    POSTGRES.start();
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry r) {
    r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    r.add("spring.datasource.username", POSTGRES::getUsername);
    r.add("spring.datasource.password", POSTGRES::getPassword);
  }

  @MockitoBean PolicyEvaluationService evaluation;

  @Autowired ApprovalWorkflowService workflow;
  @Autowired ManifestRequestRepository requests;
  @Autowired DecisionRepository decisions;
  @Autowired ProposedPlanRepository plans;
  @Autowired OutboxRepository outbox;
  @Autowired ManifestEventHandler handler;
  @Autowired ExecutionRecoveryJob recovery;
  @Autowired Blocking blocking;
  @Autowired Clock clock;
  @Autowired JdbcClient jdbc;

  WorkflowFixtures fx;

  @BeforeAll
  void setUp() {
    fx = new WorkflowFixtures(requests, decisions, plans, workflow, evaluation, blocking, clock);
  }

  @AfterEach
  void freeTeamSlot() {
    jdbc.sql("DELETE FROM team_slot_waiter").update();
    jdbc.sql("UPDATE team_execution_slot SET owner_request_id = NULL, owner_plan_id = NULL, state = 'IDLE', acquired_at = NULL").update();
  }

  // ---- helpers ----

  /** A request whose plan was approved, re-evaluated and authorized: the execution command is in the outbox. */
  WorkflowFixtures.Stage2 authorized(String repository) {
    WorkflowFixtures.Stage2 s = fx.openStage2(repository, 7);
    fx.stubOpa(DecisionType.ALLOW, List.of());
    workflow.decide(APPROVER_1, s.approval().id(), new ApprovalWorkflowService.Decision(ApprovalVerdict.APPROVE, null, null, "it", null)).block(Duration.ofSeconds(30));
    awaitStatus(s, RequestStatus.PLAN_AUTHORIZED);
    return s;
  }

  ManifestRequest request(WorkflowFixtures.Stage2 s) {
    return blocking.transactional(() -> requests.findById(s.request().id()).orElseThrow());
  }

  void awaitStatus(WorkflowFixtures.Stage2 s, RequestStatus status) {
    await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(request(s).status()).isEqualTo(status));
  }

  String reasonCode(WorkflowFixtures.Stage2 s) {
    return jdbc.sql("SELECT status_reason_code FROM governance_request WHERE id = :id").param("id", s.request().id()).query(String.class).optional().orElse(null);
  }

  String authorization(WorkflowFixtures.Stage2 s) {
    return jdbc.sql("SELECT status FROM execution_authorization WHERE request_id = :r ORDER BY issued_at DESC LIMIT 1").param("r", s.request().id())
        .query(String.class).single();
  }

  String slot() {
    return jdbc.sql("SELECT state || '/' || coalesce(owner_request_id, '-') FROM team_execution_slot WHERE team_id = :t").param("t", TEAM).query(String.class).single();
  }

  List<String> commands(WorkflowFixtures.Stage2 s) {
    return blocking.transactional(() -> outbox.findByRequest(s.request().id())).stream().map(m -> String.valueOf(m.headers().get("commandType"))).toList();
  }

  /** The acceptance window of the request's execution command is over and nothing was heard. */
  void expireCommand(WorkflowFixtures.Stage2 s) {
    jdbc.sql("UPDATE execution_authorization SET issued_at = now() - interval '20 minutes', expires_at = now() - interval '5 minutes' WHERE request_id = :r")
        .param("r", s.request().id()).update();
  }

  ManifestEvent.Builder event(WorkflowFixtures.Stage2 s, ManifestEventType type) {
    return ManifestEvent.newBuilder().setEventId("evt-" + UUID.randomUUID()).setEventType(type).setRequestId(s.request().id()).setTeamId(TEAM)
        .setRepositoryId(s.request().repositoryId()).setEnvironment(WorkflowFixtures.ENVIRONMENT).setPlanId(s.plan().planId())
        .setPlanDigest(s.plan().planDigest()).setOccurredAt(Instant.now());
  }

  ManifestEventHandler.Outcome deliver(ManifestEvent event) {
    return blocking.transactional(() -> handler.handle(event));
  }

  ManifestEventHandler.Outcome planStatus(WorkflowFixtures.Stage2 s, String status) {
    return deliver(event(s, ManifestEventType.PLAN_STATUS).setPayload(PlanStatusPayload.newBuilder().setStatus(status).setFresh(false).build()).build());
  }

  // ---- scenarios ----

  @Test
  void anUnknownOutcomeKeepsTheTeamSlotAndIsResolvedByAskingTheBackend() {
    WorkflowFixtures.Stage2 first = authorized("repo-unknown");
    assertThat(authorization(first)).isEqualTo("ISSUED");
    assertThat(slot()).isEqualTo("HELD/" + first.request().id());

    // Nothing overdue yet: the sweep changes nothing.
    recovery.sweep();
    assertThat(request(first).status()).isEqualTo(RequestStatus.PLAN_AUTHORIZED);

    expireCommand(first);
    recovery.sweep();
    assertThat(request(first).status()).isEqualTo(RequestStatus.RECOVERY_REQUIRED);
    assertThat(reasonCode(first)).isEqualTo("EXECUTION_OUTCOME_UNKNOWN");
    assertThat(authorization(first)).isEqualTo("OUTCOME_UNKNOWN");
    assertThat(slot()).as("a timeout never frees the slot").isEqualTo("RECOVERY_REQUIRED/" + first.request().id());
    // The backend is asked about the original command; the command itself is never sent again.
    assertThat(commands(first)).containsExactly("AUTHORIZE_PLAN", "GET_PLAN_STATUS");
    String commandId = jdbc.sql("SELECT command_id FROM execution_authorization WHERE request_id = :r").param("r", first.request().id()).query(String.class).single();
    assertThat(blocking.transactional(() -> outbox.findByRequest(first.request().id())).get(1).payloadJson()).contains(commandId).contains(first.plan().planId());

    // Another request of the team cannot go on while the outcome is unknown.
    WorkflowFixtures.Stage2 second = fx.openStage2("repo-behind-unknown", 7);
    workflow.decide(APPROVER_1, second.approval().id(), new ApprovalWorkflowService.Decision(ApprovalVerdict.APPROVE, null, null, "it", null)).block(Duration.ofSeconds(30));
    await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(reasonCode(second)).isEqualTo("WAITING_FOR_TEAM_SLOT"));
    assertThat(commands(second)).isEmpty();

    // No answer: asked again. An answer that settles nothing: still in recovery.
    recovery.sweep();
    assertThat(commands(first)).containsExactly("AUTHORIZE_PLAN", "GET_PLAN_STATUS", "GET_PLAN_STATUS");
    assertThat(planStatus(first, "UNKNOWN_PLAN").code()).isEqualTo("STILL_UNKNOWN");
    assertThat(request(first).status()).isEqualTo(RequestStatus.RECOVERY_REQUIRED);
    assertThat(slot()).isEqualTo("RECOVERY_REQUIRED/" + first.request().id());

    // The backend reports the plan completed: the request ends with that outcome and the team moves on.
    assertThat(planStatus(first, "COMPLETED").code()).isEqualTo("COMPLETED");
    assertThat(request(first).status()).isEqualTo(RequestStatus.COMPLETED);
    assertThat(authorization(first)).isEqualTo("COMPLETED");
    awaitStatus(second, RequestStatus.PLAN_AUTHORIZED);
    assertThat(slot()).isEqualTo("HELD/" + second.request().id());
    assertThat(commands(first).stream().filter("AUTHORIZE_PLAN"::equals).count()).isEqualTo(1);
  }

  @Test
  void aBackendFoundExecutingLeavesRecoveryAndItsOutcomeEndsTheRequest() {
    WorkflowFixtures.Stage2 s = authorized("repo-executing");
    expireCommand(s);
    recovery.sweep();
    assertThat(request(s).status()).isEqualTo(RequestStatus.RECOVERY_REQUIRED);

    assertThat(planStatus(s, "EXECUTING").code()).isEqualTo("EXECUTING");
    assertThat(request(s).status()).isEqualTo(RequestStatus.EXECUTING);
    assertThat(reasonCode(s)).isNull();
    assertThat(authorization(s)).isEqualTo("ACKNOWLEDGED");
    assertThat(slot()).isEqualTo("HELD/" + s.request().id());

    deliver(event(s, ManifestEventType.MANIFEST_COMPLETED).setPayload(ManifestCompletedPayload.newBuilder().setResults(List.of()).build()).build());
    assertThat(request(s).status()).isEqualTo(RequestStatus.COMPLETED);
    assertThat(authorization(s)).isEqualTo("COMPLETED");
    assertThat(slot()).isEqualTo("IDLE/-");
  }

  @Test
  void aCommandTheBackendNeverAcceptedEndsTheRequestWithoutExecution() {
    WorkflowFixtures.Stage2 s = authorized("repo-never-accepted");
    expireCommand(s);
    recovery.sweep();

    planStatus(s, "PROPOSED");
    assertThat(request(s).status()).isEqualTo(RequestStatus.REJECTED_BY_ORCHESTRATOR);
    assertThat(reasonCode(s)).isEqualTo("EXECUTION_NOT_STARTED");
    assertThat(authorization(s)).isEqualTo("INVALIDATED");
    // The plan still pending at the backend is dropped; the expired command would be refused anyway.
    assertThat(commands(s)).containsExactly("AUTHORIZE_PLAN", "GET_PLAN_STATUS", "REJECT_PLAN");
    assertThat(slot()).isEqualTo("IDLE/-");
  }

  @Test
  void anAcknowledgedExecutionIsExecutingAndATimeoutPutsItInRecoveryNotInFailure() {
    WorkflowFixtures.Stage2 s = authorized("repo-started");
    deliver(event(s, ManifestEventType.EXECUTION_STARTED).setPayload(ExecutionStartedPayload.newBuilder().setExecuteCommandId("cmd").setActionCount(1).build()).build());
    assertThat(request(s).status()).isEqualTo(RequestStatus.EXECUTING);
    assertThat(authorization(s)).isEqualTo("ACKNOWLEDGED");
    // The acknowledgement delivered twice changes nothing.
    assertThat(deliver(event(s, ManifestEventType.EXECUTION_STARTED).setPayload(ExecutionStartedPayload.newBuilder().setExecuteCommandId("cmd").setActionCount(1).build()).build()).ignored()).isTrue();

    // No outcome within the execution timeout (0 s in this suite): recovery, with the slot kept.
    recovery.sweep();
    assertThat(request(s).status()).isEqualTo(RequestStatus.RECOVERY_REQUIRED);
    assertThat(slot()).isEqualTo("RECOVERY_REQUIRED/" + s.request().id());
    assertThat(commands(s)).containsExactly("AUTHORIZE_PLAN", "GET_PLAN_STATUS");

    // The late outcome event is the answer: a partial failure is recorded as such.
    deliver(event(s, ManifestEventType.MANIFEST_FAILED).setPayload(ManifestFailedPayload.newBuilder().setReasonCode("PARTIAL_FAILURE").setMessage("1 of 1 actions failed")
        .setResults(List.of()).build()).build());
    assertThat(request(s).status()).isEqualTo(RequestStatus.FAILED);
    assertThat(authorization(s)).isEqualTo("COMPLETED");
    assertThat(slot()).isEqualTo("IDLE/-");
  }

  @Test
  void aPlanTheBackendRefusesAsStaleIsReplacedUnderTheSameSlotGeneration() {
    WorkflowFixtures.Stage2 s = authorized("repo-backend-stale");
    long generation = jdbc.sql("SELECT fencing_token FROM team_execution_slot WHERE team_id = :t").param("t", TEAM).query(Long.class).single();

    ManifestEventHandler.Outcome outcome = deliver(event(s, ManifestEventType.PLAN_STALE)
        .setPayload(PlanStalePayload.newBuilder().setReasonCode("STATE_CHANGED").setMessage("state moved").build()).build());
    assertThat(outcome.code()).isEqualTo("REPLANNED");
    assertThat(request(s).status()).isEqualTo(RequestStatus.SUBMITTED);
    assertThat(reasonCode(s)).isEqualTo("PLAN_STALE_REPLANNING");
    assertThat(authorization(s)).isEqualTo("INVALIDATED");
    assertThat(commands(s)).containsExactly("AUTHORIZE_PLAN", "SUBMIT_MANIFEST");
    // The request still owns the slot; no other request of the team slipped in between.
    assertThat(slot()).isEqualTo("HELD/" + s.request().id());
    assertThat(jdbc.sql("SELECT fencing_token FROM team_execution_slot WHERE team_id = :t").param("t", TEAM).query(Long.class).single()).isEqualTo(generation);
  }

  @Test
  void aSlotLeftWithAnEndedRequestIsReclaimedByTheSweep() {
    WorkflowFixtures.Stage2 s = authorized("repo-reclaim");
    // The request ended without its slot being released (a path that should not exist; the sweep is the safety net).
    jdbc.sql("UPDATE governance_request SET status = 'COMPLETED' WHERE id = :id").param("id", s.request().id()).update();
    recovery.sweep();
    assertThat(slot()).as("an authorization may still execute: the sweep leaves the slot to recovery").isEqualTo("HELD/" + s.request().id());
    jdbc.sql("UPDATE execution_authorization SET status = 'COMPLETED' WHERE request_id = :r").param("r", s.request().id()).update();
    recovery.sweep();
    assertThat(slot()).isEqualTo("IDLE/-");

    // An idle slot with a request queued behind it (as after a manual close) is handed over by the sweep.
    WorkflowFixtures.Stage2 queued = fx.openStage2("repo-queued", 7);
    jdbc.sql("INSERT INTO team_slot_waiter (request_id, team_id, purpose, subject_ref, enqueued_at) VALUES (:r, :t, 'REVALIDATE', cast(:s as jsonb), now())")
        .param("r", queued.request().id()).param("t", TEAM).param("s", "{\"approvalCaseId\":\"" + queued.approval().id() + "\",\"actor\":\"it\"}").update();
    recovery.sweep();
    assertThat(slot()).isEqualTo("HELD/" + queued.request().id());
    assertThat(jdbc.sql("SELECT count(*) FROM team_slot_waiter").query(Long.class).single()).isZero();
    assertThat(jdbc.sql("SELECT count(*) FROM audit_event WHERE request_id = :r AND action = 'TEAM_SLOT_RECLAIMED'").param("r", s.request().id()).query(Long.class).single())
        .isEqualTo(1L);
  }
}
