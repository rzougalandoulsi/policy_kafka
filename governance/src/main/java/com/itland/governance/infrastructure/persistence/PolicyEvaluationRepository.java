package com.itland.governance.infrastructure.persistence;

import com.itland.governance.application.evaluation.OpaInputAssembler;
import com.itland.governance.configuration.Json;
import com.itland.governance.domain.decision.DecisionType;
import com.itland.governance.domain.decision.EvaluationEvidence;
import com.itland.governance.domain.decision.GovernanceDecision;
import com.itland.governance.domain.request.RequestArtifact;
import com.itland.platform.contracts.Digests;
import org.springframework.stereotype.Repository;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Evaluation attempts and their findings. An attempt is written once, complete, in the transaction that records its
 * decision: the context and both raw OPA results go to {@code request_artifact}, the attempt to
 * {@code policy_evaluation} (same id as the decision) and one row per finding to {@code policy_finding}.
 */
@Repository
public class PolicyEvaluationRepository {

  public record FindingRow(String evaluationId, String stage, String findingKey, String policyId, String constraintKey, String subjectKind,
                           String subjectKey, String resourceType, String resourceKey, String incarnationId, String propertyPath,
                           String operation, String actionId, String effect, String disposition, String policyExceptionId,
                           String resourceExemptionRuleId, Long appliedGrantRevision, String message, Map<String, Object> details) {}

  public record EvaluationRow(String id, String requestId, String planId, String stage, int attemptNumber, String state, String outcome,
                              String policyReleaseId, String baseContextDigest, Map<String, Object> configurationRevisions,
                              List<Map<String, Object>> exceptionVersions, Map<String, Object> detectorBundleRevisions,
                              Map<String, Object> finalBundleRevisions, List<Map<String, Object>> approvalRequirements,
                              Instant evaluationTime, Instant completedAt, String errorCode, String errorDetail) {}

  private final JdbcClient jdbc;
  private final RequestArtifactRepository artifacts;
  private final Json json;

  public PolicyEvaluationRepository(JdbcClient jdbc, RequestArtifactRepository artifacts, Json json) {
    this.jdbc = jdbc;
    this.artifacts = artifacts;
    this.json = json;
  }

  /** Stores the attempt behind a decision. Does nothing for a decision without evidence. */
  public void insertFor(GovernanceDecision d) {
    EvaluationEvidence e = d.evidence();
    if (e == null) return;
    String stage = OpaInputAssembler.stageName(d.stage());
    Instant now = d.evaluatedAt();
    String context = artifact(d, RequestArtifact.Type.EVALUATION_CONTEXT, "governance.opa.input", e.baseContextJson(), now);
    String finalInput = artifact(d, RequestArtifact.Type.EVALUATION_CONTEXT, "governance.opa.input.final", e.finalInputJson(), now);
    String detection = artifact(d, RequestArtifact.Type.DETECTION_RESULT, "governance.opa.detection", e.detectionJson(), now);
    String result = artifact(d, RequestArtifact.Type.FINAL_RESULT, "governance.opa.decision", e.finalJson(), now);
    int attempt = jdbc.sql("SELECT coalesce(max(attempt_number), 0) + 1 FROM policy_evaluation WHERE request_id = :r AND stage = :s")
        .param("r", d.requestId()).param("s", stage).query(Integer.class).single();
    jdbc.sql("""
        INSERT INTO policy_evaluation (id, request_id, plan_id, stage, attempt_number, state, outcome, policy_release_id, context_artifact_id,
          base_context_digest, final_input_artifact_id, configuration_revisions, exception_versions, detector_result_artifact_id,
          final_result_artifact_id, detector_bundle_revisions, final_bundle_revisions, detector_opa_decision_id, final_opa_decision_id,
          approval_requirements, requirements_digest, approval_evidence_refs, evaluation_time, completed_at, error_code, error_detail)
        VALUES (:id, :request, :plan, :stage, :attempt, :state, :outcome, :release, :context, :digest, :finalInput, cast(:revisions as jsonb),
          cast(:grants as jsonb), :detection, :result, cast(:detectorRevisions as jsonb), cast(:finalRevisions as jsonb), :detectorDecision,
          :finalDecision, cast(:requirements as jsonb), :requirementsDigest, cast(:evidenceRefs as jsonb), :time, :completed, :errorCode, :errorDetail)
        """)
        .param("id", d.id()).param("request", d.requestId()).param("plan", d.planId()).param("stage", stage).param("attempt", attempt)
        .param("state", e.state()).param("outcome", d.type().name()).param("release", d.policyRevision() == null ? "" : d.policyRevision())
        .param("context", context).param("digest", e.baseContextDigest()).param("finalInput", finalInput)
        .param("evidenceRefs", json.write(e.approvalEvidenceRefs()))
        .param("revisions", json.write(e.configurationRevisions())).param("grants", json.write(e.grantVersions()))
        .param("detection", detection).param("result", result)
        .param("detectorRevisions", json.write(e.detectorRevisions())).param("finalRevisions", json.write(e.finalRevisions()))
        .param("detectorDecision", e.detectorDecisionId()).param("finalDecision", e.finalDecisionId())
        .param("requirements", e.requirementsJson() == null ? "[]" : e.requirementsJson()).param("requirementsDigest", e.requirementsDigest())
        .param("time", Jdbc.ts(e.evaluationTime())).param("completed", Jdbc.ts(now))
        .param("errorCode", d.type() == DecisionType.ERROR ? (e.errorCode() == null ? "EVALUATION_FAILED" : e.errorCode()) : null)
        .param("errorDetail", d.type() == DecisionType.ERROR ? shorten(d.errorMessage()) : null)
        .update();
    for (EvaluationEvidence.Finding f : e.findings()) {
      boolean exception = EvaluationEvidence.PRINCIPAL_EXCEPTION.equals(f.grantKind());
      boolean exemption = EvaluationEvidence.RESOURCE_LEGACY.equals(f.grantKind());
      jdbc.sql("""
          INSERT INTO policy_finding (evaluation_id, finding_key, policy_id, policy_semantics_version, constraint_key, subject_kind, subject_key,
            resource_type, resource_key, incarnation_id, property_path, operation, action_id, effect, disposition, policy_exception_id,
            resource_exemption_rule_id, applied_grant_revision, approval_case_id, message_code, message, details)
          VALUES (:evaluation, :key, :policy, :semantics, :constraint, :subjectKind, :subjectKey, :rtype, :rkey, :incarnation, :path, :operation,
            :action, :effect, :disposition, :exception, :exemption, :grantRevision, :approvalCase, :code, :message, cast(:details as jsonb))
          """)
          .param("evaluation", d.id()).param("key", f.findingKey()).param("policy", f.policyId()).param("semantics", f.policySemanticsVersion())
          .param("constraint", f.constraintKey()).param("subjectKind", f.subjectKind()).param("subjectKey", f.subjectKey())
          .param("rtype", f.resourceType()).param("rkey", f.resourceKey()).param("incarnation", f.incarnationId()).param("path", f.propertyPath())
          .param("operation", f.operation()).param("action", f.actionId()).param("effect", f.effect()).param("disposition", f.disposition())
          .param("exception", exception ? f.grantId() : null).param("exemption", exemption ? f.grantId() : null)
          .param("grantRevision", f.grantRevision()).param("approvalCase", f.approvalCaseId()).param("code", f.messageCode())
          .param("message", f.message()).param("details", json.write(f.details()))
          .update();
    }
  }

