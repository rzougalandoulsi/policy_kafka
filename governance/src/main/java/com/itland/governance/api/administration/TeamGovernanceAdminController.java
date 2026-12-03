package com.itland.governance.api.administration;

import com.itland.governance.api.Callers;
import com.itland.governance.application.teams.TeamGovernanceService;
import com.itland.governance.application.teams.TeamRegistrationService;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.team.TeamGovernance;
import com.itland.governance.infrastructure.security.TeamAuthorization;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Team governance configuration in the target model: profile, authorized prefixes, quota definitions and team
 * overrides. The team's revision is returned as {@code ETag}; changes send it back in {@code If-Match} and answer 412
 * when the team changed in between, so an edit is never silently overwritten.
 */
@RestController
@RequestMapping("/api/v1/admin")
@Tag(name = "Administration: team governance", description = "Profile, authorized prefixes and quota allocations per team; version-checked and audited")
public class TeamGovernanceAdminController {

  public record RegistrationBody(String teamId, String displayName, Map<String, String> metadata, List<TeamRegistrationService.PrefixSpec> prefixes,
                                 Map<String, Long> quotas, Map<String, Object> policyParameters, String reason) {}
  public record PatchBody(TeamGovernance.Status status, Map<String, Object> policyParameters, String reason) {}
  public record PrefixBody(String resourceType, String scopeKey, String prefix, String reason) {}
  public record QuotaDefinitionBody(String scopeKey, String unit, Long defaultLimit, Boolean enabled, String reason) {}
  public record QuotaOverrideBody(String scopeKey, Long limit, Instant expiresAt, String reason) {}

  private final TeamGovernanceService service;
  private final TeamRegistrationService registration;
  private final TeamAuthorization authorization;
  private final Callers callers;
  private final Blocking blocking;

  public TeamGovernanceAdminController(TeamGovernanceService service, TeamRegistrationService registration, TeamAuthorization authorization,
                                       Callers callers, Blocking blocking) {
    this.registration = registration;
    this.service = service;
    this.authorization = authorization;
    this.callers = callers;
    this.blocking = blocking;
  }

  @PostMapping("/teams")
  @Operation(summary = "Register a team: governance profile (pending), initial prefixes and quotas, and the registration sent to the Orchestrator; 202 with the request to follow")
  public Mono<ResponseEntity<TeamRegistrationService.Result>> register(Authentication auth, @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                                                       @RequestBody RegistrationBody b) {
    var c = callers.of(auth);
    authorization.requireAdmin(c);
    return blocking.inTransaction(() -> registration.register(c.principalId(), new TeamRegistrationService.Command(b.teamId(), b.displayName(), b.metadata(),
            b.prefixes(), b.quotas(), b.policyParameters(), b.reason()), key))
        .map(r -> ResponseEntity.status(r.replayed() ? 200 : 202).header("Location", "/api/v2/requests/" + r.requestId()).body(r));
  }

  @GetMapping("/teams/{teamId}/governance")
  @Operation(summary = "Governance configuration of a team: profile, prefixes, quota overrides and effective limits (ETag = revision)")
  public Mono<ResponseEntity<TeamGovernanceService.View>> get(Authentication auth, @PathVariable String teamId) {
    authorization.requireAuditor(callers.of(auth));
    return blocking.inTransaction(() -> service.get(teamId)).map(TeamGovernanceAdminController::tagged);
  }

  @PatchMapping("/teams/{teamId}/governance")
  @Operation(summary = "Change the status or the policy parameters of a team (If-Match required)")
  public Mono<ResponseEntity<TeamGovernanceService.View>> patch(Authentication auth, @PathVariable String teamId,
                                                                @RequestHeader(value = "If-Match", required = false) String ifMatch, @RequestBody PatchBody b) {
    var c = callers.of(auth);
    authorization.requireAdmin(c);
    return blocking.inTransaction(() -> service.patch(teamId, revision(ifMatch), b.status(), b.policyParameters(), b.reason(), c.principalId()))
        .map(TeamGovernanceAdminController::tagged);
  }

  @PostMapping("/teams/{teamId}/prefixes")
  @Operation(summary = "Allocate a literal prefix to a team; the answer lists other teams holding an overlapping prefix")
  public Mono<ResponseEntity<TeamGovernanceService.PrefixChange>> allocatePrefix(Authentication auth, @PathVariable String teamId,
                                                                                 @RequestHeader(value = "If-Match", required = false) String ifMatch, @RequestBody PrefixBody b) {
    var c = callers.of(auth);
    authorization.requireAdmin(c);
    return blocking.inTransaction(() -> service.allocatePrefix(teamId, revision(ifMatch), b.resourceType(), b.scopeKey(), b.prefix(), b.reason(), c.principalId()))
        .map(change -> ResponseEntity.status(201).eTag(etag(change.revision())).body(change));
  }

