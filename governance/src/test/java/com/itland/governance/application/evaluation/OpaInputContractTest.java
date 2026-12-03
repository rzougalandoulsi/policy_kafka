package com.itland.governance.application.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.itland.governance.domain.decision.GovernanceStage;
import com.itland.governance.domain.exception.ExceptionScope;
import com.itland.governance.domain.exception.PolicyException;
import com.itland.governance.domain.exception.ResourceExemption;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.RequestMode;
import com.itland.governance.domain.request.RequestStatus;
import com.itland.governance.domain.team.TeamGovernance;
import com.itland.governance.domain.manifest.Manifest;
import com.itland.governance.domain.policy.PolicyRelease;
import com.itland.governance.domain.policy.PolicySnapshot;
import com.itland.governance.domain.request.ProposedPlan;
import com.itland.governance.domain.team.TeamConfiguration;
import com.itland.governance.domain.usage.UsageCounts;
import com.itland.governance.domain.usage.UsageSnapshot;
import com.networknt.schema.InputFormat;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The assembled OPA input must validate against contracts/opa/v3/input.schema.json (contract 3.0), the same document the
 * policy repository validates its fixtures against. A field renamed on one side without the other fails here.
 */
class OpaInputContractTest {

  private static final JsonMapper JACKSON3 = JsonMapper.builder().build();
  private static final ObjectMapper JACKSON2 = new ObjectMapper();

