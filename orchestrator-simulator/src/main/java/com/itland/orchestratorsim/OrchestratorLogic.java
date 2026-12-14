package com.itland.orchestratorsim;

import com.itland.orchestrator.avro.Action;
import com.itland.orchestrator.avro.EndOfBatch;
import com.itland.orchestrator.avro.ProcStatus;
import com.itland.orchestrator.avro.RepoConfirmed;
import com.itland.orchestrator.avro.RepoDesired;
import com.itland.platform.avro.ActionResult;
import com.itland.platform.avro.AuthorizePlanPayload;
import com.itland.platform.avro.ContextResultPayload;
import com.itland.platform.avro.ExecutionStartedPayload;
import com.itland.platform.avro.GetContextPayload;
import com.itland.platform.avro.GetPlanStatusPayload;
import com.itland.platform.avro.ManifestCommand;
import com.itland.platform.avro.ManifestCompletedPayload;
import com.itland.platform.avro.ManifestEvent;
import com.itland.platform.avro.ManifestEventType;
import com.itland.platform.avro.ManifestFailedPayload;
import com.itland.platform.avro.ManifestRejectedPayload;
import com.itland.platform.avro.OwnershipFact;
import com.itland.platform.avro.PlanFacts;
import com.itland.platform.avro.PlanProposedPayload;
import com.itland.platform.avro.PlanStalePayload;
import com.itland.platform.avro.PlanStatusPayload;
import com.itland.platform.avro.PlannedAction;
import com.itland.platform.avro.PrincipalFact;
import com.itland.platform.avro.RegisterTeamPayload;
import com.itland.platform.avro.SubmitManifestPayload;
import com.itland.platform.avro.TeamRegisteredPayload;
import com.itland.platform.avro.UsageFact;
import com.itland.platform.contracts.Digests;
import com.itland.orchestratorsim.PlanDiff.Known;
import org.apache.avro.specific.SpecificRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Pure, Kafka-free model of the Orchestrator side of the Governance handshake, with in-memory state.
 * It documents (and lets tests exercise) exactly what the real Orchestrator must do:
 * propose an immutable plan per request, release actions only for a verified AUTHORIZE_PLAN (once),
 * reconcile Processor results into confirmed state and report a terminal event.
 *
 * <p>Two contract versions are served side by side, chosen per command by {@code ManifestCommand.contractVersion}.
 * Version 1 is the original handshake (numeric state version, MANIFEST_REJECTED for a stale plan). Version 2 adds what
 * the target architecture needs from the backend: update actions, facts and an opaque state token in the plan, a team
 * fencing token and state token checked before any dispatch (PLAN_STALE), EXECUTION_STARTED, dry-run plans, logical
 * command de-duplication, GET_PLAN_STATUS, GET_CONTEXT and REGISTER_TEAM. Plans always carry the additive version 2
 * fields; only the digest algorithm and the events emitted depend on the version.
 */
public final class OrchestratorLogic {

  private static final Logger log = LoggerFactory.getLogger(OrchestratorLogic.class);

  static final String PARTITIONS_METRIC = "TOPIC_PARTITIONS";
  /** How long a proposed plan stays executable. */
  static final long PLAN_VALIDITY_MS = 15 * 60 * 1000L;
  private static final int REPLY_CACHE_SIZE = 10_000;

  /** A record to emit: topic + key + value + routing headers. */
  public record Emitted(String topic, String key, SpecificRecord value, Map<String, String> headers) {}

  record PendingPlan(String requestId, String planId, String planDigest, String manifestDigest, long stateVersion, String stateKey,
                     List<PlannedAction> actions, ManifestCommand submit, boolean released, String decisionId,
                     int contractVersion, String stateToken, long validUntilMs, boolean dryRun, PlanFacts facts, String executeCommandId) {
    PendingPlan released(String decisionId, String executeCommandId) {
      return new PendingPlan(requestId, planId, planDigest, manifestDigest, stateVersion, stateKey, actions, submit, true, decisionId,
          contractVersion, stateToken, validUntilMs, dryRun, facts, executeCommandId);
    }

    boolean v2() {
      return contractVersion >= 2;
    }
  }

  record Batch(PendingPlan plan, int expected, List<ProcStatus> statuses) {}

  /** What GET_PLAN_STATUS reports; kept after the pending plan is gone. */
  private static final class PlanRecord {
    String status = "PROPOSED";
    String stateToken;
    String scope;
    String executeCommandId;
    List<ActionResult> results = List.of();
  }

