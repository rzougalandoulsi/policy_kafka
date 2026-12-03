package com.itland.governance.e2e;

import com.itland.governance.support.Bundles;
import com.itland.governance.support.PlatformContainers;
import com.itland.governance.support.TestJwt;
import com.itland.governance.support.TestSecurityConfig;
import com.itland.platform.avro.ManifestEvent;
import com.itland.platform.avro.ManifestEventType;
import com.itland.platform.avro.PlanProposedPayload;
import io.confluent.kafka.serializers.AbstractKafkaSchemaSerDeConfig;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.subject.RecordNameStrategy;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import com.itland.governance.application.approvals.workflow.ApprovalWorkflowService;
import com.itland.governance.configuration.GovernanceProperties;
import org.flowable.engine.ManagementService;
import org.flowable.job.api.Job;
import org.flowable.spring.SpringProcessEngineConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Full platform flow: REST -> Stage 1 (OPA) -> requests.manifest -> Orchestrator (plan) -> response.manifest ->
 * Stage 2 (OPA) -> AUTHORIZE_PLAN -> Orchestrator release -> Processor stand-in -> completion -> REST.
 * Scenarios run in order because they build on confirmed state.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
    "server.port=" + PlatformContainers.GOVERNANCE_PORT,
    "governance.opa.bundle-token=" + PlatformContainers.BUNDLE_TOKEN,
    "governance.opa.response-timeout=3s",
    "governance.opa.max-retries=1",
    "governance.opa.revision-check-interval=2s",
    "governance.outbox.poll-interval=200ms",
    "governance.work.retry-backoff=1s",
    "governance.limits.max-manifest-size=64KB",
    "governance.metrics.refresh-interval=5s",
    "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://test-issuer"})