  static JsonSchema schema(String name) {
    try (InputStream in = OpaInputContractTest.class.getResourceAsStream("/opa/" + name)) {
      assertThat(in).as("schema %s packaged in the contracts jar", name).isNotNull();
      SchemaValidatorsConfig config = SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build();
      return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(new String(in.readAllBytes()), InputFormat.JSON, config);
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }

  static Manifest manifest() {
    return new Manifest("team-a", "repo-1", "development", new Manifest.Resources(
        List.of(new Manifest.TopicResource("team-a.orders", 6, 86400000L, Map.of("cleanup.policy", "delete")),
            new Manifest.TopicResource("team-a.events", null, null, Map.of())),
        List.of(new Manifest.RbacResource("User:sa-1", "DeveloperRead", "Topic:team-a.orders")),
        List.of(new Manifest.IdentityPoolResource("pool-1", List.of("sub-1"), List.of(new Manifest.RbacResource("pool-1", "DeveloperWrite", "Topic:team-a.events"))))));
  }

  static PolicySnapshot snapshot() {
    Map<String, Object> configuration = Map.of(
        "naming", Map.of("topicPattern", "^[a-z]+$", "requireTeamPrefix", true, "teamPrefixSeparator", "."),
        "rbac", Map.of("allowedRoles", List.of("DeveloperRead")),
        "limits", Map.of("maxTopicsPerManifest", 50),
        "destructive", Map.of(),
        "approvals", Map.of(),
        "enforcement", Map.of("AUTHORIZED_PREFIX_REQUIRED", "shadow"));
    return new PolicySnapshot(7, configuration, PolicyRelease.of(Map.of("core", "core-1")));
  }

  static UsageSnapshot usage() {
    return new UsageSnapshot(UsageCounts.of(4, 24, 1, 3), UsageCounts.of(1, 6, 0, 0), UsageCounts.of(2, 7, 1, 2),
        Map.of("repo-1", UsageCounts.of(1, 6, 0, 1), "repo-2", UsageCounts.of(3, 18, 1, 2)), Map.of("repo-1", 4L, "repo-2", 9L),
        Duration.ofSeconds(3), Map.of("TOPIC:team-a.orders", "repo-2"), true, OptionalLong.of(4));
  }

  static TeamConfiguration team() {
    return new TeamConfiguration("team-a", 3, List.of("team-a.", "orders."), Map.of("topics", 25L, "topicPartitions", 100L), List.of("DeveloperRead"),
        Map.of("production", Map.of("changeWindow", "weekdays")), TeamConfiguration.SOURCE_GOVERNANCE, null, null, "c", "admin-1", Instant.EPOCH, Instant.EPOCH);
  }

  private static Set<ValidationMessage> validate(JsonSchema schema, Object document) {
    try {
      JsonNode node = JACKSON2.readTree(JACKSON3.writeValueAsString(document));
      return schema.validate(node);
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }

  static final String DIGEST = "a".repeat(64);

  static ManifestRequest request() {
    return new ManifestRequest("req-1", "dev-1", "key-1", "team-a", "repo-1", "development", manifest(), DIGEST, RequestStatus.RECEIVED, null, null,
        null, null, 0, Instant.EPOCH, Instant.EPOCH, null, RequestMode.APPLY, null, null, null);
  }

  static OpaInputAssembler.Context context(GovernanceStage stage, TeamConfiguration team, UsageSnapshot usage, ProposedPlan plan) {
    List<TeamGovernance.EffectiveLimit> limits = List.of(
        new TeamGovernance.EffectiveLimit("TOPIC_PARTITIONS", "ENV:development", 100, "TEAM_OVERRIDE", "ovr-1", 4, Instant.parse("2027-01-01T00:00:00Z")),
        new TeamGovernance.EffectiveLimit("TOPICS", "EACH_ENVIRONMENT", 25, "DEFINITION", "TOPICS|EACH_ENVIRONMENT", 0, null));
    return new OpaInputAssembler.Context("dec-1", stage, Instant.parse("2026-11-01T10:00:00Z"), "rel-1", request(), "https://idp.example", Set.of("dev"),
        team, "ACTIVE", limits, snapshot().configuration(), usage, plan);
  }

  static Map<String, Object> facts() {
    Map<String, Object> create = new java.util.LinkedHashMap<>();
    create.put("before", null);
    create.put("after", Map.of("name", "team-a.orders", "partitions", 6));
    return Map.of("complete", true, "missing", List.of(),
        "principals", List.of(Map.of("principalId", "User:sa-1", "type", "SERVICE_ACCOUNT")),
        "actionFacts", Map.of("a1", create),
        "unchangedResources", Map.of(),
        "usage", Map.of("TOPIC_PARTITIONS", Map.of("scope", "ENV:development", "before", 24, "after", 30, "executionPeak", 36)));
  }

  static ProposedPlan plan(Map<String, Object> facts) {
    return new ProposedPlan("plan-1", "req-1", "b".repeat(64), DIGEST, 4,
        List.of(new ProposedPlan.PlannedActionView("a1", "TOPIC", "team-a.orders", "TOPIC_CREATE", Map.of("partitions", "6"), "CREATE",
            "development/team-a.orders", null, List.of())), "evt-1", Instant.EPOCH, facts, "st-1");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> at(Map<String, Object> input, String... path) {
    Map<String, Object> current = input;
    for (String key : path) current = (Map<String, Object>) current.get(key);
    return current;
  }

  @Test
  void admissionInputMatchesTheContract() {
    Map<String, Object> input = OpaInputAssembler.base(context(GovernanceStage.REQUEST, team(), usage(), null));
    assertThat(validate(schema("v3/input.schema.json"), input)).isEmpty();
    assertThat(input).containsEntry("contractVersion", 3).containsEntry("plan", null);
    assertThat(at(input, "evaluation")).containsEntry("stage", "MANIFEST").containsEntry("phase", "DETECT").containsEntry("time", "2026-11-01T10:00:00Z");
    assertThat(at(input, "configuration")).containsEntry("teamRevision", 3L).containsEntry("teamStatus", "ACTIVE")
        .containsEntry("enforcement", Map.of("AUTHORIZED_PREFIX_REQUIRED", "shadow"));
    assertThat((List<?>) at(input, "configuration").get("authorizedPrefixes")).hasSize(2);
    // The shadow switches travel apart from the parameters; the team's own parameters travel inside them.
    assertThat(at(input, "configuration", "parameters")).doesNotContainKey("enforcement").containsKeys("naming", "rbac", "limits", "team");
    assertThat(at(input, "configuration", "parameters", "team")).containsEntry("allowedRoles", List.of("DeveloperRead"));
    assertThat(at(input, "configuration", "quotas", "TOPIC_PARTITIONS")).containsEntry("limit", 100L).containsEntry("overrideId", "ovr-1")
        .containsEntry("definitionRevision", 4L);
    // A definition that was never edited has revision 0 in the database; the contract wants a positive revision.
    assertThat(at(input, "configuration", "quotas", "TOPICS")).containsEntry("definitionRevision", 1L).doesNotContainKey("overrideId");
    // Usage is Governance's projection: confirmed 24 + reserved 6, then this change adds 7.
    assertThat(at(input, "facts", "usage", "TOPIC_PARTITIONS")).containsEntry("before", 30L).containsEntry("after", 37L).containsEntry("executionPeak", 37L);
    assertThat(at(input, "facts")).containsEntry("complete", true).containsEntry("resourceOwners", Map.of("TOPIC:team-a.orders", "repo-2"));
    assertThat(at(input, "facts", "ownership")).containsEntry("ownerTeamId", "team-a");
  }

  @Test
  void planInputMatchesTheContractAndCarriesTheFactsUnchanged() {
    Map<String, Object> input = OpaInputAssembler.base(context(GovernanceStage.ACTION_PLAN, TeamConfiguration.defaults("team-a", "."), UsageSnapshot.empty(), plan(facts())));
    assertThat(validate(schema("v3/input.schema.json"), input)).isEmpty();
    assertThat(at(input, "evaluation")).containsEntry("stage", "ACTION_PLAN");
    @SuppressWarnings("unchecked") List<Map<String, Object>> actions = (List<Map<String, Object>>) at(input, "plan").get("actions");
    assertThat(actions).hasSize(1);
    assertThat(actions.get(0)).containsEntry("operation", "CREATE").containsEntry("actionType", "TOPIC_CREATE");
    assertThat(at(actions.get(0), "resource")).containsEntry("key", "development/team-a.orders").containsEntry("incarnationId", null);
    assertThat(at(input, "facts")).containsEntry("complete", true);
    assertThat(at(input, "facts", "actionFacts", "a1", "after")).containsEntry("partitions", 6);
    assertThat(at(input, "facts", "stateToken")).containsEntry("opaque", "st-1").containsEntry("stateVersion", 4L);
    // The peak of the execution takes the Orchestrator's increase (36 - 24) on top of Governance's own figures.
    assertThat(at(input, "facts", "usage", "TOPIC_PARTITIONS")).containsEntry("before", 0L).containsEntry("after", 0L).containsEntry("executionPeak", 12L);
  }

  @Test
  void planWithoutFactsIsMarkedIncomplete() {
    Map<String, Object> input = OpaInputAssembler.base(context(GovernanceStage.ACTION_PLAN, team(), usage(), plan(null)));
    assertThat(validate(schema("v3/input.schema.json"), input)).isEmpty();
    assertThat(at(input, "facts")).containsEntry("complete", false).containsEntry("missing", List.of("facts"));
  }

  @Test
  void actionsOfTheFirstContractGetTheirOperationAndKeyDerived() {
    ProposedPlan old = new ProposedPlan("plan-1", "req-1", "b".repeat(64), DIGEST, 4, List.of(
        new ProposedPlan.PlannedActionView("a1", "TOPIC", "team-a.old", "TOPIC_DELETE", Map.of()),
        new ProposedPlan.PlannedActionView("a2", "RBAC", "u#r#DeveloperRead", "RBAC_ASSIGN", Map.of())), "evt-1", Instant.EPOCH);
    @SuppressWarnings("unchecked") List<Map<String, Object>> actions =
        (List<Map<String, Object>>) at(OpaInputAssembler.base(context(GovernanceStage.ACTION_PLAN, team(), usage(), old)), "plan").get("actions");
    assertThat(actions.get(0)).containsEntry("operation", "DELETE");
    assertThat(at(actions.get(0), "resource")).containsEntry("key", "development/team-a.old");
    assertThat(actions.get(1)).containsEntry("operation", "CREATE");
  }

  @Test
  void finalInputAddsGrantsAndKeepsTheBaseContext() {
    Map<String, Object> base = OpaInputAssembler.base(context(GovernanceStage.REQUEST, team(), usage(), null));
    PolicyException exception = new PolicyException("exc-1", "AUTHORIZED_PREFIX_REQUIRED", null, "team-a", "*", "legacy.*", List.of("TOPIC_CREATE", "RBAC_REVOKE"), "r",
        Instant.parse("2027-01-01T00:00:00Z"), "admin-1", Instant.EPOCH, null, null, null);
    Map<String, Object> grant = ExceptionGrantMapper.toGrant(exception).orElseThrow();
    ResourceExemption exemption = new ResourceExemption("rex-1", "team-a", "TOPIC", "development/legacy-orders", "inc-1", "repo-1", "ACTIVE", 2, "ticket-1",
        Instant.EPOCH, null, null, null, List.of());
    ResourceExemption.Rule rule = new ResourceExemption.Rule("rule-1", "rex-1", "AUTHORIZED_PREFIX_REQUIRED", "1", "AUTHORIZED_PREFIX", "/name", "PRESERVE_EXACT",
        "legacy-orders", "ACTIVE", Instant.EPOCH, null, 4, Instant.EPOCH);
    Map<String, Object> legacy = ExceptionGrantMapper.toGrant(new ResourceExemption.Candidate(exemption, rule));
    Map<String, Object> input = OpaInputAssembler.finalInput(base, List.of(grant), List.of(legacy), List.of());
    assertThat(validate(schema("v3/input.schema.json"), input)).isEmpty();
    assertThat(legacy).containsEntry("id", "rule-1").containsEntry("revision", 4L).containsEntry("parentId", "rex-1").containsEntry("parentRevision", 2L)
        .containsEntry("incarnationId", "inc-1").containsEntry("toleratedCondition", "legacy-orders").containsEntry("expiresAt", null);
    assertThat(at(input, "evaluation")).containsEntry("phase", "FINAL");
    assertThat(at(base, "evaluation")).containsEntry("phase", "DETECT");
    assertThat(OpaInputAssembler.comparable(input)).isEqualTo(OpaInputAssembler.comparable(base));
    assertThat(grant).containsEntry("subjectType", "TEAM").containsEntry("constraintKey", "*");
    assertThat(at(grant, "scope")).containsEntry("resourceSelector", Map.of("type", "PREFIX", "value", "legacy."))
        .containsEntry("environments", Map.of("mode", "ANY")).containsEntry("operations", List.of("CREATE", "DELETE"));
  }

  @Test
  void exceptionSelectorsAreExactPrefixOrAny() {
    assertThat(ExceptionScope.selector("*")).contains(Map.of("type", "ANY"));
    assertThat(ExceptionScope.selector(null)).contains(Map.of("type", "ANY"));
    assertThat(ExceptionScope.selector("orders.created")).contains(Map.of("type", "EXACT", "value", "orders.created"));
    assertThat(ExceptionScope.selector("orders.*")).contains(Map.of("type", "PREFIX", "value", "orders."));
    // A wider glob has no equivalent selector: such an exception is never active and never handed to OPA.
    assertThat(ExceptionScope.selector("orders.*.v1")).isEmpty();
    assertThat(ExceptionScope.selector("orders.?")).isEmpty();
    PolicyException glob = new PolicyException("exc-3", "TOPIC_NAME_PATTERN", null, "team-a", "*", "orders.*.v1", List.of(), "r",
        Instant.parse("2027-01-01T00:00:00Z"), "admin-1", Instant.EPOCH, null, null, null);
    assertThat(glob.status()).isEqualTo("PENDING");
    assertThat(glob.activeAt(Instant.parse("2026-12-01T00:00:00Z"))).isFalse();
    assertThat(ExceptionGrantMapper.toGrant(glob)).isEmpty();
    PolicyException principal = new PolicyException("exc-2", "TOPIC_NAME_PATTERN", "dev-1", "team-a", "production", "*", List.of(), "r",
        Instant.parse("2027-01-01T00:00:00Z"), "admin-1", Instant.EPOCH, null, null, null);
    Map<String, Object> grant = ExceptionGrantMapper.toGrant(principal).orElseThrow();
    assertThat(grant).containsEntry("subjectType", "PRINCIPAL").containsEntry("subject", Map.of("subject", "dev-1"));
    assertThat(at(grant, "scope")).containsEntry("environments", Map.of("mode", "EXACT", "ids", List.of("production"))).doesNotContainKey("operations");
  }

  @Test
  void schemaRejectsAnInputWithoutConfiguration() {
    Map<String, Object> input = new java.util.LinkedHashMap<>(OpaInputAssembler.base(context(GovernanceStage.REQUEST, team(), usage(), null)));
    input.put("configuration", Map.of("teamRevision", 1));
    assertThat(validate(schema("v3/input.schema.json"), input)).isNotEmpty();
  }

  @Test
  void schemaRejectsAnAllowThatStillBlocks() throws Exception {
    String decision = """
        {"contractVersion":3,"evaluationComplete":true,"evaluatedPolicyGroups":["core"],"outcome":"ALLOW",
         "blockingFindings":[{"findingKey":"k","policyId":"TEAM_QUOTA_EXCEEDED","policySemanticsVersion":"1","constraintKey":"TOPICS","effect":"DENY",
                              "grantKindsAccepted":[],"subjectKind":"TEAM_QUOTA","subjectKey":"team-a:TOPICS:ENV:development"}],
         "exemptedFindings":[],"approvalRequirements":[],"satisfiedRequirements":[],"warnings":[],"missingContext":[]}
        """;
    assertThat(schema("v3/decision.schema.json").validate(JACKSON2.readTree(decision))).isNotEmpty();
    assertThat(schema("v3/decision.schema.json").validate(JACKSON2.readTree(decision.replace("\"ALLOW\"", "\"DENY\"")))).isEmpty();
  }
}