  private final String responseTopic;
  private final String changesTopic;
  private final String repoManifestTopic;
  private final Map<String, RepoConfirmed> confirmed = new HashMap<>();   // key teamId|repoId|environment
  private final Map<String, Map<String, Known>> resources = new HashMap<>(); // same key -> resourceId -> known resource
  private final Map<String, PendingPlan> plansByRequest = new HashMap<>();
  private final Map<String, Batch> batchesByCorrelation = new HashMap<>(); // correlationId = planId
  private final Map<String, PlanRecord> planRecords = new HashMap<>();     // planId -> status
  private final Map<String, Long> scopeVersions = new HashMap<>();         // teamId|environment -> generation behind the state token
  private final Map<String, String> repositoryOwners = new HashMap<>();    // repositoryId -> teamId
  private final Map<String, Map<String, String>> teams = new HashMap<>();  // teamId -> registered metadata
  private final Map<String, Long> fencing = new HashMap<>();               // teamId -> highest fencing token accepted
  private final Map<String, Long> sequences = new HashMap<>();             // teamId -> last event sequence
  private final Map<String, List<Emitted>> replies = new LinkedHashMap<>(16, 0.75f, false) {
    @Override
    protected boolean removeEldestEntry(Map.Entry<String, List<Emitted>> eldest) {
      return size() > REPLY_CACHE_SIZE;
    }
  };

  public OrchestratorLogic(String responseTopic, String changesTopic) {
    this(responseTopic, changesTopic, "teams.repo.manifest");
  }

  public OrchestratorLogic(String responseTopic, String changesTopic, String repoManifestTopic) {
    this.responseTopic = responseTopic;
    this.changesTopic = changesTopic;
    this.repoManifestTopic = repoManifestTopic;
  }

  public List<Emitted> onCommand(ManifestCommand cmd, long nowMs) {
    boolean v2 = cmd.getContractVersion() >= 2;
    if (v2) {
      // Logical de-duplication: the same command id always gets the outcome it got the first time, and never a
      // second dispatch to the Processor.
      List<Emitted> earlier = replies.get(cmd.getCommandId());
      if (earlier != null) {
        log.info("Duplicate {} {}; returning its earlier outcome", cmd.getCommandType(), cmd.getCommandId());
        return earlier;
      }
    }
    List<Emitted> out = switch (cmd.getCommandType()) {
      case SUBMIT_MANIFEST -> onSubmit(cmd, nowMs);
      case AUTHORIZE_PLAN -> onAuthorize(cmd, nowMs);
      case REJECT_PLAN -> onReject(cmd);
      case GET_PLAN_STATUS -> onGetPlanStatus(cmd);
      case GET_CONTEXT -> onGetContext(cmd);
      case REGISTER_TEAM -> onRegisterTeam(cmd);
      case UNKNOWN -> {
        log.warn("Command {} has a type this version does not know; ignored", cmd.getCommandId());
        yield List.<Emitted>of();
      }
    };
    stamp(out, cmd.getTeamId(), cmd.getCommandId());
    if (v2) replies.put(cmd.getCommandId(), out.stream().filter(e -> e.topic().equals(responseTopic)).toList());
    return out;
  }

  // ---- planning ----

  private List<Emitted> onSubmit(ManifestCommand cmd, long nowMs) {
    if (!(cmd.getPayload() instanceof SubmitManifestPayload payload)) return List.of();
    boolean v2 = cmd.getContractVersion() >= 2;
    String scope = scope(cmd.getTeamId(), cmd.getEnvironment());
    PendingPlan existing = plansByRequest.get(cmd.getRequestId());
    if (existing != null) {
      boolean usable = !existing.v2() || existing.released() || (existing.stateToken().equals(stateToken(scope)) && nowMs <= existing.validUntilMs());
      if (usable) {
        log.info("Duplicate SUBMIT_MANIFEST for {}; re-proposing plan {}", cmd.getRequestId(), existing.planId());
        return List.of(event(planProposed(existing)));
      }
      // The earlier attempt can no longer execute: a new attempt replaces it and the old one stays visible to GET_PLAN_STATUS.
      record(existing.planId()).status = nowMs > existing.validUntilMs() ? "EXPIRED" : "DISCARDED";
      plansByRequest.remove(cmd.getRequestId());
    }
    String stateKey = stateKey(cmd.getTeamId(), cmd.getRepositoryId(), cmd.getEnvironment());
    RepoConfirmed current = confirmed.get(stateKey);
    long stateVersion = current == null ? 0L : current.getStateVersion();
    Map<String, Known> known = resources.getOrDefault(stateKey, Map.of());
    List<PlannedAction> actions = PlanDiff.diff(payload.getManifest(), current, known, v2);
    String token = stateToken(scope);
    PlanFacts facts = facts(cmd.getTeamId(), cmd.getRepositoryId(), cmd.getEnvironment(), actions, known, payload.getManifest());
    String digest = v2 ? Digests.planDigestV2(actions, payload.getManifestDigest(), token) : Digests.planDigest(actions, payload.getManifestDigest(), stateVersion);
    PendingPlan plan = new PendingPlan(cmd.getRequestId(), UUID.randomUUID().toString(), digest, payload.getManifestDigest(), stateVersion,
        stateKey, actions, cmd, false, null, cmd.getContractVersion(), token, nowMs + PLAN_VALIDITY_MS, payload.getDryRun(), facts, null);
    plansByRequest.put(cmd.getRequestId(), plan);
    PlanRecord rec = record(plan.planId());
    rec.stateToken = token;
    rec.scope = scope;
    log.info("Proposed plan {} for request {} ({} actions, stateVersion {}{})", plan.planId(), cmd.getRequestId(), actions.size(), stateVersion,
        plan.dryRun() ? ", dry run" : "");
    return List.of(event(planProposed(plan)));
  }

