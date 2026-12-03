package com.itland.governance.infrastructure.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class GovernanceMetrics {

  private final MeterRegistry registry;
  private final AtomicLong approvalsPending = new AtomicLong();
  private final AtomicLong outboxPending = new AtomicLong();
  private final AtomicLong outboxFailed = new AtomicLong();
  private final AtomicLong inboxRetry = new AtomicLong();
  private final AtomicLong deadLetters = new AtomicLong();
  private final AtomicLong policyRevisionMatch = new AtomicLong(-1);
  private final AtomicLong workflowInstancesActive = new AtomicLong();
  private final AtomicLong workflowTimersPending = new AtomicLong();
  private final AtomicLong workflowDeadLetterJobs = new AtomicLong();
  private final AtomicLong slotsHeld = new AtomicLong();
  private final AtomicLong slotsInRecovery = new AtomicLong();
  private final AtomicLong slotWaiters = new AtomicLong();
  private final AtomicLong executionsUnknown = new AtomicLong();
  private final AtomicLong workPending = new AtomicLong();
  private final AtomicLong workBlocked = new AtomicLong();
  private final AtomicLong workOldestSeconds = new AtomicLong();
  private final AtomicLong outboxOldestSeconds = new AtomicLong();
  private final AtomicLong releaseAgeSeconds = new AtomicLong(-1);
  private final io.micrometer.core.instrument.MultiGauge releaseInfo;

  public GovernanceMetrics(MeterRegistry registry) {
    this.registry = registry;
    Gauge.builder("governance.approvals.pending", approvalsPending, AtomicLong::get).register(registry);
    Gauge.builder("governance.outbox.pending", outboxPending, AtomicLong::get).register(registry);
    Gauge.builder("governance.outbox.failed", outboxFailed, AtomicLong::get).register(registry);
    Gauge.builder("governance.inbox.retry", inboxRetry, AtomicLong::get).register(registry);
    Gauge.builder("governance.kafka.deadletters.open", deadLetters, AtomicLong::get).register(registry);
    Gauge.builder("governance.policy.revision.match", policyRevisionMatch, AtomicLong::get)
        .description("1 when OPA runs the active bundle revision, 0 when it differs, -1 when unknown").register(registry);
    Gauge.builder("governance.workflow.instances.active", workflowInstancesActive, AtomicLong::get)
        .description("Running approval process instances").register(registry);
    Gauge.builder("governance.workflow.timers.pending", workflowTimersPending, AtomicLong::get)
        .description("Approval deadline timers waiting in the engine").register(registry);
    Gauge.builder("governance.team.slots.held", slotsHeld, AtomicLong::get)
        .description("Team execution slots held by an apply request").register(registry);
    Gauge.builder("governance.team.slots.recovery", slotsInRecovery, AtomicLong::get)
        .description("Team execution slots kept because an execution outcome is unknown; alert on > 0").register(registry);
    Gauge.builder("governance.team.slots.waiters", slotWaiters, AtomicLong::get)
        .description("Requests queued behind the owner of their team's execution slot").register(registry);
    Gauge.builder("governance.execution.outcome.unknown", executionsUnknown, AtomicLong::get)
        .description("Execution authorizations whose outcome is unknown; alert on > 0").register(registry);
    Gauge.builder("governance.work.pending", workPending, AtomicLong::get)
        .description("Work items waiting to run or to be retried").register(registry);
    Gauge.builder("governance.work.blocked", workBlocked, AtomicLong::get)
        .description("Work items that exhausted their attempts; alert on > 0").register(registry);
    Gauge.builder("governance.work.oldest.age", workOldestSeconds, AtomicLong::get).baseUnit("seconds")
        .description("Age of the oldest work item that is due and not yet done").register(registry);
    Gauge.builder("governance.outbox.oldest.age", outboxOldestSeconds, AtomicLong::get).baseUnit("seconds")
        .description("Age of the oldest command not yet published").register(registry);
    Gauge.builder("governance.policy.release.age", releaseAgeSeconds, AtomicLong::get).baseUnit("seconds")
        .description("Time since this installation's policy release was selected; -1 when none is recorded").register(registry);
    this.releaseInfo = io.micrometer.core.instrument.MultiGauge.builder("governance.policy.release.info")
        .description("1 for the policy release this installation is expected to run").register(registry);
    Gauge.builder("governance.workflow.jobs.deadletter", workflowDeadLetterJobs, AtomicLong::get)
        .description("Engine jobs that exhausted their retries (an approval deadline that could not be applied); alert on > 0").register(registry);
  }

  /** governance_approvals_resolved_total{stage,status}: every approval case outcome. */
  public void recordApprovalResolved(String stage, String status) {
    Counter.builder("governance.approvals.resolved").tag("stage", stage).tag("status", status).register(registry).increment();
  }


  public void workflowInstancesActive(long v) { workflowInstancesActive.set(v); }
  public void workflowTimersPending(long v) { workflowTimersPending.set(v); }
  public void workflowDeadLetterJobs(long v) { workflowDeadLetterJobs.set(v); }
  public void slotsHeld(long v) { slotsHeld.set(v); }
  public void slotsInRecovery(long v) { slotsInRecovery.set(v); }
  public void slotWaiters(long v) { slotWaiters.set(v); }
  public void executionsUnknown(long v) { executionsUnknown.set(v); }

  /** governance_shadow_findings_total{policyId,kind}: findings of policies in shadow mode (recorded, never blocking). */
  public void recordShadowFinding(String policyId, String kind) {
    Counter.builder("governance.shadow.findings").tag("policyId", policyId).tag("kind", kind).register(registry).increment();
  }


  /** governance_opa_pass_seconds{stage,pass,outcome}: one OPA query; pass is detection or final, outcome ok or error. */
  public void recordOpaPass(String stage, String pass, boolean ok, Duration latency) {
    Timer.builder("governance.opa.pass").tag("stage", stage).tag("pass", pass).tag("outcome", ok ? "ok" : "error")
        .publishPercentileHistogram().register(registry).record(latency);
  }

  /** governance_opa_errors_total{stage,code}: evaluation attempts that ended as a technical error, by error code. */
  public void recordOpaError(String stage, String code) {
    Counter.builder("governance.opa.errors").tag("stage", stage).tag("code", code == null ? "UNKNOWN" : code).register(registry).increment();
  }

  /** Size of one evaluation: input bytes of the final pass, findings detected, grants (exceptions and exemptions) supplied. */
  public void recordEvaluationSize(String stage, long inputBytes, int findings, int grants) {
    io.micrometer.core.instrument.DistributionSummary.builder("governance.opa.input.size").baseUnit("bytes").tag("stage", stage)
        .serviceLevelObjectives(65_536, 262_144, 1_048_576, 4_194_304).register(registry).record(inputBytes);
    io.micrometer.core.instrument.DistributionSummary.builder("governance.opa.findings").tag("stage", stage).register(registry).record(findings);
    io.micrometer.core.instrument.DistributionSummary.builder("governance.opa.grants.selected").tag("stage", stage).register(registry).record(grants);
  }

  /** governance_limits_exceeded_total{limit}: a size limit refused a submission or an evaluation (never a truncation). */
  public void recordLimitExceeded(String limit) {
    Counter.builder("governance.limits.exceeded").tag("limit", limit).register(registry).increment();
  }

  /** governance_artifacts_purged_total: evidence contents removed by the retention sweep. */
  public void recordArtifactsPurged(long count) {
    Counter.builder("governance.artifacts.purged").register(registry).increment(count);
  }

  public void recordMessagingPurged(String table, long count) {
    Counter.builder("governance.messaging.purged").tag("table", table).register(registry).increment(count);
  }

  public void workPending(long v) { workPending.set(v); }
  public void workBlocked(long v) { workBlocked.set(v); }
  public void workOldestSeconds(long v) { workOldestSeconds.set(v); }
  public void outboxOldestSeconds(long v) { outboxOldestSeconds.set(v); }

  /** The release selected for this installation and how long ago; null when none is recorded. */
  public void policyRelease(String releaseId, Long ageSeconds) {
    releaseAgeSeconds.set(ageSeconds == null ? -1 : ageSeconds);
    releaseInfo.register(releaseId == null ? java.util.List.of()
        : java.util.List.of(io.micrometer.core.instrument.MultiGauge.Row.of(io.micrometer.core.instrument.Tags.of("releaseId", releaseId), 1)), true);
  }

  public void recordOpaEvaluation(String stage, String outcome, Duration latency) {
    Timer.builder("governance.opa.evaluation").tag("stage", stage).tag("outcome", outcome)
        .publishPercentileHistogram().register(registry).record(latency);
  }

  public void recordDecision(String stage, String type) {
    Counter.builder("governance.decisions").tag("stage", stage).tag("type", type).register(registry).increment();
  }

  public void recordOutboxSent(String topic) {
    Counter.builder("governance.outbox.sent").tag("topic", topic).register(registry).increment();
  }

  public void recordInbox(String eventType, String outcome) {
    Counter.builder("governance.inbox.events").tag("type", eventType).tag("outcome", outcome).register(registry).increment();
  }

  public void recordDeadLetter(String reason) {
    Counter.builder("governance.kafka.deadletters").tag("reason", reason).register(registry).increment();
  }

  public void approvalsPending(long v) { approvalsPending.set(v); }
  public void outboxPending(long v) { outboxPending.set(v); }
  public void outboxFailed(long v) { outboxFailed.set(v); }
  public void inboxRetry(long v) { inboxRetry.set(v); }
  public void deadLetters(long v) { deadLetters.set(v); }
  public void policyRevisionMatch(Boolean match) { policyRevisionMatch.set(match == null ? -1 : match ? 1 : 0); }

  public MeterRegistry registry() {
    return registry;
  }
}
