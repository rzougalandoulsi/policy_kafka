package com.itland.governance.application.evaluation;

import com.itland.governance.application.work.WorkHandler;
import com.itland.governance.domain.decision.GovernanceDecision;

import java.util.Set;

/**
 * Which technical evaluation errors are worth another attempt. An unreachable or unready policy engine is; an evaluation
 * that went past a size limit is not, because the same manifest or plan gives the same sizes every time.
 */
public final class EvaluationErrors {

  public static final String UNAVAILABLE = "POLICY_EVALUATION_UNAVAILABLE";
  static final Set<String> PERMANENT = Set.of("EVALUATION_INPUT_TOO_LARGE", "FINDINGS_LIMIT_EXCEEDED", "OPA_RESULT_TOO_LARGE");

  private EvaluationErrors() {}

  /** The error code of an ERROR decision when retrying cannot change it; null otherwise. */
  public static String permanentCode(GovernanceDecision decision) {
    String code = decision == null || decision.evidence() == null ? null : decision.evidence().errorCode();
    return code != null && PERMANENT.contains(code) ? code : null;
  }

  public static boolean permanent(String code) {
    return code != null && PERMANENT.contains(code);
  }

  /** What a work handler throws for an ERROR decision: retried, or given up at once for a size limit. */
  public static RuntimeException workFailure(GovernanceDecision decision) {
    String permanent = permanentCode(decision);
    return permanent != null
        ? new WorkHandler.PermanentWorkException(permanent, decision.errorMessage())
        : new WorkHandler.RetryableWorkException(UNAVAILABLE, decision.errorMessage());
  }

  /** Reason code of a request that ends because its evaluation could not be obtained. */
  public static String reasonCode(String code) {
    return permanent(code) ? code : UNAVAILABLE;
  }

  public static String detail(String code, String error) {
    return (permanent(code) ? "Policy evaluation refused (" + code + "): " : "Policy evaluation unavailable: ") + error;
  }
}
