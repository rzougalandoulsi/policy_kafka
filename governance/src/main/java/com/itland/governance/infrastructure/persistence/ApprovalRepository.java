package com.itland.governance.infrastructure.persistence;

import tools.jackson.core.type.TypeReference;
import com.itland.governance.configuration.Json;
import com.itland.governance.domain.approval.ApprovalAction;
import com.itland.governance.domain.approval.ApprovalCase;
import com.itland.governance.domain.approval.ApprovalStatus;
import com.itland.governance.domain.approval.ApprovalVerdict;
import com.itland.governance.domain.decision.GovernanceStage;
import com.itland.governance.domain.policy.ApprovalConfiguration;
import com.itland.governance.domain.policy.VersionStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Approval cases, their votes, and the approval configuration that supplies the default approver settings. */
@Repository
public class ApprovalRepository {

  private static final TypeReference<List<ApprovalCase.Requirement>> REQUIREMENTS = new TypeReference<>() {};

  private final JdbcClient jdbc;
  private Json json; // not final: referenced from row-mapper field initializers

  public ApprovalRepository(JdbcClient jdbc, Json json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  private ApprovalCase mapRow(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
    int definitionVersion = rs.getInt("flowable_definition_version");
    Integer version = rs.wasNull() ? null : definitionVersion;
    return new ApprovalCase(
        rs.getString("id"), rs.getString("request_id"), ApprovalCase.stageOf(rs.getString("stage")), rs.getString("plan_id"),
        rs.getString("opening_evaluation_id"), rs.getInt("round_number"), rs.getString("target_digest"), rs.getString("manifest_digest"),
        rs.getString("plan_digest"), json.read(rs.getString("requirements"), REQUIREMENTS), rs.getString("requirements_digest"),
        rs.getString("policy_release_id"), rs.getString("configuration_digest"), rs.getString("flowable_definition_id"), version,
        rs.getString("flowable_process_instance_id"), rs.getString("business_key"), ApprovalStatus.valueOf(rs.getString("status_projection")),
        rs.getString("requester_id"), Jdbc.instant(rs, "deadline_at"), Jdbc.instant(rs, "created_at"), Jdbc.instant(rs, "completed_at"),
        rs.getString("resolution_reason"), rs.getString("approval_evidence_artifact_id"), Jdbc.instant(rs, "evidence_expires_at"),
        rs.getLong("revision"));
  }

  private final RowMapper<ApprovalCase> mapper = this::mapRow;

  private final RowMapper<ApprovalAction> actionMapper = (rs, i) -> new ApprovalAction(
      rs.getString("id"), rs.getString("approval_case_id"), rs.getString("requirement_id"), rs.getString("flowable_task_id"),
      json.readMap(rs.getString("actor_ref")), rs.getString("actor_key"), ApprovalVerdict.valueOf(rs.getString("action")), rs.getString("comment"),
      rs.getString("idempotency_key"), rs.getString("payload_digest"), json.readMap(rs.getString("authorization_evidence")),
      Jdbc.instant(rs, "created_at"));

  // ---- cases ----

  public void insert(ApprovalCase c) {
    jdbc.sql("""
        INSERT INTO approval_case (id, request_id, stage, plan_id, opening_evaluation_id, round_number, target_digest, manifest_digest, plan_digest,
          requirements, requirements_digest, policy_release_id, configuration_digest, business_key, status_projection, requester_id, deadline_at,
          created_at, revision)
        VALUES (:id, :request, :stage, :plan, :evaluation, :round, :target, :manifest, :planDigest, cast(:requirements as jsonb), :requirementsDigest,
          :release, :configuration, :businessKey, :status, :requester, :deadline, :now, 0)
        """)
        .param("id", c.id()).param("request", c.requestId()).param("stage", c.stageName()).param("plan", c.planId())
        .param("evaluation", c.openingEvaluationId()).param("round", c.roundNumber()).param("target", c.targetDigest())
        .param("manifest", c.manifestDigest()).param("planDigest", c.planDigest()).param("requirements", json.write(c.requirements()))
        .param("requirementsDigest", c.requirementsDigest()).param("release", c.policyReleaseId() == null ? "" : c.policyReleaseId())
        .param("configuration", c.configurationDigest()).param("businessKey", c.businessKey()).param("status", c.status().name())
        .param("requester", c.requesterId()).param("deadline", Jdbc.ts(c.deadlineAt())).param("now", Jdbc.ts(c.createdAt()))
        .update();
  }

  /** Correlates the case with the process instance started for it (same transaction as the start). */
  public void bindProcess(String id, String processInstanceId, String definitionId, int definitionVersion) {
    jdbc.sql("""
        UPDATE approval_case SET flowable_process_instance_id = :p, flowable_definition_id = :d, flowable_definition_version = :v WHERE id = :id
        """)
        .param("p", processInstanceId).param("d", definitionId).param("v", definitionVersion).param("id", id).update();
  }

  public Optional<ApprovalCase> findById(String id) {
    return jdbc.sql("SELECT * FROM approval_case WHERE id = :id").param("id", id).query(mapper).optional();
  }

  /** Row lock that serialises votes, the deadline and a cancellation on one case; must run inside a transaction. */
  public Optional<ApprovalCase> lockById(String id) {
    return jdbc.sql("SELECT * FROM approval_case WHERE id = :id FOR UPDATE").param("id", id).query(mapper).optional();
  }

  public List<ApprovalCase> list(ApprovalStatus status, String teamId, int limit) {
    return jdbc.sql("""
        SELECT a.* FROM approval_case a JOIN governance_request r ON r.id = a.request_id
        WHERE (cast(:status as text) IS NULL OR a.status_projection = :status) AND (cast(:team as text) IS NULL OR r.team_id = :team)
        ORDER BY a.created_at DESC LIMIT :limit
        """)
        .param("status", status == null ? null : status.name()).param("team", teamId).param("limit", limit).query(mapper).list();
  }

  public List<ApprovalCase> findByRequest(String requestId) {
    return jdbc.sql("SELECT * FROM approval_case WHERE request_id = :r ORDER BY created_at, round_number").param("r", requestId).query(mapper).list();
  }

  public List<ApprovalCase> findPendingByRequest(String requestId) {
    return jdbc.sql("SELECT * FROM approval_case WHERE request_id = :r AND status_projection = 'PENDING'").param("r", requestId).query(mapper).list();
  }

  /** Approved cases of one request and stage on one exact target: the evidence a later evaluation may use. */
  public List<ApprovalCase> findApprovedForTarget(String requestId, GovernanceStage stage, String targetDigest) {
    return jdbc.sql("""
        SELECT * FROM approval_case
        WHERE request_id = :r AND stage = :stage AND target_digest = :target AND status_projection = 'APPROVED'
          AND approval_evidence_artifact_id IS NOT NULL
        ORDER BY round_number
        """)
        .param("r", requestId).param("stage", stage == GovernanceStage.REQUEST ? ApprovalCase.STAGE_MANIFEST : ApprovalCase.STAGE_PLAN)
        .param("target", targetDigest).query(mapper).list();
  }

  /** Pending cases no process instance owns (opened before the workflow engine did): adopted at startup. */
  public List<ApprovalCase> findPendingWithoutProcess(int limit) {
    return jdbc.sql("""
        SELECT * FROM approval_case WHERE status_projection = 'PENDING' AND flowable_process_instance_id IS NULL ORDER BY created_at LIMIT :l
        """).param("l", limit).query(mapper).list();
  }

  public int nextRound(String requestId, GovernanceStage stage) {
    return jdbc.sql("SELECT coalesce(max(round_number), 0) + 1 FROM approval_case WHERE request_id = :r AND stage = :stage")
        .param("r", requestId).param("stage", stage == GovernanceStage.REQUEST ? ApprovalCase.STAGE_MANIFEST : ApprovalCase.STAGE_PLAN)
        .query(Integer.class).single();
  }

  /** Projects a workflow outcome onto the case. Optimistic on the revision; the caller holds the row lock. */
  public boolean resolve(String id, long expectedRevision, ApprovalStatus status, String reason, Instant now) {
    return jdbc.sql("""
        UPDATE approval_case SET status_projection = :s, completed_at = :now, resolution_reason = :reason, revision = revision + 1
        WHERE id = :id AND revision = :v AND status_projection = 'PENDING'
        """)
        .param("s", status.name()).param("now", Jdbc.ts(now)).param("reason", reason).param("id", id).param("v", expectedRevision).update() == 1;
  }

  public void attachEvidence(String id, String artifactId, Instant expiresAt) {
    jdbc.sql("UPDATE approval_case SET approval_evidence_artifact_id = :a, evidence_expires_at = :e, revision = revision + 1 WHERE id = :id")
        .param("a", artifactId).param("e", Jdbc.ts(expiresAt)).param("id", id).update();
  }

  public long countPending() {
    return jdbc.sql("SELECT count(*) FROM approval_case WHERE status_projection = 'PENDING'").query(Long.class).single();
  }

  // ---- votes ----

  public void insertAction(ApprovalAction a) {
    jdbc.sql("""
        INSERT INTO approval_action (id, approval_case_id, requirement_id, flowable_task_id, actor_ref, actor_key, action, comment, idempotency_key,
          payload_digest, authorization_evidence, created_at)
        VALUES (:id, :case, :requirement, :task, cast(:actor as jsonb), :key, :action, :comment, :idempotency, :digest, cast(:evidence as jsonb), :at)
        """)
        .param("id", a.id()).param("case", a.caseId()).param("requirement", a.requirementId()).param("task", a.taskId())
        .param("actor", json.write(a.actorRef())).param("key", a.actorKey()).param("action", a.action().name()).param("comment", a.comment())
        .param("idempotency", a.idempotencyKey()).param("digest", a.payloadDigest()).param("evidence", json.write(a.authorizationEvidence()))
        .param("at", Jdbc.ts(a.createdAt())).update();
  }

  /** Votes of several cases in one query, per case, in the order they were recorded. */
  public java.util.Map<String, List<ApprovalAction>> actionsByCase(java.util.Collection<String> caseIds) {
    if (caseIds.isEmpty()) return java.util.Map.of();
    return jdbc.sql("SELECT * FROM approval_action WHERE approval_case_id IN (:ids) ORDER BY created_at, id").param("ids", caseIds)
        .query(actionMapper).list().stream()
        .collect(java.util.stream.Collectors.groupingBy(ApprovalAction::caseId, java.util.LinkedHashMap::new, java.util.stream.Collectors.toList()));
  }

  public List<ApprovalAction> actions(String caseId) {
    return jdbc.sql("SELECT * FROM approval_action WHERE approval_case_id = :c ORDER BY created_at, id").param("c", caseId).query(actionMapper).list();
  }

  // ---- approval configuration: default approver groups, quorum, separation of duties and deadline ----

  private ApprovalConfiguration mapConfig(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
    return ApprovalConfiguration.fromContent(
      rs.getString("id"), rs.getLong("version"), json.readMap(rs.getString("content")), VersionStatus.valueOf(rs.getString("status")),
      rs.getString("created_by"), Jdbc.instant(rs, "created_at"), Jdbc.instant(rs, "activated_at"));
  }

  private final RowMapper<ApprovalConfiguration> configMapper = this::mapConfig;

  public Optional<ApprovalConfiguration> findActiveConfiguration() {
    return jdbc.sql("SELECT * FROM approval_configuration WHERE status = 'ACTIVE'").query(configMapper).optional();
  }

  public List<ApprovalConfiguration> listConfigurations() {
    return jdbc.sql("SELECT * FROM approval_configuration ORDER BY version DESC").query(configMapper).list();
  }

  public ApprovalConfiguration insertConfiguration(String id, Map<String, Object> content, String by, Instant now) {
    jdbc.sql("INSERT INTO approval_configuration (id, content, status, created_by, created_at) VALUES (:id, cast(:c as jsonb), 'DRAFT', :by, :now)")
        .param("id", id).param("c", json.write(content)).param("by", by).param("now", Jdbc.ts(now)).update();
    return jdbc.sql("SELECT * FROM approval_configuration WHERE id = :id").param("id", id).query(configMapper).single();
  }

  public void activateConfiguration(String id, Instant now) {
    jdbc.sql("UPDATE approval_configuration SET status = 'RETIRED' WHERE status = 'ACTIVE' AND id <> :id").param("id", id).update();
    int n = jdbc.sql("UPDATE approval_configuration SET status = 'ACTIVE', activated_at = :now WHERE id = :id").param("now", Jdbc.ts(now)).param("id", id).update();
    if (n != 1) throw new IllegalArgumentException("Unknown approval configuration " + id);
  }
}