  /**
   * Evidence for policy evaluation that the actions do not carry: ownership, principals, team-wide usage. No state of
   * a resource is reported per action; what the backend knows of a resource only serves to compute the usage.
   */
  private PlanFacts facts(String teamId, String repositoryId, String environment, List<PlannedAction> actions, Map<String, Known> known, RepoDesired desired) {
    List<String> missing = new ArrayList<>();
    Set<String> touched = new LinkedHashSet<>();
    long positive = 0;
    long net = 0;
    for (PlannedAction a : actions) {
      String id = PlanDiff.resourceId(PlanDiff.type(a), a.getResourceName());
      touched.add(id);
      Known k = known == null ? null : known.get(id);
      Map<String, String> before = k == null ? null : k.properties();
      Map<String, String> after = switch (a.getOperation()) {
        case PlanDiff.CREATE -> PlanDiff.properties(a);
        case PlanDiff.UPDATE -> merged(before, PlanDiff.properties(a));
        default -> null;
      };
      boolean existing = !PlanDiff.CREATE.equals(a.getOperation());
      if (PlanDiff.TOPIC.equals(PlanDiff.type(a))) {
        Long was = partitions(before);
        Long will = partitions(after);
        if (existing && was == null) missing.add("partitions:" + a.getResourceKey());
        long delta = (will == null ? 0 : will) - (was == null ? 0 : was);
        net += delta;
        if (delta > 0) positive += delta;
      }
    }
    // Usage is team-wide inside the environment: every repository of the team counts, not only the submitted one.
    long usage = 0;
    Map<String, Long> counts = new TreeMap<>(Map.of(PlanDiff.TOPIC, 0L, PlanDiff.RBAC, 0L, PlanDiff.IDENTITY_POOL, 0L));
    for (var repo : resources.entrySet()) {
      if (!repo.getKey().startsWith(teamId + "|") || !repo.getKey().endsWith("|" + environment)) continue;
      for (Known k : repo.getValue().values()) {
        counts.merge(k.type(), 1L, Long::sum);
        if (!PlanDiff.TOPIC.equals(k.type())) continue;
        Long p = partitions(k.properties());
        if (p == null) missing.add("partitions:" + PlanDiff.resourceKey(environment, k.name())); else usage += p;
      }
    }
    // Resources this plan creates that another repository already holds in the environment, whoever owns it.
    Map<String, String> resourceOwners = new TreeMap<>();
    for (PlannedAction a : actions) {
      if (!PlanDiff.CREATE.equals(a.getOperation()) || PlanDiff.RBAC.equals(PlanDiff.type(a))) continue;
      String id = PlanDiff.resourceId(PlanDiff.type(a), a.getResourceName());
      for (var repo : resources.entrySet()) {
        String[] key = repo.getKey().split("\\|", 3);
        if (key.length != 3 || !key[2].equals(environment) || (key[0].equals(teamId) && key[1].equals(repositoryId))) continue;
        if (repo.getValue().containsKey(id)) {
          resourceOwners.putIfAbsent(PlanDiff.type(a) + ":" + a.getResourceName(), key[0].equals(teamId) ? key[1] : key[0] + "/" + key[1]);
        }
      }
    }
    Map<String, UsageFact> usageFacts = new TreeMap<>();
    String usageScope = "ENV:" + environment;
    usageFacts.put(PARTITIONS_METRIC, UsageFact.newBuilder().setScope(usageScope).setBefore(usage).setAfter(usage + net).setExecutionPeak(usage + positive).build());
    Map<String, String> metricOf = Map.of(PlanDiff.TOPIC, "TOPICS", PlanDiff.RBAC, "RBAC_BINDINGS", PlanDiff.IDENTITY_POOL, "IDENTITY_POOLS");
    metricOf.forEach((type, metric) -> {
      long before = counts.getOrDefault(type, 0L);
      long created = actions.stream().filter(a -> type.equals(PlanDiff.type(a)) && PlanDiff.CREATE.equals(a.getOperation())).count();
      long removed = actions.stream().filter(a -> type.equals(PlanDiff.type(a)) && PlanDiff.REMOVE.equals(a.getOperation())).count();
      // A removal is not credited before it is confirmed: the peak counts the creations only.
      usageFacts.put(metric, UsageFact.newBuilder().setScope(usageScope).setBefore(before).setAfter(before + created - removed).setExecutionPeak(before + created).build());
    });
    // Resource types this backend does not manage: reported as zero, so that a limit on them is checked, not unknown.
    for (String metric : List.of("SCHEMAS", "SERVICE_ACCOUNTS", "CONNECTORS", "FLINK_STATEMENTS")) {
      usageFacts.put(metric, UsageFact.newBuilder().setScope(usageScope).setBefore(0).setAfter(0).setExecutionPeak(0).build());
    }
    Map<String, String> unchanged = new TreeMap<>();
    if (known != null) {
      known.forEach((id, k) -> {
        if (!touched.contains(id)) unchanged.put(k.type() + ":" + PlanDiff.resourceKey(environment, k.name()), FactJson.resource(k.name(), k.properties()));
      });
    }
    Set<String> pools = new LinkedHashSet<>();
    if (desired != null) desired.getIdentityPools().forEach(p -> pools.add(p.getName()));
    Map<String, PrincipalFact> principals = new TreeMap<>();
    for (PlannedAction a : actions) {
      String principal = a.getPayload().get("principal");
      if (principal == null) continue;
      boolean pool = pools.contains(principal);
      principals.put(principal, PrincipalFact.newBuilder().setPrincipalId(principal).setType(pool ? "IDENTITY_POOL" : "SERVICE_ACCOUNT")
          .setOwnerTeamId(pool ? teamId : null).build());
    }
    List<String> distinctMissing = new ArrayList<>(new LinkedHashSet<>(missing));
    return PlanFacts.newBuilder()
        .setComplete(distinctMissing.isEmpty()).setMissing(distinctMissing)
        .setOwnership(OwnershipFact.newBuilder().setTeamId(teamId).setRepositoryId(repositoryId).setOwnerTeamId(repositoryOwners.get(repositoryId)).build())
        .setPrincipals(new ArrayList<>(principals.values()))
        .setUnchangedResources(unchanged)
        .setUsage(usageFacts).setResourceOwners(resourceOwners)
        .build();
  }

