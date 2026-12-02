package com.itland.governance.infrastructure.kafka;

import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.request.WorkItem;
import com.itland.governance.infrastructure.observability.GovernanceMetrics;
import com.itland.governance.infrastructure.persistence.InboxRepository;
import com.itland.governance.infrastructure.persistence.ManifestRequestRepository;
import com.itland.governance.infrastructure.persistence.WorkItemRepository;
import com.itland.platform.avro.ManifestEvent;
import com.itland.platform.avro.PlanProposedPayload;
import com.itland.platform.contracts.Digests;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;

/**
 * Durable hand-off of an inbound event: the inbox row (idempotency by event id) and the work item that will process
 * it commit in one transaction. Only then may the consumer commit the offset. Nothing is evaluated here, so the
 * consumer thread never waits for the policy engine, and an event can no longer be stored without its processing
 * being scheduled.
 */
@Component
public class InboxReceiver {

  private static final Logger log = LoggerFactory.getLogger(InboxReceiver.class);
  /** Contract version 1 events carry no producer id; there is one Orchestrator per Governance instance. */
  private static final String DEFAULT_PRODUCER = "orchestrator";

  private final InboxRepository inbox;
  private final WorkItemRepository work;
  private final ManifestRequestRepository requests;
  private final Blocking blocking;
  private final GovernanceMetrics metrics;
  private final Clock clock;

  public InboxReceiver(InboxRepository inbox, WorkItemRepository work, ManifestRequestRepository requests, Blocking blocking,
                       GovernanceMetrics metrics, Clock clock) {
    this.inbox = inbox;
    this.work = work;
    this.requests = requests;
    this.blocking = blocking;
    this.metrics = metrics;
    this.clock = clock;
  }

  /** What the hand-off found. */
  public enum Receipt { STORED, DUPLICATE, CONFLICT }

  /**
   * Stores the event and schedules its processing. A redelivery (same id, same content) is a duplicate and changes
   * nothing. The same id carrying another content is a contract violation: the first copy stays authoritative and the
   * caller records the second one for an operator. Throws when the database is unavailable: the caller must not move
   * past the record.
   */
  public Receipt receive(String topic, int partition, long offset, ManifestEvent event) {
    String payload = AvroJson.encode(event);
    String digest = Digests.sha256(payload);
    String producer = event.getProducerId() == null ? DEFAULT_PRODUCER : event.getProducerId();
    Receipt receipt = blocking.transactional(() -> {
      Instant now = clock.instant();
      if (!inbox.insertIfAbsent(event.getEventId(), producer, topic, partition, offset, event.getEventType().name(),
          event.getRequestId(), ManifestEvent.class.getName(), payload, digest, now)) {
        return inbox.payloadDigest(event.getEventId()).map(stored -> stored.equals(digest) ? Receipt.DUPLICATE : Receipt.CONFLICT).orElse(Receipt.DUPLICATE);
      }
      // An event for a request this service does not know still gets processed (a stray plan is refused), without a request reference.
      String requestId = requests.findById(event.getRequestId()).isPresent() ? event.getRequestId() : null;
      WorkItem.Type type = event.getPayload() instanceof PlanProposedPayload ? WorkItem.Type.PROCESS_PLAN : WorkItem.Type.APPLY_RESULT;
      work.enqueue("EVENT:" + event.getEventId(), requestId, type, Map.of("eventId", event.getEventId()), now);
      return Receipt.STORED;
    });
    if (receipt != Receipt.STORED) {
      log.info("Event {} ({}) for request {} is already in the inbox ({})", event.getEventId(), event.getEventType(), event.getRequestId(), receipt);
      metrics.recordInbox(event.getEventType().name(), receipt.name());
    }
    return receipt;
  }
}
