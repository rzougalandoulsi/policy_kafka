package com.itland.governance.application.evaluation;

import com.itland.governance.domain.exception.ExceptionScope;
import com.itland.governance.domain.exception.PolicyException;
import com.itland.governance.domain.exception.ResourceExemption;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Renders stored grants as the documents OPA verifies (input contract 3.0, {@code exceptions[]} and
 * {@code resourceExemptions[]}). A grant names its subject and its exact scope; OPA decides whether it applies.
 */
public final class ExceptionGrantMapper {

  private ExceptionGrantMapper() {}

  /** Empty for an exception whose selector OPA cannot evaluate: it applies to nothing. */
  public static Optional<Map<String, Object>> toGrant(PolicyException e) {
    if (!ExceptionScope.supported(e.scope())) return Optional.empty();
    Map<String, Object> grant = new LinkedHashMap<>();
    grant.put("id", e.id());
    grant.put("revision", e.revision());
    grant.put("type", "PRINCIPAL_EXCEPTION");
    grant.put("teamId", e.teamId());
    grant.put("policyId", e.policyId());
    grant.put("policySemanticsVersion", e.policySemanticsVersion());
    grant.put("constraintKey", e.constraintKey());
    grant.put("subjectType", e.subjectType());
    grant.put("subject", e.subject());
    grant.put("scope", e.scope());
    grant.put("validFrom", e.validFrom().toString());
    grant.put("expiresAt", e.expiresAt().toString());
    return Optional.of(grant);
  }

  /** One rule of a resource exemption, with the identity and lifecycle revision of its resource. */
  public static Map<String, Object> toGrant(ResourceExemption.Candidate c) {
    ResourceExemption e = c.exemption();
    ResourceExemption.Rule r = c.rule();
    Map<String, Object> grant = new LinkedHashMap<>();
    grant.put("id", r.id());
    grant.put("revision", r.revision());
    grant.put("type", "RESOURCE_LEGACY");
    grant.put("parentId", e.id());
    grant.put("parentRevision", e.revision());
    grant.put("teamId", e.teamId());
    grant.put("resourceType", e.resourceType());
    grant.put("resourceKey", e.resourceKey());
    grant.put("incarnationId", e.incarnationId());
    grant.put("policyId", r.policyId());
    grant.put("policySemanticsVersion", r.policySemanticsVersion());
    grant.put("constraintKey", r.constraintKey());
    grant.put("propertyPath", r.propertyPath());
    grant.put("comparisonStrategy", r.comparisonStrategy());
    grant.put("toleratedCondition", r.toleratedCondition());
    grant.put("status", r.status());
    grant.put("validFrom", r.validFrom().toString());
    grant.put("expiresAt", r.expiresAt() == null ? null : r.expiresAt().toString());
    return grant;
  }
}
