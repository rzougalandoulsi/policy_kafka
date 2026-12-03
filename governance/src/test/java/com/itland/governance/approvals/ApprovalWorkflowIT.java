package com.itland.governance.approvals;

import com.itland.governance.application.approvals.ApprovalExceptions.ApprovalRuleException;
import com.itland.governance.application.approvals.workflow.ApprovalProcess;
import com.itland.governance.application.approvals.workflow.ApprovalWorkflowService;
import com.itland.governance.application.evaluation.PolicyEvaluationService;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.approval.ApprovalAction;
import com.itland.governance.domain.approval.ApprovalCase;
import com.itland.governance.domain.approval.ApprovalStatus;
import com.itland.governance.domain.approval.ApprovalVerdict;
import com.itland.governance.domain.decision.DecisionType;
import com.itland.governance.domain.decision.GovernanceStage;
import com.itland.governance.domain.request.RequestArtifact;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.RequestStatus;
import com.itland.governance.infrastructure.persistence.ApprovalRepository;
import com.itland.governance.infrastructure.persistence.AuditRepository;
import com.itland.governance.infrastructure.persistence.DecisionRepository;
import com.itland.governance.infrastructure.persistence.ManifestRequestRepository;
import com.itland.governance.infrastructure.persistence.OutboxRepository;
import com.itland.governance.infrastructure.persistence.ProposedPlanRepository;
import com.itland.governance.infrastructure.persistence.RequestArtifactRepository;
import com.itland.governance.infrastructure.security.CallerContext;
import com.itland.governance.support.TestJwt;
import com.itland.governance.support.TestSecurityConfig;
import com.itland.governance.support.WorkflowFixtures;
import org.flowable.engine.HistoryService;
import org.flowable.engine.ManagementService;
import org.flowable.engine.ProcessEngine;
import org.flowable.engine.RepositoryService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.flowable.engine.history.HistoricProcessInstance;
import org.flowable.engine.repository.ProcessDefinition;
import org.flowable.job.api.Job;
import org.flowable.spring.SpringProcessEngineConfiguration;
import org.flowable.task.api.Task;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.itland.governance.support.WorkflowFixtures.APPROVER_1;
import static com.itland.governance.support.WorkflowFixtures.APPROVER_2;
import static com.itland.governance.support.WorkflowFixtures.REQUESTER_WITH_APPROVER_ROLE;
import static com.itland.governance.support.WorkflowFixtures.TEAM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * The embedded Flowable engine running the approval processes against a real PostgreSQL (schema created by the
 * engine, approval cases and votes by Flyway V15), with OPA replaced by a controllable evaluation bean. A vote ends in
 * the approver's transaction; what follows an approved case (re-evaluation, release) runs from durable work and is
 * awaited. Kafka is not started: commands are asserted in the transactional outbox, which the relay publishes in the
 * end-to-end suite.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "governance.kafka.consumer-enabled=false",
    "governance.outbox.poll-interval=1h",
    "governance.opa.max-retries=0",
    "governance.opa.revision-check-interval=1h",
    "governance.work.retry-backoff=1s",
    "governance.work.max-attempts=4",
    "governance.execution.recovery-interval=1h",
    "flowable.process.async.executor.default-timer-job-acquire-wait-time=1s",
    "flowable.process.async.executor.default-async-job-acquire-wait-time=1s",
    "logging.structured.format.console=",
    "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://test-issuer"})
