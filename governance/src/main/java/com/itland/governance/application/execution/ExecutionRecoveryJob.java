package com.itland.governance.application.execution;

import com.itland.governance.application.audit.AuditService;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.execution.ExecutionAuthorization;
import com.itland.governance.domain.execution.TeamExecutionSlot;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.RequestStatus;
import com.itland.governance.infrastructure.kafka.ManifestCommandPublisher;
import com.itland.governance.infrastructure.persistence.ExecutionAuthorizationRepository;
import com.itland.governance.infrastructure.persistence.ManifestRequestRepository;
import com.itland.governance.infrastructure.persistence.TeamExecutionSlotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * Watches what was dispatched and what holds a team slot. It never sends an execution command again and never frees a
 * slot because time passed:
 *
 * <ul>
 *   <li>an authorization whose command was not acknowledged within its acceptance window (plus a grace), or whose
 *       execution runs past the execution timeout, becomes OUTCOME_UNKNOWN; the request and the team slot go into
 *       recovery and the backend is asked for the plan's status, again at every query interval, until it answers;</li>
 *   <li>a planning command that got no plan within the planning timeout is sent again (the Orchestrator proposes the
 *       same plan again for the same request);</li>
 *   <li>a slot whose owner no longer needs it (the request ended, or waits for a human) is released. Every path that
 *       ends a request releases the slot itself; this sweep covers a path that would have been missed.</li>
 * </ul>
 */
@Component
public class ExecutionRecoveryJob {

  private static final Logger log = LoggerFactory.getLogger(ExecutionRecoveryJob.class);

  private final ExecutionAuthorizationRepository authorizations;
  private final TeamExecutionSlotRepository slots;
  private final ManifestRequestRepository requests;
  private final ExecutionCoordinator execution;
  private final ManifestCommandPublisher publisher;
  private final AuditService audit;
  private final Blocking blocking;
  private final Clock clock;
  private final Duration acceptanceGrace;
  private final Duration executionTimeout;
  private final Duration queryInterval;
  private final Duration planningTimeout;

  public ExecutionRecoveryJob(ExecutionAuthorizationRepository authorizations, TeamExecutionSlotRepository slots, ManifestRequestRepository requests,
                              ExecutionCoordinator execution, ManifestCommandPublisher publisher, AuditService audit, Blocking blocking, Clock clock,
                              @Value("${governance.execution.acceptance-grace:PT1M}") Duration acceptanceGrace,
                              @Value("${governance.execution.execution-timeout:PT30M}") Duration executionTimeout,
                              @Value("${governance.execution.status-query-interval:PT1M}") Duration queryInterval,
                              @Value("${governance.execution.planning-timeout:PT10M}") Duration planningTimeout) {
    this.authorizations = authorizations;
    this.slots = slots;
    this.requests = requests;
    this.execution = execution;
    this.publisher = publisher;
    this.audit = audit;
    this.blocking = blocking;
    this.clock = clock;
    this.acceptanceGrace = acceptanceGrace;
    this.executionTimeout = executionTimeout;
    this.queryInterval = queryInterval;
    this.planningTimeout = planningTimeout;
  }

  @Scheduled(fixedDelayString = "${governance.execution.recovery-interval:30s}", initialDelayString = "${governance.execution.recovery-initial-delay:20s}")
  public void sweep() {
    try {
      unanswered(); // before overdue(): an authorization that becomes unknown in this pass is asked about once, not twice
      overdue();
      slotOwners();
      idleSlotsWithWaiters();
    } catch (RuntimeException e) {
      log.error("Execution recovery sweep failed; it runs again at the next interval", e);
    }
  }

  /** Commands not acknowledged in their window, executions past the timeout: the outcome is unknown from here on. */
  void overdue() {
    Instant now = clock.instant();
    for (ExecutionAuthorization a : blocking.transactional(() -> authorizations.findOverdue(now.minus(acceptanceGrace), now.minus(executionTimeout), 50))) {
      blocking.transactionalVoid(() -> authorizations.findById(a.id()).filter(fresh -> fresh.status().live()
              && fresh.status() != ExecutionAuthorization.Status.OUTCOME_UNKNOWN)
          .ifPresent(fresh -> execution.outcomeUnknown(fresh, fresh.status() == ExecutionAuthorization.Status.ACKNOWLEDGED
              ? "No outcome within " + executionTimeout + " of the start of the execution"
              : "No acknowledgement before the execution command expired at " + fresh.expiresAt())));
    }
  }

  /** Recovery that got no usable answer yet: ask again. */
  void unanswered() {
    Instant now = clock.instant();
    for (ExecutionAuthorization a : blocking.transactional(() -> authorizations.findUnknownToQuery(now.minus(queryInterval), 50))) {
      blocking.transactionalVoid(() -> requests.findById(a.requestId()).filter(r -> r.status() == RequestStatus.RECOVERY_REQUIRED)
          .ifPresent(r -> execution.queryStatus(a, r)));
    }
  }

  /** An idle slot with requests queued behind it (after a manual close, for example): the oldest one goes on. */
  void idleSlotsWithWaiters() {
    for (String teamId : blocking.transactional(slots::teamsWithWaiters)) {
      blocking.transactionalVoid(() -> execution.handOverIfIdle(teamId));
    }
  }

  void slotOwners() {
    Instant now = clock.instant();
    for (TeamExecutionSlot held : blocking.transactional(slots::findHeld)) {
      blocking.transactionalVoid(() -> {
        TeamExecutionSlot slot = slots.lock(held.teamId(), now);
        if (slot.state() == TeamExecutionSlot.State.IDLE || slot.ownerRequestId() == null) return;
        ManifestRequest owner = requests.findById(slot.ownerRequestId()).orElse(null);
        if (owner == null) return;
        boolean waitingForHumans = owner.status() == RequestStatus.PENDING_APPROVAL_STAGE1
            || (owner.status() == RequestStatus.PENDING_APPROVAL_STAGE2 && owner.statusReasonCode() == null && slot.updatedAt().isBefore(now.minus(planningTimeout)));
        if (owner.status().terminal() || waitingForHumans) {
          if (!authorizations.findLiveByRequest(owner.id()).isEmpty()) return; // something may still execute: recovery decides, not this sweep
          log.warn("Team slot of {} was still held by request {} in status {}; released", slot.teamId(), owner.id(), owner.status());
          audit.record("system", "TEAM_SLOT_RECLAIMED", "manifest_request", owner.id(), owner.id(), Map.of("teamId", slot.teamId(), "status", owner.status().name()));
          execution.release(owner, "RECLAIMED");
          return;
        }
        if (owner.status() == RequestStatus.SUBMITTED && slot.state() == TeamExecutionSlot.State.HELD && slot.updatedAt().isBefore(now.minus(planningTimeout))) {
          String outboxId = publisher.enqueueSubmit(owner);
          slots.bindPlan(slot.teamId(), slot.ownerPlanId(), now); // restarts the timeout
          audit.record("system", "PLAN_REQUEST_RESENT", "manifest_request", owner.id(), owner.id(), Map.of("teamId", slot.teamId(), "outboxId", outboxId));
          log.warn("No plan for request {} within {}; planning command sent again", owner.id(), planningTimeout);
        }
      });
    }
  }
}
