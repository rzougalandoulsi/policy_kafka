package com.itland.governance.application.evaluation;

import com.itland.governance.application.exceptions.ExceptionResolver;
import com.itland.governance.domain.decision.EvaluationEvidence;
import com.itland.governance.domain.exception.PolicyException;
import com.itland.governance.domain.exception.ResourceExemption;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.infrastructure.opa.OpaDocuments;
import com.itland.governance.infrastructure.persistence.ResourceExemptionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Selects the grants for the final OPA pass from what the detection pass reported: ordinary exceptions of the policies
 * whose findings accept one, and, in one bulk lookup, the resource exemption rules that name a finding which accepts a
 * legacy grant. A team may hold thousands of exemptions; only the ones a finding could use are read and sent.
 *
 * <p>Selection is an optimisation, never the decision: OPA checks the scope, the lifetime, the validity, the operation
 * and the comparison strategy of every grant. Nothing is dropped for size: every relevant finding is looked up.
 */
@Component
public class ExemptionResolver {

  private static final Logger log = LoggerFactory.getLogger(ExemptionResolver.class);

  private final ExceptionResolver exceptions;
  private final ResourceExemptionRepository exemptions;

  public ExemptionResolver(ExceptionResolver exceptions, ResourceExemptionRepository exemptions) {
    this.exceptions = exceptions;
    this.exemptions = exemptions;
  }

  /** The grants of one final input, with what Governance needs to check the result against them and to record them. */
  public record Selection(List<Map<String, Object>> exceptions, List<Map<String, Object>> resourceExemptions,
                          List<DecisionAggregator.SuppliedGrant> supplied, List<Map<String, Object>> versions) {
    public static Selection none() {
      return new Selection(List.of(), List.of(), List.of(), List.of());
    }
  }

  public Selection select(ManifestRequest request, List<OpaDocuments.Finding> findings, Instant now) {
    return select(request, findings, null, now);
  }

  /**
   * As above and, at the plan stage, the rules of every resource lifetime the plan updates or deletes: the final pass
   * needs them to propose what the confirmed execution would change about them (a bound to tighten, a rule that is
   * remediated, an exemption that ends with its resource), even where no finding names them any more.
   */
  public Selection select(ManifestRequest request, List<OpaDocuments.Finding> findings, com.itland.governance.domain.request.ProposedPlan plan, Instant now) {
    Set<String> exemptablePolicies = new TreeSet<>();
    Set<ResourceExemptionRepository.LookupKey> keys = new LinkedHashSet<>();
    for (OpaDocuments.Finding f : findings) {
      if (!"DENY".equals(f.effect())) continue;
      if (f.grantKindsAccepted().contains(EvaluationEvidence.PRINCIPAL_EXCEPTION)) exemptablePolicies.add(f.policyId());
      if (f.grantKindsAccepted().contains(EvaluationEvidence.RESOURCE_LEGACY) && f.resourceType() != null && f.resourceKey() != null && f.propertyPath() != null) {
        keys.add(new ResourceExemptionRepository.LookupKey(f.resourceType(), f.resourceKey(), f.incarnationId(), f.policyId(), f.policySemanticsVersion(),
            f.constraintKey(), f.propertyPath()));
      }
    }
    List<Map<String, Object>> exceptionGrants = new ArrayList<>();
    List<Map<String, Object>> exemptionGrants = new ArrayList<>();
    List<DecisionAggregator.SuppliedGrant> supplied = new ArrayList<>();
    List<Map<String, Object>> versions = new ArrayList<>();
    for (PolicyException e : exceptions.candidates(request.principalId(), request.teamId(), exemptablePolicies, now)) {
      ExceptionGrantMapper.toGrant(e).ifPresentOrElse(grant -> {
        exceptionGrants.add(grant);
        supplied.add(new DecisionAggregator.SuppliedGrant(EvaluationEvidence.PRINCIPAL_EXCEPTION, e.id(), e.revision()));
        versions.add(version(EvaluationEvidence.PRINCIPAL_EXCEPTION, e.id(), e.revision(), e.expiresAt()));
      }, () -> log.warn("Exception {} has no selector OPA can evaluate; it was not handed to OPA", e.id()));
    }
    Map<String, ResourceExemption.Candidate> rules = new java.util.TreeMap<>();
    exemptions.findCandidates(request.teamId(), List.copyOf(keys), now).forEach(c -> rules.put(c.rule().id(), c));
    if (plan != null) {
      Set<ResourceExemptionRepository.ResourceRef> touched = new LinkedHashSet<>();
      for (com.itland.governance.domain.request.ProposedPlan.PlannedActionView a : plan.actions()) {
        String operation = a.effectiveOperation();
        if (a.incarnationId() == null || !("UPDATE".equals(operation) || "DELETE".equals(operation))) continue;
        touched.add(new ResourceExemptionRepository.ResourceRef(a.effectiveResourceType(), a.effectiveResourceKey(request.environment()), a.incarnationId()));
      }
      exemptions.findByResources(request.teamId(), List.copyOf(touched), now).forEach(c -> rules.putIfAbsent(c.rule().id(), c));
    }
    for (ResourceExemption.Candidate c : rules.values()) {
      exemptionGrants.add(ExceptionGrantMapper.toGrant(c));
      supplied.add(new DecisionAggregator.SuppliedGrant(EvaluationEvidence.RESOURCE_LEGACY, c.rule().id(), c.rule().revision()));
      Map<String, Object> version = version(EvaluationEvidence.RESOURCE_LEGACY, c.rule().id(), c.rule().revision(), c.rule().expiresAt());
      version.put("parentId", c.exemption().id());
      version.put("parentRevision", c.exemption().revision());
      versions.add(version);
    }
    return new Selection(exceptionGrants, exemptionGrants, supplied, versions);
  }

  private static Map<String, Object> version(String kind, String id, long revision, Instant expiresAt) {
    Map<String, Object> version = new LinkedHashMap<>();
    version.put("kind", kind);
    version.put("id", id);
    version.put("revision", revision);
    version.put("expiresAt", expiresAt == null ? null : expiresAt.toString());
    return version;
  }
}