@Import(TestSecurityConfig.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GovernanceEndToEndIT {

  static {
    PlatformContainers.start();
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry r) {
    r.add("spring.datasource.url", PlatformContainers.POSTGRES::getJdbcUrl);
    r.add("spring.datasource.username", PlatformContainers.POSTGRES::getUsername);
    r.add("spring.datasource.password", PlatformContainers.POSTGRES::getPassword);
    r.add("governance.kafka.bootstrap-servers", PlatformContainers.KAFKA::getBootstrapServers);
    r.add("governance.kafka.schema-registry-url", PlatformContainers::schemaRegistryUrl);
    r.add("governance.opa.url", PlatformContainers::opaUrl);
  }

  static final String DEV = TestJwt.token("dev-1", List.of("team-a"), List.of("development", "production"), List.of());
  static final String DEV_WITH_APPROVER_ROLE = TestJwt.token("dev-1", List.of("team-a"), List.of("development", "production"), List.of("governance-approver"));
  static final String OUTSIDER = TestJwt.token("dev-9", List.of("team-b"), List.of("development"), List.of());
  static final String APPROVER = TestJwt.token("approver-1", List.of(), List.of(), List.of("governance-approver"));
  static final String ADMIN = TestJwt.token("admin-1", List.of(), List.of(), List.of("governance-admin"));
  static final String AUDITOR = TestJwt.token("auditor-1", List.of(), List.of(), List.of("governance-auditor"));

  @Autowired JdbcClient jdbc;
  @Autowired io.micrometer.core.instrument.MeterRegistry meters;
  @Autowired com.itland.governance.application.exceptions.GrantFreshnessGuard grantGuard;
  @Autowired com.itland.governance.infrastructure.persistence.DecisionRepository decisionRepository;
  @Autowired ApprovalWorkflowService workflow;
  @Autowired ManagementService management;
  @Autowired SpringProcessEngineConfiguration engineConfiguration;
  WebTestClient client;
  Map<String, String> bundleV1Ids = new java.util.TreeMap<>();

  @BeforeAll
  void setUp() {
    client = WebTestClient.bindToServer().baseUrl("http://localhost:" + PlatformContainers.GOVERNANCE_PORT)
        .responseTimeout(Duration.ofSeconds(60)).build();
  }

  // ---------------------------------------------------------------- helpers

  static Map<String, Object> manifest(String env, List<Map<String, Object>> topics, List<Map<String, Object>> rbac) {
    return manifest("repo-1", env, topics, rbac);
  }

  static Map<String, Object> manifest(String repository, String env, List<Map<String, Object>> topics, List<Map<String, Object>> rbac) {
    return Map.of("teamId", "team-a", "repositoryId", repository, "environment", env,
        "resources", Map.of("topics", topics, "rbac", rbac, "identityPools", List.of()));
  }

  @SuppressWarnings("unchecked")
  Map<String, Object> configureTeam(List<String> prefixes, Map<String, Object> quotas, String comment) {
    return client.put().uri("/api/v1/admin/teams/team-a").header("Authorization", "Bearer " + ADMIN).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("authorizedPrefixes", prefixes, "quotas", quotas, "allowedRoles", List.of(), "environments", Map.of(), "comment", comment))
        .exchange().expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
  }

  @SuppressWarnings("unchecked")
  Map<String, Object> teamUsage() {
    return client.get().uri("/api/v1/admin/teams/team-a/usage").header("Authorization", "Bearer " + AUDITOR).exchange()
        .expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
  }

  @SuppressWarnings("unchecked")
  Map<String, Object> activeConfigurationContent() {
    List<Map<String, Object>> versions = client.get().uri("/api/v1/admin/policy-configurations").header("Authorization", "Bearer " + ADMIN).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    return new java.util.HashMap<>((Map<String, Object>) versions.stream().filter(v -> "ACTIVE".equals(v.get("status"))).findFirst().orElseThrow().get("content"));
  }

  @SuppressWarnings("unchecked")
  void activateConfiguration(Map<String, Object> content, String comment) {
    Map<String, Object> draft = client.post().uri("/api/v1/admin/policy-configurations").header("Authorization", "Bearer " + ADMIN).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("content", content, "comment", comment)).exchange().expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
    client.post().uri("/api/v1/admin/policy-configurations/" + draft.get("id") + "/activate").header("Authorization", "Bearer " + ADMIN).exchange().expectStatus().isOk();
  }

  static Map<String, Object> topic(String name, int partitions) {
    return Map.of("name", name, "partitions", partitions, "retentionMs", 86400000L, "config", Map.of());
  }

  WebTestClient.ResponseSpec submit(String token, Map<String, Object> manifest, String key) {
    return client.post().uri("/api/v1/manifests").header("Authorization", "Bearer " + token).header("Idempotency-Key", key)
        .contentType(MediaType.APPLICATION_JSON).bodyValue(manifest).exchange();
  }

  @SuppressWarnings("unchecked")
  Map<String, Object> submitAccepted(String token, Map<String, Object> manifest) {
    return submit(token, manifest, UUID.randomUUID().toString()).expectStatus().isAccepted().expectBody(Map.class).returnResult().getResponseBody();
  }

  @SuppressWarnings("unchecked")
  Map<String, Object> request(String token, String requestId) {
    return client.get().uri("/api/v1/requests/" + requestId).header("Authorization", "Bearer " + token).exchange()
        .expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
  }

  Map<String, Object> awaitStatus(String requestId, String... expected) {
    List<String> wanted = List.of(expected);
    await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(500))
        .untilAsserted(() -> assertThat(request(DEV, requestId).get("status")).isIn(wanted));
    return request(DEV, requestId);
  }

  @SuppressWarnings("unchecked")
  List<Map<String, Object>> decisions(String requestId) {
    return client.get().uri("/api/v1/requests/" + requestId + "/decisions").header("Authorization", "Bearer " + DEV).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
  }

  @SuppressWarnings("unchecked")
  Map<String, Object> diagnostics() {
    return client.get().uri("/api/v1/admin/policy-bundles/diagnostics").header("Authorization", "Bearer " + ADMIN).exchange()
        .expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
  }

  /** Waits until OPA runs exactly the expected revision for each given bundle and the whole release matches. */
  @SuppressWarnings("unchecked")
  void awaitRelease(Map<String, String> expected) {
    try {
      await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1)).untilAsserted(() -> {
        Map<String, Object> d = diagnostics();
        assertThat(d).containsEntry("match", true).containsEntry("ready", true);
        Map<String, Map<String, Object>> bundles = (Map<String, Map<String, Object>>) d.get("bundles");
        expected.forEach((name, rev) -> assertThat(bundles.get(name)).containsEntry("loaded", rev).containsEntry("match", true));
      });
    } catch (RuntimeException e) {
      System.err.println("==== OPA container logs ====\n" + PlatformContainers.opaLogs());
      throw e;
    }
  }

  @SuppressWarnings("unchecked")
  Map<String, String> releaseRevisions() throws Exception {
    Map<String, Object> release = new tools.jackson.databind.json.JsonMapper().readValue(Files.readString(PlatformContainers.RELEASE), Map.class);
    Map<String, String> out = new java.util.TreeMap<>();
    ((Map<String, Map<String, Object>>) release.get("bundles")).forEach((n, b) -> out.put(n, (String) b.get("revision")));
    return out;
  }

  /** Uploads every built bundle of dist/release.json; returns bundle name -> version id. */
  Map<String, String> uploadRelease(String comment) throws Exception {
    Map<String, String> ids = new java.util.TreeMap<>();
    for (String name : PlatformContainers.BUNDLES) ids.put(name, uploadBundle(Files.readAllBytes(PlatformContainers.bundle(name)), comment + " " + name));
    return ids;
  }

  void activateRelease(Map<String, String> ids) {
    client.post().uri("/api/v1/admin/policy-releases").header("Authorization", "Bearer " + ADMIN).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("versionIds", List.copyOf(ids.values()))).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.id").value(id -> assertThat((String) id).startsWith("rel-")).jsonPath("$.revisions.core").isNotEmpty();
  }

  @SuppressWarnings("unchecked")
  String uploadBundle(byte[] bytes, String comment) throws Exception {
    Map<String, Object> body = Map.of("bundleBase64", Base64.getEncoder().encodeToString(bytes),
        "testReportJson", Files.readString(PlatformContainers.TEST_REPORT), "comment", comment);
    Map<String, Object> created = client.post().uri("/api/v1/admin/policy-bundles").header("Authorization", "Bearer " + ADMIN)
        .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
    return (String) created.get("id");
  }

  // ---------------------------------------------------------------- scenarios

  @Test
  @Order(1)
  void withoutAnActiveBundleGovernanceFailsClosed() {
    submit(DEV, manifest("development", List.of(topic("team-a.orders", 6)), List.of()), "no-bundle-" + UUID.randomUUID())
        .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
        .expectBody().jsonPath("$.code").isEqualTo("POLICY_EVALUATION_UNAVAILABLE");
  }

  @Test
  @Order(2)
  void adminUploadsAndActivatesTheReleaseAndOpaAdoptsAllSixBundles() throws Exception {
    client.post().uri("/api/v1/admin/policy-bundles").header("Authorization", "Bearer " + DEV).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("bundleBase64", "AA==", "testReportJson", "[]")).exchange().expectStatus().isForbidden();

    bundleV1Ids.putAll(uploadRelease("v1"));
    // A partial release is refused: every bundle must be present.
    client.post().uri("/api/v1/admin/policy-releases").header("Authorization", "Bearer " + ADMIN).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("versionIds", List.of(bundleV1Ids.get("core")))).exchange().expectStatus().isBadRequest();
    activateRelease(bundleV1Ids);
    awaitRelease(releaseRevisions());
    client.get().uri("/actuator/health/readiness").exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.components.policyRelease.status").isEqualTo("UP");
  }

  @Test
  @Order(3)
  void securityIsEnforcedBeforeAnyEvaluation() {
    client.post().uri("/api/v1/manifests").contentType(MediaType.APPLICATION_JSON)
        .bodyValue(manifest("development", List.of(), List.of())).exchange().expectStatus().isUnauthorized();
    submit(OUTSIDER, manifest("development", List.of(topic("team-a.orders", 6)), List.of()), "k-" + UUID.randomUUID())
        .expectStatus().isForbidden();
    submit(DEV, Map.of("teamId", "team-a", "repositoryId", "repo-1", "environment", "development",
        "resources", Map.of("topics", List.of(Map.of("name", "team-a.x", "partitions", 0)))), "k-" + UUID.randomUUID())
        .expectStatus().isBadRequest().expectBody().jsonPath("$.code").isEqualTo("MANIFEST_INVALID");
  }

  @Test
  @Order(4)
  void deniedManifestReturnsStructuredViolations() {
    submit(DEV, manifest("development", List.of(topic("orders", 6)), List.of()), "deny-" + UUID.randomUUID())
        .expectStatus().isEqualTo(422)
        .expectBody()
        .jsonPath("$.status").isEqualTo("REJECTED")
        .jsonPath("$.violations[0].policyId").isEqualTo("AUTHORIZED_PREFIX_REQUIRED")
        .jsonPath("$.violations[0].enforcement").isEqualTo("enforce")
        .jsonPath("$.violations[0].bypassable").isEqualTo(true);
  }

  @Test
  @Order(5)
  void happyPathRunsThroughOrchestratorAndProcessor() {
    Map<String, Object> accepted = submitAccepted(DEV, manifest("development", List.of(topic("team-a.orders", 6), topic("team-a.payments", 3)), List.of()));
    String requestId = (String) accepted.get("requestId");
    assertThat(accepted).containsEntry("status", "ACCEPTED").containsEntry("statusUrl", "/api/v1/requests/" + requestId);

    Map<String, Object> done = awaitStatus(requestId, "COMPLETED");
    assertThat(done.get("planId")).isNotNull();
    assertThat(((Number) done.get("stateVersion")).longValue()).isEqualTo(1L);

    List<Map<String, Object>> decisions = decisions(requestId);
    assertThat(decisions).extracting(d -> d.get("stage") + ":" + d.get("type")).containsExactly("REQUEST:ALLOW", "ACTION_PLAN:ALLOW");

    client.get().uri("/api/v1/requests/" + requestId + "/plan").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.actions.length()").isEqualTo(2).jsonPath("$.actions[0].actionType").isEqualTo("TOPIC_CREATE");

    client.get().uri("/api/v1/requests/" + requestId).header("Authorization", "Bearer " + OUTSIDER).exchange().expectStatus().isForbidden();
    client.get().uri("/api/v1/requests/" + requestId).header("Authorization", "Bearer " + AUDITOR).exchange().expectStatus().isOk();
  }

  @Test
  @Order(6)
  void idempotencyKeyReplaysAndConflicts() {
    String key = "idem-" + UUID.randomUUID();
    Map<String, Object> m = manifest("development", List.of(topic("team-a.orders", 6), topic("team-a.payments", 3)), List.of());
    String first = (String) submit(DEV, m, key).expectStatus().isAccepted().expectBody(Map.class).returnResult().getResponseBody().get("requestId");
    String replay = (String) submit(DEV, m, key).expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody().get("requestId");
    assertThat(replay).isEqualTo(first);
    submit(DEV, manifest("development", List.of(topic("team-a.other", 1)), List.of()), key)
        .expectStatus().isEqualTo(HttpStatus.CONFLICT).expectBody().jsonPath("$.code").isEqualTo("IDEMPOTENCY_CONFLICT");
    awaitStatus(first, "COMPLETED");
  }

  @Test
  @Order(7)
  void partialExecutionFailureIsReportedAndOnlySuccessesAreConfirmed() {
    String requestId = (String) submitAccepted(DEV, manifest("development",
        List.of(topic("team-a.orders", 6), topic("team-a.payments", 3), topic("team-a.fail.audit", 1)), List.of())).get("requestId");
    Map<String, Object> failed = awaitStatus(requestId, "FAILED");
    assertThat((String) failed.get("failureReason")).contains("PARTIAL_FAILURE");

    // Re-submitting the same desired state replans only the missing topic (confirmed state excludes the failed one).
    String retry = (String) submitAccepted(DEV, manifest("development",
        List.of(topic("team-a.orders", 6), topic("team-a.payments", 3), topic("team-a.audit", 1)), List.of())).get("requestId");
    awaitStatus(retry, "COMPLETED");
    client.get().uri("/api/v1/requests/" + retry + "/plan").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.actions.length()").isEqualTo(1).jsonPath("$.actions[0].resourceName").isEqualTo("team-a.audit");
  }

  @Test
  @Order(8)
  void hardDenyCannotBeExemptedByAnException() {
    client.post().uri("/api/v1/admin/exceptions").header("Authorization", "Bearer " + ADMIN).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("policyId", "RBAC_ADMIN_ROLE_FORBIDDEN", "teamId", "team-a", "environment", "development", "resourcePattern", "*",
            "expiresAt", Instant.now().plus(Duration.ofDays(1)).toString(), "reason", "must not work")).exchange().expectStatus().isOk();
    submit(DEV, manifest("development", List.of(), List.of(Map.of("principal", "sa-1", "role", "CloudClusterAdmin", "resource", "cluster"))), "hard-" + UUID.randomUUID())
        .expectStatus().isEqualTo(422)
        .expectBody().jsonPath("$.violations[0].policyId").isEqualTo("RBAC_ADMIN_ROLE_FORBIDDEN")
        .jsonPath("$.violations[0].severity").isEqualTo("HARD_DENY").jsonPath("$.violations[0].exempted").isEqualTo(false);
  }

  @Test
  @Order(9)
  @SuppressWarnings("unchecked")
  void scopedExceptionExemptsBypassablePolicyAndRevocationRemovesIt() {
    Map<String, Object> created = client.post().uri("/api/v1/admin/exceptions").header("Authorization", "Bearer " + ADMIN).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("policyId", "AUTHORIZED_PREFIX_REQUIRED", "principalId", "dev-1", "teamId", "team-a", "environment", "development",
            "resourcePattern", "legacy.*", "expiresAt", Instant.now().plus(Duration.ofDays(1)).toString(), "reason", "migration"))
        .exchange().expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
    String exceptionId = (String) created.get("id");

    Map<String, Object> ok = submitAccepted(DEV, manifest("development",
        List.of(topic("team-a.orders", 6), topic("team-a.payments", 3), topic("team-a.audit", 1), topic("legacy.events", 1)), List.of()));
    String requestId = (String) ok.get("requestId");
    awaitStatus(requestId, "COMPLETED");
    Map<String, Object> stage1 = decisions(requestId).get(0);
    assertThat((List<String>) stage1.get("appliedExceptions")).containsExactly(exceptionId);

    // Out of scope (different resource) still denied.
    submit(DEV, manifest("development", List.of(topic("team-a.orders", 6), topic("team-a.payments", 3), topic("team-a.audit", 1),
        topic("legacy.events", 1), topic("other.events", 1)), List.of()), "scope-" + UUID.randomUUID())
        .expectStatus().isEqualTo(422);

    client.delete().uri("/api/v1/admin/exceptions/" + exceptionId).header("Authorization", "Bearer " + ADMIN).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.revokedBy").isEqualTo("admin-1");
    submit(DEV, manifest("development", List.of(topic("team-a.orders", 6), topic("team-a.payments", 3), topic("team-a.audit", 1), topic("legacy.events", 1)), List.of()),
        "revoked-" + UUID.randomUUID()).expectStatus().isEqualTo(422);
  }

  @Test
  @Order(10)
  @SuppressWarnings("unchecked")
  void productionTopicDeletionRequiresApprovalWithSeparationOfDuties() {
    String create = (String) submitAccepted(DEV, manifest("production", List.of(topic("team-a.orders", 6)), List.of())).get("requestId");
    awaitStatus(create, "COMPLETED");

    String delete = (String) submitAccepted(DEV, manifest("production", List.of(), List.of())).get("requestId");
    Map<String, Object> pending = awaitStatus(delete, "PENDING_APPROVAL_STAGE2");
    assertThat(decisions(delete).get(1)).containsEntry("type", "REQUIRE_APPROVAL");

    List<Map<String, Object>> approvals = client.get().uri("/api/v1/approvals?status=PENDING").header("Authorization", "Bearer " + APPROVER).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    Map<String, Object> approval = approvals.stream().filter(a -> delete.equals(a.get("requestId"))).findFirst().orElseThrow();
    String approvalId = (String) approval.get("id");
    assertThat(approval).containsEntry("planDigest", pending.get("planDigest")).containsEntry("stage", "ACTION_PLAN");

    client.get().uri("/api/v1/approvals?status=PENDING").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isForbidden();
    client.get().uri("/api/v1/approvals?status=PENDING&teamId=team-a").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isOk();

    client.post().uri("/api/v1/approvals/" + approvalId + "/decisions").header("Authorization", "Bearer " + DEV).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("verdict", "APPROVE")).exchange().expectStatus().isForbidden();
    client.post().uri("/api/v1/approvals/" + approvalId + "/decisions").header("Authorization", "Bearer " + DEV_WITH_APPROVER_ROLE).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("verdict", "APPROVE")).exchange().expectStatus().isEqualTo(HttpStatus.CONFLICT)
        .expectBody().jsonPath("$.message").value(m -> assertThat((String) m).contains("Separation of duties"));

    client.post().uri("/api/v1/approvals/" + approvalId + "/decisions").header("Authorization", "Bearer " + APPROVER).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("verdict", "APPROVE", "comment", "ok")).exchange().expectStatus().isOk()
        // The vote approves the case; the plan is released by the re-evaluation that follows, not by this call.
        .expectBody().jsonPath("$.approval.status").isEqualTo("APPROVED").jsonPath("$.requestStatus").isEqualTo("PENDING_APPROVAL_STAGE2")
        .jsonPath("$.approval.requirements[0].requirementId").isEqualTo("PROD_TOPIC_DELETE_REQUIRES_APPROVAL")
        .jsonPath("$.approval.requirements[0].satisfied").isEqualTo(true);
    // Idempotent replay of the same verdict.
    client.post().uri("/api/v1/approvals/" + approvalId + "/decisions").header("Authorization", "Bearer " + APPROVER).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("verdict", "APPROVE")).exchange().expectStatus().isOk();

    awaitStatus(delete, "COMPLETED");
    assertThat(decisions(delete)).hasSize(3); // stage 1, stage 2, revalidation on release

    List<Map<String, Object>> audit = client.get().uri("/api/v1/admin/audit?requestId=" + delete).header("Authorization", "Bearer " + AUDITOR).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    assertThat(audit).extracting(a -> (String) a.get("action"))
        .contains("APPROVAL_OPENED", "APPROVAL_DECISION", "APPROVAL_APPROVED", "APPROVAL_RELEASE_STAGE2", "REQUEST_COMPLETED");
    // Exactly one AUTHORIZE_PLAN left Governance.
    assertThat(jdbc.sql("SELECT count(*) FROM kafka_outbox WHERE request_id = :r AND headers->>'commandType' = 'AUTHORIZE_PLAN'").param("r", delete).query(Long.class).single()).isEqualTo(1L);
    Map<String, Object> resolved = client.get().uri("/api/v1/approvals/" + approvalId).header("Authorization", "Bearer " + APPROVER).exchange()
        .expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
    // The list carries the tally too, not only the detail.
    List<Map<String, Object>> approved = client.get().uri("/api/v1/approvals?status=APPROVED").header("Authorization", "Bearer " + APPROVER).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    Map<String, Object> listed = approved.stream().filter(x -> approvalId.equals(x.get("id"))).findFirst().orElseThrow();
    assertThat(((List<Map<String, Object>>) listed.get("requirements")).get(0)).containsEntry("approvals", 1).containsEntry("satisfied", true);
    assertThat(((List<Map<String, Object>>) approval.get("requirements")).get(0)).containsEntry("approvals", 0).containsEntry("satisfied", false);
    Map<String, Object> approvalRow = (Map<String, Object>) resolved.get("approval");
    assertThat(approvalRow).containsEntry("roundNumber", 1).hasEntrySatisfying("processInstanceId", v -> assertThat(v).isNotNull())
        .hasEntrySatisfying("evidenceExpiresAt", v -> assertThat(v).isNotNull());
    assertThat((List<Map<String, Object>>) resolved.get("decisions")).singleElement()
        .satisfies(d -> assertThat(d).containsEntry("approverId", "approver-1").containsEntry("verdict", "APPROVE"));

    // The reapproval loop is closed by evidence, not by skipping the policy: the last evaluation ran the approval rule
    // again, was handed the evidence of this case, and the policies found the requirement satisfied by it.
    String revalidation = (String) decisions(delete).get(2).get("id");
    assertThat(decisions(delete).get(2)).containsEntry("type", "ALLOW");
    assertThat(jdbc.sql("SELECT approval_evidence_refs::text FROM policy_evaluation WHERE id = :id").param("id", revalidation).query(String.class).single())
        .contains(approvalId);
    assertThat(jdbc.sql("SELECT disposition || '/' || approval_case_id FROM policy_finding WHERE evaluation_id = :id AND policy_id = 'PROD_TOPIC_DELETE_REQUIRES_APPROVAL'")
        .param("id", revalidation).query(String.class).list()).containsExactly("APPROVAL_SATISFIED/" + approvalId);
    assertThat(jdbc.sql("SELECT disposition FROM policy_finding WHERE evaluation_id = :id AND policy_id = 'PROD_TOPIC_DELETE_REQUIRES_APPROVAL'")
        .param("id", (String) decisions(delete).get(1).get("id")).query(String.class).list()).containsExactly("APPROVAL_PENDING");
    assertThat(jdbc.sql("SELECT count(*) FROM request_artifact WHERE request_id = :r AND artifact_type = 'APPROVAL_EVIDENCE'").param("r", delete).query(Long.class).single())
        .isEqualTo(1L);
  }

  @Test
  @Order(11)
  void stageOneApprovalCanBeRejected() {
    String requestId = (String) submitAccepted(DEV, manifest("production", List.of(),
        List.of(Map.of("principal", "sa-1", "role", "DeveloperManage", "resource", "topic:team-a.orders")))).get("requestId");
    awaitStatus(requestId, "PENDING_APPROVAL_STAGE1");
    List<Map<String, Object>> approvals = client.get().uri("/api/v1/approvals?status=PENDING").header("Authorization", "Bearer " + APPROVER).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    String approvalId = (String) approvals.stream().filter(a -> requestId.equals(a.get("requestId"))).findFirst().orElseThrow().get("id");
    client.post().uri("/api/v1/approvals/" + approvalId + "/decisions").header("Authorization", "Bearer " + APPROVER).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("verdict", "REJECT", "comment", "no")).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.approval.status").isEqualTo("REJECTED").jsonPath("$.requestStatus").isEqualTo("STAGE1_DENIED");
  }

  @Test
  @Order(12)
  void replayedAndOutOfOrderEventsDoNotCorruptState() throws Exception {
    String requestId = (String) submitAccepted(DEV, manifest("development",
        List.of(topic("team-a.orders", 6), topic("team-a.payments", 3), topic("team-a.audit", 1)), List.of())).get("requestId");
    Map<String, Object> done = awaitStatus(requestId, "COMPLETED");

    Map<String, Object> props = Map.of(
        ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, PlatformContainers.KAFKA.getBootstrapServers(),
        ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName(),
        ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, KafkaAvroSerializer.class.getName(),
        AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, PlatformContainers.schemaRegistryUrl(),
        AbstractKafkaSchemaSerDeConfig.VALUE_SUBJECT_NAME_STRATEGY, RecordNameStrategy.class.getName());
    String replayId = "replay-" + UUID.randomUUID();
    try (KafkaProducer<String, Object> p = new KafkaProducer<>(props)) {
      ManifestEvent stale = ManifestEvent.newBuilder().setEventId(replayId).setEventType(ManifestEventType.PLAN_PROPOSED)
          .setRequestId(requestId).setTeamId("team-a").setRepositoryId("repo-1").setEnvironment("development")
          .setPlanId((String) done.get("planId")).setPlanDigest((String) done.get("planDigest")).setStateVersion(0L).setOccurredAt(Instant.now())
          .setPayload(PlanProposedPayload.newBuilder().setActions(List.of()).setManifestDigest((String) done.get("manifestDigest")).build()).build();
      p.send(new ProducerRecord<>("response.manifest", "team-a", stale)).get();
      p.send(new ProducerRecord<>("response.manifest", "team-a", stale)).get(); // exact duplicate
    }
    await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(
        jdbc.sql("SELECT status FROM kafka_inbox WHERE event_id = :e").param("e", replayId).query(String.class).optional()).contains("IGNORED"));
    assertThat(jdbc.sql("SELECT count(*) FROM kafka_inbox WHERE event_id = :e").param("e", replayId).query(Long.class).single()).isEqualTo(1L);
    assertThat(request(DEV, requestId)).containsEntry("status", "COMPLETED");
  }

  @Test
  @Order(13)
  @SuppressWarnings("unchecked")
  void policyConfigurationChangesApplyWithoutRedeployAndCanBeRolledBack() {
    List<Map<String, Object>> versions = client.get().uri("/api/v1/admin/policy-configurations").header("Authorization", "Bearer " + ADMIN).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    Map<String, Object> active = versions.stream().filter(v -> "ACTIVE".equals(v.get("status"))).findFirst().orElseThrow();
    Map<String, Object> content = new java.util.HashMap<>((Map<String, Object>) active.get("content"));
    Map<String, Object> naming = new java.util.HashMap<>((Map<String, Object>) content.get("naming"));
    naming.put("requireTeamPrefix", false);
    content.put("naming", naming);

    Map<String, Object> draft = client.post().uri("/api/v1/admin/policy-configurations").header("Authorization", "Bearer " + ADMIN).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("content", content, "comment", "relax prefix")).exchange().expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
    client.post().uri("/api/v1/admin/policy-configurations/" + draft.get("id") + "/activate").header("Authorization", "Bearer " + ADMIN).exchange().expectStatus().isOk();

    Map<String, Object> m = manifest("development", List.of(topic("team-a.orders", 6), topic("team-a.payments", 3), topic("team-a.audit", 1), topic("unprefixed.events", 1)), List.of());
    String requestId = (String) submitAccepted(DEV, m).get("requestId");
    awaitStatus(requestId, "COMPLETED");
    assertThat(((Number) decisions(requestId).get(0).get("configurationVersion")).longValue()).isEqualTo(((Number) draft.get("version")).longValue());

    client.post().uri("/api/v1/admin/policy-configurations/rollback").header("Authorization", "Bearer " + ADMIN).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.id").isEqualTo(active.get("id"));
    submit(DEV, manifest("development", List.of(topic("team-a.orders", 6), topic("team-a.payments", 3), topic("team-a.audit", 1), topic("unprefixed.events", 1),
        topic("another.one", 1)), List.of()), "rb-" + UUID.randomUUID()).expectStatus().isEqualTo(422);
  }

  @Test
  @Order(14)
  @SuppressWarnings("unchecked")
  void bundleActivationAndRollbackAreVerifiedAgainstOpa() throws Exception {
    Map<String, String> v1 = releaseRevisions();
    byte[] v2 = Bundles.withRevision(Files.readAllBytes(PlatformContainers.bundle("naming")), "naming-it-v2", "naming");
    String v2Id = uploadBundle(v2, "naming v2");
    client.post().uri("/api/v1/admin/policy-bundles/" + v2Id + "/activate").header("Authorization", "Bearer " + ADMIN).exchange().expectStatus().isOk();
    Map<String, String> expected = new java.util.TreeMap<>(v1);
    expected.put("naming", "naming-it-v2");
    awaitRelease(expected);

    String requestId = (String) submitAccepted(DEV, manifest("development", List.of(topic("team-a.orders", 6), topic("team-a.payments", 3), topic("team-a.audit", 1)), List.of())).get("requestId");
    awaitStatus(requestId, "COMPLETED");
    Map<String, Object> decision = decisions(requestId).get(0);
    assertThat((String) decision.get("policyRevision")).startsWith("rel-");
    assertThat((Map<String, String>) decision.get("policyRevisions")).containsEntry("naming", "naming-it-v2").containsEntry("core", v1.get("core"));

    client.post().uri("/api/v1/admin/policy-bundles/rollback?bundle=naming").header("Authorization", "Bearer " + ADMIN).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.id").isEqualTo(bundleV1Ids.get("naming"));
    awaitRelease(v1);
  }

  @Test
  @Order(15)
  void opaOutageFailsClosedAndRecovers() {
    var docker = PlatformContainers.OPA.getDockerClient();
    docker.pauseContainerCmd(PlatformContainers.OPA.getContainerId()).exec();
    String key = "outage-" + UUID.randomUUID();
    Map<String, Object> m = manifest("development", List.of(topic("team-a.orders", 6), topic("team-a.payments", 3), topic("team-a.audit", 1)), List.of());
    try {
      submit(DEV, m, key).expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE).expectBody().jsonPath("$.code").isEqualTo("POLICY_EVALUATION_UNAVAILABLE");
    } finally {
      docker.unpauseContainerCmd(PlatformContainers.OPA.getContainerId()).exec();
    }
    await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> submit(DEV, m, key).expectStatus().isAccepted());
    String requestId = (String) client.get().uri("/api/v1/admin/audit?action=&targetType=manifest_request").header("Authorization", "Bearer " + AUDITOR)
        .exchange().expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody().stream()
        .map(a -> (String) ((Map<?, ?>) a).get("requestId")).filter(java.util.Objects::nonNull).findFirst().orElseThrow();
    assertThat(requestId).isNotBlank();
  }

  @Test
  @Order(16)
  @SuppressWarnings("unchecked")
  void policyCatalogueIsServedFromTheActiveBundle() {
    client.get().uri("/api/v1/admin/policies").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isForbidden();
    List<Map<String, Object>> catalogue = client.get().uri("/api/v1/admin/policies").header("Authorization", "Bearer " + AUDITOR).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    assertThat(catalogue).hasSize(21);
    assertThat(catalogue).allSatisfy(p -> assertThat(p.get("bundle")).isIn("core", "manifests", "naming", "quotas", "resources", "changes"));
    Map<String, Object> hardDeny = catalogue.stream().filter(p -> "RBAC_ADMIN_ROLE_FORBIDDEN".equals(p.get("policyId"))).findFirst().orElseThrow();
    assertThat(hardDeny).containsEntry("severity", "HARD_DENY").containsEntry("bypassable", false).containsEntry("acceptedGrantKinds", List.of())
        .containsEntry("stages", List.of("MANIFEST", "ACTION_PLAN"));
    assertThat(catalogue.stream().filter(p -> Boolean.TRUE.equals(p.get("bypassable"))).count()).isEqualTo(16);
    // Grant eligibility comes from the policy release: only an existing resource can keep an exempted name.
    Map<String, Object> prefix = catalogue.stream().filter(p -> "AUTHORIZED_PREFIX_REQUIRED".equals(p.get("policyId"))).findFirst().orElseThrow();
    assertThat(prefix).containsEntry("acceptedGrantKinds", List.of("PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY")).containsEntry("legacyComparisonStrategy", "PRESERVE_EXACT")
        .containsEntry("constraintKey", "AUTHORIZED_PREFIX").containsEntry("semanticsVersion", "1");
    assertThat(catalogue).extracting(p -> (String) p.get("policyId")).contains("AUTHORIZED_PREFIX_REQUIRED", "TEAM_QUOTA_EXCEEDED", "RESOURCE_OWNED_BY_OTHER_REPOSITORY").doesNotContain("TEAM_PREFIX_REQUIRED");
  }

  @Test
  @Order(17)
  void observabilityEndpointsExposeTheMetrics() {
    client.get().uri("/actuator/health/readiness").exchange().expectStatus().isOk().expectBody().jsonPath("$.status").isEqualTo("UP")
        .jsonPath("$.components.workflowEngine.status").isEqualTo("UP")
        .jsonPath("$.components.workflowEngine.details.definitions.governance-action-plan-approval").isEqualTo("v1");
    String prometheus = client.get().uri("/actuator/prometheus").exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
    assertThat(prometheus).contains("governance_opa_evaluation_seconds").contains("governance_decisions_total")
        .contains("governance_outbox_pending").contains("governance_approvals_pending").contains("governance_policy_revision_match")
        .contains("governance_opa_pass_seconds").contains("pass=\"detection\"").contains("pass=\"final\"")
        .contains("governance_opa_input_size_bytes").contains("governance_opa_findings").contains("governance_opa_grants_selected")
        .contains("governance_work_pending").contains("governance_work_oldest_age_seconds").contains("governance_outbox_oldest_age_seconds")
        .contains("governance_policy_release_age_seconds")
        .contains("governance_team_slots_held").contains("governance_execution_outcome_unknown")
        .doesNotContain("governance_usage_snapshots_total").doesNotContain("governance_quota_reservations_open")
        .contains("governance_workflow_jobs_deadletter").contains("governance_workflow_instances_active")
        .contains("kafka_consumer_");
  }

  @Test
  @Order(18)
  void aBundleOpaCannotLoadFailsClosedUntilRolledBack() throws Exception {
    Map<String, String> v1 = releaseRevisions();
    byte[] broken = Bundles.withBrokenPolicy(Files.readAllBytes(PlatformContainers.bundle("naming")), "naming-it-broken", "naming");
    String brokenId = uploadBundle(broken, "naming broken");
    client.post().uri("/api/v1/admin/policy-bundles/" + brokenId + "/activate").header("Authorization", "Bearer " + ADMIN).exchange().expectStatus().isOk();

    // Governance now expects naming-it-broken while OPA keeps the previous revision: decisions fail closed, readiness is down.
    await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofSeconds(1)).untilAsserted(() ->
        submit(DEV, manifest("development", List.of(topic("team-a.orders", 6)), List.of()), "broken-" + UUID.randomUUID())
            .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    assertThat(diagnostics()).containsEntry("match", false);
    client.get().uri("/actuator/health/readiness").exchange().expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
        .expectBody().jsonPath("$.components.policyRelease.status").isEqualTo("DOWN");

    client.post().uri("/api/v1/admin/policy-bundles/rollback?bundle=naming").header("Authorization", "Bearer " + ADMIN).exchange().expectStatus().isOk();
    awaitRelease(v1);
    submit(DEV, manifest("development", List.of(topic("team-a.orders", 6), topic("team-a.payments", 3), topic("team-a.audit", 1)), List.of()), "recovered-" + UUID.randomUUID())
        .expectStatus().isAccepted();
  }

  // ---------------------------------------------------------------- phase 2: team configuration, usage, quotas, shadow mode

  @Test
  @Order(19)
  @SuppressWarnings("unchecked")
  void teamQuotaIsEnforcedJointlyAcrossRepositoriesFromTheUsageTheOrchestratorReports() {
    // Governance keeps no copy of the resource state. What it shows of a team's usage is what the Orchestrator reported
    // with the team's latest plan in each environment; the other two lists of the earlier shape stay empty.
    Map<String, Object> shown = teamUsage();
    assertThat(((Map<String, Map<String, Number>>) shown.get("currentByEnvironment")).get("development").get("topics").intValue()).isEqualTo(3);
    assertThat((Map<String, Object>) shown.get("asOfByEnvironment")).containsKey("development");
    assertThat((List<?>) shown.get("repositories")).isEmpty();
    assertThat((List<?>) shown.get("reservations")).isEmpty();

    // Role boundaries: readers see, only admins write.
    client.get().uri("/api/v1/admin/teams/team-a").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isForbidden();
    client.put().uri("/api/v1/admin/teams/team-a").header("Authorization", "Bearer " + AUDITOR).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("authorizedPrefixes", List.of("team-a."))).exchange().expectStatus().isForbidden();
    client.get().uri("/api/v1/admin/teams/team-a").header("Authorization", "Bearer " + AUDITOR).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.source").isEqualTo("default").jsonPath("$.version").isEqualTo(0).jsonPath("$.authorizedPrefixes[0]").isEqualTo("team-a.");
    client.put().uri("/api/v1/admin/teams/team-a").header("Authorization", "Bearer " + ADMIN).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("authorizedPrefixes", List.of("team-a."), "quotas", Map.of("partitions", 1))).exchange().expectStatus().isBadRequest();

    // Quota of 4 topics for the whole team: repo-1 already holds 3, so repo-2 may add one topic but not two.
    Map<String, Object> created = configureTeam(List.of("team-a."), Map.of("topics", 4), "quota for the IT");
    assertThat(created).containsEntry("version", 1).containsEntry("source", "governance");
    // The usage is a fact of the plan, so the quota is decided at the plan stage: the request is admitted, planned and
    // its plan rejected, with the Orchestrator's figures in the finding.
    String overQuota = (String) submitAccepted(DEV, manifest("repo-2", "development", List.of(topic("team-a.repo2.events", 1), topic("team-a.repo2.audit", 1)), List.of()))
        .get("requestId");
    awaitStatus(overQuota, "PLAN_REJECTED");
    assertThat(decisions(overQuota).get(0)).containsEntry("stage", "REQUEST").containsEntry("type", "ALLOW");
    assertThat((List<Map<String, Object>>) decisions(overQuota).get(1).get("violations")).singleElement().satisfies(v -> {
      assertThat(v).containsEntry("policyId", "TEAM_QUOTA_EXCEEDED").containsEntry("resourceName", "topics");
      assertThat((String) v.get("message")).contains("would use 5 TOPICS").contains("quota is 4").contains("3 before this change");
    });
    assertThat(commandsSent(overQuota, "AUTHORIZE_PLAN")).isZero();
    String repo2 = (String) submitAccepted(DEV, manifest("repo-2", "development", List.of(topic("team-a.repo2.events", 1)), List.of())).get("requestId");
    awaitStatus(repo2, "COMPLETED");

    // repo-2 took the last slot: repo-1 can no longer grow, until an admin raises the quota (no restart involved).
    Map<String, Object> grown = manifest("development", List.of(topic("team-a.orders", 6), topic("team-a.payments", 3), topic("team-a.audit", 1), topic("team-a.extra", 1)), List.of());
    String full = (String) submitAccepted(DEV, grown).get("requestId");
    awaitStatus(full, "PLAN_REJECTED");
    assertThat((List<Map<String, Object>>) decisions(full).get(1).get("violations")).anySatisfy(v -> assertThat(v).containsEntry("policyId", "TEAM_QUOTA_EXCEEDED"));
    assertThat(configureTeam(List.of("team-a."), Map.of("topics", 5), "one more")).containsEntry("version", 2);
    awaitStatus((String) submitAccepted(DEV, grown).get("requestId"), "COMPLETED");

    List<Map<String, Object>> history = client.get().uri("/api/v1/admin/teams/team-a/history").header("Authorization", "Bearer " + AUDITOR).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    assertThat(history).extracting(h -> (String) h.get("action")).containsExactly("UPDATED", "CREATED");
    List<Map<String, Object>> audit = client.get().uri("/api/v1/admin/audit?targetType=team_configuration&targetId=team-a").header("Authorization", "Bearer " + AUDITOR).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    assertThat(audit).extracting(a -> (String) a.get("action")).contains("TEAM_CONFIGURATION_CREATED", "TEAM_CONFIGURATION_UPDATED");
  }

  @Test
  @Order(20)
  @SuppressWarnings("unchecked")
  void authorizedPrefixChangeAppliesToTheNextEvaluationWithoutRestart() {
    configureTeam(List.of("team-a.", "shared."), Map.of(), "shared topics allowed");
    String requestId = (String) submitAccepted(DEV, manifest("repo-3", "development", List.of(topic("shared.events", 1)), List.of())).get("requestId");
    awaitStatus(requestId, "COMPLETED");
    assertThat((List<String>) decisions(requestId).get(0).get("matchedPolicies")).isEmpty();

    configureTeam(List.of("team-a."), Map.of(), "shared topics withdrawn");
    submit(DEV, manifest("repo-3", "development", List.of(topic("shared.events", 1), topic("shared.more", 1)), List.of()), "prefix-" + UUID.randomUUID())
        .expectStatus().isEqualTo(422)
        .expectBody().jsonPath("$.violations[0].policyId").isEqualTo("AUTHORIZED_PREFIX_REQUIRED")
        .jsonPath("$.violations[0].message").value(m -> assertThat((String) m).contains("team-a."));
    client.get().uri("/api/v1/admin/teams").header("Authorization", "Bearer " + AUDITOR).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$[0].teamId").isEqualTo("team-a").jsonPath("$[0].version").isEqualTo(4);
  }

  @Test
  @Order(21)
  @SuppressWarnings("unchecked")
  void shadowPoliciesNeverBlockButAreRecordedAsFindings() {
    Map<String, Object> content = activeConfigurationContent();
    content.put("enforcement", Map.of("AUTHORIZED_PREFIX_REQUIRED", "shadow"));
    activateConfiguration(content, "prefix rule in shadow mode");
    client.post().uri("/api/v1/admin/policy-configurations").header("Authorization", "Bearer " + ADMIN).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("content", withEnforcement(content, Map.of("AUTHORIZED_PREFIX_REQUIRED", "audit")), "comment", "bad mode")).exchange().expectStatus().isBadRequest();

    Map<String, Object> unprefixed = manifest("repo-3", "development", List.of(topic("shared.events", 1), topic("other.thing", 1)), List.of());
    String requestId = (String) submitAccepted(DEV, unprefixed).get("requestId");
    awaitStatus(requestId, "COMPLETED");
    Map<String, Object> stage1 = decisions(requestId).get(0);
    assertThat(stage1).containsEntry("type", "ALLOW");
    List<Map<String, Object>> violations = (List<Map<String, Object>>) stage1.get("violations");
    assertThat(violations).hasSize(2).allSatisfy(v -> assertThat(v).containsEntry("policyId", "AUTHORIZED_PREFIX_REQUIRED").containsEntry("enforcement", "shadow").containsEntry("exempted", false));

    client.get().uri("/api/v1/admin/shadow-findings").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isForbidden();
    List<Map<String, Object>> findings = client.get().uri("/api/v1/admin/shadow-findings?policyId=AUTHORIZED_PREFIX_REQUIRED&teamId=team-a").header("Authorization", "Bearer " + AUDITOR).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    // Both declared names at admission; at the plan stage only the topic the plan creates (shared.events already exists).
    assertThat(findings.stream().filter(f -> requestId.equals(f.get("requestId")) && "REQUEST".equals(f.get("stage")))).hasSize(2)
        .allSatisfy(f -> assertThat(f).containsEntry("kind", "VIOLATION").containsEntry("environment", "development"));
    assertThat(findings.stream().filter(f -> requestId.equals(f.get("requestId")) && "ACTION_PLAN".equals(f.get("stage")))).hasSize(1)
        .allSatisfy(f -> assertThat((String) f.get("message")).contains("other.thing"));
    assertThat(jdbc.sql("""
        SELECT e.stage || ':' || f.disposition || ':' || coalesce(f.operation, '-') FROM policy_finding f JOIN policy_evaluation e ON e.id = f.evaluation_id
        WHERE e.request_id = :r ORDER BY e.evaluation_time, f.finding_key""").param("r", requestId).query(String.class).list())
        .containsExactly("MANIFEST:SHADOW:-", "MANIFEST:SHADOW:-", "ACTION_PLAN:SHADOW:CREATE");
    String prometheus = client.get().uri("/actuator/prometheus").exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
    assertThat(prometheus).contains("governance_shadow_findings_total{kind=\"VIOLATION\",policyId=\"AUTHORIZED_PREFIX_REQUIRED\"");

    client.post().uri("/api/v1/admin/policy-configurations/rollback").header("Authorization", "Bearer " + ADMIN).exchange().expectStatus().isOk();
    submit(DEV, unprefixed, "enforced-again-" + UUID.randomUUID()).expectStatus().isEqualTo(422);
  }

  private static Map<String, Object> withEnforcement(Map<String, Object> content, Map<String, Object> enforcement) {
    Map<String, Object> copy = new java.util.HashMap<>(content);
    copy.put("enforcement", enforcement);
    return copy;
  }

  @Test
  @Order(22)
  @SuppressWarnings("unchecked")
  void concurrentApprovalsOfOneTeamAdmitExactlyOnePlanWithinTheQuota() throws Exception {
    // 128 partitions per team in production; each plan creates 128 (2 x 64) and needs approval (high impact threshold 128).
    configureTeam(List.of("team-a."), Map.of("topicPartitions", 128), "partition budget");
    String first = (String) submitAccepted(DEV, manifest("repo-p1", "production", List.of(topic("team-a.p1.a", 64), topic("team-a.p1.b", 64)), List.of())).get("requestId");
    String second = (String) submitAccepted(DEV, manifest("repo-p2", "production", List.of(topic("team-a.p2.a", 64), topic("team-a.p2.b", 64)), List.of())).get("requestId");
    awaitStatus(first, "PENDING_APPROVAL_STAGE2");
    awaitStatus(second, "PENDING_APPROVAL_STAGE2");
    List<Map<String, Object>> pending = client.get().uri("/api/v1/approvals?status=PENDING").header("Authorization", "Bearer " + APPROVER).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    String approvalFirst = (String) pending.stream().filter(a -> first.equals(a.get("requestId"))).findFirst().orElseThrow().get("id");
    String approvalSecond = (String) pending.stream().filter(a -> second.equals(a.get("requestId"))).findFirst().orElseThrow().get("id");

    java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
    java.util.function.Function<String, java.util.concurrent.CompletableFuture<String>> approve = id -> java.util.concurrent.CompletableFuture.supplyAsync(() -> {
      try { go.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
      Map<String, Object> body = client.post().uri("/api/v1/approvals/" + id + "/decisions").header("Authorization", "Bearer " + APPROVER)
          .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("verdict", "APPROVE", "comment", "race")).exchange()
          .expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
      return (String) ((Map<String, Object>) body.get("approval")).get("status");
    });
    var a = approve.apply(approvalFirst);
    var b = approve.apply(approvalSecond);
    go.countDown();
    // Both cases are approved; an approval is not an authorization. The two re-evaluations are serialised on the team
    // and the second one sees the first plan's reservation.
    assertThat(List.of(a.get(60, java.util.concurrent.TimeUnit.SECONDS), b.get(60, java.util.concurrent.TimeUnit.SECONDS))).containsExactly("APPROVED", "APPROVED");
    await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(List.of((String) request(DEV, first).get("status"), (String) request(DEV, second).get("status")))
        .containsExactlyInAnyOrder("COMPLETED", "PLAN_REJECTED"));

    String admitted = "COMPLETED".equals(request(DEV, first).get("status")) ? first : second;
    String refused = admitted.equals(first) ? second : first;
    List<Map<String, Object>> refusedDecisions = decisions(refused);
    Map<String, Object> last = refusedDecisions.get(refusedDecisions.size() - 1);
    assertThat(last).containsEntry("type", "DENY");
    assertThat((List<Map<String, Object>>) last.get("violations")).anySatisfy(v -> assertThat(v).containsEntry("policyId", "TEAM_QUOTA_EXCEEDED").containsEntry("resourceName", "topicPartitions"));
    assertThat(request(DEV, refused)).containsEntry("status", "PLAN_REJECTED");

    // The usage the Orchestrator last reported for production carries the 128 partitions of the admitted plan.
    await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
      Map<String, Object> usage = teamUsage();
      assertThat((List<?>) usage.get("reservations")).isEmpty();
      Map<String, Map<String, Number>> current = (Map<String, Map<String, Number>>) usage.get("currentByEnvironment");
      assertThat(current.get("production").get("topicPartitions").intValue()).isEqualTo(128);
    });
    List<Map<String, Object>> audit = client.get().uri("/api/v1/admin/audit?requestId=" + refused).header("Authorization", "Bearer " + AUDITOR).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    assertThat(audit).extracting(a2 -> (String) a2.get("action")).contains("APPROVAL_RELEASE_STAGE2");
  }

  @Test
  @Order(23)
  @SuppressWarnings("unchecked")
  void expiredStage2ApprovalTellsTheOrchestratorToDropThePlan() {
    configureTeam(List.of("team-a."), Map.of("topicPartitions", 4096), "room for the expiry scenario");
    String requestId = (String) submitAccepted(DEV, manifest("repo-expiry", "production", List.of(topic("team-a.exp.a", 64), topic("team-a.exp.b", 64)), List.of())).get("requestId");
    awaitStatus(requestId, "PENDING_APPROVAL_STAGE2");
    List<Map<String, Object>> pending = client.get().uri("/api/v1/approvals?status=PENDING").header("Authorization", "Bearer " + APPROVER).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    Map<String, Object> approval = pending.stream().filter(a -> requestId.equals(a.get("requestId"))).findFirst().orElseThrow();
    String approvalId = (String) approval.get("id");

    // The deadline is the engine's boundary timer: run it now instead of waiting 72 hours.
    engineConfiguration.getAsyncExecutor().shutdown();
    try {
      Job timer = management.createTimerJobQuery().processInstanceId((String) approval.get("processInstanceId")).singleResult();
      management.moveTimerToExecutableJob(timer.getId());
      management.executeJob(timer.getId());
    } finally {
      engineConfiguration.getAsyncExecutor().start();
    }
    awaitStatus(requestId, "APPROVAL_EXPIRED");
    client.get().uri("/api/v1/approvals/" + approvalId).header("Authorization", "Bearer " + APPROVER).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.approval.status").isEqualTo("EXPIRED");
    // REJECT_PLAN APPROVAL_EXPIRED left through the outbox and reached the Orchestrator stand-in, which dropped the plan.
    await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(
        jdbc.sql("SELECT status FROM kafka_outbox WHERE request_id = :r AND headers->>'commandType' = 'REJECT_PLAN'").param("r", requestId).query(String.class).list())
        .containsExactly("PUBLISHED"));
    assertThat(jdbc.sql("SELECT payload->'payload'->>'com.itland.platform.avro.RejectPlanPayload' FROM kafka_outbox WHERE request_id = :r AND headers->>'commandType' = 'REJECT_PLAN'")
        .param("r", requestId).query(String.class).single()).contains("APPROVAL_EXPIRED");
    assertThat((List<?>) teamUsage().get("reservations")).noneMatch(r -> requestId.equals(((Map<String, Object>) r).get("requestId")));
    List<Map<String, Object>> audit = client.get().uri("/api/v1/admin/audit?requestId=" + requestId).header("Authorization", "Bearer " + AUDITOR).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    assertThat(audit).extracting(a -> (String) a.get("action")).contains("APPROVAL_EXPIRED");
    // A late verdict is refused.
    client.post().uri("/api/v1/approvals/" + approvalId + "/decisions").header("Authorization", "Bearer " + APPROVER).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("verdict", "APPROVE")).exchange().expectStatus().isEqualTo(HttpStatus.CONFLICT).expectBody().jsonPath("$.code").isEqualTo("APPROVAL_RULE");
  }

  @Test
  @Order(24)
  @SuppressWarnings("unchecked")
  void replayedPlanProposedWhileAnApprovalIsPendingOpensNoSecondApproval() throws Exception {
    String requestId = (String) submitAccepted(DEV, manifest("repo-replay", "production", List.of(topic("team-a.rp.a", 64), topic("team-a.rp.b", 64)), List.of())).get("requestId");
    Map<String, Object> pending = awaitStatus(requestId, "PENDING_APPROVAL_STAGE2");

    Map<String, Object> props = Map.of(
        ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, PlatformContainers.KAFKA.getBootstrapServers(),
        ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName(),
        ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, KafkaAvroSerializer.class.getName(),
        AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, PlatformContainers.schemaRegistryUrl(),
        AbstractKafkaSchemaSerDeConfig.VALUE_SUBJECT_NAME_STRATEGY, RecordNameStrategy.class.getName());
    String replayId = "replay-pending-" + UUID.randomUUID();
    try (KafkaProducer<String, Object> p = new KafkaProducer<>(props)) {
      // Same plan, new event id: the inbox cannot deduplicate it, the lifecycle guard must.
      ManifestEvent again = ManifestEvent.newBuilder().setEventId(replayId).setEventType(ManifestEventType.PLAN_PROPOSED)
          .setRequestId(requestId).setTeamId("team-a").setRepositoryId("repo-replay").setEnvironment("production")
          .setPlanId((String) pending.get("planId")).setPlanDigest((String) pending.get("planDigest"))
          .setStateVersion(((Number) pending.getOrDefault("stateVersion", 0)).longValue()).setOccurredAt(Instant.now())
          .setPayload(PlanProposedPayload.newBuilder().setActions(List.of()).setManifestDigest((String) pending.get("manifestDigest")).build()).build();
      p.send(new ProducerRecord<>("response.manifest", "team-a", again)).get();
    }
    await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(
        jdbc.sql("SELECT status FROM kafka_inbox WHERE event_id = :e").param("e", replayId).query(String.class).optional()).contains("IGNORED"));
    assertThat(jdbc.sql("SELECT count(*) FROM approval_case WHERE request_id = :r").param("r", requestId).query(Long.class).single()).isEqualTo(1L);
    assertThat(request(DEV, requestId)).containsEntry("status", "PENDING_APPROVAL_STAGE2");

    List<Map<String, Object>> approvals = client.get().uri("/api/v1/approvals?status=PENDING").header("Authorization", "Bearer " + APPROVER).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    String approvalId = (String) approvals.stream().filter(a -> requestId.equals(a.get("requestId"))).findFirst().orElseThrow().get("id");
    client.post().uri("/api/v1/approvals/" + approvalId + "/decisions").header("Authorization", "Bearer " + APPROVER).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("verdict", "APPROVE", "comment", "after replay")).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.approval.status").isEqualTo("APPROVED");
    awaitStatus(requestId, "COMPLETED");
  }

  // ---------------------------------------------------------------- API v2: asynchronous admission, dry run, cancel

  static Map<String, Object> submission(String mode, String repository, String env, List<Map<String, Object>> topics) {
    return Map.of("mode", mode, "teamId", "team-a", "repositoryId", repository, "environment", env,
        "source", Map.of("gitCommit", "0123abc"),
        "manifest", Map.of("resources", Map.of("topics", topics, "rbac", List.of(), "identityPools", List.of())));
  }

  WebTestClient.ResponseSpec submitV2(Map<String, Object> body, String key) {
    var spec = client.post().uri("/api/v2/manifests").header("Authorization", "Bearer " + DEV);
    if (key != null) spec = spec.header("Idempotency-Key", key);
    return spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange();
  }

  @SuppressWarnings("unchecked")
  String acceptedV2(Map<String, Object> body) {
    Map<String, Object> accepted = submitV2(body, UUID.randomUUID().toString()).expectStatus().isAccepted().expectBody(Map.class).returnResult().getResponseBody();
    return (String) accepted.get("requestId");
  }

  @SuppressWarnings("unchecked")
  Map<String, Object> requestV2(String requestId) {
    return client.get().uri("/api/v2/requests/" + requestId).header("Authorization", "Bearer " + DEV).exchange()
        .expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
  }

  Map<String, Object> awaitV2(String requestId, String status) {
    await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(500))
        .untilAsserted(() -> assertThat(requestV2(requestId).get("status")).isEqualTo(status));
    return requestV2(requestId);
  }

  long commandsSent(String requestId, String commandType) {
    return jdbc.sql("SELECT count(*) FROM kafka_outbox WHERE request_id = :r AND headers ->> 'commandType' = :t")
        .param("r", requestId).param("t", commandType).query(Long.class).single();
  }

  @Test
  @Order(25)
  @SuppressWarnings("unchecked")
  void v2SubmissionIsStoredThenAdmittedFromDurableWorkAndCompletes() {
    configureTeam(List.of("team-a."), Map.of("topicPartitions", 4096), "v2 scenarios");
    Map<String, Object> body = submission("APPLY", "repo-v2", "development", List.of(topic("team-a.v2-orders", 3)));

    submitV2(body, null).expectStatus().isBadRequest().expectBody().jsonPath("$.code").isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

    String key = "v2-" + UUID.randomUUID();
    Map<String, Object> accepted = submitV2(body, key).expectStatus().isAccepted().expectHeader().exists("Location")
        .expectBody(Map.class).returnResult().getResponseBody();
    String requestId = (String) accepted.get("requestId");
    assertThat(accepted).containsEntry("statusUrl", "/api/v2/requests/" + requestId);

    Map<String, Object> done = awaitV2(requestId, "COMPLETED");
    assertThat(done).containsEntry("mode", "APPLY").containsEntry("sourceCommit", "0123abc").containsEntry("terminal", true);
    assertThat((Map<String, Object>) done.get("currentPlan")).containsEntry("attempt", 1).containsEntry("status", "SUCCEEDED");

    // A2: the same key replays the original request; the same key for another mode is a conflict.
    submitV2(body, key).expectStatus().isOk().expectBody().jsonPath("$.requestId").isEqualTo(requestId);
    submitV2(submission("DRY_RUN", "repo-v2", "development", List.of(topic("team-a.v2-orders", 3))), key).expectStatus().isEqualTo(409)
        .expectBody().jsonPath("$.code").isEqualTo("IDEMPOTENCY_CONFLICT");

    client.get().uri("/api/v2/requests/" + requestId + "/plans").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.length()").isEqualTo(1).jsonPath("$[0].status").isEqualTo("SUCCEEDED");
    client.get().uri("/api/v2/requests/" + requestId + "/plan").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.actions.length()").isEqualTo(1).jsonPath("$.plan.attempt").isEqualTo(1);
    client.get().uri("/api/v2/requests/" + requestId).header("Authorization", "Bearer " + OUTSIDER).exchange().expectStatus().isForbidden();

    // Evidence of the request: what was submitted, what was planned, what the backend confirmed.
    List<String> artifacts = jdbc.sql("SELECT artifact_type FROM request_artifact WHERE request_id = :r ORDER BY created_at, id").param("r", requestId).query(String.class).list();
    assertThat(artifacts.stream().filter(t -> List.of("SUBMISSION", "PLAN", "EXECUTION_RESULT").contains(t))).containsExactly("SUBMISSION", "PLAN", "EXECUTION_RESULT");
    // Each of the two evaluations keeps its base context, its final input and both OPA results.
    assertThat(artifacts.stream().filter("EVALUATION_CONTEXT"::equals)).hasSize(4);
    assertThat(artifacts.stream().filter("DETECTION_RESULT"::equals)).hasSize(2);
    assertThat(artifacts.stream().filter("FINAL_RESULT"::equals)).hasSize(2);
    List<Map<String, Object>> evaluations = jdbc.sql("""
        SELECT stage, attempt_number, state, outcome, plan_id, base_context_digest, policy_release_id,
               detector_bundle_revisions::text AS detector, final_bundle_revisions::text AS final, configuration_revisions::text AS revisions
        FROM policy_evaluation WHERE request_id = :r ORDER BY evaluation_time""").param("r", requestId).query().listOfRows();
    assertThat(evaluations).extracting(e -> e.get("stage") + ":" + e.get("attempt_number") + ":" + e.get("state") + ":" + e.get("outcome"))
        .containsExactly("MANIFEST:1:COMPLETED:ALLOW", "ACTION_PLAN:1:COMPLETED:ALLOW");
    assertThat(evaluations).allSatisfy(e -> {
      // Both passes ran on the same six revisions, the ones of the active release.
      assertThat(e.get("detector")).isEqualTo(e.get("final"));
      assertThat((String) e.get("detector")).contains("core").contains("naming").contains("changes");
      assertThat((String) e.get("base_context_digest")).hasSize(64);
      assertThat((String) e.get("policy_release_id")).startsWith("rel-");
      assertThat((String) e.get("revisions")).contains("policyConfiguration").contains("team");
    });
    assertThat(evaluations.get(0).get("plan_id")).isNull();
    assertThat(evaluations.get(1).get("plan_id")).isNotNull();
    // Admission, plan evaluation and the execution result each ran as one durable work item.
    await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(
        jdbc.sql("SELECT work_type || ':' || status FROM governance_work_item WHERE request_id = :r ORDER BY created_at, id").param("r", requestId)
            .query(String.class).list())
        .containsExactly("EVALUATE_MANIFEST:DONE", "PROCESS_PLAN:DONE", "APPLY_RESULT:DONE", "APPLY_RESULT:DONE", "RECONCILE_EXEMPTIONS:DONE"));
    // The two results are the backend's acknowledgement (EXECUTION_STARTED) and its confirmed outcome; the last item
    // reconciles resource exemptions with that outcome (nothing to do here).
    assertThat(jdbc.sql("SELECT to_status FROM request_status_history WHERE request_id = :r ORDER BY id").param("r", requestId).query(String.class).list())
        .containsSubsequence("SUBMITTED", "PLAN_PROPOSED", "PLAN_AUTHORIZED", "EXECUTING", "COMPLETED");
    // One authorization for the plan, issued under the team slot's generation, closed by the confirmed outcome; the
    // execution command was a contract version 2 command carrying that generation and the plan's state token.
    Map<String, Object> authorization = jdbc.sql("SELECT * FROM execution_authorization WHERE request_id = :r").param("r", requestId).query().singleRow();
    assertThat(authorization).containsEntry("status", "COMPLETED").containsEntry("team_id", "team-a");
    assertThat(((Number) authorization.get("team_fencing_token")).longValue()).isPositive();
    String command = jdbc.sql("SELECT payload::text FROM kafka_outbox WHERE request_id = :r AND headers->>'commandType' = 'AUTHORIZE_PLAN'").param("r", requestId)
        .query(String.class).single().replace(" ", "");
    assertThat(command).contains("\"contractVersion\":2").contains("\"teamFencingToken\":{\"long\":" + authorization.get("team_fencing_token") + "}")
        .contains(String.valueOf(authorization.get("id"))).contains("expectedStateToken").contains(String.valueOf(authorization.get("command_id")));
    // The slot is free again once the outcome is confirmed.
    await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(
        jdbc.sql("SELECT state FROM team_execution_slot WHERE team_id = 'team-a'").query(String.class).single()).isEqualTo("IDLE"));
    assertThat(decisions(requestId)).extracting(d -> d.get("stage") + ":" + d.get("type")).containsExactly("REQUEST:ALLOW", "ACTION_PLAN:ALLOW");
  }

  @Test
  @Order(26)
  void v2DenialIsReadFromTheRequestNotFromTheHttpStatus() {
    String requestId = acceptedV2(submission("APPLY", "repo-v2", "development", List.of(topic("v2-unprefixed", 3), topic("team-a.v2-orders", 3))));
    Map<String, Object> rejected = awaitV2(requestId, "REJECTED");
    assertThat(rejected).containsEntry("statusReasonCode", "POLICY_DENIED_MANIFEST").containsEntry("terminal", true);
    assertThat(commandsSent(requestId, "SUBMIT_MANIFEST")).as("a denied manifest never reaches the orchestrator").isZero();

    client.get().uri("/api/v2/requests/" + requestId + "/findings?disposition=BLOCKING&size=1").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.outcome").isEqualTo("DENY").jsonPath("$.total").isEqualTo(1).jsonPath("$.findings.length()").isEqualTo(1)
        .jsonPath("$.findings[0].policyId").isEqualTo("AUTHORIZED_PREFIX_REQUIRED").jsonPath("$.findings[0].resourceName").isEqualTo("v2-unprefixed");
    client.get().uri("/api/v2/requests/" + requestId + "/findings?size=0").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isBadRequest();
  }

  /** A24: a dry run plans and reports; it never executes, reserves or opens an approval. */
  @Test
  @Order(27)
  @SuppressWarnings("unchecked")
  void dryRunReportsWithoutExecutingReservingOrOpeningApprovals() {
    String allowed = acceptedV2(submission("DRY_RUN", "repo-v2", "development", List.of(topic("team-a.v2-orders", 3), topic("team-a.v2-dry", 3))));
    Map<String, Object> report = awaitV2(allowed, "DRY_RUN_COMPLETED");
    assertThat(report).containsEntry("statusReasonCode", "PLAN_WOULD_BE_AUTHORIZED").containsEntry("mode", "DRY_RUN");
    assertThat((Map<String, Object>) report.get("currentPlan")).containsEntry("status", "DISCARDED");
    assertThat(commandsSent(allowed, "AUTHORIZE_PLAN")).isZero();
    assertThat(commandsSent(allowed, "REJECT_PLAN")).as("the plan is discarded at the orchestrator").isEqualTo(1);
    assertThat(jdbc.sql("SELECT count(*) FROM execution_authorization WHERE request_id = :r").param("r", allowed).query(Long.class).single()).isZero();
    client.get().uri("/api/v2/requests/" + allowed + "/plan").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.actions.length()").isEqualTo(1).jsonPath("$.actions[0].resourceName").isEqualTo("team-a.v2-dry");

    // Nothing was created: the same manifest applied afterwards still has the topic to create.
    String applied = acceptedV2(submission("APPLY", "repo-v2", "development", List.of(topic("team-a.v2-orders", 3), topic("team-a.v2-dry", 3))));
    awaitV2(applied, "COMPLETED");
    client.get().uri("/api/v2/requests/" + applied + "/plan").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.actions.length()").isEqualTo(1).jsonPath("$.actions[0].actionType").isEqualTo("TOPIC_CREATE");

    String denied = acceptedV2(submission("DRY_RUN", "repo-v2", "development", List.of(topic("v2-unprefixed", 3))));
    assertThat(awaitV2(denied, "REJECTED")).containsEntry("mode", "DRY_RUN");
  }

  @Test
  @Order(28)
  void dryRunOfAChangeNeedingApprovalReportsItAndTheApplyCanBeCancelledBeforeExecution() {
    String create = acceptedV2(submission("APPLY", "repo-v2-prod", "production", List.of(topic("team-a.v2-prod", 3))));
    awaitV2(create, "COMPLETED");

    String dryRun = acceptedV2(submission("DRY_RUN", "repo-v2-prod", "production", List.of()));
    assertThat(awaitV2(dryRun, "DRY_RUN_COMPLETED")).containsEntry("statusReasonCode", "PLAN_APPROVAL_REQUIRED");
    assertThat(jdbc.sql("SELECT count(*) FROM approval_case WHERE request_id = :r").param("r", dryRun).query(Long.class).single())
        .as("a dry run opens no approval").isZero();

    String apply = acceptedV2(submission("APPLY", "repo-v2-prod", "production", List.of()));
    assertThat(awaitV2(apply, "PENDING_APPROVAL")).containsEntry("statusReasonCode", "PLAN_APPROVAL_REQUIRED");

    client.post().uri("/api/v2/requests/" + apply + "/cancel").header("Authorization", "Bearer " + OUTSIDER).exchange().expectStatus().isForbidden();
    client.post().uri("/api/v2/requests/" + apply + "/cancel").header("Authorization", "Bearer " + DEV).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("reason", "no longer needed")).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.status").isEqualTo("CANCELLED").jsonPath("$.statusReasonCode").isEqualTo("CANCELLED_BY_REQUESTER");
    assertThat(jdbc.sql("SELECT status_projection FROM approval_case WHERE request_id = :r").param("r", apply).query(String.class).list()).containsExactly("CANCELLED");
    assertThat(commandsSent(apply, "REJECT_PLAN")).isEqualTo(1);
    assertThat(commandsSent(apply, "AUTHORIZE_PLAN")).isZero();

    // Repeating the cancellation is harmless; a request that already ended cannot be cancelled.
    client.post().uri("/api/v2/requests/" + apply + "/cancel").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isOk();
    client.post().uri("/api/v2/requests/" + create + "/cancel").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isEqualTo(409)
        .expectBody().jsonPath("$.code").isEqualTo("REQUEST_CLOSED");
  }

  @Test
  @Order(29)
  void workLeftBehindByADeadWorkerIsPickedUpAgain() {
    String requestId = acceptedV2(submission("APPLY", "repo-v2", "development", List.of(topic("team-a.v2-orders", 3), topic("team-a.v2-dry", 3))));
    awaitV2(requestId, "COMPLETED");
    // A worker claimed this item and died: its claim has expired and nobody signals the queue.
    jdbc.sql("""
        INSERT INTO governance_work_item (id, deduplication_key, request_id, work_type, status, available_at, claim_owner, claim_expires_at,
          attempt_count, created_at, updated_at)
        VALUES (:id, :id, :r, 'EVALUATE_MANIFEST', 'RUNNING', now() - interval '10 minutes', 'worker-gone', now() - interval '5 minutes', 1, now(), now())
        """).param("id", "work-orphan-" + requestId).param("r", requestId).update();
    await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(
        jdbc.sql("SELECT status || ':' || attempt_count FROM governance_work_item WHERE id = :id").param("id", "work-orphan-" + requestId).query(String.class).single())
        .isEqualTo("DONE:2"));
    assertThat(requestV2(requestId)).as("already admitted: running the work again changes nothing").containsEntry("status", "COMPLETED");
  }
  // ---------------------------------------------------------------- replanning

  String pendingApprovalOf(String requestId) {
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> approvals = client.get().uri("/api/v1/approvals?status=PENDING").header("Authorization", "Bearer " + APPROVER).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    return (String) approvals.stream().filter(a -> requestId.equals(a.get("requestId"))).findFirst().orElseThrow().get("id");
  }

  @Test
  @Order(30)
  void planRefusedAsStaleByTheOrchestratorIsReplacedByANewAttempt() {
    Map<String, Object> small = topic("team-a.stale.c", 3);
    // The large request waits for its approval with a plan computed on the empty repository.
    String requestId = (String) submitAccepted(DEV, manifest("repo-stale", "production",
        List.of(small, topic("team-a.stale.a", 64), topic("team-a.stale.b", 64)), List.of())).get("requestId");
    String firstPlan = (String) awaitStatus(requestId, "PENDING_APPROVAL_STAGE2").get("planId");
    String firstApproval = pendingApprovalOf(requestId);

    // Meanwhile another request changes the same repository, so the Orchestrator's confirmed state moves on.
    String other = (String) submitAccepted(DEV, manifest("repo-stale", "production", List.of(small), List.of())).get("requestId");
    awaitStatus(other, "COMPLETED");
    // Governance keeps no state of its own to notice with: the Orchestrator does, when the execution command arrives.

    client.post().uri("/api/v1/approvals/" + firstApproval + "/decisions").header("Authorization", "Bearer " + APPROVER).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("verdict", "APPROVE", "comment", "first plan")).exchange().expectStatus().isOk();

    // The stale answer does not end the request: a second plan is requested, evaluated and needs its own approval.
    await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
      assertThat(jdbc.sql("SELECT status FROM request_plan WHERE request_id = :r ORDER BY attempt_number").param("r", requestId).query(String.class).list())
          .containsExactly("STALE", "PROPOSED");
      assertThat(request(DEV, requestId)).containsEntry("status", "PENDING_APPROVAL_STAGE2");
    });
    assertThat(request(DEV, requestId).get("planId")).isNotEqualTo(firstPlan);
    assertThat(commandsSent(requestId, "SUBMIT_MANIFEST")).isEqualTo(2);
    assertThat(jdbc.sql("SELECT count(*) FROM audit_event WHERE request_id = :r AND action = 'REQUEST_REPLANNED'").param("r", requestId).query(Long.class).single()).isEqualTo(1L);

    String secondApproval = pendingApprovalOf(requestId);
    assertThat(secondApproval).isNotEqualTo(firstApproval);
    client.post().uri("/api/v1/approvals/" + secondApproval + "/decisions").header("Authorization", "Bearer " + APPROVER).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("verdict", "APPROVE", "comment", "second plan")).exchange().expectStatus().isOk();
    awaitStatus(requestId, "COMPLETED");
    client.get().uri("/api/v2/requests/" + requestId + "/plans").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.length()").isEqualTo(2).jsonPath("$[0].status").isEqualTo("STALE").jsonPath("$[1].status").isEqualTo("SUCCEEDED");
  }

  // ---------------------------------------------------------------- reliability records

  @Test
  @Order(31)
  void commandsKeepAStableIdentityAndAnEventIdReusedWithAnotherContentIsQuarantined() throws Exception {
    String requestId = (String) submitAccepted(DEV, manifest("repo-reliability", "development", List.of(topic("team-a.rel.a", 3)), List.of())).get("requestId");
    awaitStatus(requestId, "COMPLETED");

    // Outbox: the message id is the command id the Orchestrator deduplicates on; the team's commands are ordered.
    List<Map<String, Object>> commands = jdbc.sql("""
        SELECT message_id, payload ->> 'commandId' AS command_id, aggregate_key, aggregate_sequence, payload_digest, status
        FROM kafka_outbox WHERE request_id = :r ORDER BY aggregate_sequence""").param("r", requestId).query().listOfRows();
    assertThat(commands).hasSize(2).allSatisfy(c -> {
      assertThat(c.get("message_id")).isEqualTo(c.get("command_id"));
      assertThat(c).containsEntry("aggregate_key", "team-a").containsEntry("status", "PUBLISHED");
      assertThat((String) c.get("payload_digest")).isNotBlank();
    });

    // Audit: structured actor, team scope and the message that caused the change.
    Map<String, Object> audit = jdbc.sql("SELECT actor_ref ->> 'type' AS actor_type, team_id, correlation_id, causation_id FROM audit_event WHERE request_id = :r AND action = 'REQUEST_COMPLETED'")
        .param("r", requestId).query().singleRow();
    assertThat(audit).containsEntry("actor_type", "SYSTEM").containsEntry("team_id", "team-a").containsEntry("correlation_id", requestId);
    assertThat((String) audit.get("causation_id")).isNotBlank();

    // Inbox: the completion event again under the same id but saying something else is a contract violation.
    Map<String, Object> stored = jdbc.sql("SELECT event_id, payload_digest, producer_id FROM kafka_inbox WHERE request_id = :r AND event_type = 'MANIFEST_COMPLETED'")
        .param("r", requestId).query().singleRow();
    assertThat(stored).containsEntry("producer_id", "orchestrator");
    String eventId = (String) stored.get("event_id");
    Map<String, Object> props = Map.of(
        ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, PlatformContainers.KAFKA.getBootstrapServers(),
        ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName(),
        ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, KafkaAvroSerializer.class.getName(),
        AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, PlatformContainers.schemaRegistryUrl(),
        AbstractKafkaSchemaSerDeConfig.VALUE_SUBJECT_NAME_STRATEGY, RecordNameStrategy.class.getName());
    try (KafkaProducer<String, Object> p = new KafkaProducer<>(props)) {
      ManifestEvent forged = ManifestEvent.newBuilder().setEventId(eventId).setEventType(ManifestEventType.MANIFEST_FAILED)
          .setRequestId(requestId).setTeamId("team-a").setRepositoryId("repo-reliability").setEnvironment("development").setOccurredAt(Instant.now())
          .setPayload(com.itland.platform.avro.ManifestFailedPayload.newBuilder().setReasonCode("FORGED").setMessage("same id, other content").setResults(List.of()).build()).build();
      p.send(new ProducerRecord<>("response.manifest", "team-a", forged)).get();
    }
    await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(
        jdbc.sql("SELECT count(*) FROM kafka_dead_letter WHERE event_id = :e AND reason = 'MESSAGE_ID_REUSED'").param("e", eventId).query(Long.class).single()).isEqualTo(1L));
    assertThat(jdbc.sql("SELECT payload_digest FROM kafka_inbox WHERE event_id = :e").param("e", eventId).query(String.class).single()).isEqualTo(stored.get("payload_digest"));
    assertThat(request(DEV, requestId)).containsEntry("status", "COMPLETED");
    jdbc.sql("UPDATE kafka_dead_letter SET resolved_at = now() WHERE event_id = :e").param("e", eventId).update();
  }

  // ---------------------------------------------------------------- team governance configuration, registration, releases

  @SuppressWarnings("unchecked")
  Map<String, Object> governanceOf(String teamId) {
    return client.get().uri("/api/v1/admin/teams/" + teamId + "/governance").header("Authorization", "Bearer " + AUDITOR).exchange()
        .expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
  }

  String revisionOf(String teamId) {
    return "\"" + governanceOf(teamId).get("revision") + "\"";
  }

  @Test
  @Order(32)
  @SuppressWarnings("unchecked")
  void teamGovernanceIsEditedWithExpectedRevisionsAndAppliesToTheNextEvaluation() {
    configureTeam(List.of("team-a."), Map.of("topicPartitions", 4096), "governance scenarios");
    Map<String, Object> before = governanceOf("team-a");
    assertThat(before).containsEntry("status", "ACTIVE");
    assertThat((List<Map<String, Object>>) before.get("prefixes")).extracting(p -> p.get("prefix")).containsExactly("team-a.");
    assertThat((List<Map<String, Object>>) before.get("effectiveLimits")).anySatisfy(l -> assertThat(l)
        .containsEntry("metric", "TOPIC_PARTITIONS").containsEntry("scopeKey", "EACH_ENVIRONMENT").containsEntry("limit", 4096).containsEntry("source", "TEAM_OVERRIDE"));
    client.get().uri("/api/v1/admin/teams/team-a/governance").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isForbidden();
    client.get().uri("/api/v1/admin/teams/no-such-team/governance").header("Authorization", "Bearer " + AUDITOR).exchange().expectStatus().isNotFound();

    // A03: a second prefix; a name matching either one passes.
    String rev = "\"" + before.get("revision") + "\"";
    Map<String, Object> allocated = client.post().uri("/api/v1/admin/teams/team-a/prefixes").header("Authorization", "Bearer " + ADMIN).header("If-Match", rev)
        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("prefix", "shared-a.", "reason", "shared namespace")).exchange()
        .expectStatus().isCreated().expectHeader().exists("ETag").expectBody(Map.class).returnResult().getResponseBody();
    String prefixId = (String) ((Map<String, Object>) allocated.get("prefix")).get("id");
    // The revision moved: the same If-Match is now stale, and a pattern is not a prefix.
    client.post().uri("/api/v1/admin/teams/team-a/prefixes").header("Authorization", "Bearer " + ADMIN).header("If-Match", rev)
        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("prefix", "other-a.")).exchange()
        .expectStatus().isEqualTo(412).expectBody().jsonPath("$.code").isEqualTo("REVISION_MISMATCH");
    client.post().uri("/api/v1/admin/teams/team-a/prefixes").header("Authorization", "Bearer " + ADMIN)
        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("prefix", "team-*")).exchange().expectStatus().isBadRequest();
    // A prefix applies everywhere: a scope the policies would not honour is refused, not stored.
    client.post().uri("/api/v1/admin/teams/team-a/prefixes").header("Authorization", "Bearer " + ADMIN)
        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("prefix", "prod-a.", "scopeKey", "ENV:production")).exchange().expectStatus().isBadRequest();
    client.post().uri("/api/v1/admin/teams/team-a/prefixes").header("Authorization", "Bearer " + ADMIN)
        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("prefix", "shared-a.")).exchange().expectStatus().isEqualTo(409);
    List<Map<String, Object>> both = List.of(topic("team-a.gov.one", 1), topic("shared-a.gov.two", 1));
    awaitStatus((String) submitAccepted(DEV, manifest("repo-gov", "development", both, List.of())).get("requestId"), "COMPLETED");

    // Revoked: the next evaluation no longer accepts the name; the existing topic is left alone.
    client.delete().uri("/api/v1/admin/teams/team-a/prefixes/" + prefixId + "?reason=no+longer+shared").header("Authorization", "Bearer " + ADMIN)
        .exchange().expectStatus().isOk().expectBody().jsonPath("$.prefix.status").isEqualTo("REVOKED");
    submit(DEV, manifest("repo-gov", "development", List.of(topic("team-a.gov.one", 1), topic("shared-a.gov.two", 1), topic("shared-a.gov.three", 1)), List.of()),
        "gov-" + UUID.randomUUID()).expectStatus().isEqualTo(422).expectBody().jsonPath("$.violations[0].policyId").isEqualTo("AUTHORIZED_PREFIX_REQUIRED");

    // Quota: an allocation for one environment replaces the team's general one there, and only there.
    client.put().uri("/api/v1/admin/teams/team-a/quotas/TOPIC_PARTITIONS").header("Authorization", "Bearer " + ADMIN).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("scopeKey", "ENV:development", "limit", 0, "reason", "freeze development")).exchange()
        .expectStatus().isEqualTo(428).expectBody().jsonPath("$.code").isEqualTo("REVISION_REQUIRED");
    client.put().uri("/api/v1/admin/teams/team-a/quotas/TOPIC_PARTITIONS").header("Authorization", "Bearer " + ADMIN).header("If-Match", revisionOf("team-a"))
        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("scopeKey", "ENV:development", "limit", 0, "reason", "freeze development")).exchange()
        .expectStatus().isOk().expectBody().jsonPath("$.override.limitValue").isEqualTo(0);
    client.put().uri("/api/v1/admin/teams/team-a/quotas/PARTITIONS").header("Authorization", "Bearer " + ADMIN).header("If-Match", revisionOf("team-a"))
        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("limit", 1, "reason", "x")).exchange().expectStatus().isBadRequest();
    String frozen = (String) submitAccepted(DEV, manifest("repo-gov-quota", "development", List.of(topic("team-a.gov.q", 2)), List.of())).get("requestId");
    awaitStatus(frozen, "PLAN_REJECTED");
    assertThat((List<Map<String, Object>>) decisions(frozen).get(1).get("violations")).anySatisfy(v -> assertThat(v).containsEntry("policyId", "TEAM_QUOTA_EXCEEDED"));
    client.delete().uri("/api/v1/admin/teams/team-a/quotas/TOPIC_PARTITIONS?scopeKey=ENV:development").header("Authorization", "Bearer " + ADMIN)
        .header("If-Match", revisionOf("team-a")).exchange().expectStatus().isNoContent();
    awaitStatus((String) submitAccepted(DEV, manifest("repo-gov-quota", "development", List.of(topic("team-a.gov.q", 2)), List.of())).get("requestId"), "COMPLETED");

    // Global definition: version-checked like the rest.
    List<Map<String, Object>> definitions = client.get().uri("/api/v1/admin/quotas").header("Authorization", "Bearer " + AUDITOR).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    // Eight metrics for every environment, plus the scope the override above needed; none is enforced until enabled.
    assertThat(definitions).hasSize(9).allSatisfy(d -> assertThat(d).containsEntry("enabled", false));
    assertThat(definitions).filteredOn(d -> "EACH_ENVIRONMENT".equals(d.get("scopeKey"))).hasSize(8);
    assertThat(definitions).filteredOn(d -> "ENV:development".equals(d.get("scopeKey"))).singleElement()
        .satisfies(d -> assertThat(d).containsEntry("metric", "TOPIC_PARTITIONS").containsEntry("unit", "PARTITION"));
    client.put().uri("/api/v1/admin/quotas/SCHEMAS").header("Authorization", "Bearer " + ADMIN).header("If-Match", "\"7\"").contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("defaultLimit", 500, "enabled", true, "reason", "first allocation")).exchange().expectStatus().isEqualTo(412);
    client.put().uri("/api/v1/admin/quotas/SCHEMAS").header("Authorization", "Bearer " + ADMIN).header("If-Match", "\"1\"").contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("defaultLimit", 500, "enabled", true, "reason", "first allocation")).exchange()
        .expectStatus().isOk().expectBody().jsonPath("$.revision").isEqualTo(2).jsonPath("$.defaultLimit").isEqualTo(500);
    assertThat((List<Map<String, Object>>) governanceOf("team-a").get("effectiveLimits")).anySatisfy(l -> assertThat(l)
        .containsEntry("metric", "SCHEMAS").containsEntry("limit", 500).containsEntry("source", "DEFINITION"));

    // Parameters and status: unknown keys are refused, two edits from the same revision cannot both win.
    String current = revisionOf("team-a");
    client.patch().uri("/api/v1/admin/teams/team-a/governance").header("Authorization", "Bearer " + ADMIN).header("If-Match", current)
        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("policyParameters", Map.of("skipNaming", true))).exchange().expectStatus().isBadRequest();
    client.patch().uri("/api/v1/admin/teams/team-a/governance").header("Authorization", "Bearer " + ADMIN).header("If-Match", current)
        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("status", "SUSPENDED", "reason", "incident")).exchange()
        .expectStatus().isOk().expectBody().jsonPath("$.status").isEqualTo("SUSPENDED");
    client.patch().uri("/api/v1/admin/teams/team-a/governance").header("Authorization", "Bearer " + ADMIN).header("If-Match", current)
        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("status", "DISABLED")).exchange().expectStatus().isEqualTo(412);
    submit(DEV, manifest("repo-gov", "development", List.of(topic("team-a.gov.one", 1)), List.of()), "gov-s-" + UUID.randomUUID())
        .expectStatus().isEqualTo(409).expectBody().jsonPath("$.code").isEqualTo("TEAM_NOT_ACTIVE");
    client.patch().uri("/api/v1/admin/teams/team-a/governance").header("Authorization", "Bearer " + ADMIN).header("If-Match", revisionOf("team-a"))
        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("status", "ACTIVE", "reason", "incident closed")).exchange().expectStatus().isOk();

    assertThat(jdbc.sql("SELECT DISTINCT action FROM audit_event WHERE target_type = 'team_governance_config' AND target_id = 'team-a'").query(String.class).list())
        .contains("TEAM_PREFIX_ALLOCATED", "TEAM_PREFIX_REVOKED", "TEAM_QUOTA_OVERRIDE_SET", "TEAM_QUOTA_OVERRIDE_REVOKED", "TEAM_GOVERNANCE_UPDATED");
    // The legacy view still reads the same data.
    client.get().uri("/api/v1/admin/teams/team-a").header("Authorization", "Bearer " + AUDITOR).exchange().expectStatus().isOk()
        .expectBody().jsonPath("$.authorizedPrefixes.length()").isEqualTo(1).jsonPath("$.quotas.topicPartitions").isEqualTo(4096);
  }

  @Test
  @Order(33)
  @SuppressWarnings("unchecked")
  void teamRegistrationCreatesAPendingProfileAndActivatesItOnConfirmation() {
    String teamId = "team-reg-" + UUID.randomUUID().toString().substring(0, 8);
    Map<String, Object> body = Map.of("teamId", teamId, "displayName", "Registered team", "metadata", Map.of("costCenter", "cc-42"),
        "prefixes", List.of(Map.of("prefix", teamId + ".")), "quotas", Map.of("TOPIC_PARTITIONS", 64), "reason", "onboarding");
    client.post().uri("/api/v1/admin/teams").header("Authorization", "Bearer " + AUDITOR).contentType(MediaType.APPLICATION_JSON).bodyValue(body)
        .exchange().expectStatus().isForbidden();
    Map<String, Object> accepted = client.post().uri("/api/v1/admin/teams").header("Authorization", "Bearer " + ADMIN).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(body).exchange().expectStatus().isAccepted().expectHeader().exists("Location").expectBody(Map.class).returnResult().getResponseBody();
    String requestId = (String) accepted.get("requestId");
    assertThat((Map<String, Object>) accepted.get("team")).containsEntry("registrationRequestId", requestId);

    // A23: the confirmation is applied from durable work; the profile ends ACTIVE and the request COMPLETED.
    await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(governanceOf(teamId)).containsEntry("status", "ACTIVE"));
    assertThat(jdbc.sql("SELECT status || ':' || request_kind FROM governance_request WHERE id = :r").param("r", requestId).query(String.class).single())
        .isEqualTo("COMPLETED:TEAM_REGISTRATION");
    // Only identity and general metadata travel to the Orchestrator.
    String command = jdbc.sql("SELECT payload::text FROM kafka_outbox WHERE request_id = :r AND headers ->> 'commandType' = 'REGISTER_TEAM'").param("r", requestId)
        .query(String.class).single();
    assertThat(command).contains("Registered team").contains("cc-42").doesNotContain(teamId + ".\"").doesNotContain("TOPIC_PARTITIONS");
    Map<String, Object> team = governanceOf(teamId);
    assertThat((List<Map<String, Object>>) team.get("prefixes")).extracting(p -> p.get("prefix")).containsExactly(teamId + ".");
    assertThat((List<Map<String, Object>>) team.get("quotaOverrides")).extracting(o -> o.get("metric") + "=" + o.get("limitValue")).containsExactly("TOPIC_PARTITIONS=64");

    // The same registration again answers with the same request; another content for the team is a conflict.
    client.post().uri("/api/v1/admin/teams").header("Authorization", "Bearer " + ADMIN).contentType(MediaType.APPLICATION_JSON).bodyValue(body)
        .exchange().expectStatus().isOk().expectBody().jsonPath("$.requestId").isEqualTo(requestId).jsonPath("$.replayed").isEqualTo(true);
    client.post().uri("/api/v1/admin/teams").header("Authorization", "Bearer " + ADMIN).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("teamId", teamId, "displayName", "Another name")).exchange().expectStatus().isEqualTo(409);
    assertThat(commandsSent(requestId, "REGISTER_TEAM")).isEqualTo(1);
    assertThat(jdbc.sql("SELECT action FROM audit_event WHERE request_id = :r ORDER BY id").param("r", requestId).query(String.class).list())
        .containsExactly("TEAM_REGISTRATION_REQUESTED", "TEAM_REGISTRATION_COMPLETED");
  }

  @Test
  @Order(34)
  @SuppressWarnings("unchecked")
  void theExpectedPolicyReleaseIsRecordedOnceAndSelectedForTheDeploymentRealm() {
    Map<String, Object> current = client.get().uri("/api/v1/admin/policy-releases/current").header("Authorization", "Bearer " + AUDITOR).exchange()
        .expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
    Map<String, Object> active = client.get().uri("/api/v1/admin/policy-releases/active").header("Authorization", "Bearer " + AUDITOR).exchange()
        .expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
    assertThat(active).containsEntry("deploymentRealm", "local");
    Map<String, Object> release = (Map<String, Object>) active.get("release");
    assertThat(release).containsEntry("id", current.get("releaseId")).containsEntry("inputContractVersion", 2);
    assertThat(((Map<String, Object>) release.get("bundleManifest")).keySet()).containsExactlyInAnyOrderElementsOf(PlatformContainers.BUNDLES);
    assertThat((Map<String, Object>) active.get("selection")).containsEntry("releaseId", current.get("releaseId"));
    assertThat((Map<String, Object>) active.get("runtime")).containsEntry("match", true);

    List<Map<String, Object>> releases = client.get().uri("/api/v1/admin/policy-releases").header("Authorization", "Bearer " + AUDITOR).exchange()
        .expectStatus().isOk().expectBody(List.class).returnResult().getResponseBody();
    assertThat(releases).extracting(r -> r.get("id")).contains(current.get("releaseId"));
    // Reading it again records nothing new.
    long rows = jdbc.sql("SELECT count(*) FROM policy_release").query(Long.class).single();
    client.get().uri("/api/v1/admin/policy-releases/active").header("Authorization", "Bearer " + AUDITOR).exchange().expectStatus().isOk();
    assertThat(jdbc.sql("SELECT count(*) FROM policy_release").query(Long.class).single()).isEqualTo(rows);
    client.get().uri("/api/v1/admin/policy-releases").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isForbidden();
  }

  private Map<String, Object> createException(Map<String, Object> body) {
    return client.post().uri("/api/v1/admin/exceptions").header("Authorization", "Bearer " + ADMIN).contentType(MediaType.APPLICATION_JSON).bodyValue(body)
        .exchange().expectStatus().isOk().expectHeader().valueEquals("ETag", "\"1\"").expectBody(Map.class).returnResult().getResponseBody();
  }

  private List<String> findingsOf(String requestId) {
    return jdbc.sql("""
        SELECT e.stage || ':' || f.policy_id || ':' || f.disposition || ':' || coalesce(f.operation, '-') || ':' || f.resource_key
        FROM policy_finding f JOIN policy_evaluation e ON e.id = f.evaluation_id
        WHERE e.request_id = :r ORDER BY e.evaluation_time, f.finding_key""").param("r", requestId).query(String.class).list();
  }

  @Test
  @Order(35)
  @SuppressWarnings("unchecked")
  void ordinaryExceptionCarriesAScopeAndARevisionAndIsRecordedWithTheFindingItLifts() {
    // A selector is a literal name, a prefix or anything: a wider glob is refused, because Java and Rego would have to agree on it.
    Map<String, Object> base = Map.of("policyId", "AUTHORIZED_PREFIX_REQUIRED", "teamId", "team-a", "environment", "development",
        "expiresAt", Instant.now().plus(Duration.ofDays(1)).toString(), "reason", "billing topics keep their name");
    Map<String, Object> glob = new java.util.HashMap<>(base);
    glob.put("resourcePattern", "old-*-v1");
    client.post().uri("/api/v1/admin/exceptions").header("Authorization", "Bearer " + ADMIN).contentType(MediaType.APPLICATION_JSON).bodyValue(glob)
        .exchange().expectStatus().isBadRequest();
    Map<String, Object> exact = new java.util.HashMap<>(base);
    exact.put("resourcePattern", "old-billing");
    exact.put("constraintKey", "AUTHORIZED_PREFIX");
    exact.put("resourceType", "TOPIC");
    Map<String, Object> created = createException(exact);
    String exceptionId = (String) created.get("id");
    assertThat(created).containsEntry("status", "ACTIVE").containsEntry("revision", 1).containsEntry("subjectType", "TEAM").containsEntry("constraintKey", "AUTHORIZED_PREFIX");
    Map<String, Object> scope = (Map<String, Object>) created.get("scope");
    assertThat(scope).containsEntry("resourceSelector", Map.of("type", "EXACT", "value", "old-billing")).containsEntry("resourceType", "TOPIC")
        .containsEntry("environments", Map.of("mode", "EXACT", "ids", List.of("development"))).containsEntry("repositories", Map.of("mode", "ANY"));

    // The exception lifts the finding at admission and again at the plan stage, where the topic is created.
    List<Map<String, Object>> topics = List.of(topic("team-a.legacy.ok", 1), topic("old-billing", 1));
    String requestId = (String) submitAccepted(DEV, manifest("repo-legacy", "development", topics, List.of())).get("requestId");
    awaitStatus(requestId, "COMPLETED");
    assertThat(findingsOf(requestId)).containsExactly(
        "MANIFEST:AUTHORIZED_PREFIX_REQUIRED:EXEMPTED:-:development/old-billing",
        "ACTION_PLAN:AUTHORIZED_PREFIX_REQUIRED:EXEMPTED:CREATE:development/old-billing");
    assertThat(jdbc.sql("""
        SELECT DISTINCT f.policy_exception_id || ':' || f.applied_grant_revision FROM policy_finding f JOIN policy_evaluation e ON e.id = f.evaluation_id
        WHERE e.request_id = :r""").param("r", requestId).query(String.class).list()).containsExactly(exceptionId + ":1");
    assertThat(jdbc.sql("SELECT exception_versions::text FROM policy_evaluation WHERE request_id = :r AND stage = 'ACTION_PLAN'").param("r", requestId)
        .query(String.class).single()).contains(exceptionId).contains("PRINCIPAL_EXCEPTION");
    Map<String, Object> stage2 = decisions(requestId).get(1);
    assertThat((List<Map<String, Object>>) stage2.get("violations")).singleElement()
        .satisfies(v -> assertThat(v).containsEntry("disposition", "EXEMPTED").containsEntry("exceptionId", exceptionId).containsEntry("exempted", true));

    // A15: a grant revoked after the evaluation invalidates the decision that used it.
    var decision = decisionRepository.findByRequest(requestId).get(1);
    var evidence = new com.itland.governance.domain.decision.EvaluationEvidence(Instant.now(), "COMPLETED", null, null, null, null, null, null, Map.of(), Map.of(),
        null, null, Map.of(), List.of(), List.of(new com.itland.governance.domain.decision.EvaluationEvidence.Finding("k", "AUTHORIZED_PREFIX_REQUIRED", "1",
            "AUTHORIZED_PREFIX", "RESOURCE", "TOPIC:development/old-billing", "TOPIC", "development/old-billing", null, "/name", "CREATE", "a", "DENY", "EXEMPTED",
            "PRINCIPAL_EXCEPTION", exceptionId, 1L, null, "c", "m", Map.of())), null, null, List.of());
    var withEvidence = new com.itland.governance.domain.decision.GovernanceDecision(decision.id(), decision.requestId(), decision.planId(), decision.stage(),
        decision.type(), decision.policyRevision(), decision.policyRevisions(), decision.configurationVersion(), decision.digest(), decision.matchedPolicies(),
        decision.violations(), decision.approvalRequirements(), decision.appliedExceptions(), null, 1L, decision.evaluatedAt(), evidence);
    assertThat(grantGuard.firstStale(withEvidence, Instant.now())).isEmpty();

    // Revocation is version-checked and moves the revision.
    client.post().uri("/api/v1/admin/exceptions/" + exceptionId + "/revoke").header("Authorization", "Bearer " + ADMIN).header("If-Match", "\"7\"")
        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("reason", "wrong revision")).exchange()
        .expectStatus().isEqualTo(412).expectBody().jsonPath("$.code").isEqualTo("REVISION_MISMATCH");
    client.post().uri("/api/v1/admin/exceptions/" + exceptionId + "/revoke").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isForbidden();
    client.post().uri("/api/v1/admin/exceptions/" + exceptionId + "/revoke").header("Authorization", "Bearer " + ADMIN).header("If-Match", "\"1\"")
        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("reason", "name is being migrated")).exchange()
        .expectStatus().isOk().expectHeader().valueEquals("ETag", "\"2\"")
        .expectBody().jsonPath("$.status").isEqualTo("REVOKED").jsonPath("$.revision").isEqualTo(2).jsonPath("$.revokeReason").isEqualTo("name is being migrated");
    assertThat(grantGuard.firstStale(withEvidence, Instant.now())).hasValueSatisfying(g -> assertThat(g).contains(exceptionId).contains("revision 1"));
    client.get().uri("/api/v1/admin/exceptions?teamId=team-a&status=REVOKED&policyId=AUTHORIZED_PREFIX_REQUIRED").header("Authorization", "Bearer " + AUDITOR).exchange()
        .expectStatus().isOk().expectBody().jsonPath("$[?(@.id == '" + exceptionId + "')]").exists();

    // Without the grant the existing name is refused again at admission.
    submit(DEV, manifest("repo-legacy", "development", topics, List.of()), "legacy-" + UUID.randomUUID()).expectStatus().isEqualTo(422)
        .expectBody().jsonPath("$.violations[0].policyId").isEqualTo("AUTHORIZED_PREFIX_REQUIRED").jsonPath("$.violations[0].disposition").isEqualTo("BLOCKING");
  }

  @Test
  @Order(36)
  @SuppressWarnings("unchecked")
  void resourceExemptionKeepsAnExistingNameButNeverANewOrRecreatedOne() {
    // The topic old-billing exists (previous test) and its name has no grant any more. Enrol it: one resource lifetime, one exempted violation.
    jdbc.sql("""
        INSERT INTO resource_exemption (id, team_id, resource_type, resource_key, incarnation_id, original_repository_id, evidence_reference, created_at)
        VALUES ('rex-it-1', 'team-a', 'TOPIC', 'development/old-billing', 'inc-enrolled', 'repo-legacy', 'enrolment-ticket-1', now())""").update();
    jdbc.sql("""
        INSERT INTO resource_exemption_rule (id, resource_exemption_id, policy_id, policy_semantics_version, constraint_key, property_path,
          comparison_strategy, tolerated_condition, valid_from, updated_at)
        VALUES ('rule-it-1', 'rex-it-1', 'AUTHORIZED_PREFIX_REQUIRED', '1', 'AUTHORIZED_PREFIX', '/name', 'PRESERVE_EXACT',
          '{"schemaVersion": 1, "value": "old-billing"}'::jsonb, now() - interval '1 day', now())""").update();

    // A05: the unchanged resource no longer blocks the manifest. Admission cannot tell an existing resource from a new
    // one, so it defers the finding to the plan stage; the plan does not touch the topic, so nothing is left to judge.
    List<Map<String, Object>> kept = List.of(topic("team-a.legacy.ok", 1), topic("old-billing", 1), topic("team-a.legacy.new", 1));
    String requestId = (String) submitAccepted(DEV, manifest("repo-legacy", "development", kept, List.of())).get("requestId");
    awaitStatus(requestId, "COMPLETED");
    assertThat(findingsOf(requestId)).containsExactly("MANIFEST:AUTHORIZED_PREFIX_REQUIRED:DEFERRED:-:development/old-billing");
    Map<String, Object> admission = decisions(requestId).get(0);
    assertThat(admission).containsEntry("type", "ALLOW");
    assertThat((List<Map<String, Object>>) admission.get("violations")).singleElement()
        .satisfies(v -> assertThat(v).containsEntry("disposition", "DEFERRED").containsEntry("exempted", false).containsEntry("resourceName", "old-billing"));
    // The selected rule is recorded with the evaluation, although admission exempted nothing with it.
    assertThat(jdbc.sql("SELECT exception_versions::text FROM policy_evaluation WHERE request_id = :r AND stage = 'MANIFEST'").param("r", requestId)
        .query(String.class).single()).contains("rule-it-1").contains("RESOURCE_LEGACY").contains("rex-it-1");
    // Nothing was looked up at the plan stage: no finding there accepted a legacy grant.
    assertThat(jdbc.sql("SELECT exception_versions::text FROM policy_evaluation WHERE request_id = :r AND stage = 'ACTION_PLAN'").param("r", requestId)
        .query(String.class).single()).isEqualTo("[]");

    // The exemption covers that resource and that constraint only: another non-compliant name is still refused.
    List<Map<String, Object>> another = List.of(topic("team-a.legacy.ok", 1), topic("old-billing", 1), topic("team-a.legacy.new", 1), topic("old-invoices", 1));
    submit(DEV, manifest("repo-legacy", "development", another, List.of()), "legacy-" + UUID.randomUUID()).expectStatus().isEqualTo(422)
        .expectBody().jsonPath("$.violations.length()").isEqualTo(2)
        .jsonPath("$.violations[?(@.disposition == 'BLOCKING')].resourceName").isEqualTo("old-invoices")
        .jsonPath("$.violations[?(@.disposition == 'DEFERRED')].resourceName").isEqualTo("old-billing");

    // A06: delete the topic, then declare it again. Admission still defers (the exemption names the key), but the plan
    // now creates a new lifetime, and a creation never accepts a legacy grant: the plan is rejected.
    List<Map<String, Object>> without = List.of(topic("team-a.legacy.ok", 1), topic("team-a.legacy.new", 1));
    awaitStatus((String) submitAccepted(DEV, manifest("repo-legacy", "development", without, List.of())).get("requestId"), "COMPLETED");
    String recreated = (String) submitAccepted(DEV, manifest("repo-legacy", "development", kept, List.of())).get("requestId");
    awaitStatus(recreated, "PLAN_REJECTED");
    assertThat(findingsOf(recreated)).containsExactly(
        "MANIFEST:AUTHORIZED_PREFIX_REQUIRED:DEFERRED:-:development/old-billing",
        "ACTION_PLAN:AUTHORIZED_PREFIX_REQUIRED:BLOCKING:CREATE:development/old-billing");
    assertThat(commandsSent(recreated, "AUTHORIZE_PLAN")).as("a rejected plan is never authorized").isZero();
    assertThat(jdbc.sql("""
        SELECT f.details ->> 'resourceName' FROM policy_finding f JOIN policy_evaluation e ON e.id = f.evaluation_id
        WHERE e.request_id = :r AND e.stage = 'ACTION_PLAN'""").param("r", recreated).query(String.class).single()).isEqualTo("old-billing");

    // Administration: inspection for auditors, version-checked revocation for administrators, no enrolment endpoint.
    client.get().uri("/api/v1/admin/resource-exemptions?teamId=team-a").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isForbidden();
    client.get().uri("/api/v1/admin/resource-exemptions?teamId=team-a&status=ACTIVE").header("Authorization", "Bearer " + AUDITOR).exchange()
        .expectStatus().isOk().expectBody().jsonPath("$.length()").isEqualTo(1).jsonPath("$[0].id").isEqualTo("rex-it-1")
        .jsonPath("$[0].incarnationId").isEqualTo("inc-enrolled").jsonPath("$[0].rules[0].comparisonStrategy").isEqualTo("PRESERVE_EXACT")
        .jsonPath("$[0].rules[0].toleratedCondition").isEqualTo("old-billing");
    client.get().uri("/api/v1/admin/resource-exemptions/rex-it-1").header("Authorization", "Bearer " + AUDITOR).exchange()
        .expectStatus().isOk().expectHeader().valueEquals("ETag", "\"1\"");
    client.get().uri("/api/v1/admin/resource-exemptions/rex-missing").header("Authorization", "Bearer " + AUDITOR).exchange().expectStatus().isNotFound();
    client.post().uri("/api/v1/admin/resource-exemptions").header("Authorization", "Bearer " + ADMIN).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("teamId", "team-a")).exchange().expectStatus().isEqualTo(405).expectBody().jsonPath("$.code").isEqualTo("METHOD_NOT_ALLOWED");
    client.post().uri("/api/v1/admin/resource-exemptions/rex-it-1/revoke").header("Authorization", "Bearer " + ADMIN).contentType(MediaType.APPLICATION_JSON)
        .bodyValue(Map.of("reason", "no revision")).exchange().expectStatus().isEqualTo(428);
    client.post().uri("/api/v1/admin/resource-exemptions/rex-it-1/revoke").header("Authorization", "Bearer " + ADMIN).header("If-Match", "\"9\"")
        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("reason", "stale")).exchange().expectStatus().isEqualTo(412);
    client.post().uri("/api/v1/admin/resource-exemptions/rex-it-1/revoke").header("Authorization", "Bearer " + ADMIN).header("If-Match", "\"1\"")
        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("reason", "resource was recreated")).exchange()
        .expectStatus().isOk().expectHeader().valueEquals("ETag", "\"2\"")
        .expectBody().jsonPath("$.status").isEqualTo("REVOKED").jsonPath("$.rules[0].status").isEqualTo("REVOKED").jsonPath("$.rules[0].revision").isEqualTo(2);
    assertThat(jdbc.sql("SELECT count(*) FROM audit_event WHERE action = 'RESOURCE_EXEMPTION_REVOKED' AND target_id = 'rex-it-1'").query(Long.class).single()).isEqualTo(1);

    // Revoked: the name is an ordinary violation again, at admission.
    submit(DEV, manifest("repo-legacy", "development", kept, List.of()), "legacy-" + UUID.randomUUID()).expectStatus().isEqualTo(422)
        .expectBody().jsonPath("$.violations[0].disposition").isEqualTo("BLOCKING");
  }


  // ---------------------------------------------------------------- execution consistency

  @Test
  @Order(37)
  @SuppressWarnings("unchecked")
  void twoPlansOfOneTeamCannotBothSpendTheSameRemainingQuota() throws Exception {
    // A10: room for 100 more partitions in development; two repositories of the team each ask for 60 at the same time.
    Map<String, Map<String, Number>> current = (Map<String, Map<String, Number>>) teamUsage().get("currentByEnvironment");
    int used = current == null || current.get("development") == null || current.get("development").get("topicPartitions") == null
        ? 0 : current.get("development").get("topicPartitions").intValue();
    configureTeam(List.of("team-a."), Map.of("topicPartitions", used + 100), "remaining quota of 100");
    java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
    java.util.function.Function<String, java.util.concurrent.CompletableFuture<String>> submit = repo -> java.util.concurrent.CompletableFuture.supplyAsync(() -> {
      try { go.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
      // Five topics of 12 partitions (the most a topic may have in development): 60 per request.
      return acceptedV2(submission("APPLY", repo, "development", java.util.stream.Stream.of("a", "b", "c", "d", "e")
          .map(n -> topic("team-a." + repo + "." + n, 12)).toList()));
    });
    var a = submit.apply("slotone");
    var b = submit.apply("slottwo");
    go.countDown();
    String first = a.get(30, java.util.concurrent.TimeUnit.SECONDS);
    String second = b.get(30, java.util.concurrent.TimeUnit.SECONDS);
    await().atMost(Duration.ofSeconds(90)).untilAsserted(() -> assertThat(List.of((String) request(DEV, first).get("status"), (String) request(DEV, second).get("status")))
        .containsExactlyInAnyOrder("COMPLETED", "PLAN_REJECTED"));
    String refused = "PLAN_REJECTED".equals(request(DEV, first).get("status")) ? first : second;
    String admitted = refused.equals(first) ? second : first;
    List<Map<String, Object>> refusedDecisions = decisions(refused);
    assertThat((List<Map<String, Object>>) refusedDecisions.get(refusedDecisions.size() - 1).get("violations"))
        .anySatisfy(v -> assertThat(v).containsEntry("policyId", "TEAM_QUOTA_EXCEEDED"));
    // The team's plans were serialised: the refused one was planned only after the admitted one had completed, so its
    // plan was computed on a state that already contained the other's topics.
    Instant admittedDone = jdbc.sql("SELECT max(occurred_at) FROM request_status_history WHERE request_id = :r AND to_status = 'COMPLETED'").param("r", admitted)
        .query(java.sql.Timestamp.class).single().toInstant();
    Instant refusedPlanned = jdbc.sql("SELECT min(occurred_at) FROM request_status_history WHERE request_id = :r AND to_status = 'PLAN_PROPOSED'").param("r", refused)
        .query(java.sql.Timestamp.class).single().toInstant();
    assertThat(refusedPlanned).isAfterOrEqualTo(admittedDone);
    assertThat(jdbc.sql("SELECT count(*) FROM execution_authorization WHERE request_id = :r").param("r", refused).query(Long.class).single()).isZero();
    assertThat(jdbc.sql("SELECT state FROM team_execution_slot WHERE team_id = 'team-a'").query(String.class).single()).isEqualTo("IDLE");
    assertThat(jdbc.sql("SELECT count(*) FROM team_slot_waiter WHERE team_id = 'team-a'").query(Long.class).single()).isZero();
  }

  static Map<String, Object> topicWithRetention(String name, long retentionMs) {
    return Map.of("name", name, "partitions", 1, "retentionMs", retentionMs, "config", Map.of());
  }

  @Test
  @Order(38)
  @SuppressWarnings("unchecked")
  void legacyRetentionTightensWithEachConfirmedImprovementAndTheExemptionEndsWithCompliance() {
    long day = 86_400_000L;
    configureTeam(List.of("team-a."), Map.of("topicPartitions", 4096), "exemption lifecycle");
    String name = "team-a.legacy.audit";
    java.util.function.LongFunction<Map<String, Object>> declared = days -> manifest("repo-retention", "development", List.of(topicWithRetention(name, days * day)), List.of());

    // An existing topic with 30 days of retention (the limit in development is 7): created under an ordinary exception
    // that is then revoked, and enrolled as a legacy resource with a bound of 30 days.
    Map<String, Object> exception = createException(Map.of("policyId", "TOPIC_RETENTION_LIMIT", "teamId", "team-a", "environment", "development",
        "resourcePattern", name, "resourceType", "TOPIC", "expiresAt", Instant.now().plus(Duration.ofDays(1)).toString(), "reason", "existing audit topic"));
    String creation = (String) submitAccepted(DEV, declared.apply(30)).get("requestId");
    awaitStatus(creation, "COMPLETED");
    client.post().uri("/api/v1/admin/exceptions/" + exception.get("id") + "/revoke").header("Authorization", "Bearer " + ADMIN).header("If-Match", "\"1\"")
        .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("reason", "enrolled as a legacy resource")).exchange().expectStatus().isOk();
    String result = jdbc.sql("SELECT payload::text FROM request_artifact WHERE request_id = :r AND artifact_type = 'EXECUTION_RESULT'").param("r", creation)
        .query(String.class).single();
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"incarnationId\"\\s*:\\s*\\{\\s*\"string\"\\s*:\\s*\"([^\"]+)\"").matcher(result);
    assertThat(m.find()).as("the backend reports the lifetime it created").isTrue();
    String incarnation = m.group(1);
    jdbc.sql("""
        INSERT INTO resource_exemption (id, team_id, resource_type, resource_key, incarnation_id, original_repository_id, evidence_reference, created_at)
        VALUES ('rex-it-2', 'team-a', 'TOPIC', :key, :inc, 'repo-retention', 'enrolment-ticket-2', now())""")
        .param("key", "development/" + name).param("inc", incarnation).update();
    jdbc.sql("""
        INSERT INTO resource_exemption_rule (id, resource_exemption_id, policy_id, policy_semantics_version, constraint_key, property_path,
          comparison_strategy, tolerated_condition, valid_from, updated_at)
        VALUES ('rule-it-2', 'rex-it-2', 'TOPIC_RETENTION_LIMIT', '1', 'MAX_RETENTION', '/configuration/retention.ms', 'MAXIMUM_BOUND',
          cast(:c as jsonb), now() - interval '1 day', now())""").param("c", "{\"schemaVersion\": 1, \"value\": " + 30 * day + "}").update();
    java.util.function.Supplier<String> rule = () -> jdbc.sql(
        "SELECT status || '/' || (tolerated_condition ->> 'value') || '/' || revision FROM resource_exemption_rule WHERE id = 'rule-it-2'").query(String.class).single();

    // A07: 30 to 20 days is an improvement. It is allowed under the exemption, and once the backend has confirmed the
    // update the bound follows it down. Until then nothing changes: an ALLOW is not evidence of execution.
    String improve = (String) submitAccepted(DEV, declared.apply(20)).get("requestId");
    awaitStatus(improve, "COMPLETED");
    assertThat(findingsOf(improve)).contains("ACTION_PLAN:TOPIC_RETENTION_LIMIT:EXEMPTED:UPDATE:development/" + name);
    await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(rule.get()).isEqualTo("ACTIVE/" + 20 * day + "/2"));
    assertThat(jdbc.sql("SELECT change_summary::text FROM audit_event WHERE request_id = :r AND action = 'RESOURCE_EXEMPTION_TIGHTENED'").param("r", improve)
        .query(String.class).single()).contains("rule-it-2").contains(String.valueOf(30 * day)).contains(String.valueOf(20 * day));
    assertThat(jdbc.sql("SELECT work_type || ':' || status FROM governance_work_item WHERE request_id = :r AND work_type = 'RECONCILE_EXEMPTIONS'").param("r", improve)
        .query(String.class).list()).containsExactly("RECONCILE_EXEMPTIONS:DONE");

    // The same improvement again is a no-op plan: nothing to confirm, nothing changes.
    awaitStatus((String) submitAccepted(DEV, declared.apply(20)).get("requestId"), "COMPLETED");
    assertThat(rule.get()).isEqualTo("ACTIVE/" + 20 * day + "/2");

    // Back to 25 days is a regression against the tightened bound: the plan is rejected and the bound stays.
    String regress = (String) submitAccepted(DEV, declared.apply(25)).get("requestId");
    awaitStatus(regress, "PLAN_REJECTED");
    assertThat(findingsOf(regress)).contains("ACTION_PLAN:TOPIC_RETENTION_LIMIT:BLOCKING:UPDATE:development/" + name);
    assertThat(rule.get()).isEqualTo("ACTIVE/" + 20 * day + "/2");

    // A09: 7 days is compliant. No rule reports the retention any more; the confirmed update remediates the rule and,
    // as it was the only one, retires the exemption.
    String comply = (String) submitAccepted(DEV, declared.apply(7)).get("requestId");
    awaitStatus(comply, "COMPLETED");
    await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(rule.get()).startsWith("REMEDIATED/"));
    assertThat(jdbc.sql("SELECT status FROM resource_exemption WHERE id = 'rex-it-2'").query(String.class).single()).isEqualTo("RETIRED");
    assertThat(jdbc.sql("SELECT count(*) FROM audit_event WHERE request_id = :r AND action = 'RESOURCE_EXEMPTION_RULE_REMEDIATED'").param("r", comply)
        .query(Long.class).single()).isEqualTo(1L);

    // A later recurrence finds no exemption: the retention is an ordinary violation again, refused at admission.
    submit(DEV, declared.apply(20), "retention-" + UUID.randomUUID()).expectStatus().isEqualTo(422)
        .expectBody().jsonPath("$.violations[0].policyId").isEqualTo("TOPIC_RETENTION_LIMIT").jsonPath("$.violations[0].disposition").isEqualTo("BLOCKING");
  }

  @Test
  @Order(39)
  void aManifestOverTheSizeLimitIsRefusedWholeWithItsSizeAndTheLimit() {
    List<Map<String, Object>> topics = new java.util.ArrayList<>();
    for (int i = 0; i < 1500; i++) topics.add(topic("team-a.bulk.topic-number-" + i, 1));
    long before = jdbc.sql("SELECT count(*) FROM governance_request").query(Long.class).single();

    submit(DEV, manifest("repo-large", "development", topics, List.of()), "large-" + UUID.randomUUID()).expectStatus().isEqualTo(413)
        .expectBody().jsonPath("$.code").isEqualTo("MANIFEST_TOO_LARGE").jsonPath("$.details.limit").isEqualTo(65536)
        .jsonPath("$.details.size").value(size -> assertThat(((Number) size).longValue()).isGreaterThan(65536));
    submitV2(submission("DRY_RUN", "repo-large", "development", topics), "large-" + UUID.randomUUID()).expectStatus().isEqualTo(413)
        .expectBody().jsonPath("$.code").isEqualTo("MANIFEST_TOO_LARGE");

    // Nothing was stored and the refusal is counted.
    assertThat(jdbc.sql("SELECT count(*) FROM governance_request").query(Long.class).single()).isEqualTo(before);
    assertThat(meters.get("governance.limits.exceeded").tag("limit", "manifest").counter().count()).isEqualTo(2.0);
  }

  @Test
  @Order(40)
  void requestsAreListedNewestFirstWithFiltersPagesAndTeamScopedAccess() {
    Map<String, Object> first = client.get().uri("/api/v2/requests?limit=2").header("Authorization", "Bearer " + AUDITOR).exchange()
        .expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
    List<Map<String, Object>> page1 = (List<Map<String, Object>>) first.get("requests");
    assertThat(page1).hasSize(2);
    assertThat(page1.get(0)).containsKeys("requestId", "status", "teamId", "createdAt", "statusUrl").doesNotContainKey("manifest");
    assertThat((String) page1.get(0).get("createdAt")).isGreaterThanOrEqualTo((String) page1.get(1).get("createdAt"));
    String cursor = (String) first.get("nextCursor");
    assertThat(cursor).isNotNull();

    Map<String, Object> second = client.get().uri(b -> b.path("/api/v2/requests").queryParam("limit", 2).queryParam("cursor", cursor).build())
        .header("Authorization", "Bearer " + AUDITOR).exchange().expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
    List<Map<String, Object>> page2 = (List<Map<String, Object>>) second.get("requests");
    assertThat(page2).isNotEmpty().extracting(r -> r.get("requestId")).doesNotContainAnyElementsOf(page1.stream().map(r -> r.get("requestId")).toList());

    // Walking every page returns each request exactly once.
    long total = jdbc.sql("SELECT count(*) FROM governance_request").query(Long.class).single();
    java.util.Set<Object> seen = new java.util.HashSet<>();
    String next = null;
    do {
      String at = next;
      Map<String, Object> page = client.get().uri(b -> at == null ? b.path("/api/v2/requests").queryParam("limit", 200).build()
              : b.path("/api/v2/requests").queryParam("limit", 200).queryParam("cursor", at).build())
          .header("Authorization", "Bearer " + AUDITOR).exchange().expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
      ((List<Map<String, Object>>) page.get("requests")).forEach(r -> assertThat(seen.add(r.get("requestId"))).isTrue());
      next = (String) page.get("nextCursor");
    } while (next != null);
    assertThat((long) seen.size()).isEqualTo(total);

    List<Map<String, Object>> completed = (List<Map<String, Object>>) client.get().uri("/api/v2/requests?status=COMPLETED&teamId=team-a")
        .header("Authorization", "Bearer " + AUDITOR).exchange().expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody().get("requests");
    assertThat(completed).isNotEmpty().allSatisfy(r -> assertThat(r).containsEntry("status", "COMPLETED").containsEntry("teamId", "team-a").containsEntry("terminal", true));
    List<Map<String, Object>> ended = (List<Map<String, Object>>) client.get().uri("/api/v2/requests?open=false&limit=200")
        .header("Authorization", "Bearer " + AUDITOR).exchange().expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody().get("requests");
    assertThat(ended).isNotEmpty().allSatisfy(r -> assertThat(r).containsEntry("terminal", true));
    List<Map<String, Object>> open = (List<Map<String, Object>>) client.get().uri("/api/v2/requests?open=true&limit=200")
        .header("Authorization", "Bearer " + AUDITOR).exchange().expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody().get("requests");
    assertThat(open).allSatisfy(r -> assertThat(r).containsEntry("terminal", false));

    // A team member lists the requests of a team they belong to, and only those.
    client.get().uri("/api/v2/requests").header("Authorization", "Bearer " + DEV).exchange().expectStatus().isForbidden();
    client.get().uri("/api/v2/requests?teamId=team-a").header("Authorization", "Bearer " + OUTSIDER).exchange().expectStatus().isForbidden();
    List<Map<String, Object>> mine = (List<Map<String, Object>>) client.get().uri("/api/v2/requests?teamId=team-a").header("Authorization", "Bearer " + DEV)
        .exchange().expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody().get("requests");
    assertThat(mine).isNotEmpty().allSatisfy(r -> assertThat(r).containsEntry("teamId", "team-a"));

    client.get().uri("/api/v2/requests?status=NOT_A_STATUS").header("Authorization", "Bearer " + AUDITOR).exchange().expectStatus().isBadRequest();
    client.get().uri("/api/v2/requests?cursor=nonsense").header("Authorization", "Bearer " + AUDITOR).exchange().expectStatus().isBadRequest();
    client.get().uri("/api/v2/requests?limit=0").header("Authorization", "Bearer " + AUDITOR).exchange().expectStatus().isBadRequest();
  }
}
