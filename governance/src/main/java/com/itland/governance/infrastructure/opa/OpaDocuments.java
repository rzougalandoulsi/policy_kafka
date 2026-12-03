package com.itland.governance.infrastructure.opa;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The two documents of {@code governance.core.evaluation} (output contract 3.0, contracts/opa/v3) and the envelope the
 * OPA Data API wraps them in. Lists are never null after parsing; a missing {@code result} stays null and is an error.
 */
public final class OpaDocuments {

  private OpaDocuments() {}

  /** One finding as the rules raised it. The key identifies it inside one evaluation. */
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Finding(String findingKey, String policyId, String policySemanticsVersion, String constraintKey, String effect,
                        List<String> grantKindsAccepted, String subjectKind, String subjectKey, String resourceType, String resourceKey,
                        String incarnationId, String propertyPath, String operation, String actionId, String enforcement,
                        String messageCode, String message, Map<String, Object> details) {
    public Finding {
      grantKindsAccepted = grantKindsAccepted == null ? List.of() : List.copyOf(grantKindsAccepted);
      details = details == null ? Map.of() : details;
      enforcement = "shadow".equals(enforcement) ? "shadow" : "enforce";
    }

    public boolean shadow() {
      return "shadow".equals(enforcement);
    }

    /** Name of the subject as exceptions select it and as the API shows it. */
    public String resourceName() {
      Object name = details.get("resourceName");
      return name == null ? subjectKey : String.valueOf(name);
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Target(String kind, String manifestDigest, String planDigest) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Requirement(String requirementId, Integer requirementVersion, List<String> eligibleGroups, Integer quorum,
                            Boolean requesterMayApprove, Integer expiresAfterSeconds, Target target, List<String> findingKeys, String message) {
    public Requirement {
      eligibleGroups = eligibleGroups == null ? List.of() : List.copyOf(eligibleGroups);
      findingKeys = findingKeys == null ? List.of() : List.copyOf(findingKeys);
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Deferred(String policyId, String reason) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Grant(String findingKey, String grantKind, String grantId, Long grantRevision) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Satisfied(String requirementId, String approvalCaseId) {}

  /** {@code governance.core.evaluation.violations}: raw findings, obligations and coverage. Never an authorization. */
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Detection(Integer contractVersion, Boolean evaluationComplete, List<String> evaluatedPolicyGroups, List<Finding> findings,
                          List<Requirement> approvalRequirements, List<String> missingContext, List<Deferred> deferredChecks) {
    public Detection {
      evaluatedPolicyGroups = evaluatedPolicyGroups == null ? List.of() : evaluatedPolicyGroups;
      findings = findings == null ? List.of() : findings;
      approvalRequirements = approvalRequirements == null ? List.of() : approvalRequirements;
      missingContext = missingContext == null ? List.of() : missingContext;
      deferredChecks = deferredChecks == null ? List.of() : deferredChecks;
    }
  }

  /** {@code governance.core.evaluation.decision}: the rules again, with grants and approval evidence applied. */
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Final(Integer contractVersion, Boolean evaluationComplete, List<String> evaluatedPolicyGroups, String outcome,
                      List<Finding> blockingFindings, List<Grant> exemptedFindings, List<Requirement> approvalRequirements,
                      List<Satisfied> satisfiedRequirements, List<Finding> warnings, List<Finding> shadowFindings,
                      List<String> missingContext, List<Deferred> deferredChecks, List<Map<String, Object>> proposedExemptionUpdates) {
    public Final {
      evaluatedPolicyGroups = evaluatedPolicyGroups == null ? List.of() : evaluatedPolicyGroups;
      blockingFindings = blockingFindings == null ? List.of() : blockingFindings;
      exemptedFindings = exemptedFindings == null ? List.of() : exemptedFindings;
      approvalRequirements = approvalRequirements == null ? List.of() : approvalRequirements;
      satisfiedRequirements = satisfiedRequirements == null ? List.of() : satisfiedRequirements;
      warnings = warnings == null ? List.of() : warnings;
      shadowFindings = shadowFindings == null ? List.of() : shadowFindings;
      missingContext = missingContext == null ? List.of() : missingContext;
      deferredChecks = deferredChecks == null ? List.of() : deferredChecks;
      proposedExemptionUpdates = proposedExemptionUpdates == null ? List.of() : proposedExemptionUpdates;
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record BundleInfo(String revision) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Provenance(String version, Map<String, BundleInfo> bundles) {}

  /** A Data API answer queried with {@code provenance=true}: the document, the bundle revisions that produced it. */
  public record Answer<T>(T result, Map<String, String> bundleRevisions, String opaDecisionId, String rawResult) {

    /** Revision OPA reports for the named bundle, or null when OPA has none loaded. */
    public String bundleRevision(String bundleName) {
      return bundleRevisions.get(bundleName);
    }
  }

  static Map<String, String> revisions(Provenance provenance) {
    Map<String, String> out = new TreeMap<>();
    if (provenance != null && provenance.bundles() != null) {
      provenance.bundles().forEach((name, info) -> {
        if (info != null && info.revision() != null) out.put(name, info.revision());
      });
    }
    return out;
  }
}
