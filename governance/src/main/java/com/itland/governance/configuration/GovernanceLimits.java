package com.itland.governance.configuration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;

/**
 * Size limits (governance.limits.*). Going past one is always an explicit refusal or an explicit technical error with
 * the measured size and the limit: nothing is ever shortened to fit, because a truncated manifest, input or finding
 * list would be decided on as if it were complete.
 */
@Component
public class GovernanceLimits {

  private final long maxManifestBytes;
  private final long maxEvaluationInputBytes;
  private final int maxFindings;

  public GovernanceLimits(@Value("${governance.limits.max-manifest-size:1MB}") DataSize maxManifest,
                          @Value("${governance.limits.max-evaluation-input-size:4MB}") DataSize maxEvaluationInput,
                          @Value("${governance.limits.max-findings:5000}") int maxFindings) {
    this.maxManifestBytes = maxManifest.toBytes();
    this.maxEvaluationInputBytes = maxEvaluationInput.toBytes();
    this.maxFindings = maxFindings;
  }

  /** Canonical JSON size of one submitted manifest. */
  public long maxManifestBytes() {
    return maxManifestBytes;
  }

  /** JSON size of the input of one OPA query (base context, or final input with the selected grants). */
  public long maxEvaluationInputBytes() {
    return maxEvaluationInputBytes;
  }

  /** Findings one detection pass may return. */
  public int maxFindings() {
    return maxFindings;
  }
}
