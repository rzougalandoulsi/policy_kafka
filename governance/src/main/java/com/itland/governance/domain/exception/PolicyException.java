package com.itland.governance.domain.exception;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * An ordinary exception: an explicit, expiring permission for one subject (a principal or a team) to deviate from one
 * policy inside a scope. Never a blanket whitelist, and never a way around an approval. Clients cannot supply one.
 *
 * <p>{@code principalId}, {@code environment}, {@code resourcePattern} and {@code actionTypes} are the fields the API
 * has always shown; {@code subject} and {@code scope} are what OPA evaluates.
 */
public record PolicyException(
    String id,
    String policyId,
    String principalId,      // null = the whole team
    String teamId,
    String environment,      // "*" = any
    String resourcePattern,  // "*", a literal name or a prefix ending with "*"
    List<String> actionTypes, // empty = any
    String reason,
    Instant expiresAt,
    String createdBy,
    Instant createdAt,
    String revokedBy,
    Instant revokedAt,
    String revokeReason,
    String policySemanticsVersion,
    /** Constraint of the policy the grant covers; {@code *} covers every constraint of the policy. */
    String constraintKey,
    /** PRINCIPAL or TEAM. */
    String subjectType,
    Map<String, Object> subject,
    Map<String, Object> scope,
    Instant validFrom,
    /** PENDING (not activated, see {@code reviewNote}), ACTIVE or REVOKED. An expired grant stays ACTIVE and applies to nothing. */
    String status,
    long revision,
    String reviewNote) {

  public static final String PENDING = "PENDING";
  public static final String ACTIVE = "ACTIVE";
  public static final String REVOKED = "REVOKED";

  /** The earlier shape: subject and scope are derived from the principal, the environment and the pattern. */
  public PolicyException(String id, String policyId, String principalId, String teamId, String environment, String resourcePattern,
                         List<String> actionTypes, String reason, Instant expiresAt, String createdBy, Instant createdAt,
                         String revokedBy, Instant revokedAt, String revokeReason) {
    this(id, policyId, principalId, teamId, environment, resourcePattern, actionTypes, reason, expiresAt, createdBy, createdAt, revokedBy, revokedAt,
        revokeReason, "1", "*", principalId == null ? "TEAM" : "PRINCIPAL",
        principalId == null ? Map.of("teamId", teamId) : Map.of("subject", principalId),
        ExceptionScope.of(environment, ExceptionScope.selector(resourcePattern).orElse(Map.of("type", "UNSUPPORTED_GLOB", "value", String.valueOf(resourcePattern))),
            null, List.of(), List.of(), ExceptionScope.operations(actionTypes)),
        createdAt, revokedAt != null ? REVOKED : ExceptionScope.selector(resourcePattern).isPresent() ? ACTIVE : PENDING, 1, null);
  }

  public boolean activeAt(Instant now) {
    return ACTIVE.equals(status) && revokedAt == null && !validFrom.isAfter(now) && expiresAt.isAfter(now);
  }

  /** What the API reports: an ACTIVE grant past its expiry is EXPIRED, without any job having to touch the row. */
  public String effectiveStatus(Instant now) {
    return ACTIVE.equals(status) && !expiresAt.isAfter(now) ? "EXPIRED" : status;
  }
}
