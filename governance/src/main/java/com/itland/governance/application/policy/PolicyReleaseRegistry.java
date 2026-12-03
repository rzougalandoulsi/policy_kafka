package com.itland.governance.application.policy;

import com.itland.governance.application.audit.AuditService;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.policy.PolicyRelease;
import com.itland.governance.infrastructure.persistence.PolicyReleaseRecordRepository;
import com.itland.platform.contracts.Digests;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Keeps the record of policy releases. Whatever the release source says this installation must run (the release
 * manifest mounted by the deployment, or the ACTIVE local versions) is stored once as an immutable {@code policy_release}
 * row, and the installation's deployment realm is pointed at it. This is the expected set; what OPA actually loaded is
 * verified at every evaluation and shown by the diagnostics. Nothing here installs a bundle.
 */
@Component
public class PolicyReleaseRegistry {

  private static final Logger log = LoggerFactory.getLogger(PolicyReleaseRegistry.class);
  /** Contract of the evaluation input and output the releases of this installation are evaluated with. */
  static final int INPUT_CONTRACT = 2;
  static final int OUTPUT_CONTRACT = 2;

  public record Active(String deploymentRealm, PolicyReleaseRecordRepository.Selection selection, PolicyReleaseRecordRepository.ReleaseRecord release,
                       PolicyBundleService.RevisionDiagnostics runtime) {}

  private final PolicyReleaseSource source;
  private final PolicyReleaseRecordRepository repository;
  private final PolicyBundleService bundles;
  private final AuditService audit;
  private final Blocking blocking;
  private final Clock clock;
  private final String realm;

  public PolicyReleaseRegistry(PolicyReleaseSource source, PolicyReleaseRecordRepository repository, PolicyBundleService bundles, AuditService audit,
                               Blocking blocking, Clock clock, @Value("${governance.opa.deployment-realm:local}") String realm) {
    this.source = source;
    this.repository = repository;
    this.bundles = bundles;
    this.audit = audit;
    this.blocking = blocking;
    this.clock = clock;
    this.realm = realm;
  }

  @Scheduled(fixedDelayString = "${governance.opa.release-record-interval:30s}", initialDelayString = "10s")
  public void recordExpected() {
    try {
      sync();
    } catch (RuntimeException e) {
      log.warn("Could not record the expected policy release: {}", e.toString());
    }
  }

  /** Records the expected release and the realm's selection; returns the release id, empty when none is defined. */
  public Optional<String> sync() {
    Optional<PolicyRelease> expected = source.expected();
    if (expected.isEmpty()) return Optional.empty();
    PolicyRelease release = expected.get();
    Map<String, Object> manifest = new TreeMap<>();
    release.revisions().forEach((name, revision) -> {
      Map<String, Object> bundle = new LinkedHashMap<>();
      bundle.put("revision", revision);
      bundle.put("root", "governance/" + name);
      manifest.put(name, bundle);
    });
    StringBuilder canonical = new StringBuilder();
    new TreeMap<>(release.revisions()).forEach((name, revision) -> canonical.append(name).append('=').append(revision).append('\n'));
    String digest = Digests.sha256(canonical.toString());
    blocking.transactionalVoid(() -> {
      Instant now = clock.instant();
      boolean created = repository.recordIfAbsent(release.id(), digest, manifest, INPUT_CONTRACT, OUTPUT_CONTRACT, source.mode(), now);
      boolean selected = repository.select(realm, release.id(), Map.of("type", "SYSTEM", "id", "release-source:" + source.mode()), now);
      if (created || selected) {
        log.info("Policy release {} {}for deployment realm {}", release.id(), created ? "recorded and selected " : "selected ", realm);
        audit.record("system", "POLICY_RELEASE_SELECTED", "policy_release", release.id(),
            Map.of("deploymentRealm", realm, "source", source.description(), "revisions", release.revisions(), "newRecord", created));
      }
    });
    return Optional.of(release.id());
  }

  public List<PolicyReleaseRecordRepository.ReleaseRecord> list() {
    return repository.list(200);
  }

  /** The release this realm is expected to run next to what OPA reports. Blocking. */
  public Active active() {
    sync();
    Optional<PolicyReleaseRecordRepository.Selection> selection = repository.selection(realm);
    PolicyReleaseRecordRepository.ReleaseRecord record = selection
        .flatMap(s -> repository.list(200).stream().filter(r -> r.id().equals(s.releaseId())).findFirst()).orElse(null);
    return new Active(realm, selection.orElse(null), record, bundles.diagnostics());
  }
}
