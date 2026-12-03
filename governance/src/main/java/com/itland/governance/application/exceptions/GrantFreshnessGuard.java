package com.itland.governance.application.exceptions;

import com.itland.governance.domain.decision.EvaluationEvidence;
import com.itland.governance.domain.decision.GovernanceDecision;
import com.itland.governance.infrastructure.persistence.PolicyExceptionRepository;
import com.itland.governance.infrastructure.persistence.ResourceExemptionRepository;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Optional;

/**
 * Last check before a decision turns into an authorization: every grant that lifted a finding must still be the grant
 * the evaluation used (same revision, still active, not expired). The check locks the grant rows until the calling
 * transaction commits, so a revocation either lands before it (and the decision is thrown away) or after the
 * authorization is written. A revocation cannot recall a command that already left.
 */
@Component
public class GrantFreshnessGuard {

  private final PolicyExceptionRepository exceptions;
  private final ResourceExemptionRepository exemptions;

  public GrantFreshnessGuard(PolicyExceptionRepository exceptions, ResourceExemptionRepository exemptions) {
    this.exceptions = exceptions;
    this.exemptions = exemptions;
  }

  /** The first applied grant that changed since the evaluation, described for the log; empty when all are unchanged. */
  public Optional<String> firstStale(GovernanceDecision decision, Instant now) {
    if (decision.evidence() == null) return Optional.empty();
    for (EvaluationEvidence.Finding f : decision.evidence().findings()) {
      if (!EvaluationEvidence.EXEMPTED.equals(f.disposition()) || f.grantId() == null || f.grantRevision() == null) continue;
      boolean valid = EvaluationEvidence.RESOURCE_LEGACY.equals(f.grantKind())
          ? exemptions.stillValid(f.grantId(), f.grantRevision(), now)
          : exceptions.stillValid(f.grantId(), f.grantRevision(), now);
      if (!valid) return Optional.of(f.grantKind() + " " + f.grantId() + " revision " + f.grantRevision());
    }
    return Optional.empty();
  }
}
