package com.itland.governance.application.teams;

import com.itland.governance.application.audit.AuditService;
import com.itland.governance.application.lifecycle.ManifestEventHandler.Outcome;
import com.itland.governance.application.submission.SubmissionExceptions;
import com.itland.governance.configuration.Json;
import com.itland.governance.domain.manifest.Manifest;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.RequestLifecycle;
import com.itland.governance.domain.request.RequestMode;
import com.itland.governance.domain.request.RequestStatus;
import com.itland.governance.domain.team.TeamGovernance;
import com.itland.governance.infrastructure.kafka.ManifestCommandPublisher;
import com.itland.governance.infrastructure.persistence.ManifestRequestRepository;
import com.itland.governance.infrastructure.persistence.TeamGovernanceRepository;
import com.itland.platform.avro.ManifestEvent;
import com.itland.platform.avro.TeamRegisteredPayload;
import com.itland.platform.contracts.Digests;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Standard team onboarding as one administrative operation. One local transaction stores the registration request, the
 * governance profile in PENDING_REGISTRATION with its initial prefixes and quota overrides, and the REGISTER_TEAM
 * command. The command carries identity and general metadata only. The profile becomes ACTIVE when the Orchestrator
 * confirms; that step runs from the durable work item of the confirmation event, so it is retried until it succeeds and
 * doing it twice changes nothing. All methods are blocking and expect the caller's transaction.
 */
@Service
public class TeamRegistrationService {

  private static final Logger log = LoggerFactory.getLogger(TeamRegistrationService.class);
  private static final Pattern TEAM_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
  /** A registration has no repository and no environment. */
  public static final String NONE = "-";

  public record PrefixSpec(String resourceType, String scopeKey, String prefix) {}

  public record Command(String teamId, String displayName, Map<String, String> metadata, List<PrefixSpec> prefixes, Map<String, Long> quotas,
                        Map<String, Object> policyParameters, String reason) {}

  public record Result(String requestId, boolean replayed, TeamGovernanceService.View team) {}

  private final ManifestRequestRepository requests;
  private final TeamGovernanceRepository repository;
  private final TeamGovernanceService governance;
  private final ManifestCommandPublisher publisher;
  private final AuditService audit;
  private final Json json;
  private final Clock clock;

  public TeamRegistrationService(ManifestRequestRepository requests, TeamGovernanceRepository repository, TeamGovernanceService governance,
                                 ManifestCommandPublisher publisher, AuditService audit, Json json, Clock clock) {
    this.requests = requests;
    this.repository = repository;
    this.governance = governance;
    this.publisher = publisher;
    this.audit = audit;
    this.json = json;
    this.clock = clock;
  }

  public Result register(String actor, Command c, String idempotencyKey) {
    if (c == null || c.teamId() == null || !TEAM_ID.matcher(c.teamId()).matches()) throw new IllegalArgumentException("teamId must match " + TEAM_ID);
    String teamId = c.teamId();
    Map<String, Object> parameters = TeamGovernanceService.validateParameters(c.policyParameters() == null ? Map.of() : c.policyParameters());
    List<PrefixSpec> prefixes = c.prefixes() == null ? List.of() : c.prefixes().stream()
        .map(p -> new PrefixSpec(blank(p.resourceType()) ? TeamGovernance.RESOURCE_ALL : p.resourceType(), blank(p.scopeKey()) ? TeamGovernance.SCOPE_GLOBAL : p.scopeKey(), p.prefix()))
        .distinct().toList();
    prefixes.forEach(p -> {
      TeamGovernanceService.validatePrefixScope(p.scopeKey());
      TeamGovernanceService.validatePrefix(p.resourceType(), p.prefix());
    });
    Map<String, Long> quotas = new TreeMap<>(c.quotas() == null ? Map.of() : c.quotas());
    quotas.forEach((metric, limit) -> {
      if (!TeamGovernance.METRIC_KEYS.containsKey(metric)) throw new IllegalArgumentException("unknown quota metric '" + metric + "'; supported: " + TeamGovernance.METRIC_KEYS.keySet());
      if (limit == null || limit < 0) throw new IllegalArgumentException("quotas." + metric + " must be a non-negative integer");
    });

    Map<String, Object> registration = new LinkedHashMap<>();
    registration.put("displayName", c.displayName() == null ? "" : c.displayName());
    registration.put("metadata", new TreeMap<>(c.metadata() == null ? Map.of() : c.metadata()));
    registration.put("prefixes", prefixes);
    registration.put("quotas", quotas);
    registration.put("policyParameters", parameters);
    String registrationJson = json.write(registration);
    String digest = Digests.sha256("TEAM_REGISTRATION\n" + teamId + "\n" + registrationJson);
    String key = blank(idempotencyKey) ? "register-team:" + teamId : idempotencyKey;

    Optional<ManifestRequest> replay = requests.findByIdempotency(actor, key);
    if (replay.isPresent()) {
      if (!digest.equals(requests.storedRequestDigest(replay.get().id()).orElse(null))) throw new SubmissionExceptions.IdempotencyConflictException(replay.get().id());
      return resume(replay.get(), actor);
    }
    TeamGovernance.Profile existing = repository.lockProfile(teamId).orElse(null);
    if (existing != null) {
      if (existing.status() == TeamGovernance.Status.PENDING_REGISTRATION && existing.registrationRequestId() != null) {
        // Registered before under another key and still unconfirmed: the pending registration is the one that counts.
        return resume(requests.findById(existing.registrationRequestId()).orElseThrow(), actor);
      }
      throw new IllegalStateException("Team " + teamId + " already has a governance profile (" + existing.status() + ")");
    }

    Instant now = clock.instant();
    ManifestRequest request = new ManifestRequest("req-" + UUID.randomUUID(), actor, key, teamId, NONE, NONE,
        new Manifest(teamId, NONE, NONE, new Manifest.Resources(List.of(), List.of(), List.of())), digest, RequestStatus.RECEIVED,
        null, null, null, null, 0, now, now, null, RequestMode.APPLY, null, null, null);
    requests.insertRegistration(request, registrationJson, digest);
    repository.insertProfile(teamId, TeamGovernance.Status.PENDING_REGISTRATION, parameters, request.id(), "governance", null, null, c.reason(), actor, now);
    for (PrefixSpec p : prefixes) repository.insertPrefix(teamId, p.resourceType(), p.scopeKey(), p.prefix(), actor, now);
    for (Map.Entry<String, Long> q : quotas.entrySet()) {
      repository.insertOverride(teamId, q.getKey(), TeamGovernance.SCOPE_EACH_ENVIRONMENT, q.getValue(), null, "Initial allocation at registration", actor, now);
    }
    requests.transition(request.id(), 0, RequestStatus.RECEIVED, RequestStatus.SUBMITTED, "Team registration sent to the Orchestrator", null, null, null, null, now);
    requests.reasonCode(request.id(), "TEAM_REGISTRATION_PENDING");
    String outboxId = publisher.enqueueRegisterTeam(request, c.displayName(), stringMetadata(registration));
    audit.record(actor, "TEAM_REGISTRATION_REQUESTED", "team_governance_config", teamId, request.id(),
        Map.of("prefixes", prefixes.stream().map(PrefixSpec::prefix).toList(), "quotas", quotas, "outboxId", outboxId, "reason", c.reason() == null ? "" : c.reason()));
    return new Result(request.id(), false, governance.get(teamId));
  }

