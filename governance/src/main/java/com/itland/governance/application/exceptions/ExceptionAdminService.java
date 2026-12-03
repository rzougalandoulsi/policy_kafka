package com.itland.governance.application.exceptions;

import com.itland.governance.application.audit.AuditService;
import com.itland.governance.application.policy.NotFoundException;
import com.itland.governance.application.teams.TeamGovernanceService.RevisionMismatchException;
import com.itland.governance.domain.exception.ExceptionScope;
import com.itland.governance.domain.exception.PolicyException;
import com.itland.governance.infrastructure.persistence.PolicyExceptionRepository;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Administration of ordinary exceptions. A grant names one policy (optionally one constraint of it), one subject (a
 * principal, or the whole team) and an explicit scope; it always expires. Selectors are ANY, EXACT or PREFIX: a wider
 * glob is refused, because Java and Rego would have to agree on its meaning.
 */
@Service
public class ExceptionAdminService {

  private static final Pattern POLICY_ID = Pattern.compile("^[A-Z][A-Z0-9_]{2,63}$");
  private static final Pattern CONSTRAINT_KEY = Pattern.compile("^(\\*|[A-Z][A-Z0-9_]{1,63})$");
  private static final Set<String> STAGES = Set.of("MANIFEST", "ACTION_PLAN");
  private static final Set<String> OPERATIONS = Set.of("CREATE", "UPDATE", "DELETE");
  private static final Duration MAX_TTL = Duration.ofDays(365);

  private final PolicyExceptionRepository repository;
  private final AuditService audit;
  private final Clock clock;

  public ExceptionAdminService(PolicyExceptionRepository repository, AuditService audit, Clock clock) {
    this.repository = repository;
    this.audit = audit;
    this.clock = clock;
  }

  /**
   * @param resourcePattern {@code *}, a literal resource name, or a prefix ending with {@code *}
   * @param actionTypes     action types of the earlier model; folded into {@code operations}
   */
  public record CreateCommand(String policyId, String principalId, String teamId, String environment, String resourcePattern,
                              List<String> actionTypes, Instant expiresAt, String reason, String constraintKey, String resourceType,
                              List<String> repositories, List<String> stages, List<String> operations, Instant validFrom) {}

  public PolicyException create(CreateCommand c, String actor) {
    Instant now = clock.instant();
    if (c.policyId() == null || !POLICY_ID.matcher(c.policyId()).matches()) throw new IllegalArgumentException("policyId must match " + POLICY_ID);
    if (c.teamId() == null || c.teamId().isBlank()) throw new IllegalArgumentException("teamId is required");
    if (c.reason() == null || c.reason().isBlank()) throw new IllegalArgumentException("reason is required");
    Instant validFrom = c.validFrom() == null ? now : c.validFrom();
    if (c.expiresAt() == null || !c.expiresAt().isAfter(now) || !c.expiresAt().isAfter(validFrom)) {
      throw new IllegalArgumentException("expiresAt must be in the future and after validFrom");
    }
    if (c.expiresAt().isAfter(now.plus(MAX_TTL))) throw new IllegalArgumentException("expiresAt may be at most " + MAX_TTL.toDays() + " days ahead");
    String constraint = c.constraintKey() == null || c.constraintKey().isBlank() ? "*" : c.constraintKey();
    if (!CONSTRAINT_KEY.matcher(constraint).matches()) throw new IllegalArgumentException("constraintKey must be * or a constraint key of the policy");
    String env = c.environment() == null || c.environment().isBlank() ? "*" : c.environment();
    String pattern = c.resourcePattern() == null || c.resourcePattern().isBlank() ? "*" : c.resourcePattern();
    Map<String, Object> selector = ExceptionScope.selector(pattern).orElseThrow(() -> new IllegalArgumentException(
        "resourcePattern must be *, a literal resource name or a prefix ending with * (got '" + pattern + "')"));
    List<String> stages = c.stages() == null ? List.of() : c.stages();
    if (!STAGES.containsAll(stages)) throw new IllegalArgumentException("stages must be among " + STAGES);
    List<String> operations = new java.util.ArrayList<>(ExceptionScope.operations(c.actionTypes()));
    for (String o : c.operations() == null ? List.<String>of() : c.operations()) if (!operations.contains(o)) operations.add(o);
    if (!OPERATIONS.containsAll(operations)) throw new IllegalArgumentException("operations must be among " + OPERATIONS + " (action types end with _CREATE, _ASSIGN, _UPDATE, _DELETE or _REVOKE)");
    String principal = c.principalId() == null || c.principalId().isBlank() ? null : c.principalId();
    Map<String, Object> scope = ExceptionScope.of(env, selector, c.resourceType(), c.repositories(), stages, operations);

    PolicyException e = new PolicyException("exc-" + UUID.randomUUID(), c.policyId(), principal, c.teamId(), env, pattern,
        c.actionTypes() == null ? List.of() : c.actionTypes(), c.reason(), c.expiresAt(), actor, now, null, null, null,
        "1", constraint, principal == null ? "TEAM" : "PRINCIPAL", principal == null ? Map.of("teamId", c.teamId()) : Map.of("subject", principal),
        scope, validFrom, PolicyException.ACTIVE, 1, null);
    repository.insert(e);
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("policyId", e.policyId());
    details.put("constraintKey", e.constraintKey());
    details.put("teamId", e.teamId());
    details.put("subjectType", e.subjectType());
    details.put("subject", e.subject());
    details.put("scope", e.scope());
    details.put("validFrom", e.validFrom().toString());
    details.put("expiresAt", e.expiresAt().toString());
    details.put("reason", e.reason());
    audit.record(actor, "EXCEPTION_CREATED", "policy_exception", e.id(), details);
    return e;
  }

  /** Revokes the grant. Idempotent; with an expected revision the stored one must match (412 otherwise). */
  public PolicyException revoke(String id, Long expectedRevision, String reason, String actor) {
    PolicyException existing = get(id);
    if (existing.revokedAt() != null) return existing;
    if (expectedRevision != null && expectedRevision != existing.revision()) {
      throw new RevisionMismatchException("Exception " + id, expectedRevision, existing.revision());
    }
    if (!repository.revoke(id, actor, reason, clock.instant())) return get(id);
    audit.record(actor, "EXCEPTION_REVOKED", "policy_exception", id, Map.of("reason", reason == null ? "" : reason, "revision", existing.revision() + 1));
    return get(id);
  }

  public PolicyException get(String id) {
    return repository.findById(id).orElseThrow(() -> new NotFoundException("Exception " + id + " not found"));
  }

  public List<PolicyException> list(String teamId, String policyId, String status, boolean includeInactive) {
    return repository.list(teamId, policyId, status, includeInactive || status != null, clock.instant());
  }
}
