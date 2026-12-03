package com.itland.governance.domain.decision;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * What one evaluation attempt read and what OPA answered, kept so a decision can be explained later: the base context
 * both passes shared, the final input with the selected grants, both raw results, the bundle revisions each pass ran
 * on, the configuration revisions that were read and every finding with what the final pass did with it.
 */
public record EvaluationEvidence(
    Instant evaluationTime,
    /** COMPLETED or FAILED. */
    String state,
    String errorCode,
    String baseContextJson,
    String baseContextDigest,
    String finalInputJson,
    String detectionJson,
    String finalJson,
    Map<String, String> detectorRevisions,
    Map<String, String> finalRevisions,
    String detectorDecisionId,
    String finalDecisionId,
    Map<String, Object> configurationRevisions,
    /** Grants handed to the final pass: kind, id, revision and validity. */
    List<Map<String, Object>> grantVersions,
    List<Finding> findings,
    /** Outstanding approval requirements as OPA returned them (JSON array). */
    String requirementsJson,
    String requirementsDigest,
    /** Approval cases whose evidence was handed to the final pass. */
    List<String> approvalEvidenceRefs) {

  public EvaluationEvidence {
    approvalEvidenceRefs = approvalEvidenceRefs == null ? List.of() : List.copyOf(approvalEvidenceRefs);
  }

  public static final String COMPLETED = "COMPLETED";
  public static final String FAILED = "FAILED";

  public static final String BLOCKING = "BLOCKING";
  public static final String EXEMPTED = "EXEMPTED";
  public static final String APPROVAL_PENDING = "APPROVAL_PENDING";
  public static final String APPROVAL_SATISFIED = "APPROVAL_SATISFIED";
  public static final String WARNING = "WARNING";
  public static final String SHADOW = "SHADOW";
  public static final String DEFERRED = "DEFERRED";

  public static final String PRINCIPAL_EXCEPTION = "PRINCIPAL_EXCEPTION";
  public static final String RESOURCE_LEGACY = "RESOURCE_LEGACY";

  /** One finding with its disposition and, when exempted, the single grant that applied. */
  public record Finding(String findingKey, String policyId, String policySemanticsVersion, String constraintKey, String subjectKind,
                        String subjectKey, String resourceType, String resourceKey, String incarnationId, String propertyPath,
                        String operation, String actionId, String effect, String disposition, String grantKind, String grantId,
                        Long grantRevision, String approvalCaseId, String messageCode, String message, Map<String, Object> details) {}
}