  private static Map<String, String> merged(Map<String, String> before, Map<String, String> patch) {
    Map<String, String> m = new LinkedHashMap<>(before == null ? Map.of() : before);
    m.putAll(patch);
    return m;
  }

  private static Long partitions(Map<String, String> properties) {
    if (properties == null) return null;
    String p = properties.get("partitions");
    return p == null || !p.matches("\\d+") ? null : Long.valueOf(p);
  }

  // ---- execution ----

  private List<Emitted> onAuthorize(ManifestCommand cmd, long nowMs) {
    PendingPlan plan = plansByRequest.get(cmd.getRequestId());
    if (plan == null) return List.of(event(rejected(cmd, cmd.getPlanId(), cmd.getPlanDigest(), "UNKNOWN_PLAN", "No pending plan for request")));
    if (plan.released()) {
      log.info("Duplicate AUTHORIZE_PLAN for plan {}; already released", plan.planId());
      return List.of();
    }
    if (!(cmd.getPayload() instanceof AuthorizePlanPayload payload)) return List.of(event(rejected(cmd, plan, "INVALID_COMMAND", "Missing AuthorizePlanPayload")));
    if (cmd.getDecisionId() == null || cmd.getDecisionId().isBlank()) return List.of(event(rejected(cmd, plan, "MISSING_DECISION", "Authorization without a governance decision id")));
    if (!plan.planId().equals(cmd.getPlanId()) || !plan.planDigest().equals(cmd.getPlanDigest())) return List.of(event(rejected(cmd, plan, "DIGEST_MISMATCH", "Authorization does not match the proposed plan")));
    if (plan.dryRun()) return List.of(event(rejected(cmd, plan, "DRY_RUN_PLAN", "A dry-run plan can never be executed")));
    if (payload.getAuthorizationExpiresAt().toEpochMilli() < nowMs) return List.of(event(rejected(cmd, plan, "AUTHORIZATION_EXPIRED", "Authorization expired before release")));
    RepoConfirmed current = confirmed.get(plan.stateKey());
    long currentVersion = current == null ? 0L : current.getStateVersion();
    if (plan.v2()) {
      Long fence = payload.getTeamFencingToken();
      if (fence == null || payload.getExpectedStateToken() == null) return List.of(event(rejected(cmd, plan, "INVALID_COMMAND", "Fencing token and expected state token are required")));
      long highest = fencing.getOrDefault(cmd.getTeamId(), Long.MIN_VALUE);
      String currentToken = stateToken(scope(cmd.getTeamId(), cmd.getEnvironment()));
      String stale = fence < highest ? "FENCED"
          : nowMs > plan.validUntilMs() ? "PLAN_EXPIRED"
          : !plan.stateToken().equals(payload.getExpectedStateToken()) || !plan.stateToken().equals(currentToken) ? "STATE_CHANGED" : null;
      if (stale != null) {
        // Refused before anything reaches the Processor; the plan is gone and a new one has to be requested.
        plansByRequest.remove(cmd.getRequestId());
        record(plan.planId()).status = "PLAN_EXPIRED".equals(stale) ? "EXPIRED" : "DISCARDED";
        log.info("Plan {} for request {} refused as stale ({})", plan.planId(), cmd.getRequestId(), stale);
        return List.of(event(base(plan, ManifestEventType.PLAN_STALE).setDecisionId(cmd.getDecisionId()).setStateVersion(currentVersion)
            .setPayload(PlanStalePayload.newBuilder().setReasonCode(stale).setMessage("Plan " + plan.planId() + " can no longer be executed")
                .setCurrentStateToken(currentToken).build()).build()));
      }
      fencing.put(cmd.getTeamId(), fence);
    } else if (currentVersion != plan.stateVersion() || payload.getStateVersion() != plan.stateVersion()) {
      plansByRequest.remove(cmd.getRequestId());
      record(plan.planId()).status = "DISCARDED";
      return List.of(event(rejected(cmd, plan, "STALE_PLAN", "Plan computed against state version " + plan.stateVersion() + " but current is " + currentVersion)));
    }
    PendingPlan released = plan.released(cmd.getDecisionId(), cmd.getCommandId());
    plansByRequest.put(cmd.getRequestId(), released);
    PlanRecord rec = record(plan.planId());
    rec.executeCommandId = cmd.getCommandId();
    if (released.actions().isEmpty()) {
      // A plan without actions completes without touching the Processor and without changing confirmed state.
      plansByRequest.remove(cmd.getRequestId());
      rec.status = "COMPLETED";
      return List.of(event(terminal(released, List.of(), currentVersion, true)));
    }
    rec.status = "EXECUTING";
    log.info("Releasing plan {} for request {} ({} actions) under decision {}", plan.planId(), cmd.getRequestId(), released.actions().size(), cmd.getDecisionId());
    String key = plan.stateKey();
    List<Emitted> out = new ArrayList<>();
    if (plan.v2()) {
      out.add(event(base(released, ManifestEventType.EXECUTION_STARTED).setStateVersion(currentVersion)
          .setPayload(ExecutionStartedPayload.newBuilder().setExecuteCommandId(cmd.getCommandId()).setActionCount(released.actions().size()).build()).build()));
    }
    // The exact stored actions, in plan order (dependencies precede their dependents in the diff).
    for (PlannedAction a : released.actions()) {
      out.add(new Emitted(changesTopic, key, Action.newBuilder().setType(a.getActionType()).setPayload(a.getPayload()).build(),
          Map.of("intendedFor", "processor", "type", "ACTION")));
    }
    EndOfBatch marker = EndOfBatch.newBuilder().setType("END_OF_BATCH").setCorrelationId(plan.planId()).setExpectedCount(released.actions().size())
        .setTeamId(cmd.getTeamId()).setRepoId(cmd.getRepositoryId()).setRequestId(cmd.getRequestId()).setPlanId(plan.planId())
        .setEnvironment(cmd.getEnvironment()).build();
    out.add(new Emitted(changesTopic, key, marker, Map.of("intendedFor", "orchestrator", "type", "END_OF_BATCH")));
    batchesByCorrelation.put(plan.planId(), new Batch(released, released.actions().size(), new ArrayList<>()));
    return out;
  }

