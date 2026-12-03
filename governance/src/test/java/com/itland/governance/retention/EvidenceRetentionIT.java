package com.itland.governance.retention;

import com.itland.governance.application.approvals.workflow.ApprovalWorkflowService;
import com.itland.governance.application.audit.AuditService;
import com.itland.governance.application.evaluation.PolicyEvaluationService;
import com.itland.governance.application.retention.EvidenceRetentionJob;
import com.itland.governance.application.retention.MessagingRetentionJob;
import com.itland.governance.infrastructure.persistence.InboxRepository;
import com.itland.governance.infrastructure.persistence.MessagingRetentionRepository;
import com.itland.governance.infrastructure.persistence.OutboxRepository;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.RequestArtifact;
import com.itland.governance.domain.request.WorkItem;
import com.itland.governance.infrastructure.observability.GovernanceMetrics;
import com.itland.governance.infrastructure.persistence.DecisionRepository;
import com.itland.governance.infrastructure.persistence.ManifestRequestRepository;
import com.itland.governance.infrastructure.persistence.ProposedPlanRepository;
import com.itland.governance.infrastructure.persistence.RequestArtifactRepository;
import com.itland.governance.infrastructure.persistence.WorkItemRepository;
import com.itland.governance.support.TestSecurityConfig;
import com.itland.governance.support.WorkflowFixtures;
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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Retention of request evidence against a real PostgreSQL: what is dated, what is purged, and what is never touched
 * (open requests, finished requests with work left, evidence not yet past its date).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "governance.kafka.consumer-enabled=false",
    "governance.outbox.poll-interval=1h",
    "governance.opa.max-retries=0",
    "governance.opa.revision-check-interval=1h",
    "governance.execution.recovery-interval=1h",
    "logging.structured.format.console=",
    "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://test-issuer"})
