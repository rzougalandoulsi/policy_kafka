package com.itland.governance.api.v2;

import com.itland.governance.api.Callers;
import com.itland.governance.application.lifecycle.RequestCancellationService;
import com.itland.governance.application.policy.NotFoundException;
import com.itland.governance.application.tracking.RequestTrackingService;
import com.itland.governance.domain.decision.GovernanceDecision;
import com.itland.governance.domain.request.RequestProjection;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/api/v2/requests")
@Tag(name = "Requests v2", description = "Status, plan attempts, decisions and findings of a request; cancellation before execution")
public class RequestV2Controller {

  static final int MAX_PAGE_SIZE = 200;

  private final RequestTrackingService tracking;
  private final RequestCancellationService cancellation;
  private final Callers callers;

  public RequestV2Controller(RequestTrackingService tracking, RequestCancellationService cancellation, Callers callers) {
    this.tracking = tracking;
    this.cancellation = cancellation;
    this.callers = callers;
  }

  @GetMapping
  @Operation(summary = "List requests, newest first",
      description = "Administrators, auditors and approvers see every team; team members pass teamId of one of their teams. "
          + "Filter with teamId, environment, repositoryId, status (the status shown by this API) or open (true: not ended, false: ended).")
  public Mono<RequestV2Dtos.RequestPage> list(Authentication auth, @RequestParam(required = false) String teamId,
                                              @RequestParam(required = false) String environment, @RequestParam(required = false) String repositoryId,
                                              @RequestParam(required = false) String status, @RequestParam(required = false) Boolean open,
                                              @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "50") int limit) {
    if (limit < 1 || limit > MAX_PAGE_SIZE) throw new IllegalArgumentException("limit must be between 1 and " + MAX_PAGE_SIZE);
    RequestProjection.Status wanted = null;
    if (status != null && !status.isBlank()) {
      try {
        wanted = RequestProjection.Status.valueOf(status);
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("status must be one of " + java.util.Arrays.toString(RequestProjection.Status.values()));
      }
    }
    Instant beforeCreatedAt = null;
    String beforeId = null;
    if (cursor != null && !cursor.isBlank()) {
      int cut = cursor.indexOf('_');
      try {
        beforeCreatedAt = Instant.parse(cursor.substring(0, Math.max(cut, 0)));
        beforeId = cursor.substring(cut + 1);
      } catch (RuntimeException e) {
        throw new IllegalArgumentException("cursor is not one returned by this endpoint");
      }
    }
    // One row more than asked tells whether another page exists.
    return tracking.list(callers.of(auth), new RequestTrackingService.ListQuery(blankToNull(teamId), blankToNull(environment), blankToNull(repositoryId),
        wanted, open, beforeCreatedAt, beforeId, limit + 1)).map(rows -> {
      boolean more = rows.size() > limit;
      List<RequestV2Dtos.RequestSummary> page = rows.stream().limit(limit).map(RequestV2Dtos.RequestSummary::of).toList();
      String next = more ? page.get(page.size() - 1).createdAt() + "_" + page.get(page.size() - 1).requestId() : null;
      return new RequestV2Dtos.RequestPage(page, next);
    });
  }

  private static String blankToNull(String s) {
    return s == null || s.isBlank() ? null : s;
  }

  @GetMapping("/{requestId}")
  @Operation(summary = "Current status of a request")
  public Mono<RequestV2Dtos.RequestView> get(Authentication auth, @PathVariable String requestId) {
    return tracking.current(callers.of(auth), requestId).map(c -> RequestV2Dtos.RequestView.of(c.request(), c.plan().orElse(null)));
  }

  @GetMapping("/{requestId}/plans")
  @Operation(summary = "Every plan the orchestrator proposed for the request, oldest first")
  public Mono<List<RequestV2Dtos.PlanAttempt>> plans(Authentication auth, @PathVariable String requestId) {
    return tracking.planAttempts(callers.of(auth), requestId).map(l -> l.stream().map(RequestV2Dtos.PlanAttempt::of).toList());
  }

  @GetMapping("/{requestId}/plan")
  @Operation(summary = "The plan the request currently stands on, with its actions")
  public Mono<RequestV2Dtos.CurrentPlan> plan(Authentication auth, @PathVariable String requestId) {
    var caller = callers.of(auth);
    return tracking.current(caller, requestId).flatMap(c -> tracking.plan(caller, requestId).map(p -> {
      if (c.plan().isEmpty() || p.isEmpty()) throw new NotFoundException("No plan proposed yet for request " + requestId);
      return new RequestV2Dtos.CurrentPlan(RequestV2Dtos.PlanRef.of(c.plan().get()), p.get().stateVersion(), p.get().actions());
    }));
  }

  @GetMapping("/{requestId}/decisions")
  @Operation(summary = "Evaluation attempts of the request with their policy release")
  public Mono<List<GovernanceDecision>> decisions(Authentication auth, @PathVariable String requestId) {
    return tracking.decisions(callers.of(auth), requestId);
  }

  @GetMapping("/{requestId}/findings")
  @Operation(summary = "Findings of the most recent evaluation, paginated", description = "Filter with policyId and disposition (BLOCKING, EXEMPTED, WARNING).")
  public Mono<RequestV2Dtos.FindingsPage> findings(Authentication auth, @PathVariable String requestId,
                                                   @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
                                                   @RequestParam(required = false) String policyId, @RequestParam(required = false) String disposition) {
    if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) throw new IllegalArgumentException("page must be >= 0 and size between 1 and " + MAX_PAGE_SIZE);
    return tracking.latestDecision(callers.of(auth), requestId).map(d -> {
      GovernanceDecision decision = d.orElseThrow(() -> new NotFoundException("Request " + requestId + " has not been evaluated yet"));
      List<RequestV2Dtos.Finding> all = decision.violations().stream().map(RequestV2Dtos.Finding::of)
          .filter(f -> policyId == null || policyId.equals(f.policyId()))
          .filter(f -> disposition == null || disposition.equals(f.disposition())).toList();
      return RequestV2Dtos.FindingsPage.of(decision, all, page, size);
    });
  }

  @PostMapping("/{requestId}/cancel")
  @Operation(summary = "Cancel a request before execution", description = "409 EXECUTION_ISSUED once an execution command exists, 409 REQUEST_CLOSED when the request already ended.")
  public Mono<RequestV2Dtos.RequestView> cancel(Authentication auth, @PathVariable String requestId, @RequestBody(required = false) RequestV2Dtos.CancelBody body) {
    return cancellation.cancel(callers.of(auth), requestId, body == null ? null : body.reason())
        .map(r -> RequestV2Dtos.RequestView.of(r, null));
  }
}
