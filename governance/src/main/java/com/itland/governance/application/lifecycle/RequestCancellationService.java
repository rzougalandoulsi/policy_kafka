package com.itland.governance.application.lifecycle;

import com.itland.governance.application.approvals.workflow.ApprovalWorkflowService;
import com.itland.governance.application.audit.AuditService;
import com.itland.governance.application.policy.NotFoundException;
import com.itland.governance.application.usage.QuotaReservationService;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.RequestLifecycle;
import com.itland.governance.domain.request.RequestPlan;
import com.itland.governance.domain.request.RequestStatus;
import com.itland.governance.infrastructure.kafka.ManifestCommandPublisher;
import com.itland.governance.infrastructure.persistence.ManifestRequestRepository;
import com.itland.governance.infrastructure.persistence.RequestPlanRepository;
import com.itland.governance.infrastructure.security.CallerContext;
import com.itland.governance.infrastructure.security.TeamAuthorization;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.List;
import java.util.Map;

/**
 * Cancels a request before any execution command exists for it. Once an authorization was issued the outcome belongs
 * to the backend: a local status change could not recall it, so cancellation is refused instead of being reported.
 */
@Service
public class RequestCancellationService {

  /** The request can no longer be cancelled; the code says why. */
  public static class NotCancellableException extends RuntimeException {
    private final String code;

    public NotCancellableException(String code, String message) {
      super(message);
      this.code = code;
    }

    public String code() {
      return code;
    }
  }

  private final com.itland.governance.application.execution.ExecutionCoordinator execution;
  private final ManifestRequestRepository requests;
  private final RequestPlanRepository requestPlans;
  private final ApprovalWorkflowService approvals;
  private final QuotaReservationService reservations;
  private final ManifestCommandPublisher publisher;
  private final TeamAuthorization authorization;
  private final AuditService audit;
  private final Blocking blocking;
  private final Clock clock;

  public RequestCancellationService(ManifestRequestRepository requests, RequestPlanRepository requestPlans, ApprovalWorkflowService approvals,
                                    QuotaReservationService reservations, ManifestCommandPublisher publisher, TeamAuthorization authorization,
                                    AuditService audit, Blocking blocking, Clock clock,
                                    com.itland.governance.application.execution.ExecutionCoordinator execution) {
    this.execution = execution;
    this.requests = requests;
    this.requestPlans = requestPlans;
    this.approvals = approvals;
    this.reservations = reservations;
    this.publisher = publisher;
    this.authorization = authorization;
    this.audit = audit;
    this.blocking = blocking;
    this.clock = clock;
  }

  public Mono<ManifestRequest> cancel(CallerContext caller, String requestId, String reason) {
    return blocking.inTransaction(() -> {
      ManifestRequest request = requests.findById(requestId).orElseThrow(() -> new NotFoundException("Request " + requestId + " not found"));
      // Whoever may submit for the team and environment may withdraw the request; administrators too.
      if (!authorization.isAdmin(caller)) authorization.requireSubmit(caller, request.teamId(), request.environment());
      if (request.status() == RequestStatus.CANCELLED) return request; // repeating the call is harmless
      if (request.status().terminal()) {
        throw new NotCancellableException("REQUEST_CLOSED", "Request " + requestId + " already ended as " + request.status());
      }
      if (!RequestLifecycle.canTransition(request.status(), RequestStatus.CANCELLED)) {
        throw new NotCancellableException("EXECUTION_ISSUED", "An execution command was already issued for request " + requestId
            + "; its outcome is reported by the backend and cannot be cancelled here");
      }
      String text = reason == null || reason.isBlank() ? "Cancelled by " + caller.principalId() : "Cancelled by " + caller.principalId() + ": " + reason;
      if (!requests.transition(requestId, request.version(), request.status(), RequestStatus.CANCELLED, text, null, null, null, null, clock.instant())) {
        // The request moved while we looked at it (for example the authorization just committed): decide again.
        throw new NotCancellableException("CONCURRENT_CHANGE", "Request " + requestId + " changed concurrently; read its status and retry");
      }
      requests.reasonCode(requestId, "CANCELLED_BY_REQUESTER");
      approvals.cancel(requestId, "Request cancelled");
      reservations.release(requestId, "CANCELLED");
      execution.release(request, "CANCELLED");
      // Commands that have not left yet (a submission waiting in the outbox) are withdrawn rather than sent and undone.
      publisher.cancelUnpublished(requestId);
      if (request.planId() != null) {
        // A plan is pending at the Orchestrator: tell it to drop the plan.
        publisher.enqueueReject(request, request.planId(), request.planDigest(), null, "CANCELLED", List.of());
        requestPlans.mark(request.planId(), RequestPlan.Status.DISCARDED, clock.instant());
      }
      audit.record(caller.principalId(), "REQUEST_CANCELLED", "manifest_request", requestId, requestId, Map.of("from", request.status().name(), "reason", text));
      return requests.findById(requestId).orElseThrow();
    });
  }
}