  private String artifact(GovernanceDecision d, RequestArtifact.Type type, String schema, String content, Instant now) {
    if (content == null) return null;
    return artifacts.insert(d.requestId(), type, schema, OpaInputAssembler.CONTRACT_VERSION, 1, Digests.sha256(content), content, now);
  }

  private static String shorten(String s) {
    return s == null || s.length() <= 2000 ? s : s.substring(0, 2000);
  }

  /** The final OPA result of an evaluation exactly as it was returned, when it is still stored. */
  public java.util.Optional<String> finalResult(String evaluationId) {
    return jdbc.sql("""
        SELECT a.payload::text FROM policy_evaluation e JOIN request_artifact a ON a.id = e.final_result_artifact_id
        WHERE e.id = :id AND a.payload IS NOT NULL
        """).param("id", evaluationId).query(String.class).optional();
  }

  public List<EvaluationRow> findByRequest(String requestId) {
    return jdbc.sql("SELECT * FROM policy_evaluation WHERE request_id = :r ORDER BY evaluation_time, id").param("r", requestId)
        .query((rs, i) -> new EvaluationRow(rs.getString("id"), rs.getString("request_id"), rs.getString("plan_id"), rs.getString("stage"),
            rs.getInt("attempt_number"), rs.getString("state"), rs.getString("outcome"), rs.getString("policy_release_id"),
            rs.getString("base_context_digest"), json.readMap(rs.getString("configuration_revisions")),
            json.readListOfMaps(rs.getString("exception_versions")), json.readMap(rs.getString("detector_bundle_revisions")),
            json.readMap(rs.getString("final_bundle_revisions")), json.readListOfMaps(rs.getString("approval_requirements")),
            Jdbc.instant(rs, "evaluation_time"), Jdbc.instant(rs, "completed_at"), rs.getString("error_code"), rs.getString("error_detail")))
        .list();
  }

  /** Findings of every evaluation of a request, newest evaluation first, in key order. */
  public List<FindingRow> findingsOfRequest(String requestId, int limit, int offset) {
    return jdbc.sql("""
        SELECT f.*, e.stage FROM policy_finding f JOIN policy_evaluation e ON e.id = f.evaluation_id
        WHERE e.request_id = :r ORDER BY e.evaluation_time DESC, e.id, f.finding_key LIMIT :limit OFFSET :offset
        """).param("r", requestId).param("limit", limit).param("offset", offset)
        .query((rs, i) -> new FindingRow(rs.getString("evaluation_id"), rs.getString("stage"), rs.getString("finding_key"), rs.getString("policy_id"),
            rs.getString("constraint_key"), rs.getString("subject_kind"), rs.getString("subject_key"), rs.getString("resource_type"),
            rs.getString("resource_key"), rs.getString("incarnation_id"), rs.getString("property_path"), rs.getString("operation"),
            rs.getString("action_id"), rs.getString("effect"), rs.getString("disposition"), rs.getString("policy_exception_id"),
            rs.getString("resource_exemption_rule_id"), Jdbc.longOrNull(rs, "applied_grant_revision"), rs.getString("message"),
            json.readMap(rs.getString("details"))))
        .list();
  }
}