@Import(TestSecurityConfig.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EvidenceRetentionIT {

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
  @Autowired RequestArtifactRepository artifacts;
  @Autowired WorkItemRepository work;
  @Autowired AuditService audit;
  @Autowired GovernanceMetrics metrics;
  @Autowired EvidenceRetentionJob configured;
  @Autowired Blocking blocking;
  @Autowired Clock clock;
  @Autowired JdbcClient jdbc;
  @Autowired MessagingRetentionRepository messagingRepository;
  @Autowired MessagingRetentionJob configuredMessaging;
  @Autowired InboxRepository inbox;
  @Autowired OutboxRepository outbox;

  WorkflowFixtures fx;

  @BeforeAll
  void setUp() {
    fx = new WorkflowFixtures(requests, decisions, plans, workflow, evaluation, blocking, clock);
  }

  EvidenceRetentionJob job(Duration retention) {
    return new EvidenceRetentionJob(artifacts, audit, metrics, blocking, clock, retention, 500);
  }

  /** A request with one stored artifact; {@code endedDaysAgo} null leaves it open. */
  String requestWithEvidence(String repository, Integer endedDaysAgo) {
    ManifestRequest request = fx.newRequest(repository);
    String artifact = blocking.transactional(() -> artifacts.insert(request.id(), RequestArtifact.Type.PLAN, "test.plan", 1, 1, "sha256:" + repository,
        "{\"plan\":\"" + repository + "\"}", clock.instant()));
    if (endedDaysAgo != null) {
      jdbc.sql("UPDATE governance_request SET status = 'COMPLETED', updated_at = now() - make_interval(days => :d) WHERE id = :id")
          .param("d", endedDaysAgo).param("id", request.id()).update();
    }
    return artifact;
  }

  Map<String, Object> row(String artifactId) {
    return jdbc.sql("SELECT payload IS NULL AS empty, retain_until IS NOT NULL AS dated, purged_at IS NOT NULL AS purged, content_digest, byte_size "
        + "FROM request_artifact WHERE id = :id").param("id", artifactId).query().singleRow();
  }

  @Test
  void nothingIsPurgedWithoutAConfiguredDuration() {
    String old = requestWithEvidence("repo-keep", 4000);
    assertThat(configured.sweep()).isZero();
    assertThat(job(null).sweep()).isZero();
    assertThat(row(old)).containsEntry("empty", false).containsEntry("dated", false).containsEntry("purged", false);
  }

  @Test
  void onlyEvidencePastItsDateOfFinishedRequestsWithNoWorkLeftIsPurged() {
    String expired = requestWithEvidence("repo-expired", 40);
    String recent = requestWithEvidence("repo-recent", 5);
    String open = requestWithEvidence("repo-open", null);
    String withWork = requestWithEvidence("repo-work", 40);
    String withWorkRequest = jdbc.sql("SELECT request_id FROM request_artifact WHERE id = :id").param("id", withWork).query(String.class).single();
    blocking.transactionalVoid(() -> {
      work.enqueue("retention-it-" + withWorkRequest, withWorkRequest, WorkItem.Type.RECONCILE_EXEMPTIONS, Map.of(), clock.instant());
      // Not due for a day: the work runner leaves it alone, and it still counts as work left to do.
      jdbc.sql("UPDATE governance_work_item SET available_at = now() + interval '1 day' WHERE request_id = :r").param("r", withWorkRequest).update();
    });

    int purged = job(Duration.ofDays(30)).sweep();

    assertThat(purged).isEqualTo(1);
    // Content gone; identity, digest and size stay.
    assertThat(row(expired)).containsEntry("empty", true).containsEntry("purged", true).containsEntry("content_digest", "sha256:repo-expired");
    assertThat((Long) row(expired).get("byte_size")).isPositive();
    assertThat(artifacts.findById(expired).orElseThrow().payload()).isNull();
    assertThat(artifacts.findById(expired).orElseThrow().purgedAt()).isNotNull();
    assertThat(row(recent)).containsEntry("empty", false).containsEntry("dated", true).containsEntry("purged", false);
    assertThat(row(open)).containsEntry("empty", false).containsEntry("dated", false).containsEntry("purged", false);
    assertThat(row(withWork)).containsEntry("empty", false).containsEntry("dated", true).containsEntry("purged", false);
    assertThat(jdbc.sql("SELECT count(*) FROM audit_event WHERE action = 'EVIDENCE_PURGED'").query(Long.class).single()).isEqualTo(1);

    // A second pass finds nothing more; once the work is done the remaining expired evidence goes.
    assertThat(job(Duration.ofDays(30)).sweep()).isZero();
    jdbc.sql("UPDATE governance_work_item SET status = 'DONE' WHERE request_id = :r").param("r", withWorkRequest).update();
    assertThat(job(Duration.ofDays(30)).sweep()).isEqualTo(1);
    assertThat(row(withWork)).containsEntry("purged", true);
  }

  /** A request with one handled event, one open event, one published command, one pending command and one finished work item. */
  String requestWithMessaging(String repository, Integer endedDaysAgo) {
    ManifestRequest request = fx.newRequest(repository);
    String id = request.id();
    blocking.transactionalVoid(() -> {
      inbox.insertIfAbsent("evt-done-" + id, "orchestrator", "response.manifest", 0, Math.abs(id.hashCode()) * 2L, "PLAN_PROPOSED", id, "x", "{}", "d", clock.instant());
      inbox.markProcessed("evt-done-" + id, "OK", clock.instant());
      inbox.insertIfAbsent("evt-open-" + id, "orchestrator", "response.manifest", 0, Math.abs(id.hashCode()) * 2L + 1, "PLAN_PROPOSED", id, "x", "{}", "d", clock.instant());
      outbox.enqueue("out-done-" + id, "cmd-done-" + id, "requests.manifest", "team-a", "x", "{}", Map.of(), id, clock.instant());
      outbox.markPublished("out-done-" + id, clock.instant());
      outbox.enqueue("out-open-" + id, "cmd-open-" + id, "requests.manifest", "team-a", "x", "{}", Map.of(), id, clock.instant());
      work.enqueue("messaging-it-" + id, id, WorkItem.Type.RECONCILE_EXEMPTIONS, Map.of(), clock.instant());
      jdbc.sql("UPDATE governance_work_item SET status = 'DONE' WHERE request_id = :r").param("r", id).update();
    });
    if (endedDaysAgo != null) {
      jdbc.sql("UPDATE governance_request SET status = 'COMPLETED', updated_at = now() - make_interval(days => :d) WHERE id = :id")
          .param("d", endedDaysAgo).param("id", id).update();
    }
    return id;
  }

  long count(String table, String requestId) {
    return jdbc.sql("SELECT count(*) FROM " + table + " WHERE request_id = :r").param("r", requestId).query(Long.class).single();
  }

  @Test
  void handledMessagingRowsOfRequestsEndedLongAgoAreRemovedAndOpenRowsStay() {
    String old = requestWithMessaging("repo-msg-old", 120);
    String recent = requestWithMessaging("repo-msg-recent", 5);
    String open = requestWithMessaging("repo-msg-open", null);

    assertThat(configuredMessaging.sweep()).isEmpty(); // no duration configured: nothing is removed

    Map<String, Integer> removed = new MessagingRetentionJob(messagingRepository, audit, metrics, blocking, clock, Duration.ofDays(90), 500).sweep();

    assertThat(removed).containsEntry("kafka_inbox", 1).containsEntry("kafka_outbox", 1).containsEntry("governance_work_item", 1);
    // The handled rows are gone; the event not yet handled and the command not yet published stay, whatever their age.
    assertThat(count("kafka_inbox", old)).isEqualTo(1);
    assertThat(count("kafka_outbox", old)).isEqualTo(1);
    assertThat(count("governance_work_item", old)).isZero();
    for (String untouched : new String[] {recent, open}) {
      assertThat(count("kafka_inbox", untouched)).isEqualTo(2);
      assertThat(count("kafka_outbox", untouched)).isEqualTo(2);
      assertThat(count("governance_work_item", untouched)).isEqualTo(1);
    }
    assertThat(jdbc.sql("SELECT count(*) FROM audit_event WHERE action = 'MESSAGING_PURGED'").query(Long.class).single()).isEqualTo(1);
  }
}
