package com.itland.governance.application.retention;

import com.itland.governance.application.audit.AuditService;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.request.RequestStatus;
import com.itland.governance.infrastructure.observability.GovernanceMetrics;
import com.itland.governance.infrastructure.persistence.RequestArtifactRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Retention of request evidence (data model 11.6). Off unless {@code governance.retention.evidence} is set: the
 * duration is an organization decision and nothing is purged by default.
 *
 * <p>Each pass dates the evidence of requests that ended ({@code retain_until} = end of the request + the configured
 * duration) and removes the content of evidence past its date. The artifact row stays with its digest, type and size.
 * Open requests are never touched, nor a finished request that still has work to do. A date once given is kept:
 * changing the duration applies to requests that end afterwards.
 */
@Component
public class EvidenceRetentionJob {

  private static final Logger log = LoggerFactory.getLogger(EvidenceRetentionJob.class);
  private static final List<String> TERMINAL = Arrays.stream(RequestStatus.values()).filter(RequestStatus::terminal).map(Enum::name).toList();

  private final RequestArtifactRepository artifacts;
  private final AuditService audit;
  private final GovernanceMetrics metrics;
  private final Blocking blocking;
  private final Clock clock;
  private final Duration evidence;
  private final int batchSize;

  public EvidenceRetentionJob(RequestArtifactRepository artifacts, AuditService audit, GovernanceMetrics metrics, Blocking blocking, Clock clock,
                              @Value("${governance.retention.evidence:}") Duration evidence,
                              @Value("${governance.retention.batch-size:500}") int batchSize) {
    this.artifacts = artifacts;
    this.audit = audit;
    this.metrics = metrics;
    this.blocking = blocking;
    this.clock = clock;
    this.evidence = evidence;
    this.batchSize = batchSize;
  }

  @Scheduled(fixedDelayString = "${governance.retention.sweep-interval:1h}", initialDelayString = "${governance.retention.initial-delay:5m}")
  public void scheduled() {
    try {
      sweep();
    } catch (RuntimeException e) {
      log.warn("Evidence retention sweep failed: {}", e.toString());
    }
  }

  /** One pass; returns how many artifacts were purged. Does nothing when no retention duration is configured. */
  public int sweep() {
    if (evidence == null || evidence.isZero() || evidence.isNegative()) return 0;
    int purged = 0;
    for (int round = 0; round < 100; round++) {
      int[] step = blocking.transactional(() -> {
        int dated = artifacts.stampRetention(TERMINAL, evidence, batchSize);
        int removed = artifacts.purgeExpired(TERMINAL, clock.instant(), batchSize);
        if (removed > 0) {
          audit.record("system", "EVIDENCE_PURGED", "request_artifact", "retention", Map.of("artifacts", removed, "retention", evidence.toString()));
        }
        return new int[] {dated, removed};
      });
      purged += step[1];
      if (step[0] < batchSize && step[1] < batchSize) break;
    }
    if (purged > 0) {
      metrics.recordArtifactsPurged(purged);
      log.info("Evidence retention: content of {} artifacts purged (retention {})", purged, evidence);
    }
    return purged;
  }
}
