package com.itland.governance.application.exceptions;

import com.itland.governance.domain.exception.PolicyException;
import com.itland.governance.infrastructure.persistence.PolicyExceptionRepository;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

/** Selects the ordinary exceptions Governance (never the client) hands to OPA for one evaluation. */
@Component
public class ExceptionResolver {

  private final PolicyExceptionRepository repository;

  public ExceptionResolver(PolicyExceptionRepository repository) {
    this.repository = repository;
  }

  /** Active exceptions of the team, for the caller or the whole team, for the policies detection reported. */
  public List<PolicyException> candidates(String principalId, String teamId, Collection<String> policyIds, Instant now) {
    return repository.findCandidates(teamId, principalId, policyIds, now).stream().filter(e -> e.activeAt(now)).toList();
  }
}