  @DeleteMapping("/teams/{teamId}/prefixes/{prefixId}")
  @Operation(summary = "Revoke a prefix; existing resources are not touched, later evaluations stop accepting it")
  public Mono<ResponseEntity<TeamGovernanceService.PrefixChange>> revokePrefix(Authentication auth, @PathVariable String teamId, @PathVariable String prefixId,
                                                                               @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                                                               @RequestParam(required = false) String reason) {
    var c = callers.of(auth);
    authorization.requireAdmin(c);
    return blocking.inTransaction(() -> service.revokePrefix(teamId, revision(ifMatch), prefixId, reason, c.principalId()))
        .map(change -> ResponseEntity.ok().eTag(etag(change.revision())).body(change));
  }

  @GetMapping("/quotas")
  @Operation(summary = "Global quota definitions (metric, scope, default limit, whether enforced)")
  public Mono<List<TeamGovernance.QuotaDefinition>> definitions(Authentication auth) {
    authorization.requireAuditor(callers.of(auth));
    return blocking.call(service::definitions);
  }

  @PutMapping("/quotas/{metric}")
  @Operation(summary = "Create or replace a global quota definition for a scope (If-Match with its revision when it exists)")
  public Mono<ResponseEntity<TeamGovernance.QuotaDefinition>> putDefinition(Authentication auth, @PathVariable String metric,
                                                                            @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                                                            @RequestBody QuotaDefinitionBody b) {
    var c = callers.of(auth);
    authorization.requireAdmin(c);
    if (b.defaultLimit() == null || b.enabled() == null) throw new IllegalArgumentException("defaultLimit and enabled are required");
    return blocking.inTransaction(() -> service.putDefinition(metric, b.scopeKey(), revision(ifMatch), b.unit(), b.defaultLimit(), b.enabled(), b.reason(), c.principalId()))
        .map(d -> ResponseEntity.ok().eTag(etag(d.revision())).body(d));
  }

  @PutMapping("/teams/{teamId}/quotas/{metric}")
  @Operation(summary = "Create or replace the team's allocation for a metric and scope (replacement, not an addition; If-Match required)")
  public Mono<ResponseEntity<TeamGovernanceService.OverrideChange>> putOverride(Authentication auth, @PathVariable String teamId, @PathVariable String metric,
                                                                                @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                                                                @RequestBody QuotaOverrideBody b) {
    var c = callers.of(auth);
    authorization.requireAdmin(c);
    if (b.limit() == null) throw new IllegalArgumentException("limit is required");
    return blocking.inTransaction(() -> service.putOverride(teamId, revision(ifMatch), metric, b.scopeKey(), b.limit(), b.expiresAt(), b.reason(), c.principalId()))
        .map(change -> ResponseEntity.ok().eTag(etag(change.revision())).body(change));
  }

  @DeleteMapping("/teams/{teamId}/quotas/{metric}")
  @Operation(summary = "Revoke the team's override; the global definition applies again (If-Match required)")
  public Mono<ResponseEntity<Void>> revokeOverride(Authentication auth, @PathVariable String teamId, @PathVariable String metric,
                                                   @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                                   @RequestParam(required = false) String scopeKey, @RequestParam(required = false) String reason) {
    var c = callers.of(auth);
    authorization.requireAdmin(c);
    return blocking.inTransaction(() -> service.revokeOverride(teamId, revision(ifMatch), metric, scopeKey, reason, c.principalId()))
        .map(revision -> ResponseEntity.noContent().eTag(etag(revision)).<Void>build());
  }

  private static ResponseEntity<TeamGovernanceService.View> tagged(TeamGovernanceService.View view) {
    return ResponseEntity.ok().eTag(etag(view.revision())).body(view);
  }

  static String etag(long revision) {
    return "\"" + revision + "\"";
  }

  /** {@code If-Match: "7"} (weak prefix and quotes optional). Absent header: null, each operation decides whether it is required. */
  static Long revision(String ifMatch) {
    if (ifMatch == null || ifMatch.isBlank()) return null;
    String value = ifMatch.trim();
    if (value.startsWith("W/")) value = value.substring(2);
    value = value.replace("\"", "").trim();
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("If-Match must carry the revision as returned in ETag");
    }
  }
}
