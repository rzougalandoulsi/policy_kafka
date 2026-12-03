package com.itland.governance.configuration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

@ConfigurationProperties(prefix = "governance")
public record GovernanceProperties(
    Kafka kafka,
    Opa opa,
    Security security,
    @DefaultValue Workflow workflow,
    @DefaultValue Outbox outbox,
    @DefaultValue Inbox inbox,
    @DefaultValue Usage usage) {

  public record Kafka(
      String bootstrapServers,
      String schemaRegistryUrl,
      @DefaultValue("requests.manifest") String requestsTopic,
      @DefaultValue("response.manifest") String responseTopic,
      @DefaultValue("governance") String consumerGroup,
      @DefaultValue("governance-producer") String producerClientId,
      @DefaultValue("true") boolean consumerEnabled,
      @DefaultValue("") String securityProtocol,
      @DefaultValue("") String saslMechanism,
      @DefaultValue("") String saslJaasConfig,
      @DefaultValue("") String schemaRegistryAuth,
      /** Compacted confirmed state (RepoConfirmed) the Orchestrator publishes; Governance only reads it (usage snapshot). */
      @DefaultValue("teams.repo.manifest") String repositoryStateTopic,
      @DefaultValue("governance-usage") String usageConsumerGroup,
      @DefaultValue("true") boolean usageConsumerEnabled) {}

  public record Opa(
      String url,
      /** Package of the two evaluation documents; the client appends /violations (detection) and /decision (final). */
      @DefaultValue("/v1/data/governance/core/evaluation") String evaluationPath,
      @DefaultValue("/v1/data/governance/core/policy_catalog") String catalogPath,
      @DefaultValue("/v1/data/governance/core/ready") String readyPath,
      /** Bundle names of the policy release OPA must run; every decision verifies all of their revisions. */
      @DefaultValue({"core", "manifests", "naming", "quotas", "resources", "changes"}) List<String> bundles,
      @DefaultValue("2s") Duration connectTimeout,
      @DefaultValue("5s") Duration responseTimeout,
      @DefaultValue("2") int maxRetries,
      @DefaultValue("200ms") Duration retryBackoff,
      @DefaultValue("true") boolean verifyRevision,
      /** Shared secret OPA presents when pulling bundles from /internal/opa/bundles. */
      String bundleToken,
      /** Input contract version OpaInputAssembler produces (contracts/opa/v3/input.schema.json). */
      @DefaultValue("3") String contractVersion,
      /** Core contract majors this build accepts in decisions; a major bump ships Governance first (both), then policies. */
      @DefaultValue({"3"}) List<String> supportedContractMajors,
      /**
       * {@code local}: ACTIVE bundle versions in the database, served to OPA by Governance, administered through the API.
       * {@code release}: the release manifest at {@code releaseFile} is the only source; OPA pulls pinned revisions from
       * Artifactory and the local administration endpoints answer 409 POLICY_SOURCE_IS_GIT.
       */
      @DefaultValue("local") String mode,
      /** Release manifest file (contracts/release-manifest.schema.json) mounted from the deployment; required in release mode. */
      String releaseFile) {

    public boolean releaseMode() {
      return "release".equalsIgnoreCase(mode);
    }
  }

  public record Security(
      String issuerUri,
      @DefaultValue("teams") String teamsClaim,
      @DefaultValue("environments") String environmentsClaim,
      @DefaultValue("roles") String rolesClaim,
      @DefaultValue("governance-admin") String adminRole,
      @DefaultValue("governance-approver") String approverRole,
      @DefaultValue("governance-auditor") String auditorRole,
      @DefaultValue List<String> extraPermitPaths) {}

  public record Workflow(
      /** How long an AUTHORIZE_PLAN stays valid for the Orchestrator to release it (also the quota reservation TTL). */
      @DefaultValue("PT15M") Duration authorizationValidity,
      @DefaultValue("PT72H") Duration defaultApprovalTtl,
      @DefaultValue("3") int maxEvaluationAttempts,
      @DefaultValue("30s") Duration evaluationRetryBackoff,
      /** Plan attempts per request: a plan the Orchestrator reports stale is replaced by a new one until this many were tried. */
      @DefaultValue("3") int maxPlanAttempts,
      /**
       * Which implementation owns new approvals (ADR 0011). {@code flowable}: the embedded engine (human tasks,
       * deadlines, quorum, cancellation, history). {@code shadow}: the legacy code stays authoritative and every approval
       * is mirrored into a process instance whose outcome is compared and recorded, never released. {@code legacy}: no
       * process instance is started. Approvals already open keep the implementation they were opened with.
       */
      @DefaultValue("flowable") Engine engine) {

    public enum Engine { LEGACY, SHADOW, FLOWABLE }
  }

  public record Outbox(
      @DefaultValue("500ms") Duration pollInterval,
      @DefaultValue("100") int batchSize,
      @DefaultValue("10") int maxAttempts,
      @DefaultValue("2s") Duration retryBackoff) {}

  public record Inbox(
      @DefaultValue("200") int pollRecords) {}

  public record Usage(
      /**
       * Stage 2 freshness guard: when the usage snapshot of the request's repository is older than the plan's
       * stateVersion the decision is ERROR and the inbox retries, so quotas are never computed on stale usage.
       */
      @DefaultValue("true") boolean requireFreshSnapshot) {}
}
