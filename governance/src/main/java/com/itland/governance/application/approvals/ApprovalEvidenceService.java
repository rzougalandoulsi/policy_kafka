package com.itland.governance.application.approvals;

import com.itland.governance.configuration.GovernanceProperties;
import com.itland.governance.configuration.Json;
import com.itland.governance.domain.approval.ApprovalAction;
import com.itland.governance.domain.approval.ApprovalCase;
import com.itland.governance.domain.approval.ApprovalVerdict;
import com.itland.governance.domain.decision.GovernanceStage;
import com.itland.governance.domain.request.RequestArtifact;
import com.itland.governance.infrastructure.persistence.ApprovalRepository;
import com.itland.governance.infrastructure.persistence.RequestArtifactRepository;
import com.itland.platform.contracts.Digests;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Approval evidence as the policies read it ({@code input.approvalEvidence}, contract 3.0). It is built once, when a
 * case is approved, from the recorded votes only, and stored as an immutable artifact; later evaluations of the same
 * request, stage and target get it back unchanged. Nothing here says that a requirement is satisfied: the policies
 * decide that from the approvers, their groups, the target and the expiry.
 */
@Service
public class ApprovalEvidenceService {

  public static final String SCHEMA = "governance.approval-evidence";

  /** Evidence entries for the final OPA input and the cases they come from. */
  public record Evidence(List<Map<String, Object>> entries, List<String> caseIds) {
    public static final Evidence NONE = new Evidence(List.of(), List.of());
  }

  private final ApprovalRepository approvals;
  private final RequestArtifactRepository artifacts;
  private final Json json;
  private final String issuer;
  private final java.time.Duration evidenceTtl;

  public ApprovalEvidenceService(ApprovalRepository approvals, RequestArtifactRepository artifacts, Json json, GovernanceProperties properties) {
    this.approvals = approvals;
    this.artifacts = artifacts;
    this.json = json;
    this.issuer = properties.security() == null || properties.security().issuerUri() == null ? "governance" : properties.security().issuerUri();
    this.evidenceTtl = properties.workflow().approvalEvidenceTtl();
  }

  public String issuer() {
    return issuer;
  }

  /** Stores the evidence of an approved case and attaches it. Caller's transaction; the case row is locked. */
  public String record(ApprovalCase approval, List<ApprovalAction> actions, Instant completedAt) {
    Instant expiresAt = completedAt.plus(evidenceTtl);
    List<Map<String, Object>> entries = new ArrayList<>();
    for (ApprovalCase.Requirement requirement : approval.requirements()) {
      List<Map<String, Object>> approvers = new ArrayList<>();
      for (ApprovalAction action : actions) {
        if (action.action() != ApprovalVerdict.APPROVE || !action.requirementId().equals(requirement.requirementId())) continue;
        Map<String, Object> approver = new LinkedHashMap<>();
        Object actorIssuer = action.actorRef() == null ? null : action.actorRef().get("issuer");
        approver.put("issuer", actorIssuer == null ? issuer : actorIssuer.toString());
        approver.put("subject", action.subject());
        approver.put("decidedAt", action.createdAt().toString());
        Object groups = action.authorizationEvidence() == null ? null : action.authorizationEvidence().get("groups");
        approver.put("groups", groups instanceof List<?> l ? l : List.of());
        approvers.add(approver);
      }
      if (approvers.isEmpty()) continue; // the schema asks for at least one approver; the policy would not accept an empty entry anyway
      Map<String, Object> entry = new LinkedHashMap<>();
      entry.put("approvalCaseId", approval.id());
      entry.put("requirementId", requirement.requirementId());
      entry.put("requirementVersion", requirement.requirementVersion());
      entry.put("target", requirement.target());
      entry.put("requirementsDigest", approval.requirementsDigest());
      entry.put("approvers", approvers);
      entry.put("completedAt", completedAt.toString());
      entry.put("expiresAt", expiresAt.toString());
      entries.add(entry);
    }
    String content = json.write(entries);
    String artifactId = artifacts.insert(approval.requestId(), RequestArtifact.Type.APPROVAL_EVIDENCE, SCHEMA, 1, 1, Digests.sha256(content), content, completedAt);
    approvals.attachEvidence(approval.id(), artifactId, expiresAt);
    return artifactId;
  }

  /**
   * Evidence usable for one evaluation: the approved cases of this request and stage whose target is exactly the
   * content being evaluated. A replacement plan has another digest and therefore no evidence.
   */
  public Evidence forTarget(String requestId, GovernanceStage stage, String targetDigest) {
    if (targetDigest == null) return Evidence.NONE;
    List<Map<String, Object>> entries = new ArrayList<>();
    List<String> caseIds = new ArrayList<>();
    for (ApprovalCase approved : approvals.findApprovedForTarget(requestId, stage, targetDigest)) {
      artifacts.findById(approved.evidenceArtifactId()).ifPresent(artifact -> {
        entries.addAll(json.readListOfMaps(artifact.payload()));
        caseIds.add(approved.id());
      });
    }
    return entries.isEmpty() ? Evidence.NONE : new Evidence(List.copyOf(entries), List.copyOf(caseIds));
  }
}
