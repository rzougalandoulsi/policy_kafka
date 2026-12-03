package com.itland.governance.application.retention;

import com.itland.governance.application.audit.AuditService;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.request.RequestStatus;
import com.itland.governance.infrastructure.observability.GovernanceMetrics;
import com.itland.governance.infrastructure.persistence.MessagingRetentionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Retention of delivery bookkeeping: handled inbox rows, published or cancelled commands and finished work items of
 * requests that ended more than {@code governance.retention.messaging} ago. Off unless that duration is set.
 *
 * <p>The inbox is what recognises a redelivered event. The duration must therefore be longer than the retention of
 * the response topic: past it Kafka cannot redeliver the event any more. Decisions, findings, approval cases, votes,
 * status history and the audit trail are the record of what was decided and are not covered by any retention here.
 */
@Component
public class MessagingRetentionJob {

  private static final Logger log = LoggerFactory.getLogger(MessagingRetentionJob.class);
  private static final List<String> TERMINAL = Arrays.stream(RequestStatus.values()).filter(RequestStatus::terminal).map(Enum::name).toList();

  private final MessagingRetentionRepository repository;
  private final AuditService audit;
  private final GovernanceMetrics metrics;
  private final Blocking blocking;
  private final Clock clock;
  private final Duration messaging;
  private final int batchSize;

  public MessagingRetentionJob(MessagingRetentionRepository repository, AuditService audit, GovernanceMetrics metrics, Blocking blocking, Clock clock,
                               @Value("${governance.retention.messaging:}") Duration messaging,
                               @Value("${governance.retention.batch-size:500}") int batchSize) {
    this.repository = repository;
    this.audit = audit;
    this.metrics = metrics;
    this.blocking = blocking;
    this.clock = clock;
    this.messaging = messaging;
    this.batchSize = batchSize;
  }

  @Scheduled(fixedDelayString = "${governance.retention.sweep-interval:1h}", initialDelayString = "${governance.retention.initial-delay:5m}")
  public void scheduled() {
    try {
      sweep();
    } catch (RuntimeException e) {
      log.warn("Messaging retention sweep failed: {}", e.toString());
    }
  }

  /** One pass; returns the rows removed per table. Does nothing when no duration is configured. */
  public Map<String, Integer> sweep() {
    Map<String, Integer> removed = new LinkedHashMap<>();
    if (messaging == null || messaging.isZero() || messaging.isNegative()) return removed;
    Instant endedBefore = clock.instant().minus(messaging);
    for (int round = 0; round < 100; round++) {
      int[] step = blocking.transactional(() -> new int[] {
          repository.purgeInbox(TERMINAL, endedBefore, batchSize),
          repository.purgeOutbox(TERMINAL, endedBefore, batchSize),
          // Last: the two statements above look at the work items to tell whether a request has work left.
          repository.purgeWork(TERMINAL, endedBefore, batchSize)});
      removed.merge("kafka_inbox", step[0], Integer::sum);
      removed.merge("kafka_outbox", step[1], Integer::sum);
      removed.merge("governance_work_item", step[2], Integer::sum);
      if (step[0] < batchSize && step[1] < batchSize && step[2] < batchSize) break;
    }
    removed.values().removeIf(n -> n == 0);
    if (!removed.isEmpty()) {
      removed.forEach(metrics::recordMessagingPurged);
      Map<String, Object> details = new LinkedHashMap<>(removed);
      details.put("retention", messaging.toString());
      blocking.transactionalVoid(() -> audit.record("system", "MESSAGING_PURGED", "messaging", "retention", details));
      log.info("Messaging retention: {} removed (retention {})", removed, messaging);
    }
    return removed;
  }
}