  private List<Emitted> onReject(ManifestCommand cmd) {
    PendingPlan plan = plansByRequest.get(cmd.getRequestId());
    if (plan != null && !plan.released()) {
      plansByRequest.remove(cmd.getRequestId());
      record(plan.planId()).status = "DISCARDED";
      log.info("Dropped plan {} for request {} on REJECT_PLAN", plan.planId(), cmd.getRequestId());
    }
    return List.of();
  }

  /** Processor statuses are de-duplicated per resource; the batch completes when every expected action reported. */
  public List<Emitted> onStatus(ProcStatus status) {
    Batch batch = batchesByCorrelation.get(status.getCorrelationId());
    if (batch == null) return List.of();
    boolean duplicate = batch.statuses().stream().anyMatch(s -> s.getResourceType().equals(status.getResourceType()) && s.getResourceName().equals(status.getResourceName()));
    if (!duplicate) batch.statuses().add(status);
    if (batch.statuses().size() < batch.expected()) return List.of();
    batchesByCorrelation.remove(status.getCorrelationId());
    PendingPlan plan = batch.plan();
    plansByRequest.remove(plan.requestId());
    Map<String, Known> known = resources.computeIfAbsent(plan.stateKey(), k -> new LinkedHashMap<>());
    List<ActionResult> results = new ArrayList<>();
    for (ProcStatus s : batch.statuses()) {
      PlannedAction a = actionFor(plan, s);
      String id = PlanDiff.resourceId(s.getResourceType(), s.getResourceName());
      String incarnation = a == null ? null : a.getIncarnationId();
      String confirmedState = null;
      if (s.getSuccess() && a != null) {
        // Only confirmed outcomes change what the backend knows about a resource.
        switch (a.getOperation()) {
          case PlanDiff.CREATE -> {
            incarnation = "inc-" + UUID.randomUUID();
            known.put(id, new Known(PlanDiff.type(a), a.getResourceName(), incarnation, Map.copyOf(PlanDiff.properties(a))));
            confirmedState = FactJson.resource(a.getResourceName(), PlanDiff.properties(a));
          }
          case PlanDiff.UPDATE -> {
            Known before = known.get(id);
            Map<String, String> after = merged(before == null ? null : before.properties(), PlanDiff.properties(a));
            known.put(id, new Known(PlanDiff.type(a), a.getResourceName(), incarnation, Map.copyOf(after)));
            confirmedState = FactJson.resource(a.getResourceName(), after);
          }
          default -> known.remove(id);
        }
      }
      results.add(ActionResult.newBuilder().setResourceType(s.getResourceType()).setResourceName(s.getResourceName()).setSuccess(s.getSuccess())
          .setMessage(s.getPayload().getOrDefault("error", ""))
          .setActionId(a == null ? "" : a.getActionId()).setStatus(s.getSuccess() ? "SUCCEEDED" : "FAILED")
          .setIncarnationId(incarnation).setConfirmedState(confirmedState).build());
    }
    RepoConfirmed next = reconcile(batch);
    confirmed.put(plan.stateKey(), next);
    ManifestCommand submit = plan.submit();
    repositoryOwners.putIfAbsent(submit.getRepositoryId(), submit.getTeamId());
    scopeVersions.merge(scope(submit.getTeamId(), submit.getEnvironment()), 1L, Long::sum);
    boolean allOk = batch.statuses().stream().allMatch(ProcStatus::getSuccess);
    PlanRecord rec = record(plan.planId());
    rec.status = allOk ? "COMPLETED" : "FAILED";
    rec.results = results;
    log.info("Request {} finished ({}), stateVersion {}", plan.requestId(), allOk ? "COMPLETED" : "FAILED", next.getStateVersion());
    // The confirmed state is published (compacted, keyed teamId|repoId|environment per ADR 0005) before the terminal
    // event, exactly as the real Orchestrator does: Governance consumes it for projected usage and ownership checks.
    List<Emitted> out = List.of(
        new Emitted(repoManifestTopic, plan.stateKey(), next, Map.of("type", "REPO_CONFIRMED", "stateVersion", String.valueOf(next.getStateVersion()))),
        event(terminal(plan, results, next.getStateVersion(), allOk)));
    stamp(out, submit.getTeamId(), plan.executeCommandId());
    return out;
  }

