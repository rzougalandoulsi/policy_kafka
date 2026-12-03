package com.itland.governance.application.evaluation;

import com.itland.governance.domain.decision.EvaluationEvidence;
import com.itland.governance.infrastructure.opa.OpaDocuments;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Contract validation of the two OPA results. The decision itself is OPA's: this class never recomputes it. It checks
 * that the final result is coherent with the detection result and with what Governance supplied (every finding is
 * accounted for, an exemption names a grant Governance selected and a kind the finding accepts, the outcome matches
 * the lists), and gives every finding its disposition. Anything incoherent is a contract violation, which the caller
 * records as a technical error; a finding never silently disappears.
 */
public final class DecisionAggregator {

  /** The final result cannot be used: it contradicts the detection result, the supplied grants or itself. */
  public static final class ContractViolation extends RuntimeException {
    public ContractViolation(String message) {
      super(message);
    }
  }

  /** A grant Governance handed to the final pass. */
  public record SuppliedGrant(String kind, String id, long revision) {}

  private DecisionAggregator() {}

  public static List<EvaluationEvidence.Finding> validate(String stage, OpaDocuments.Detection detection, OpaDocuments.Final result,
                                                          List<SuppliedGrant> supplied) {
    Map<String, OpaDocuments.Finding> detected = new HashMap<>();
    for (OpaDocuments.Finding f : detection.findings()) {
      requireComplete(f);
      if (detected.put(f.findingKey(), f) != null) throw new ContractViolation("finding key " + f.findingKey() + " is not unique");
    }
    Map<String, String> disposition = new HashMap<>();
    for (OpaDocuments.Finding f : result.blockingFindings()) assign(disposition, detected, f.findingKey(), EvaluationEvidence.BLOCKING);
    for (OpaDocuments.Finding f : result.warnings()) assign(disposition, detected, f.findingKey(), EvaluationEvidence.WARNING);
    for (OpaDocuments.Finding f : result.shadowFindings()) assign(disposition, detected, f.findingKey(), EvaluationEvidence.SHADOW);

    Map<String, OpaDocuments.Grant> grants = new HashMap<>();
    for (OpaDocuments.Grant g : result.exemptedFindings()) {
      assign(disposition, detected, g.findingKey(), EvaluationEvidence.EXEMPTED);
      OpaDocuments.Finding f = detected.get(g.findingKey());
      if (g.grantId() == null || g.grantRevision() == null || g.grantKind() == null) throw new ContractViolation("exemption of " + g.findingKey() + " names no grant");
      if (!f.grantKindsAccepted().contains(g.grantKind())) {
        throw new ContractViolation("finding " + g.findingKey() + " does not accept a " + g.grantKind() + " grant");
      }
      if (!supplied.contains(new SuppliedGrant(g.grantKind(), g.grantId(), g.grantRevision()))) {
        throw new ContractViolation("exemption of " + g.findingKey() + " names grant " + g.grantId() + " revision " + g.grantRevision() + " that Governance did not supply");
      }
      grants.put(g.findingKey(), g);
    }

    Map<String, String> satisfiedBy = new HashMap<>();
    result.satisfiedRequirements().forEach(s -> satisfiedBy.put(s.requirementId(), s.approvalCaseId()));
    Set<String> outstanding = new HashSet<>();
    result.approvalRequirements().forEach(r -> outstanding.add(r.requirementId()));
    Map<String, String> approvalCase = new HashMap<>();
    for (OpaDocuments.Requirement r : detection.approvalRequirements()) {
      boolean pending = outstanding.contains(r.requirementId());
      boolean satisfied = satisfiedBy.containsKey(r.requirementId());
      if (pending == satisfied) throw new ContractViolation("approval requirement " + r.requirementId() + " is neither outstanding nor satisfied in the final result");
      for (String key : r.findingKeys()) {
        assign(disposition, detected, key, pending ? EvaluationEvidence.APPROVAL_PENDING : EvaluationEvidence.APPROVAL_SATISFIED);
        if (satisfied) approvalCase.put(key, satisfiedBy.get(r.requirementId()));
      }
    }
    for (OpaDocuments.Requirement r : result.approvalRequirements()) {
      if (detection.approvalRequirements().stream().noneMatch(d -> d.requirementId().equals(r.requirementId()))) {
        throw new ContractViolation("final result requires approval " + r.requirementId() + " that detection did not report");
      }
    }

    // What is left was denied by detection and neither blocks nor is exempted: only admission may defer it.
    Set<String> deferredPolicies = new HashSet<>();
    result.deferredChecks().forEach(d -> deferredPolicies.add(d.policyId()));
    for (OpaDocuments.Finding f : detection.findings()) {
      if (disposition.containsKey(f.findingKey())) continue;
      boolean deferrable = OpaInputAssembler.STAGE_MANIFEST.equals(stage) && "DENY".equals(f.effect()) && deferredPolicies.contains(f.policyId());
      if (!deferrable) throw new ContractViolation("finding " + f.findingKey() + " is missing from the final result");
      disposition.put(f.findingKey(), EvaluationEvidence.DEFERRED);
    }

    boolean complete = Boolean.TRUE.equals(result.evaluationComplete());
    String outcome = result.outcome();
    boolean blocking = !result.blockingFindings().isEmpty();
    boolean approvals = !result.approvalRequirements().isEmpty();
    boolean coherent = switch (outcome == null ? "" : outcome) {
      case "ALLOW" -> complete && !blocking && !approvals && result.missingContext().isEmpty();
      case "REQUIRE_APPROVAL" -> complete && !blocking && approvals;
      case "DENY" -> !complete || blocking;
      default -> false;
    };
    if (!coherent) {
      throw new ContractViolation("outcome " + outcome + " contradicts the final result (" + result.blockingFindings().size() + " blocking, "
          + result.approvalRequirements().size() + " approval requirements, complete=" + complete + ")");
    }

    List<EvaluationEvidence.Finding> out = new ArrayList<>();
    for (OpaDocuments.Finding f : detection.findings()) {
      OpaDocuments.Grant g = grants.get(f.findingKey());
      out.add(new EvaluationEvidence.Finding(f.findingKey(), f.policyId(), f.policySemanticsVersion(), f.constraintKey(), f.subjectKind(),
          f.subjectKey(), f.resourceType(), f.resourceKey(), f.incarnationId(), f.propertyPath(), f.operation(), f.actionId(), f.effect(),
          disposition.get(f.findingKey()), g == null ? null : g.grantKind(), g == null ? null : g.grantId(), g == null ? null : g.grantRevision(),
          approvalCase.get(f.findingKey()), f.messageCode() == null ? f.policyId() : f.messageCode(), f.message() == null ? "" : f.message(), f.details()));
    }
    return out;
  }

  private static void requireComplete(OpaDocuments.Finding f) {
    if (f.findingKey() == null || f.policyId() == null || f.policySemanticsVersion() == null || f.constraintKey() == null
        || f.effect() == null || f.subjectKind() == null || f.subjectKey() == null) {
      throw new ContractViolation("finding " + f.findingKey() + " of policy " + f.policyId() + " lacks a required field");
    }
  }

  private static void assign(Map<String, String> disposition, Map<String, OpaDocuments.Finding> detected, String key, String value) {
    if (!detected.containsKey(key)) throw new ContractViolation("final result names finding " + key + " that detection did not report");
    String earlier = disposition.put(key, value);
    if (earlier != null && !earlier.equals(value)) throw new ContractViolation("finding " + key + " is both " + earlier + " and " + value);
  }
}
