package com.itland.governance.application.work;

import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.request.WorkItem;
import com.itland.governance.infrastructure.persistence.WorkItemRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs the durable work queue. The periodic sweep is the guarantee: work committed with a request is found again after
 * a crash or on another replica once its claim expires. {@link #signal()} only shortens the wait.
 * Handlers run outside any transaction and open their own short ones, so no connection is held across an OPA call.
 */
@Component
public class GovernanceWorkRunner {

  private static final Logger log = LoggerFactory.getLogger(GovernanceWorkRunner.class);

  private final WorkItemRepository work;
  private final Map<WorkItem.Type, WorkHandler> handlers = new EnumMap<>(WorkItem.Type.class);
  private final Blocking blocking;
  private final ExecutorService executor;
  private final Clock clock;
  private final int batchSize;
  private final int maxAttempts;
  private final Duration claimDuration;
  private final Duration retryBackoff;
  private final String owner = "worker-" + UUID.randomUUID();
  private final AtomicBoolean draining = new AtomicBoolean();

  public GovernanceWorkRunner(WorkItemRepository work, List<WorkHandler> handlers, Blocking blocking, ExecutorService blockingExecutor, Clock clock,
                              @Value("${governance.work.batch-size:20}") int batchSize,
                              @Value("${governance.work.max-attempts:8}") int maxAttempts,
                              @Value("${governance.work.claim-duration:2m}") Duration claimDuration,
                              @Value("${governance.work.retry-backoff:5s}") Duration retryBackoff) {
    this.work = work;
    handlers.forEach(h -> this.handlers.put(h.type(), h));
    this.blocking = blocking;
    this.executor = blockingExecutor;
    this.clock = clock;
    this.batchSize = batchSize;
    this.maxAttempts = maxAttempts;
    this.claimDuration = claimDuration;
    this.retryBackoff = retryBackoff;
  }

  /** Work was just committed: start draining now instead of waiting for the next sweep. */
  public void signal() {
    executor.execute(this::drain);
  }

  @Scheduled(fixedDelayString = "${governance.work.poll-interval:500ms}")
  public void sweep() {
    drain();
  }

  void drain() {
    if (!draining.compareAndSet(false, true)) return; // another thread of this replica is already at it
    try {
      while (true) {
        List<WorkItem> claimed = blocking.transactional(() -> work.claim(owner, batchSize, claimDuration, clock.instant()));
        if (claimed.isEmpty()) return;
        claimed.forEach(this::run);
      }
    } catch (RuntimeException e) {
      log.warn("Work sweep failed; the next sweep retries: {}", e.toString());
    } finally {
      draining.set(false);
    }
  }

  private void run(WorkItem item) {
    WorkHandler handler = handlers.get(item.type());
    if (handler == null) {
      blocking.transactionalVoid(() -> work.block(item.id(), "NO_HANDLER", "No handler for " + item.type(), clock.instant()));
      return;
    }
    try {
      handler.handle(item);
      blocking.transactionalVoid(() -> work.done(item.id(), clock.instant()));
    } catch (RuntimeException e) {
      boolean permanent = e instanceof WorkHandler.PermanentWorkException;
      String code = e instanceof WorkHandler.RetryableWorkException r ? r.code() : e instanceof WorkHandler.PermanentWorkException p ? p.code() : "UNEXPECTED";
      String message = e.getMessage() == null ? e.toString() : e.getMessage();
      Instant now = clock.instant();
      if (permanent || item.attemptCount() >= maxAttempts) {
        log.error("Work {} ({}) for request {} gave up after {} attempts ({}): {}", item.id(), item.type(), item.requestId(), item.attemptCount(), code, message);
        try {
          handler.exhausted(item, code, message);
        } catch (RuntimeException inner) {
          log.error("Exhaustion handling of work {} failed", item.id(), inner);
        }
        blocking.transactionalVoid(() -> work.block(item.id(), code, message, now));
      } else {
        // Doubling backoff, capped at 32 times the base.
        Duration wait = retryBackoff.multipliedBy(1L << Math.min(item.attemptCount() - 1, 5));
        log.warn("Work {} ({}) for request {} failed (attempt {}), retrying in {}: {}", item.id(), item.type(), item.requestId(), item.attemptCount(), wait, message);
        blocking.transactionalVoid(() -> work.retry(item.id(), now.plus(wait), code, message, now));
      }
    }
  }
}