  private static PlannedAction actionFor(PendingPlan plan, ProcStatus s) {
    return plan.actions().stream().filter(a -> PlanDiff.type(a).equals(s.getResourceType()) && a.getResourceName().equals(s.getResourceName()))
        .findFirst().orElse(null);
  }

  private RepoConfirmed reconcile(Batch batch) {
    RepoConfirmed current = confirmed.get(batch.plan().stateKey());
    Set<String> topics = new LinkedHashSet<>(current == null ? List.of() : current.getTopics());
    Set<String> pools = new LinkedHashSet<>(current == null ? List.of() : current.getPools());
    Set<String> rbacs = new LinkedHashSet<>(current == null ? List.of() : current.getRbacsKey());
    for (ProcStatus s : batch.statuses()) {
      if (!s.getSuccess()) continue;
      PlannedAction a = actionFor(batch.plan(), s);
      String operation = a == null ? PlanDiff.REMOVE : a.getOperation();
      Set<String> target = switch (s.getResourceType()) {
        case PlanDiff.TOPIC -> topics;
        case PlanDiff.IDENTITY_POOL -> pools;
        default -> rbacs;
      };
      String value = PlanDiff.RBAC.equals(s.getResourceType()) ? s.getPayload().getOrDefault("rbacKey", s.getResourceName()) : s.getResourceName();
      if (PlanDiff.REMOVE.equals(operation)) target.remove(value); else target.add(value);
    }
    ManifestCommand submit = batch.plan().submit();
    return RepoConfirmed.newBuilder().setTeamId(submit.getTeamId()).setRepoId(submit.getRepositoryId()).setEnvironment(submit.getEnvironment())
        .setTopics(new ArrayList<>(topics)).setPools(new ArrayList<>(pools)).setRbacsKey(new ArrayList<>(rbacs))
        .setStateVersion((current == null ? 0L : current.getStateVersion()) + 1).build();
  }

