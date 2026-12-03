package com.itland.governance.domain.approval;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.itland.governance.domain.decision.GovernanceStage;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * One approval round: the exact target (manifest digest, or plan digest) and the exact requirements the opening
 * evaluation returned. Neither changes afterwards; a different target or requirement set is another case.
 */
public record ApprovalCase(
    String id,
    String requestId,
    GovernanceStage stage,
    String planId,
    /** Decision (evaluation attempt) that required the approval. */
    String openingEvaluationId,
    int roundNumber,
    String targetDigest,
    String manifestDigest,
    String planDigest,
    List<Requirement> requirements,
    String requirementsDigest,
    String policyReleaseId,
    String configurationDigest,
    String definitionId,
    Integer definitionVersion,
    String processInstanceId,
    String businessKey,
    ApprovalStatus status,
    String requesterId,
    Instant deadlineAt,
    Instant createdAt,
    Instant completedAt,
    String resolutionReason,
    String evidenceArtifactId,
    Instant evidenceExpiresAt,
    long revision) {

  public static final String STAGE_MANIFEST = "MANIFEST";
  public static final String STAGE_PLAN = "ACTION_PLAN";

  /** An approval requirement as the policies return it (contracts/opa/v3/decision.schema.json). */
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Requirement(String requirementId, int requirementVersion, List<String> eligibleGroups, int quorum, boolean requesterMayApprove,
                            int expiresAfterSeconds, Map<String, Object> target, List<String> findingKeys, String message) {
    public Requirement {
      eligibleGroups = eligibleGroups == null ? List.of() : List.copyOf(eligibleGroups);
      findingKeys = findingKeys == null ? List.of() : List.copyOf(findingKeys);
    }
  }

  public String stageName() {
    return stage == GovernanceStage.REQUEST ? STAGE_MANIFEST : STAGE_PLAN;
  }

  public static GovernanceStage stageOf(String name) {
    return STAGE_MANIFEST.equals(name) ? GovernanceStage.REQUEST : GovernanceStage.ACTION_PLAN;
  }

  public Requirement requirement(String requirementId) {
    return requirements.stream().filter(r -> r.requirementId().equals(requirementId)).findFirst().orElse(null);
  }
}