  /**
   * The same registration again. While it is unconfirmed the command is sent once more (the Orchestrator treats a
   * repeated registration with the same metadata as a success), which recovers a confirmation that never arrived.
   */
  private Result resume(ManifestRequest request, String actor) {
    TeamGovernance.Profile profile = repository.findProfile(request.teamId()).orElse(null);
    if (request.status() == RequestStatus.SUBMITTED && profile != null && profile.status() == TeamGovernance.Status.PENDING_REGISTRATION) {
      Map<String, Object> registration = requests.registrationOf(request.id()).orElse(Map.of());
      String outboxId = publisher.enqueueRegisterTeam(request, String.valueOf(registration.getOrDefault("displayName", "")), stringMetadata(registration));
      audit.record(actor, "TEAM_REGISTRATION_RESENT", "team_governance_config", request.teamId(), request.id(), Map.of("outboxId", outboxId));
    }
    return new Result(request.id(), true, profile == null ? null : governance.get(request.teamId()));
  }

  /** Outcome of REGISTER_TEAM, applied from the work item of the event. Safe to run more than once. */
  public Outcome onRegistered(ManifestRequest request, ManifestEvent event) {
    if (!(event.getPayload() instanceof TeamRegisteredPayload payload) || requests.registrationOf(request.id()).isEmpty()) {
      log.warn("TEAM_REGISTERED event {} does not belong to a registration request ({}); ignored", event.getEventId(), request.id());
      return Outcome.ignored("NOT_A_REGISTRATION");
    }
    Instant now = clock.instant();
    if (!payload.getSuccess()) {
      if (!RequestLifecycle.canTransitionRegistration(request.status(), RequestStatus.FAILED)) return Outcome.ignored("OUT_OF_ORDER");
      requests.transition(request.id(), request.version(), request.status(), RequestStatus.FAILED, "Team registration refused: " + payload.getMessage(),
          event.getEventId(), null, null, null, now);
      requests.reasonCode(request.id(), "TEAM_REGISTRATION_REFUSED");
      audit.record("system", "TEAM_REGISTRATION_REFUSED", "team_governance_config", request.teamId(), request.id(),
          Map.of("eventId", event.getEventId(), "reason", payload.getMessage()));
      return Outcome.ok("REGISTRATION_REFUSED");
    }
    TeamGovernance.Profile profile = repository.lockProfile(request.teamId()).orElse(null);
    boolean activated = false;
    if (profile != null && profile.status() == TeamGovernance.Status.PENDING_REGISTRATION && request.id().equals(profile.registrationRequestId())) {
      repository.touchProfile(request.teamId(), TeamGovernance.Status.ACTIVE, null, null, "system", now);
      activated = true;
    }
    if (RequestLifecycle.canTransitionRegistration(request.status(), RequestStatus.COMPLETED)) {
      requests.transition(request.id(), request.version(), request.status(), RequestStatus.COMPLETED, "Team registered", event.getEventId(), null, null, null, now);
      requests.reasonCode(request.id(), null);
    }
    if (!activated) return Outcome.ignored("ALREADY_ACTIVE");
    audit.record("system", "TEAM_REGISTRATION_COMPLETED", "team_governance_config", request.teamId(), request.id(), Map.of("eventId", event.getEventId()));
    return Outcome.ok("TEAM_ACTIVATED");
  }

  private static Map<String, String> stringMetadata(Map<String, Object> registration) {
    Map<String, String> out = new TreeMap<>();
    if (registration.get("metadata") instanceof Map<?, ?> m) m.forEach((k, v) -> out.put(String.valueOf(k), String.valueOf(v)));
    return out;
  }

  private static boolean blank(String s) {
    return s == null || s.isBlank();
  }
}