  // ---- queries and registration (contract version 2) ----

  private List<Emitted> onGetPlanStatus(ManifestCommand cmd) {
    PlanRecord rec = cmd.getPlanId() == null ? null : planRecords.get(cmd.getPlanId());
    String asked = cmd.getPayload() instanceof GetPlanStatusPayload p ? p.getExecuteCommandId() : null;
    PlanStatusPayload.Builder b = PlanStatusPayload.newBuilder();
    if (rec == null) {
      b.setStatus("UNKNOWN_PLAN").setFresh(false);
    } else {
      String currentToken = stateToken(rec.scope);
      b.setStatus(rec.status).setExecuteCommandId(rec.executeCommandId).setCurrentStateToken(currentToken)
          .setFresh("PROPOSED".equals(rec.status) && rec.stateToken.equals(currentToken)).setResults(rec.results);
      if (asked != null && rec.executeCommandId != null && !asked.equals(rec.executeCommandId)) {
        log.warn("GET_PLAN_STATUS for plan {} names execute command {} but {} was accepted", cmd.getPlanId(), asked, rec.executeCommandId);
      }
    }
    return List.of(event(reply(cmd, ManifestEventType.PLAN_STATUS).setPayload(b.build()).build()));
  }

  private List<Emitted> onGetContext(ManifestCommand cmd) {
    if (!(cmd.getPayload() instanceof GetContextPayload payload)) return List.of();
    String stateKey = stateKey(cmd.getTeamId(), cmd.getRepositoryId(), cmd.getEnvironment());
    PlanFacts facts = facts(cmd.getTeamId(), cmd.getRepositoryId(), cmd.getEnvironment(), List.of(), resources.getOrDefault(stateKey, Map.of()), null);
    return List.of(event(reply(cmd, ManifestEventType.CONTEXT_RESULT).setPayload(ContextResultPayload.newBuilder().setQueryId(payload.getQueryId())
        .setStateToken(stateToken(scope(cmd.getTeamId(), cmd.getEnvironment()))).setFacts(facts).build()).build()));
  }

  private List<Emitted> onRegisterTeam(ManifestCommand cmd) {
    if (!(cmd.getPayload() instanceof RegisterTeamPayload payload)) return List.of();
    Map<String, String> metadata = new TreeMap<>(payload.getMetadata());
    metadata.put("displayName", payload.getDisplayName());
    Map<String, String> earlier = teams.put(cmd.getTeamId(), metadata);
    log.info("Team {} {}", cmd.getTeamId(), earlier == null ? "registered" : metadata.equals(earlier) ? "already registered" : "metadata updated");
    return List.of(event(reply(cmd, ManifestEventType.TEAM_REGISTERED).setPayload(TeamRegisteredPayload.newBuilder().setSuccess(true)
        .setMessage(earlier == null ? "registered" : "already registered").build()).build()));
  }

  // ---- events ----

  private Emitted event(ManifestEvent e) {
    return new Emitted(responseTopic, e.getTeamId(), e, Map.of("requestId", e.getRequestId(), "eventType", e.getEventType().name()));
  }

  /** Envelope bookkeeping shared by every event: what caused it and its per-team order. */
  private void stamp(List<Emitted> out, String teamId, String causationId) {
    for (Emitted e : out) {
      if (!(e.value() instanceof ManifestEvent event)) continue;
      event.setContractVersion(2);
      event.setCausationId(causationId);
      event.setSequence(sequences.merge(teamId, 1L, Long::sum));
    }
  }

  private static ManifestEvent.Builder base(PendingPlan plan, ManifestEventType type) {
    ManifestCommand c = plan.submit();
    return ManifestEvent.newBuilder().setEventId(UUID.randomUUID().toString()).setEventType(type)
        .setRequestId(c.getRequestId()).setTeamId(c.getTeamId()).setRepositoryId(c.getRepositoryId()).setEnvironment(c.getEnvironment())
        .setPlanId(plan.planId()).setPlanDigest(plan.planDigest()).setDecisionId(plan.decisionId()).setOccurredAt(Instant.now());
  }

  private static ManifestEvent.Builder reply(ManifestCommand cmd, ManifestEventType type) {
    return ManifestEvent.newBuilder().setEventId(UUID.randomUUID().toString()).setEventType(type)
        .setRequestId(cmd.getRequestId()).setTeamId(cmd.getTeamId()).setRepositoryId(cmd.getRepositoryId()).setEnvironment(cmd.getEnvironment())
        .setPlanId(cmd.getPlanId()).setPlanDigest(cmd.getPlanDigest()).setDecisionId(cmd.getDecisionId()).setOccurredAt(Instant.now());
  }

