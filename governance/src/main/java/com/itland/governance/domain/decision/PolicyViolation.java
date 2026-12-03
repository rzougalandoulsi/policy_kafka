package com.itland.governance.domain.decision;

/**
 * One policy violation as reported by OPA. severity: HARD_DENY (never exemptable, never approvable) or DENY.
 * exempted=true means a grant (an ordinary exception or a resource exemption) applied, so the violation does not block.
 * enforcement: "enforce" (default) or "shadow"; a shadow violation is recorded as a finding and never blocks.
 */
public record PolicyViolation(
    String policyId,
    String severity,
    String message,
    String resourceType,
    String resourceName,
    boolean bypassable,
    boolean exempted,
    String exceptionId,
    String enforcement,
    /** What the final OPA pass did with the finding (BLOCKING, EXEMPTED, WARNING, SHADOW, DEFERRED); null on rows written before contract 3.0. */
    String disposition,
    /** Identity of the finding inside its evaluation (policy_finding.finding_key); null on rows written before contract 3.0. */
    String findingKey) {

  public static final String HARD_DENY = "HARD_DENY";
  public static final String DENY = "DENY";
  public static final String ENFORCE = "enforce";
  public static final String SHADOW = "shadow";

  public PolicyViolation(String policyId, String severity, String message, String resourceType, String resourceName,
                         boolean bypassable, boolean exempted, String exceptionId, String enforcement) {
    this(policyId, severity, message, resourceType, resourceName, bypassable, exempted, exceptionId, enforcement, null, null);
  }

  public PolicyViolation {
    // Rows written before contract 2.0 have no enforcement field: they were enforced.
    enforcement = SHADOW.equals(enforcement) ? SHADOW : ENFORCE;
  }

  public boolean blocking() {
    if (disposition != null) return "BLOCKING".equals(disposition);
    return !exempted && !shadow();
  }

  public boolean shadow() {
    return SHADOW.equals(enforcement);
  }

  public boolean hardDeny() {
    return HARD_DENY.equals(severity);
  }
}