@Import(TestSecurityConfig.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApprovalWorkflowIT {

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
  @Autowired ApprovalRepository approvals;
  @Autowired ManifestRequestRepository requests;
  @Autowired DecisionRepository decisions;
  @Autowired ProposedPlanRepository plans;
  @Autowired OutboxRepository outbox;
  @Autowired AuditRepository audit;
  @Autowired com.itland.governance.application.lifecycle.ManifestEventHandler handler;
  @Autowired RequestArtifactRepository artifacts;
  @Autowired Blocking blocking;
  @Autowired Clock clock;
  @Autowired ProcessEngine engine;
  @Autowired RuntimeService runtime;
  @Autowired TaskService tasks;
  @Autowired RepositoryService repository;
  @Autowired ManagementService management;
  @Autowired HistoryService history;
  @Autowired SpringProcessEngineConfiguration configuration;
  @Autowired DataSource dataSource;
  @Autowired PlatformTransactionManager transactionManager;
  @Autowired ApplicationContext context;
  @Autowired JdbcClient jdbc;
  @LocalServerPort int port;

  WorkflowFixtures fx;
  WebTestClient client;

  @BeforeAll
  void setUp() {
    fx = new WorkflowFixtures(requests, decisions, plans, workflow, evaluation, blocking, clock);
    client = WebTestClient.bindToServer().baseUrl("http://localhost:" + port).responseTimeout(Duration.ofSeconds(30)).build();
  }

  @Autowired com.itland.governance.application.execution.ExecutionCoordinator execution;

  @BeforeEach
  void defaults() {
    fx.resetRequirements();
  }

  /** No backend answers in this suite, so an authorized plan never completes: free the team for the next test. */
  @AfterEach
  void freeTeamSlot() {
    jdbc.sql("DELETE FROM team_slot_waiter").update();
    jdbc.sql("UPDATE team_execution_slot SET owner_request_id = NULL, owner_plan_id = NULL, state = 'IDLE', acquired_at = NULL").update();
  }

  // ---- helpers ----

  static final CallerContext SECURITY_APPROVER = new CallerContext("security-1", Set.of(), Set.of(), Set.of("security-approver"));
  static final Duration RELEASE = Duration.ofSeconds(30);

  ApprovalCase approval(String id) {
    return blocking.transactional(() -> approvals.findById(id).orElseThrow());
  }

  List<ApprovalAction> votes(String approvalId) {
    return blocking.transactional(() -> approvals.actions(approvalId));
  }

  ManifestRequest request(String id) {
    return blocking.transactional(() -> requests.findById(id).orElseThrow());
  }

  void awaitStatus(String requestId, RequestStatus status) {
    await().atMost(RELEASE).untilAsserted(() -> assertThat(request(requestId).status()).isEqualTo(status));
  }

  String reasonCode(String requestId) {
    return jdbc.sql("SELECT status_reason_code FROM governance_request WHERE id = :id").param("id", requestId).query(String.class).optional().orElse(null);
  }

  List<OutboxRepository.OutboxMessage> outboxOf(String requestId) {
    return blocking.transactional(() -> outbox.findByRequest(requestId));
  }

  List<String> auditActions(String requestId) {
    return blocking.transactional(() -> audit.query(null, null, requestId, null, null, 100)).stream().map(AuditRepository.AuditEntry::action).toList();
  }

  ApprovalWorkflowService.Detail decide(CallerContext who, String approvalId, ApprovalVerdict verdict) {
    return decide(who, approvalId, new ApprovalWorkflowService.Decision(verdict, null, null, "it", null));
  }

  ApprovalWorkflowService.Detail decide(CallerContext who, String approvalId, ApprovalWorkflowService.Decision decision) {
    return workflow.decide(who, approvalId, decision).block(Duration.ofSeconds(30));
  }

  Task openTask(String approvalId) {
    return tasks.createTaskQuery().processInstanceBusinessKey(approvalId).taskDefinitionKey(ApprovalProcess.VERDICT_TASK).singleResult();
  }

  HistoricProcessInstance historic(String processInstanceId) {
    return history.createHistoricProcessInstanceQuery().processInstanceId(processInstanceId).singleResult();
  }

  static String commandType(OutboxRepository.OutboxMessage m) {
    return String.valueOf(m.headers().get("commandType"));
  }

  List<String> commandTypes(String requestId) {
    return outboxOf(requestId).stream().map(ApprovalWorkflowIT::commandType).toList();
  }

  // ---- deployment ----

  @Test
  @Order(1)
  void threeDefinitionsAreDeployedOnceAtStartup() {
    for (String key : ApprovalProcess.DEFINITION_KEYS) {
      ProcessDefinition latest = repository.createProcessDefinitionQuery().processDefinitionKey(key).latestVersion().singleResult();
      assertThat(latest).as(key).isNotNull();
      assertThat(latest.getVersion()).as(key).isEqualTo(1);
      assertThat(latest.getDeploymentId()).isNotNull();
    }
    assertThat(repository.createDeploymentQuery().deploymentName("governance-approvals").count()).isEqualTo(1);
    // Redeploying the unchanged resources under their deployed names creates no new version (duplicate filtering,
    // what every pod start does).
    String deploymentId = repository.createDeploymentQuery().deploymentName("governance-approvals").singleResult().getId();
    List<String> names = repository.getDeploymentResourceNames(deploymentId);
    assertThat(names).hasSize(3);
    var redeploy = repository.createDeployment().name("governance-approvals").enableDuplicateFiltering();
    for (String name : names) {
      redeploy.addInputStream(name, repository.getResourceAsStream(deploymentId, name));
    }
    redeploy.deploy();
    assertThat(repository.createDeploymentQuery().deploymentName("governance-approvals").count()).isEqualTo(1);
    assertThat(repository.createProcessDefinitionQuery().processDefinitionKey(ApprovalProcess.APPROVAL_DECISION).latestVersion().singleResult().getVersion()).isEqualTo(1);
  }

  @Test
  @Order(2)
  void readinessAndMetricsExposeTheEngine() {
    // OPA is not running in this suite, so the readiness group as a whole is DOWN; the engine contributor is UP.
    client.get().uri("/actuator/health/readiness").exchange().expectStatus().value(status -> assertThat(status).isIn(200, 503))
        .expectBody().jsonPath("$.components.workflowEngine.status").isEqualTo("UP")
        .jsonPath("$.components.workflowEngine.details.definitions.governance-manifest-approval").isEqualTo("v1")
        .jsonPath("$.components.workflowEngine.details.deadLetterJobs").isEqualTo(0);
    await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
      String body = client.get().uri("/actuator/prometheus").exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
      assertThat(body).contains("governance_workflow_jobs_deadletter").contains("governance_approvals_pending").contains("governance_workflow_instances_active")
          .doesNotContain("governance_approvals_legacy_pending");
    });
  }

  // ---- stage 1 ----

  @Test
  @Order(10)
  void stage1ApprovalStoresEvidenceThenRevalidationSubmitsTheManifest() {
    ApprovalCase opened = fx.openStage1("repo-s1-approve");
    assertThat(opened.stageName()).isEqualTo("MANIFEST");
    assertThat(opened.roundNumber()).isEqualTo(1);
    assertThat(opened.targetDigest()).isEqualTo(request(opened.requestId()).manifestDigest());
    assertThat(opened.processInstanceId()).isNotNull();
    assertThat(opened.definitionVersion()).isNotNull();
    assertThat(openTask(opened.id())).isNotNull();
    assertThat(openTask(opened.id()).getDueDate()).isEqualTo(Date.from(opened.deadlineAt()));
    assertThat(management.createTimerJobQuery().processInstanceId(opened.processInstanceId()).count()).isEqualTo(1);

    fx.stubOpa(DecisionType.ALLOW, List.of());
    ApprovalWorkflowService.Detail detail = decide(APPROVER_1, opened.id(), ApprovalVerdict.APPROVE);

    // The vote commits the approval, its evidence and the follow-up work; the release is not part of that transaction.
    assertThat(detail.approval().status()).isEqualTo(ApprovalStatus.APPROVED);
    assertThat(detail.request().status()).isEqualTo(RequestStatus.PENDING_APPROVAL_STAGE1);
    ApprovalCase approved = approval(opened.id());
    assertThat(approved.evidenceArtifactId()).isNotNull();
    assertThat(approved.evidenceExpiresAt()).isAfter(clock.instant());
    RequestArtifact evidence = blocking.transactional(() -> artifacts.findById(approved.evidenceArtifactId()).orElseThrow());
    assertThat(evidence.type()).isEqualTo(RequestArtifact.Type.APPROVAL_EVIDENCE);
    // Stored as JSON: compare without the whitespace the database adds.
    assertThat(evidence.payload().replace(" ", "")).contains("\"approvalCaseId\":\"" + opened.id() + "\"").contains("\"requirementId\":\"PROD_TOPIC_DELETE\"")
        .contains("\"subject\":\"approver-1\"").contains("\"issuer\":\"").contains("\"groups\":[\"governance-approver\"]")
        .contains("\"kind\":\"MANIFEST\"").contains(approved.manifestDigest());
    assertThat(historic(opened.processInstanceId()).getEndTime()).isNotNull();
    assertThat(openTask(opened.id())).isNull();
    assertThat(management.createTimerJobQuery().processInstanceId(opened.processInstanceId()).count()).isZero();

    awaitStatus(opened.requestId(), RequestStatus.SUBMITTED);
    List<OutboxRepository.OutboxMessage> commands = outboxOf(opened.requestId());
    assertThat(commands).hasSize(1);
    assertThat(commandType(commands.get(0))).isEqualTo("SUBMIT_MANIFEST");
    assertThat(commands.get(0).key()).isEqualTo(TEAM);
    assertThat(auditActions(opened.requestId())).contains("APPROVAL_OPENED", "APPROVAL_DECISION", "APPROVAL_APPROVED", "APPROVAL_RELEASE_STAGE1");
    assertThat(blocking.transactional(() -> decisions.findByRequest(opened.requestId()))).hasSize(2); // trigger + revalidation

    // The same verdict again after resolution is a replay: one vote, one release.
    assertThat(decide(APPROVER_1, opened.id(), ApprovalVerdict.APPROVE).approval().status()).isEqualTo(ApprovalStatus.APPROVED);
    assertThat(votes(opened.id())).hasSize(1);
    assertThat(outboxOf(opened.requestId())).hasSize(1);
  }

  @Test
  @Order(11)
  void stage1RejectionDeniesWithoutPublishing() {
    ApprovalCase opened = fx.openStage1("repo-s1-reject");
    fx.stubOpa(DecisionType.ALLOW, List.of());
    ApprovalWorkflowService.Detail detail = decide(APPROVER_1, opened.id(), ApprovalVerdict.REJECT);
    assertThat(detail.approval().status()).isEqualTo(ApprovalStatus.REJECTED);
    assertThat(detail.approval().resolutionReason()).isEqualTo("Rejected by approver-1");
    assertThat(detail.request().status()).isEqualTo(RequestStatus.STAGE1_DENIED);
    assertThat(outboxOf(opened.requestId())).isEmpty();
    assertThat(approval(opened.id()).evidenceArtifactId()).isNull();
    verify(evaluation, never()).evaluate(any(), any(), any(), any());
    assertThat(auditActions(opened.requestId())).contains("APPROVAL_REJECTED_RELEASE").doesNotContain("APPROVAL_APPROVED");
  }

  @Test
  @Order(12)
  void stage1DenyOnRevalidationEndsTheRequest() {
    ApprovalCase opened = fx.openStage1("repo-s1-deny");
    fx.stubOpa(DecisionType.DENY, List.of(WorkflowFixtures.violation("NAMING_CONVENTION")));
    assertThat(decide(APPROVER_1, opened.id(), ApprovalVerdict.APPROVE).approval().status()).isEqualTo(ApprovalStatus.APPROVED);
    awaitStatus(opened.requestId(), RequestStatus.STAGE1_DENIED);
    assertThat(request(opened.requestId()).failureReason()).contains("NAMING_CONVENTION");
    assertThat(outboxOf(opened.requestId())).isEmpty();
  }

  @Test
  @Order(13)
  void aRequirementStillOutstandingAfterApprovalOpensAnotherRoundInsteadOfReleasing() {
    ApprovalCase first = fx.openStage1("repo-s1-again");
    // The policies still ask for an approval although evidence exists (a new requirement, or evidence they do not accept).
    fx.requirements(new WorkflowFixtures.Requirement("SENSITIVE_PERMISSION", List.of("security-approver"), 1, false));
    fx.stubOpa(DecisionType.REQUIRE_APPROVAL, List.of());
    decide(APPROVER_1, first.id(), ApprovalVerdict.APPROVE);

    await().atMost(RELEASE).untilAsserted(() -> assertThat(blocking.transactional(() -> approvals.findByRequest(first.requestId()))).hasSize(2));
    List<ApprovalCase> rounds = blocking.transactional(() -> approvals.findByRequest(first.requestId()));
    assertThat(rounds.get(0).status()).isEqualTo(ApprovalStatus.APPROVED);
    ApprovalCase second = rounds.get(1);
    assertThat(second.roundNumber()).isEqualTo(2);
    assertThat(second.status()).isEqualTo(ApprovalStatus.PENDING);
    assertThat(second.requirements()).extracting(ApprovalCase.Requirement::requirementId).containsExactly("SENSITIVE_PERMISSION");
    assertThat(second.targetDigest()).isEqualTo(first.targetDigest());
    assertThat(request(first.requestId()).status()).isEqualTo(RequestStatus.PENDING_APPROVAL_STAGE1);
    assertThat(reasonCode(first.requestId())).isEqualTo("APPROVAL_REQUIRED_AGAIN");
    assertThat(outboxOf(first.requestId())).isEmpty();

    // The approver of the first round holds no group of the second one.
    assertThatThrownBy(() -> decide(APPROVER_1, second.id(), ApprovalVerdict.APPROVE))
        .isInstanceOf(com.itland.governance.infrastructure.security.AccessDeniedException.class);
    fx.stubOpa(DecisionType.ALLOW, List.of());
    decide(SECURITY_APPROVER, second.id(), ApprovalVerdict.APPROVE);
    awaitStatus(first.requestId(), RequestStatus.SUBMITTED);
    assertThat(commandTypes(first.requestId())).containsExactly("SUBMIT_MANIFEST");
  }

  // ---- stage 2 ----

  @Test
  @Order(20)
  void stage2ApprovalRevalidatesReservesAndAuthorizesThePlan() {
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-s2-approve", 7);
    assertThat(s.approval().stageName()).isEqualTo("ACTION_PLAN");
    assertThat(s.approval().targetDigest()).isEqualTo(s.plan().planDigest());
    var revalidation = fx.stubOpa(DecisionType.ALLOW, List.of());
    ApprovalWorkflowService.Detail detail = decide(APPROVER_1, s.approval().id(), ApprovalVerdict.APPROVE);

    assertThat(detail.approval().status()).isEqualTo(ApprovalStatus.APPROVED);
    assertThat(detail.request().status()).isEqualTo(RequestStatus.PENDING_APPROVAL_STAGE2);
    awaitStatus(s.request().id(), RequestStatus.PLAN_AUTHORIZED);
    List<OutboxRepository.OutboxMessage> commands = outboxOf(s.request().id());
    assertThat(commands).hasSize(1);
    assertThat(commandType(commands.get(0))).isEqualTo("AUTHORIZE_PLAN");
    assertThat(commands.get(0).payloadJson()).contains(revalidation.get().id()).contains(s.plan().planId());
    assertThat(auditActions(s.request().id())).contains("APPROVAL_APPROVED", "APPROVAL_RELEASE_STAGE2", "EXECUTION_AUTHORIZED");
    assertThat(historic(s.approval().processInstanceId()).getEndTime()).isNotNull();

    // The authorization ledger: one live authorization for the plan, bound to the evaluation, the plan digest and the
    // team slot generation, and the command carries the same generation, state token and reference.
    Map<String, Object> authorization = jdbc.sql("SELECT * FROM execution_authorization WHERE request_id = :r").param("r", s.request().id()).query().singleRow();
    assertThat(authorization).containsEntry("plan_id", s.plan().planId()).containsEntry("plan_digest", s.plan().planDigest())
        .containsEntry("evaluation_id", revalidation.get().id()).containsEntry("status", "ISSUED").containsEntry("team_id", TEAM);
    long fence = ((Number) authorization.get("team_fencing_token")).longValue();
    assertThat(fence).isPositive();
    assertThat(commands.get(0).payloadJson().replace(" ", "")).contains("\"contractVersion\":2").contains(String.valueOf(authorization.get("id")));
    assertThat(jdbc.sql("SELECT owner_request_id || '/' || state || '/' || fencing_token FROM team_execution_slot WHERE team_id = :t").param("t", TEAM)
        .query(String.class).single()).isEqualTo(s.request().id() + "/HELD/" + fence);
  }

  @Test
  @Order(21)
  void stage2RejectionPublishesRejectPlan() {
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-s2-reject", 7);
    fx.stubOpa(DecisionType.ALLOW, List.of());
    ApprovalWorkflowService.Detail detail = decide(APPROVER_1, s.approval().id(), ApprovalVerdict.REJECT);
    assertThat(detail.approval().status()).isEqualTo(ApprovalStatus.REJECTED);
    assertThat(detail.request().status()).isEqualTo(RequestStatus.PLAN_REJECTED);
    List<OutboxRepository.OutboxMessage> commands = outboxOf(s.request().id());
    assertThat(commands).hasSize(1);
    assertThat(commandType(commands.get(0))).isEqualTo("REJECT_PLAN");
    assertThat(commands.get(0).payloadJson()).contains("APPROVAL_REJECTED");
    verify(evaluation, never()).evaluate(any(), any(), any(), any());
  }

  @Test
  @Order(22)
  void aPlanThatWentStaleWhileItWaitedIsReplacedAndTheApprovalDoesNotCarryOver() {
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-s2-stale", 7);
    fx.stubOpa(DecisionType.ALLOW, List.of());
    assertThat(decide(APPROVER_1, s.approval().id(), ApprovalVerdict.APPROVE).approval().status()).isEqualTo(ApprovalStatus.APPROVED);
    awaitStatus(s.request().id(), RequestStatus.PLAN_AUTHORIZED);

    // Whether a plan is still current is the backend's to say: the state moved while the humans decided, and it
    // refuses the execution command before dispatching anything. A new plan is requested; nothing was executed.
    blocking.transactionalVoid(() -> handler.handle(com.itland.platform.avro.ManifestEvent.newBuilder().setEventId("evt-" + UUID.randomUUID())
        .setEventType(com.itland.platform.avro.ManifestEventType.PLAN_STALE).setRequestId(s.request().id()).setTeamId(TEAM)
        .setRepositoryId(s.request().repositoryId()).setEnvironment(WorkflowFixtures.ENVIRONMENT).setPlanId(s.plan().planId())
        .setPlanDigest(s.plan().planDigest()).setOccurredAt(java.time.Instant.now())
        .setPayload(com.itland.platform.avro.PlanStalePayload.newBuilder().setReasonCode("STATE_CHANGED").setMessage("state moved").build()).build()));
    assertThat(request(s.request().id()).status()).isEqualTo(RequestStatus.SUBMITTED);
    assertThat(reasonCode(s.request().id())).isEqualTo("PLAN_STALE_REPLANNING");
    assertThat(commandTypes(s.request().id())).containsExactly("AUTHORIZE_PLAN", "SUBMIT_MANIFEST");
    assertThat(auditActions(s.request().id())).contains("REQUEST_REPLANNED");

    // The replacement plan is another target: the evidence of the approved case is not offered for it.
    assertThat(blocking.transactional(() -> approvals.findApprovedForTarget(s.request().id(), GovernanceStage.ACTION_PLAN, s.plan().planDigest()))).hasSize(1);
    assertThat(blocking.transactional(() -> approvals.findApprovedForTarget(s.request().id(), GovernanceStage.ACTION_PLAN, "sha256:replacement"))).isEmpty();
  }

  @Test
  @Order(23)
  void stage2DenyOnRevalidationPublishesPolicyDenied() {
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-s2-deny", 7);
    fx.stubOpa(DecisionType.DENY, List.of(WorkflowFixtures.violation("TEAM_QUOTA_EXCEEDED")));
    decide(APPROVER_1, s.approval().id(), ApprovalVerdict.APPROVE);
    awaitStatus(s.request().id(), RequestStatus.PLAN_REJECTED);
    List<OutboxRepository.OutboxMessage> commands = outboxOf(s.request().id());
    assertThat(commands).hasSize(1);
    assertThat(commands.get(0).payloadJson()).contains("POLICY_DENIED").contains("TEAM_QUOTA_EXCEEDED");
  }

  @Test
  @Order(24)
  void anUnavailablePolicyEngineKeepsTheApprovalAndRetriesTheRelease() {
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-s2-error", 7);
    fx.stubOpa(DecisionType.ERROR, List.of());
    assertThat(decide(APPROVER_1, s.approval().id(), ApprovalVerdict.APPROVE).approval().status()).isEqualTo(ApprovalStatus.APPROVED);

    // The vote is kept; the request waits, qualified by a reason code, and nothing is released.
    await().atMost(RELEASE).untilAsserted(() -> assertThat(reasonCode(s.request().id())).isEqualTo("POLICY_EVALUATION_RETRY"));
    assertThat(approval(s.approval().id()).status()).isEqualTo(ApprovalStatus.APPROVED);
    assertThat(votes(s.approval().id())).hasSize(1);
    assertThat(request(s.request().id()).status()).isEqualTo(RequestStatus.PENDING_APPROVAL_STAGE2);
    assertThat(outboxOf(s.request().id())).isEmpty();

    // OPA is back: the same work item releases the plan; the approver does nothing again.
    fx.stubOpa(DecisionType.ALLOW, List.of());
    awaitStatus(s.request().id(), RequestStatus.PLAN_AUTHORIZED);
    assertThat(commandTypes(s.request().id())).containsExactly("AUTHORIZE_PLAN");
    assertThat(reasonCode(s.request().id())).isNull();
  }

  @Test
  @Order(25)
  void planReplacedUnderneathTheApprovalFailsClosed() {
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-s2-replaced", 7);
    // Stored plans are immutable (upsert ignores conflicts); corrupt the stored digest directly to simulate a swap.
    blocking.transactionalVoid(() -> jdbc.sql("UPDATE proposed_plan SET plan_digest = 'sha256:replaced' WHERE plan_id = :p").param("p", s.plan().planId()).update());
    fx.stubOpa(DecisionType.ALLOW, List.of());
    decide(APPROVER_1, s.approval().id(), ApprovalVerdict.APPROVE);
    // Every attempt refuses the swapped plan; once the retry budget is spent the request fails and the plan is dropped.
    awaitStatus(s.request().id(), RequestStatus.FAILED);
    assertThat(commandTypes(s.request().id())).containsExactly("REJECT_PLAN");
    assertThat(outboxOf(s.request().id()).get(0).payloadJson()).contains("EVALUATION_ERROR");
    verify(evaluation, never()).evaluate(any(), any(), any(), any());
    assertThat(auditActions(s.request().id())).contains("APPROVAL_REVALIDATION_EXHAUSTED");
  }

  // ---- requirements, quorum, separation of duties, idempotency, concurrency ----

  @Test
  @Order(30)
  void quorumOfTwoNeedsTwoDistinctApprovers() {
    fx.requirements(new WorkflowFixtures.Requirement("PROD_TOPIC_DELETE", List.of("governance-approver"), 2, false));
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-quorum", 7);
    fx.stubOpa(DecisionType.ALLOW, List.of());
    ApprovalWorkflowService.Detail first = decide(APPROVER_1, s.approval().id(), ApprovalVerdict.APPROVE);
    assertThat(first.approval().status()).isEqualTo(ApprovalStatus.PENDING);
    assertThat(first.request().status()).isEqualTo(RequestStatus.PENDING_APPROVAL_STAGE2);
    Task again = openTask(s.approval().id());
    assertThat(again).as("a new verdict task iteration").isNotNull();
    assertThat(runtime.getVariable(again.getProcessInstanceId(), ApprovalProcess.REQUIREMENTS_SATISFIED)).isEqualTo(false);
    // The same approver again counts once.
    assertThat(decide(APPROVER_1, s.approval().id(), ApprovalVerdict.APPROVE).approval().status()).isEqualTo(ApprovalStatus.PENDING);
    assertThat(votes(s.approval().id())).hasSize(1);
    assertThat(decide(APPROVER_2, s.approval().id(), ApprovalVerdict.APPROVE).approval().status()).isEqualTo(ApprovalStatus.APPROVED);
    awaitStatus(s.request().id(), RequestStatus.PLAN_AUTHORIZED);
    assertThat(outboxOf(s.request().id())).hasSize(1);

    WorkflowFixtures.Stage2 r = fx.openStage2("repo-quorum-reject", 7);
    decide(APPROVER_1, r.approval().id(), ApprovalVerdict.APPROVE);
    ApprovalWorkflowService.Detail rejected = decide(APPROVER_2, r.approval().id(), ApprovalVerdict.REJECT);
    assertThat(rejected.approval().status()).isEqualTo(ApprovalStatus.REJECTED);
    assertThat(rejected.request().status()).isEqualTo(RequestStatus.PLAN_REJECTED);
  }

  @Test
  @Order(31)
  void separationOfDutiesIsEnforcedBeforeTheTaskIsTouched() {
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-sod", 7);
    assertThatThrownBy(() -> decide(REQUESTER_WITH_APPROVER_ROLE, s.approval().id(), ApprovalVerdict.APPROVE))
        .isInstanceOf(ApprovalRuleException.class).hasMessageContaining("Separation of duties");
    assertThat(votes(s.approval().id())).isEmpty();
    assertThat(openTask(s.approval().id())).isNotNull();
    assertThat(approval(s.approval().id()).status()).isEqualTo(ApprovalStatus.PENDING);

    // A requirement may allow the requester; that is the policies' choice, not a client flag.
    fx.requirements(new WorkflowFixtures.Requirement("PROD_TOPIC_DELETE", List.of("governance-approver"), 1, true));
    WorkflowFixtures.Stage2 allowed = fx.openStage2("repo-sod-allowed", 7);
    fx.stubOpa(DecisionType.ALLOW, List.of());
    assertThat(decide(REQUESTER_WITH_APPROVER_ROLE, allowed.approval().id(), ApprovalVerdict.APPROVE).approval().status()).isEqualTo(ApprovalStatus.APPROVED);
    awaitStatus(allowed.request().id(), RequestStatus.PLAN_AUTHORIZED);
  }

  @Test
  @Order(32)
  void openingTwiceForTheSameTargetAndRequirementsReusesTheOpenCase() {
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-duplicate", 7);
    ApprovalCase again = blocking.transactional(() -> workflow.open(request(s.request().id()), s.trigger(), GovernanceStage.ACTION_PLAN, s.plan()));
    assertThat(again.id()).isEqualTo(s.approval().id());
    // The called sub-process inherits the business key, hence one parent and one child instance.
    assertThat(runtime.createProcessInstanceQuery().processInstanceBusinessKey(s.approval().id()).processDefinitionKey(ApprovalProcess.ACTION_PLAN_APPROVAL).count()).isEqualTo(1);
    assertThat(runtime.createProcessInstanceQuery().processInstanceBusinessKey(s.approval().id()).processDefinitionKey(ApprovalProcess.APPROVAL_DECISION).count()).isEqualTo(1);
    assertThat(tasks.createTaskQuery().processInstanceBusinessKey(s.approval().id()).count()).isEqualTo(1);
    assertThat(blocking.transactional(() -> approvals.findByRequest(s.request().id()))).hasSize(1);
  }

  @Test
  @Order(33)
  void concurrentDecisionsOnOneApprovalAreSerialised() throws Exception {
    fx.requirements(new WorkflowFixtures.Requirement("PROD_TOPIC_DELETE", List.of("governance-approver"), 2, false));
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-race", 7);
    fx.stubOpa(DecisionType.ALLOW, List.of());
    CountDownLatch go = new CountDownLatch(1);
    CompletableFuture<ApprovalStatus> a = CompletableFuture.supplyAsync(() -> { awaitLatch(go); return decide(APPROVER_1, s.approval().id(), ApprovalVerdict.APPROVE).approval().status(); });
    CompletableFuture<ApprovalStatus> b = CompletableFuture.supplyAsync(() -> { awaitLatch(go); return decide(APPROVER_2, s.approval().id(), ApprovalVerdict.APPROVE).approval().status(); });
    go.countDown();
    List<ApprovalStatus> outcomes = List.of(a.get(60, TimeUnit.SECONDS), b.get(60, TimeUnit.SECONDS));
    assertThat(outcomes).containsExactlyInAnyOrder(ApprovalStatus.PENDING, ApprovalStatus.APPROVED);
    assertThat(approval(s.approval().id()).status()).isEqualTo(ApprovalStatus.APPROVED);
    awaitStatus(s.request().id(), RequestStatus.PLAN_AUTHORIZED);
    assertThat(outboxOf(s.request().id())).hasSize(1);
    assertThat(votes(s.approval().id())).hasSize(2);
  }

  @Test
  @Order(34)
  void eachRequirementNeedsItsOwnEligibleApprovers() {
    fx.requirements(new WorkflowFixtures.Requirement("PROD_TOPIC_DELETE", List.of("governance-approver"), 1, false),
        new WorkflowFixtures.Requirement("SENSITIVE_PERMISSION", List.of("security-approver"), 1, false));
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-two-requirements", 7);
    fx.stubOpa(DecisionType.ALLOW, List.of());

    // A vote counts only for the requirements whose group the approver holds.
    ApprovalWorkflowService.Detail first = decide(APPROVER_1, s.approval().id(), ApprovalVerdict.APPROVE);
    assertThat(first.approval().status()).isEqualTo(ApprovalStatus.PENDING);
    assertThat(first.actions()).extracting(ApprovalAction::requirementId).containsExactly("PROD_TOPIC_DELETE");
    // Naming a requirement one may not decide is refused, and naming one that does not exist too.
    assertThatThrownBy(() -> decide(APPROVER_1, s.approval().id(), new ApprovalWorkflowService.Decision(ApprovalVerdict.APPROVE, "SENSITIVE_PERMISSION", null, null, null)))
        .isInstanceOf(com.itland.governance.infrastructure.security.AccessDeniedException.class);
    assertThatThrownBy(() -> decide(APPROVER_1, s.approval().id(), new ApprovalWorkflowService.Decision(ApprovalVerdict.APPROVE, "NO_SUCH", null, null, null)))
        .isInstanceOf(ApprovalRuleException.class).hasMessageContaining("NO_SUCH");
    assertThat(outboxOf(s.request().id())).isEmpty();

    // Someone who may vote on a requirement may read the case, even without the general approver role; others may not.
    assertThat(workflow.get(SECURITY_APPROVER, s.approval().id()).block(Duration.ofSeconds(10)).approval().id()).isEqualTo(s.approval().id());
    assertThatThrownBy(() -> workflow.get(new CallerContext("stranger", Set.of(), Set.of(), Set.of("developer")), s.approval().id()).block(Duration.ofSeconds(10)))
        .isInstanceOf(com.itland.governance.infrastructure.security.AccessDeniedException.class);

    ApprovalWorkflowService.Detail second = decide(SECURITY_APPROVER, s.approval().id(),
        new ApprovalWorkflowService.Decision(ApprovalVerdict.APPROVE, "SENSITIVE_PERMISSION", s.plan().planDigest(), "reviewed", "key-1"));
    assertThat(second.approval().status()).isEqualTo(ApprovalStatus.APPROVED);
    awaitStatus(s.request().id(), RequestStatus.PLAN_AUTHORIZED);
    RequestArtifact evidence = blocking.transactional(() -> artifacts.findById(approval(s.approval().id()).evidenceArtifactId()).orElseThrow());
    assertThat(evidence.payload().replace(" ", "")).contains("\"requirementId\":\"PROD_TOPIC_DELETE\"").contains("\"requirementId\":\"SENSITIVE_PERMISSION\"")
        .contains("\"subject\":\"security-1\"").contains("\"groups\":[\"security-approver\"]");
  }

  @Test
  @Order(35)
  void decisionsAreIdempotentAndBoundToTheTargetTheApproverReviewed() {
    fx.requirements(new WorkflowFixtures.Requirement("PROD_TOPIC_DELETE", List.of("governance-approver"), 2, false));
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-idempotent", 7);
    String id = s.approval().id();

    // The digest the approver reviewed must be the one the case is bound to.
    assertThatThrownBy(() -> decide(APPROVER_1, id, new ApprovalWorkflowService.Decision(ApprovalVerdict.APPROVE, null, "sha256:another-plan", null, "k-1")))
        .isInstanceOf(ApprovalRuleException.class).hasMessageContaining("is bound to");
    assertThat(votes(id)).isEmpty();

    ApprovalWorkflowService.Decision vote = new ApprovalWorkflowService.Decision(ApprovalVerdict.APPROVE, null, s.plan().planDigest(), "ok", "k-2");
    decide(APPROVER_1, id, vote);
    decide(APPROVER_1, id, vote); // the same call delivered twice
    assertThat(votes(id)).hasSize(1);
    assertThat(approval(id).status()).isEqualTo(ApprovalStatus.PENDING);
    // The same key with another decision is a conflict, not a second vote.
    assertThatThrownBy(() -> decide(APPROVER_1, id, new ApprovalWorkflowService.Decision(ApprovalVerdict.APPROVE, null, s.plan().planDigest(), "changed my comment", "k-2")))
        .isInstanceOf(ApprovalRuleException.class).hasMessageContaining("Idempotency key");
    // A principal cannot turn an approval into a rejection.
    assertThatThrownBy(() -> decide(APPROVER_1, id, ApprovalVerdict.REJECT))
        .isInstanceOf(ApprovalRuleException.class).hasMessageContaining("already recorded APPROVE");
    assertThat(votes(id)).hasSize(1);
  }

  // ---- deadline, cancellation ----

  @Test
  @Order(40)
  void deadlineTimerExpiresTheApprovalThroughTheAsyncExecutor() {
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-expire", 7);
    Job timer = management.createTimerJobQuery().processInstanceId(s.approval().processInstanceId()).singleResult();
    assertThat(timer.getDuedate()).isEqualTo(Date.from(s.approval().deadlineAt()));
    try {
      configuration.getClock().setCurrentTime(Date.from(s.approval().deadlineAt().plusSeconds(5)));
      await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(approval(s.approval().id()).status()).isEqualTo(ApprovalStatus.EXPIRED));
    } finally {
      configuration.getClock().reset();
    }
    assertThat(request(s.request().id()).status()).isEqualTo(RequestStatus.APPROVAL_EXPIRED);
    List<OutboxRepository.OutboxMessage> commands = outboxOf(s.request().id());
    assertThat(commands).hasSize(1);
    assertThat(commandType(commands.get(0))).isEqualTo("REJECT_PLAN");
    assertThat(commands.get(0).payloadJson()).contains("APPROVAL_EXPIRED");
    assertThat(auditActions(s.request().id())).contains("APPROVAL_EXPIRED");
    assertThat(historic(s.approval().processInstanceId()).getEndTime()).isNotNull();
    assertThat(management.createDeadLetterJobQuery().count()).isZero();
    // A late verdict is refused on the resolved approval.
    assertThatThrownBy(() -> decide(APPROVER_1, s.approval().id(), ApprovalVerdict.APPROVE))
        .isInstanceOf(ApprovalRuleException.class).hasMessageContaining("EXPIRED");
  }

  @Test
  @Order(41)
  void stage1DeadlineExpiresWithoutPublishing() {
    ApprovalCase opened = fx.openStage1("repo-expire-s1");
    withoutAsyncExecutor(() -> {
      Job timer = management.createTimerJobQuery().processInstanceId(opened.processInstanceId()).singleResult();
      management.moveTimerToExecutableJob(timer.getId());
      management.executeJob(timer.getId());
    });
    assertThat(approval(opened.id()).status()).isEqualTo(ApprovalStatus.EXPIRED);
    assertThat(request(opened.requestId()).status()).isEqualTo(RequestStatus.APPROVAL_EXPIRED);
    assertThat(outboxOf(opened.requestId())).isEmpty();
  }

  @Test
  @Order(42)
  void cancellationEndsTheProcessWithoutPublishing() {
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-cancel", 7);
    blocking.transactionalVoid(() -> workflow.cancel(s.request().id(), "Request ended: COMPLETED"));
    ApprovalCase cancelled = approval(s.approval().id());
    assertThat(cancelled.status()).isEqualTo(ApprovalStatus.CANCELLED);
    assertThat(cancelled.resolutionReason()).isEqualTo("Request ended: COMPLETED");
    assertThat(historic(s.approval().processInstanceId()).getEndTime()).isNotNull();
    assertThat(outboxOf(s.request().id())).isEmpty();
    assertThat(auditActions(s.request().id())).contains("APPROVAL_CANCELLED");
    assertThat(management.createTimerJobQuery().processInstanceId(s.approval().processInstanceId()).count()).isZero();
    // Cancelling again is a no-op.
    blocking.transactionalVoid(() -> workflow.cancel(s.request().id(), "again"));
    assertThat(approval(s.approval().id()).resolutionReason()).isEqualTo("Request ended: COMPLETED");
  }

  @Test
  @Order(43)
  void aCaseWhoseTargetWasReplacedIsSupersededAndCanNoLongerBeDecided() {
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-superseded", 7);
    blocking.transactionalVoid(() -> workflow.supersede(s.request().id(), "Plan replaced"));
    ApprovalCase superseded = approval(s.approval().id());
    assertThat(superseded.status()).isEqualTo(ApprovalStatus.SUPERSEDED);
    assertThat(historic(s.approval().processInstanceId()).getEndTime()).isNotNull();
    assertThat(auditActions(s.request().id())).contains("APPROVAL_SUPERSEDED");
    assertThatThrownBy(() -> decide(APPROVER_1, s.approval().id(), ApprovalVerdict.APPROVE))
        .isInstanceOf(ApprovalRuleException.class).hasMessageContaining("SUPERSEDED");
  }

  @Test
  @Order(44)
  void aFinalVoteAndTheDeadlineRacingProduceExactlyOneOutcome() throws Exception {
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-vote-vs-deadline", 7);
    fx.stubOpa(DecisionType.ALLOW, List.of());
    CountDownLatch go = new CountDownLatch(1);
    withoutAsyncExecutor(() -> {
      Job timer = management.createTimerJobQuery().processInstanceId(s.approval().processInstanceId()).singleResult();
      management.moveTimerToExecutableJob(timer.getId());
      CompletableFuture<String> vote = CompletableFuture.supplyAsync(() -> {
        awaitLatch(go);
        try {
          return decide(APPROVER_1, s.approval().id(), ApprovalVerdict.APPROVE).approval().status().name();
        } catch (RuntimeException e) {
          return "REFUSED";
        }
      });
      CompletableFuture<String> deadline = CompletableFuture.supplyAsync(() -> {
        awaitLatch(go);
        try {
          management.executeJob(timer.getId());
          return "FIRED";
        } catch (RuntimeException e) {
          return "LOST";
        }
      });
      go.countDown();
      try {
        vote.get(60, TimeUnit.SECONDS);
        deadline.get(60, TimeUnit.SECONDS);
      } catch (Exception e) {
        throw new AssertionError(e);
      }
    });
    ApprovalStatus outcome = approval(s.approval().id()).status();
    assertThat(outcome).isIn(ApprovalStatus.APPROVED, ApprovalStatus.EXPIRED);
    if (outcome == ApprovalStatus.APPROVED) {
      awaitStatus(s.request().id(), RequestStatus.PLAN_AUTHORIZED);
      assertThat(commandTypes(s.request().id())).containsExactly("AUTHORIZE_PLAN");
      assertThat(auditActions(s.request().id())).doesNotContain("APPROVAL_EXPIRED");
    } else {
      assertThat(request(s.request().id()).status()).isEqualTo(RequestStatus.APPROVAL_EXPIRED);
      assertThat(commandTypes(s.request().id())).containsExactly("REJECT_PLAN");
      assertThat(approval(s.approval().id()).evidenceArtifactId()).isNull();
      assertThat(auditActions(s.request().id())).doesNotContain("APPROVAL_APPROVED");
    }
  }

  // ---- restart recovery, multiple engines on one database ----

  @Test
  @Order(50)
  void aSecondEngineOnTheSameDatabaseRunsTheDueTimerExactlyOnce() {
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-restart", 7);
    SpringProcessEngineConfiguration second = new SpringProcessEngineConfiguration();
    second.setEngineName("governance-replica");
    second.setDataSource(dataSource);
    second.setTransactionManager(transactionManager);
    second.setApplicationContext(context);
    second.setDatabaseSchemaUpdate("true");
    second.setAsyncExecutorActivate(false);
    second.setDisableIdmEngine(true);
    second.setDisableEventRegistry(true);
    ProcessEngine replica = second.buildProcessEngine();
    try {
      // The first engine's executor is paused so the replica (a freshly started pod) is the one that runs the job.
      withoutAsyncExecutor(() -> {
        Job timer = replica.getManagementService().createTimerJobQuery().processInstanceId(s.approval().processInstanceId()).singleResult();
        assertThat(timer).isNotNull();
        replica.getManagementService().moveTimerToExecutableJob(timer.getId());
        replica.getManagementService().executeJob(timer.getId());
      });
    } finally {
      replica.close();
    }
    assertThat(approval(s.approval().id()).status()).isEqualTo(ApprovalStatus.EXPIRED);
    assertThat(auditActions(s.request().id()).stream().filter("APPROVAL_EXPIRED"::equals).count()).isEqualTo(1);
    assertThat(outboxOf(s.request().id())).hasSize(1);
    // The first engine sees the ended instance and has nothing left to run.
    assertThat(historic(s.approval().processInstanceId()).getEndTime()).isNotNull();
    assertThat(management.createTimerJobQuery().processInstanceId(s.approval().processInstanceId()).count()).isZero();
  }

  @Test
  @Order(51)
  void aPendingCaseWithoutProcessIsAdoptedAtStartup() {
    // A case carried over from before the workflow engine: the row exists, no process instance owns it.
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-adopt", 7);
    String orphanId = "apr-orphan-" + UUID.randomUUID();
    blocking.transactionalVoid(() -> {
      workflow.cancel(s.request().id(), "replaced by an orphan for the test");
      ApprovalCase c = s.approval();
      approvals.insert(new ApprovalCase(orphanId, c.requestId(), c.stage(), c.planId(), c.openingEvaluationId(), 2, c.targetDigest(), c.manifestDigest(),
          c.planDigest(), c.requirements(), c.requirementsDigest(), c.policyReleaseId(), c.configurationDigest(), null, null, null, orphanId,
          ApprovalStatus.PENDING, c.requesterId(), clock.instant().plusSeconds(3600), clock.instant(), null, null, null, null, 0));
    });
    assertThat(openTask(orphanId)).isNull();

    assertThat(workflow.adoptCasesWithoutProcess()).isEqualTo(1);
    assertThat(workflow.adoptCasesWithoutProcess()).isZero();
    ApprovalCase adopted = approval(orphanId);
    assertThat(adopted.processInstanceId()).isNotNull();
    assertThat(openTask(orphanId)).isNotNull();
    assertThat(management.createTimerJobQuery().processInstanceId(adopted.processInstanceId()).count()).isEqualTo(1);

    fx.stubOpa(DecisionType.ALLOW, List.of());
    decide(APPROVER_1, orphanId, ApprovalVerdict.APPROVE);
    awaitStatus(s.request().id(), RequestStatus.PLAN_AUTHORIZED);
  }

  // ---- definition versioning ----

  @Test
  @Order(60)
  void inFlightInstancesStayOnTheirDefinitionVersionAfterAnUpgrade() throws Exception {
    WorkflowFixtures.Stage2 before = fx.openStage2("repo-upgrade-before", 7);
    String current = new String(getClass().getResourceAsStream("/processes/approval-decision.bpmn20.xml").readAllBytes(), StandardCharsets.UTF_8);
    String next = current.replace("<documentation>v2: ", "<documentation>v3 (test): ");
    assertThat(next).isNotEqualTo(current);
    int previous = repository.createProcessDefinitionQuery().processDefinitionKey(ApprovalProcess.APPROVAL_DECISION).latestVersion().singleResult().getVersion();
    repository.createDeployment().name("governance-approvals").addString("approval-decision.bpmn20.xml", next).deploy();
    assertThat(repository.createProcessDefinitionQuery().processDefinitionKey(ApprovalProcess.APPROVAL_DECISION).latestVersion().singleResult().getVersion()).isEqualTo(previous + 1);

    WorkflowFixtures.Stage2 after = fx.openStage2("repo-upgrade-after", 7);
    HistoricProcessInstance childBefore = history.createHistoricProcessInstanceQuery().superProcessInstanceId(before.approval().processInstanceId()).singleResult();
    HistoricProcessInstance childAfter = history.createHistoricProcessInstanceQuery().superProcessInstanceId(after.approval().processInstanceId()).singleResult();
    assertThat(childBefore.getProcessDefinitionVersion()).isEqualTo(previous);
    assertThat(childAfter.getProcessDefinitionVersion()).isEqualTo(previous + 1);

    fx.stubOpa(DecisionType.ALLOW, List.of());
    decide(APPROVER_1, before.approval().id(), ApprovalVerdict.APPROVE);
    awaitStatus(before.request().id(), RequestStatus.PLAN_AUTHORIZED);
    // Both requests are of one team: the second approved plan waits for the team slot the first one holds.
    decide(APPROVER_1, after.approval().id(), ApprovalVerdict.APPROVE);
    await().atMost(RELEASE).untilAsserted(() -> assertThat(reasonCode(after.request().id())).isEqualTo("WAITING_FOR_TEAM_SLOT"));
    assertThat(request(after.request().id()).status()).isEqualTo(RequestStatus.PENDING_APPROVAL_STAGE2);
    assertThat(outboxOf(after.request().id())).isEmpty();
    // The first execution ends (here: its slot is released as a confirmed outcome would): the waiting one goes on.
    blocking.transactionalVoid(() -> execution.release(request(before.request().id()), "outcome confirmed (test)"));
    awaitStatus(after.request().id(), RequestStatus.PLAN_AUTHORIZED);
    assertThat(auditActions(after.request().id())).contains("TEAM_SLOT_WAITING", "TEAM_SLOT_GRANTED");
    List<Long> generations = jdbc.sql("SELECT team_fencing_token FROM execution_authorization WHERE request_id IN (:a, :b) ORDER BY issued_at")
        .param("a", before.request().id()).param("b", after.request().id()).query(Long.class).list();
    assertThat(generations).hasSize(2);
    assertThat(generations.get(1)).as("a new owner of the slot gets a higher generation").isGreaterThan(generations.get(0));
    assertThat(history.createHistoricProcessInstanceQuery().processInstanceId(childBefore.getId()).singleResult().getProcessDefinitionVersion()).isEqualTo(previous);
  }

  @Test
  @Order(61)
  void instancesStartedOnTheFirstDefinitionsFinishUnderThisBuild() throws Exception {
    // The definitions as they were before requirements came from the policies: a quorum gateway on approvedCount and a
    // synchronous revalidation step after it. An approval opened on them must still end, through the same handlers.
    var first = repository.createDeployment().name("governance-approvals");
    for (String name : List.of("action-plan-approval", "approval-decision", "manifest-approval")) {
      first.addInputStream(name + ".bpmn20.xml", getClass().getResourceAsStream("/processes-v1/" + name + ".bpmn20.xml"));
    }
    first.deploy();
    WorkflowFixtures.Stage2 approved;
    WorkflowFixtures.Stage2 rejected;
    ApprovalCase stage1;
    try {
      approved = fx.openStage2("repo-v1-approve", 7);
      rejected = fx.openStage2("repo-v1-reject", 7);
      stage1 = fx.openStage1("repo-v1-s1");
    } finally {
      // The pod is upgraded while those approvals are open: the current definitions become the latest again.
      var current = repository.createDeployment().name("governance-approvals");
      for (String name : List.of("action-plan-approval", "approval-decision", "manifest-approval")) {
        current.addInputStream(name + ".bpmn20.xml", getClass().getResourceAsStream("/processes/" + name + ".bpmn20.xml"));
      }
      current.deploy();
    }
    String firstDefinition = historic(approved.approval().processInstanceId()).getProcessDefinitionId();
    assertThat(repository.getProcessModel(firstDefinition)).isNotNull();
    assertThat(new String(repository.getProcessModel(firstDefinition).readAllBytes(), StandardCharsets.UTF_8)).contains("revalidatePlanDelegate");

    fx.stubOpa(DecisionType.ALLOW, List.of());
    assertThat(decide(APPROVER_1, approved.approval().id(), ApprovalVerdict.APPROVE).approval().status()).isEqualTo(ApprovalStatus.APPROVED);
    assertThat(historic(approved.approval().processInstanceId()).getEndTime()).isNotNull();
    awaitStatus(approved.request().id(), RequestStatus.PLAN_AUTHORIZED);
    assertThat(commandTypes(approved.request().id())).containsExactly("AUTHORIZE_PLAN");

    assertThat(decide(APPROVER_1, rejected.approval().id(), ApprovalVerdict.REJECT).request().status()).isEqualTo(RequestStatus.PLAN_REJECTED);
    assertThat(historic(rejected.approval().processInstanceId()).getEndTime()).isNotNull();

    decide(APPROVER_1, stage1.id(), ApprovalVerdict.APPROVE);
    awaitStatus(stage1.requestId(), RequestStatus.SUBMITTED);
    assertThat(management.createDeadLetterJobQuery().count()).isZero();
  }

  // ---- public API shape ----

  @Test
  @Order(70)
  void approvalApiExposesTheCaseItsRequirementsAndTheVotes() {
    WorkflowFixtures.Stage2 s = fx.openStage2("repo-api", 7);
    String approver = TestJwt.token("approver-9", List.of(), List.of(), List.of("governance-approver"));
    client.get().uri("/api/v1/approvals/" + s.approval().id()).header("Authorization", "Bearer " + approver).exchange().expectStatus().isOk()
        .expectBody()
        .jsonPath("$.approval.id").isEqualTo(s.approval().id())
        .jsonPath("$.approval.status").isEqualTo("PENDING")
        .jsonPath("$.approval.stage").isEqualTo("ACTION_PLAN")
        .jsonPath("$.approval.roundNumber").isEqualTo(1)
        .jsonPath("$.approval.targetDigest").isEqualTo(s.plan().planDigest())
        .jsonPath("$.approval.requirements[0].requirementId").isEqualTo("PROD_TOPIC_DELETE")
        .jsonPath("$.approval.requirements[0].eligibleGroups[0]").isEqualTo("governance-approver")
        .jsonPath("$.approval.requirements[0].approvals").isEqualTo(0)
        .jsonPath("$.approval.requirements[0].satisfied").isEqualTo(false)
        .jsonPath("$.approval.processInstanceId").isEqualTo(s.approval().processInstanceId())
        .jsonPath("$.requestStatus").isEqualTo("PENDING_APPROVAL_STAGE2")
        .jsonPath("$.teamId").isEqualTo(TEAM);
    fx.stubOpa(DecisionType.ALLOW, List.of());
    // A digest other than the case's target is refused before anything is recorded.
    client.post().uri("/api/v1/approvals/" + s.approval().id() + "/decisions").header("Authorization", "Bearer " + approver)
        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("action", "APPROVE", "expectedTargetDigest", "sha256:something-else")).exchange()
        .expectStatus().isEqualTo(409).expectBody().jsonPath("$.code").isEqualTo("TARGET_MISMATCH");
    // The earlier body shape ({"verdict": ...}) is still accepted.
    client.post().uri("/api/v1/approvals/" + s.approval().id() + "/decisions").header("Authorization", "Bearer " + approver)
        .header("Idempotency-Key", "api-1")
        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).bodyValue(Map.of("verdict", "APPROVE", "comment", "via api")).exchange()
        .expectStatus().isOk().expectBody()
        .jsonPath("$.approval.status").isEqualTo("APPROVED")
        .jsonPath("$.approval.requirements[0].approvals").isEqualTo(1)
        .jsonPath("$.approval.requirements[0].satisfied").isEqualTo(true)
        .jsonPath("$.requestStatus").isEqualTo("PENDING_APPROVAL_STAGE2")
        .jsonPath("$.decisions[0].approverId").isEqualTo("approver-9")
        .jsonPath("$.decisions[0].requirementId").isEqualTo("PROD_TOPIC_DELETE");
    client.post().uri("/api/v1/approvals/" + s.approval().id() + "/decisions").header("Authorization", "Bearer " + approver)
        .header("Idempotency-Key", "api-1")
        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).bodyValue(Map.of("action", "REJECT")).exchange()
        .expectStatus().isEqualTo(409).expectBody().jsonPath("$.code").isEqualTo("IDEMPOTENCY_CONFLICT");
    awaitStatus(s.request().id(), RequestStatus.PLAN_AUTHORIZED);
    client.get().uri("/api/v1/approvals/" + s.approval().id()).header("Authorization", "Bearer " + approver).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.requestStatus").isEqualTo("PLAN_AUTHORIZED").jsonPath("$.approval.evidenceExpiresAt").isNotEmpty();
  }

  // ---- support ----

  /** Deterministic job execution: the engine's own executor would otherwise race the explicit executeJob call. */
  void withoutAsyncExecutor(Runnable body) {
    configuration.getAsyncExecutor().shutdown();
    try {
      body.run();
    } finally {
      configuration.getAsyncExecutor().start();
    }
  }

  static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