  private static ManifestEvent planProposed(PendingPlan plan) {
    return base(plan, ManifestEventType.PLAN_PROPOSED).setStateVersion(plan.stateVersion())
        .setPayload(PlanProposedPayload.newBuilder().setActions(plan.actions()).setManifestDigest(plan.manifestDigest())
            .setCanonicalizationVersion(plan.v2() ? Digests.CANONICALIZATION_V2 : 1).setStateToken(plan.stateToken()).setFacts(plan.facts())
            .setValidUntil(Instant.ofEpochMilli(plan.validUntilMs())).setDryRun(plan.dryRun()).build()).build();
  }

  private ManifestEvent terminal(PendingPlan plan, List<ActionResult> results, long stateVersion, boolean completed) {
    ManifestCommand c = plan.submit();
    String token = stateToken(scope(c.getTeamId(), c.getEnvironment()));
    ManifestEvent.Builder b = base(plan, completed ? ManifestEventType.MANIFEST_COMPLETED : ManifestEventType.MANIFEST_FAILED).setStateVersion(stateVersion);
    if (completed) {
      b.setPayload(ManifestCompletedPayload.newBuilder().setResults(results).setExecuteCommandId(plan.executeCommandId()).setResultingStateToken(token).build());
    } else {
      long failed = results.stream().filter(r -> !r.getSuccess()).count();
      b.setPayload(ManifestFailedPayload.newBuilder().setReasonCode("PARTIAL_FAILURE").setMessage(failed + " of " + results.size() + " actions failed").setResults(results)
          .setExecuteCommandId(plan.executeCommandId()).setResultingStateToken(token).build());
    }
    return b.build();
  }

  private static ManifestEvent rejected(ManifestCommand cmd, PendingPlan plan, String reason, String message) {
    return rejected(cmd, plan.planId(), plan.planDigest(), reason, message);
  }

  private static ManifestEvent rejected(ManifestCommand cmd, String planId, String planDigest, String reason, String message) {
    return ManifestEvent.newBuilder().setEventId(UUID.randomUUID().toString()).setEventType(ManifestEventType.MANIFEST_REJECTED)
        .setRequestId(cmd.getRequestId()).setTeamId(cmd.getTeamId()).setRepositoryId(cmd.getRepositoryId()).setEnvironment(cmd.getEnvironment())
        .setPlanId(planId).setPlanDigest(planDigest).setDecisionId(cmd.getDecisionId()).setOccurredAt(Instant.now())
        .setPayload(ManifestRejectedPayload.newBuilder().setReasonCode(reason).setMessage(message).build()).build();
  }

  // ---- state ----

  private PlanRecord record(String planId) {
    return planRecords.computeIfAbsent(planId, k -> new PlanRecord());
  }

  static String stateKey(String teamId, String repoId, String environment) {
    return teamId + "|" + repoId + "|" + environment;
  }

  private static String scope(String teamId, String environment) {
    return teamId + "|" + environment;
  }

  /**
   * Opaque token over everything a plan of this team and environment depends on. It changes whenever any repository
   * of the team in that environment is reconciled, so a plan computed before another repository's apply is stale.
   * Callers compare it for equality and never order it.
   */
  String stateToken(String scope) {
    return "st-" + Digests.sha256(scope + "@" + scopeVersions.getOrDefault(scope, 0L)).substring(0, 20);
  }

  /** Test hook: seed confirmed state. Seeded resources get an incarnation but no known properties. */
  void seed(RepoConfirmed state) {
    String key = stateKey(state.getTeamId(), state.getRepoId(), state.getEnvironment());
    confirmed.put(key, state);
    Map<String, Known> known = new LinkedHashMap<>();
    state.getTopics().forEach(n -> known.put(PlanDiff.resourceId(PlanDiff.TOPIC, n), new Known(PlanDiff.TOPIC, n, "inc-seed-" + n, Map.of())));
    state.getPools().forEach(n -> known.put(PlanDiff.resourceId(PlanDiff.IDENTITY_POOL, n), new Known(PlanDiff.IDENTITY_POOL, n, "inc-seed-" + n, Map.of())));
    state.getRbacsKey().forEach(n -> known.put(PlanDiff.resourceId(PlanDiff.RBAC, n), new Known(PlanDiff.RBAC, n, "inc-seed-" + n, Map.of())));
    resources.put(key, known);
    repositoryOwners.putIfAbsent(state.getRepoId(), state.getTeamId());
    scopeVersions.merge(scope(state.getTeamId(), state.getEnvironment()), 1L, Long::sum);
  }
}
