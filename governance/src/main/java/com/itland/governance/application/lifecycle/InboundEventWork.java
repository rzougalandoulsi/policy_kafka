package com.itland.governance.application.lifecycle;

import com.itland.governance.application.work.WorkHandler;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.decision.DecisionType;
import com.itland.governance.domain.decision.GovernanceDecision;
import com.itland.governance.domain.request.WorkItem;
import com.itland.governance.infrastructure.kafka.AvroJson;
import com.itland.governance.infrastructure.observability.GovernanceMetrics;
import com.itland.governance.infrastructure.observability.Mdc;
import com.itland.governance.infrastructure.persistence.DeadLetterRepository;
import com.itland.governance.infrastructure.persistence.InboxRepository;
import com.itland.platform.avro.ManifestEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * Processes the events the consumer handed over. A proposed plan runs in three steps (store, evaluate, apply) so that
 * neither a transaction nor the team lock is held across the policy evaluation; every other event is applied in one
 * transaction. When the retry budget is spent the inbox row is marked dead, the event is listed with the dead letters
 * and, for a plan, the Orchestrator is told to drop it.
 */
@Configuration
public class InboundEventWork {

  private final InboxRepository inbox;
  private final DeadLetterRepository deadLetters;
  private final ManifestEventHandler handler;
  private final Blocking blocking;
  private final GovernanceMetrics metrics;
  private final Clock clock;

  public InboundEventWork(InboxRepository inbox, DeadLetterRepository deadLetters, ManifestEventHandler handler, Blocking blocking,
                          GovernanceMetrics metrics, Clock clock) {
    this.inbox = inbox;
    this.deadLetters = deadLetters;
    this.handler = handler;
    this.blocking = blocking;
    this.metrics = metrics;
    this.clock = clock;
  }

  @Bean
  WorkHandler processPlanWork() {
    return new EventWork(WorkItem.Type.PROCESS_PLAN) {
      @Override
      void process(InboxRepository.InboxEntry entry, ManifestEvent event) {
        ManifestEventHandler.PlanStep step = blocking.transactional(() -> {
          ManifestEventHandler.PlanStep s = handler.preparePlan(event);
          if (!s.needsEvaluation()) mark(event, s.finished());
          return s;
        });
        if (!step.needsEvaluation()) return;
        GovernanceDecision decision = handler.evaluatePlan(step);
        blocking.transactionalVoid(() -> {
          ManifestEventHandler.Outcome outcome = handler.completePlan(step, decision);
          // After a technical failure the event stays open in the inbox: the same work evaluates the plan again.
          if (decision.type() != DecisionType.ERROR || outcome.ignored()) mark(event, outcome);
        });
        if (decision.type() == DecisionType.ERROR) {
          metrics.recordInbox(event.getEventType().name(), "RETRY");
          throw com.itland.governance.application.evaluation.EvaluationErrors.workFailure(decision);
        }
      }

      @Override
      void giveUp(ManifestEvent event, String code, String error) {
        handler.onExhausted(event, code, error);
      }
    };
  }

  @Bean
  WorkHandler applyResultWork() {
    return new EventWork(WorkItem.Type.APPLY_RESULT) {
      @Override
      void process(InboxRepository.InboxEntry entry, ManifestEvent event) {
        blocking.transactionalVoid(() -> mark(event, handler.handle(event)));
      }

      @Override
      void giveUp(ManifestEvent event, String code, String error) {}
    };
  }

  private void mark(ManifestEvent event, ManifestEventHandler.Outcome outcome) {
    if (outcome.ignored()) inbox.markIgnored(event.getEventId(), outcome.code(), clock.instant());
    else inbox.markProcessed(event.getEventId(), outcome.code(), clock.instant());
    metrics.recordInbox(event.getEventType().name(), outcome.code());
  }

  private abstract class EventWork implements WorkHandler {

    private final WorkItem.Type type;

    EventWork(WorkItem.Type type) {
      this.type = type;
    }

    abstract void process(InboxRepository.InboxEntry entry, ManifestEvent event);

    abstract void giveUp(ManifestEvent event, String code, String error);

    @Override
    public WorkItem.Type type() {
      return type;
    }

    @Override
    public void handle(WorkItem item) {
      InboxRepository.InboxEntry entry = inbox.find(String.valueOf(item.subject().get("eventId")))
          .orElseThrow(() -> new IllegalStateException("Work " + item.id() + " refers to an event that is not in the inbox"));
      if (!"RECEIVED".equals(entry.status())) return; // already processed, ignored or quarantined: the work ran before
      ManifestEvent event = AvroJson.decode(entry.recordType(), entry.payloadJson());
      try (Mdc ignored = Mdc.of(event.getRequestId(), event.getPlanId())) {
        process(entry, event);
      } catch (ManifestEventHandler.RetryableException e) {
        metrics.recordInbox(event.getEventType().name(), "RETRY");
        throw new RetryableWorkException("CONCURRENT_CHANGE", e.getMessage());
      }
    }

    @Override
    public void exhausted(WorkItem item, String code, String error) {
      // A size limit is not a poison message: the reason is the evaluation error itself.
      String reason = com.itland.governance.application.evaluation.EvaluationErrors.permanent(code) ? code : "HANDLER_EXHAUSTED";
      inbox.find(String.valueOf(item.subject().get("eventId"))).ifPresent(entry -> {
        ManifestEvent event = AvroJson.decode(entry.recordType(), entry.payloadJson());
        blocking.transactionalVoid(() -> {
          inbox.markQuarantined(entry.eventId(), error, clock.instant());
          deadLetters.record(entry.topic(), entry.partition(), entry.offset(), event.getTeamId(), entry.eventId(), event.getRequestId(),
              reason, error, null, clock.instant());
          giveUp(event, code, error);
        });
        metrics.recordDeadLetter(reason);
        metrics.recordInbox(event.getEventType().name(), "QUARANTINED");
      });
    }
  }
}
