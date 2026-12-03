package com.itland.governance.api.administration;

import com.itland.governance.api.Callers;
import com.itland.governance.application.exceptions.ResourceExemptionAdminService;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.exception.ResourceExemption;
import com.itland.governance.infrastructure.security.TeamAuthorization;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.List;

@RestController
@RequestMapping("/api/v1/admin/resource-exemptions")
@Tag(name = "Administration: resource exemptions", description = "Accepted non-compliance of existing resources: inspection and revocation (no enrolment here)")
public class ResourceExemptionAdminController {

  public record RevokeBody(String reason, Long expectedRevision) {}

  private final ResourceExemptionAdminService service;
  private final TeamAuthorization authorization;
  private final Callers callers;
  private final Blocking blocking;

  public ResourceExemptionAdminController(ResourceExemptionAdminService service, TeamAuthorization authorization, Callers callers, Blocking blocking) {
    this.service = service;
    this.authorization = authorization;
    this.callers = callers;
    this.blocking = blocking;
  }

  @GetMapping
  @Operation(summary = "List resource exemptions with their rules", description = "Filter with teamId and status (ACTIVE, RETIRED, REVOKED).")
  public Mono<List<ResourceExemption>> list(Authentication auth, @RequestParam(required = false) String teamId, @RequestParam(required = false) String status) {
    authorization.requireAuditor(callers.of(auth));
    return blocking.call(() -> service.list(teamId, status));
  }

  @GetMapping("/{id}")
  @Operation(summary = "One exempted resource and its exempted violations")
  public Mono<ResponseEntity<ResourceExemption>> get(Authentication auth, @PathVariable String id) {
    authorization.requireAuditor(callers.of(auth));
    return blocking.call(() -> service.get(id)).map(ResourceExemptionAdminController::withRevision);
  }

  @PostMapping("/{id}/revoke")
  @Operation(summary = "Revoke a resource exemption and its active rules",
      description = "Reason required; the expected revision comes in If-Match or in the body (428 without it, 412 when stale). Idempotent once revoked.")
  public Mono<ResponseEntity<ResourceExemption>> revoke(Authentication auth, @PathVariable String id,
                                                        @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                                        @RequestBody(required = false) RevokeBody b) {
    var c = callers.of(auth);
    authorization.requireAdmin(c);
    Long expected = ifMatch != null ? TeamGovernanceAdminController.revision(ifMatch) : b == null ? null : b.expectedRevision();
    return blocking.inTransaction(() -> service.revoke(id, expected, b == null ? null : b.reason(), c.principalId())).map(ResourceExemptionAdminController::withRevision);
  }

  private static ResponseEntity<ResourceExemption> withRevision(ResourceExemption e) {
    return ResponseEntity.ok().eTag("\"" + e.revision() + "\"").body(e);
  }
}
