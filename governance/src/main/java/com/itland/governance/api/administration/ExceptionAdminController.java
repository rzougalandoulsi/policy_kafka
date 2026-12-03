package com.itland.governance.api.administration;

import com.itland.governance.api.Callers;
import com.itland.governance.application.exceptions.ExceptionAdminService;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.exception.PolicyException;
import com.itland.governance.infrastructure.security.TeamAuthorization;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/api/v1/admin/exceptions")
@Tag(name = "Administration: ordinary exceptions", description = "Expiring, scoped permissions to deviate from one policy; the revision is returned as ETag")
public class ExceptionAdminController {

  public record CreateBody(@NotBlank String policyId, String principalId, @NotBlank String teamId, String environment, String resourcePattern,
                           List<String> actionTypes, @NotNull Instant expiresAt, @NotBlank String reason, String constraintKey, String resourceType,
                           List<String> repositories, List<String> stages, List<String> operations, Instant validFrom) {}

  public record RevokeBody(String reason, Long expectedRevision) {}

  private final ExceptionAdminService service;
  private final TeamAuthorization authorization;
  private final Callers callers;
  private final Blocking blocking;

  public ExceptionAdminController(ExceptionAdminService service, TeamAuthorization authorization, Callers callers, Blocking blocking) {
    this.service = service;
    this.authorization = authorization;
    this.callers = callers;
    this.blocking = blocking;
  }

  @GetMapping
  @Operation(summary = "List exceptions", description = "Active and unexpired ones by default; filter with teamId, policyId and status (PENDING, ACTIVE, REVOKED).")
  public Mono<List<PolicyException>> list(Authentication auth, @RequestParam(required = false) String teamId,
                                          @RequestParam(required = false) String policyId, @RequestParam(required = false) String status,
                                          @RequestParam(defaultValue = "false") boolean includeInactive) {
    authorization.requireAuditor(callers.of(auth));
    return blocking.call(() -> service.list(teamId, policyId, status, includeInactive));
  }

  @GetMapping("/{id}")
  public Mono<ResponseEntity<PolicyException>> get(Authentication auth, @PathVariable String id) {
    authorization.requireAuditor(callers.of(auth));
    return blocking.call(() -> service.get(id)).map(ExceptionAdminController::withRevision);
  }

  @PostMapping
  @Operation(summary = "Create an exception (admin only; clients can never supply their own)",
      description = "resourcePattern is *, a literal resource name or a prefix ending with *; any other glob is refused.")
  public Mono<ResponseEntity<PolicyException>> create(Authentication auth, @RequestBody CreateBody b) {
    var c = callers.of(auth);
    authorization.requireAdmin(c);
    return blocking.inTransaction(() -> service.create(new ExceptionAdminService.CreateCommand(b.policyId(), b.principalId(), b.teamId(),
        b.environment(), b.resourcePattern(), b.actionTypes(), b.expiresAt(), b.reason(), b.constraintKey(), b.resourceType(), b.repositories(),
        b.stages(), b.operations(), b.validFrom()), c.principalId())).map(ExceptionAdminController::withRevision);
  }

  @PostMapping("/{id}/revoke")
  @Operation(summary = "Revoke an exception with a reason", description = "The expected revision comes in If-Match or in the body; 412 when it is stale. Idempotent.")
  public Mono<ResponseEntity<PolicyException>> revoke(Authentication auth, @PathVariable String id,
                                                      @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                                      @RequestBody(required = false) RevokeBody b) {
    var c = callers.of(auth);
    authorization.requireAdmin(c);
    Long expected = ifMatch != null ? TeamGovernanceAdminController.revision(ifMatch) : b == null ? null : b.expectedRevision();
    return blocking.inTransaction(() -> service.revoke(id, expected, b == null ? null : b.reason(), c.principalId())).map(ExceptionAdminController::withRevision);
  }

  @DeleteMapping("/{id}")
  @Operation(summary = "Revoke an exception (idempotent; kept for the admin console, prefer POST /{id}/revoke)")
  public Mono<PolicyException> delete(Authentication auth, @PathVariable String id, @RequestParam(required = false) String reason) {
    var c = callers.of(auth);
    authorization.requireAdmin(c);
    return blocking.inTransaction(() -> service.revoke(id, null, reason, c.principalId()));
  }

  private static ResponseEntity<PolicyException> withRevision(PolicyException e) {
    return ResponseEntity.ok().eTag("\"" + e.revision() + "\"").body(e);
  }
}
