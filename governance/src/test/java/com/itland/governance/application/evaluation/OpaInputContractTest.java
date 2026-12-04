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
 * The assembled OPA input must validate against contracts/opa/v4/input.schema.json (contract 4.0), the same document the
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

  static OpaInputAssembler.Context context(GovernanceStage stage, TeamConfiguration team, ProposedPlan plan) {
    List<TeamGovernance.EffectiveLimit> limits = List.of(
        new TeamGovernance.EffectiveLimit("TOPIC_PARTITIONS", "ENV:development", 100, "TEAM_OVERRIDE", "ovr-1", 4, Instant.parse("2027-01-01T00:00:00Z")),
        new TeamGovernance.EffectiveLimit("TOPICS", "EACH_ENVIRONMENT", 25, "DEFINITION", "TOPICS|EACH_ENVIRONMENT", 0, null));
    return new OpaInputAssembler.Context("dec-1", stage, Instant.parse("2026-11-01T10:00:00Z"), "rel-1", request(), "https://idp.example", Set.of("dev"),
        team, "ACTIVE", limits, snapshot().configuration(), plan);
  }

  static Map<String, Object> facts() {
    return Map.of("complete", true, "missing", List.of(),
        "principals", List.of(Map.of("principalId", "User:sa-1", "type", "SERVICE_ACCOUNT")),
        "unchangedResources", Map.of(),
        "ownership", Map.of("teamId", "team-a", "repositoryId", "repo-1", "ownerTeamId", "team-a"),
        "resourceOwners", Map.of("TOPIC:team-a.orders", "repo-2"),
        "usage", Map.of("TOPIC_PARTITIONS", Map.of("scope", "ENV:development", "before", 24, "after", 30, "executionPeak", 36)));
  }

  /** An action as the backend sends it: a verb and a payload that names the resource type. */
  static ProposedPlan plan(Map<String, Object> facts) {
    return new ProposedPlan("plan-1", "req-1", "b".repeat(64), DIGEST, 4,
        List.of(new ProposedPlan.PlannedActionView("a1", "", "team-a.orders", "TOPIC_CREATE", Map.of("resourceType", "TOPIC", "partitions", "6"), "CREATE",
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
    Map<String, Object> input = OpaInputAssembler.base(context(GovernanceStage.REQUEST, team(), null));
    assertThat(validate(schema("v4/input.schema.json"), input)).isEmpty();
    assertThat(input).containsEntry("contractVersion", 4).containsEntry("plan", null);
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
    // No plan yet, so no fact of the Orchestrator: usage, ownership and resource owners are decided at the plan stage.
    assertThat(at(input, "facts")).containsEntry("complete", true).containsEntry("usage", Map.of()).containsEntry("resourceOwners", Map.of())
        .doesNotContainKey("ownership");
  }

  @Test
  void planInputMatchesTheContractAndCarriesTheFactsUnchanged() {
    Map<String, Object> input = OpaInputAssembler.base(context(GovernanceStage.ACTION_PLAN, TeamConfiguration.defaults("team-a", "."), plan(facts())));
    assertThat(validate(schema("v4/input.schema.json"), input)).isEmpty();
    assertThat(at(input, "evaluation")).containsEntry("stage", "ACTION_PLAN");
    @SuppressWarnings("unchecked") List<Map<String, Object>> actions = (List<Map<String, Object>>) at(input, "plan").get("actions");
    assertThat(actions).hasSize(1);
    assertThat(actions.get(0)).containsEntry("operation", "CREATE").containsEntry("actionType", "TOPIC_CREATE");
    // The resource type is part of the payload, with what the action sets; no state of the resource comes with it.
    assertThat(at(actions.get(0), "resource")).containsEntry("key", "development/team-a.orders").containsEntry("incarnationId", null).doesNotContainKey("type");
    assertThat(at(actions.get(0), "payload")).containsEntry("resourceType", "TOPIC").containsEntry("partitions", "6");
    assertThat(at(input, "facts")).containsEntry("complete", true).doesNotContainKey("actionFacts");
    assertThat(at(input, "facts", "stateToken")).containsEntry("opaque", "st-1").containsEntry("stateVersion", 4L);
    // Usage, ownership and resource owners are the Orchestrator's figures, passed on as reported.
    assertThat(at(input, "facts", "usage", "TOPIC_PARTITIONS")).containsEntry("before", 24).containsEntry("after", 30).containsEntry("executionPeak", 36);
    assertThat(at(input, "facts")).containsEntry("resourceOwners", Map.of("TOPIC:team-a.orders", "repo-2"));
    assertThat(at(input, "facts", "ownership")).containsEntry("ownerTeamId", "team-a");
  }

  @Test
  void planWithoutFactsIsMarkedIncomplete() {
    Map<String, Object> input = OpaInputAssembler.base(context(GovernanceStage.ACTION_PLAN, team(), plan(null)));
    assertThat(validate(schema("v4/input.schema.json"), input)).isEmpty();
    assertThat(at(input, "facts")).containsEntry("complete", false).containsEntry("missing", List.of("facts"));
  }

  @Test
  void planStoredBeforeTheTypeMovedIntoThePayloadIsStillEvaluated() {
    Map<String, Object> stored = new java.util.LinkedHashMap<>(facts());
    stored.put("actionFacts", Map.of("a1", Map.of("after", Map.of("partitions", 6))));
    ProposedPlan old = new ProposedPlan("plan-1", "req-1", "b".repeat(64), DIGEST, 4,
        List.of(new ProposedPlan.PlannedActionView("a1", "TOPIC", "team-a.orders", "TOPIC_CREATE", Map.of("partitions", "6"), "CREATE",
            "development/team-a.orders", null, List.of())), "evt-1", Instant.EPOCH, stored, "st-1");
    Map<String, Object> input = OpaInputAssembler.base(context(GovernanceStage.ACTION_PLAN, team(), old));
    assertThat(validate(schema("v4/input.schema.json"), input)).isEmpty();
    @SuppressWarnings("unchecked") List<Map<String, Object>> actions = (List<Map<String, Object>>) at(input, "plan").get("actions");
    assertThat(at(actions.get(0), "payload")).containsEntry("resourceType", "TOPIC").containsEntry("partitions", "6");
    assertThat(at(input, "facts")).doesNotContainKey("actionFacts");
  }

  @Test
  void theTypeOfAnActionIsTheOneItsPayloadNames() {
    ProposedPlan.PlannedActionView typed = new ProposedPlan.PlannedActionView("a1", "", "pool-1", "IDENTITY_POOL_CREATE", Map.of("resourceType", "IDENTITY_POOL"));
    assertThat(typed.effectiveResourceType()).isEqualTo("IDENTITY_POOL");
    assertThat(new ProposedPlan.PlannedActionView("a1", "TOPIC", "t", "TOPIC_CREATE", Map.of()).effectiveResourceType()).isEqualTo("TOPIC");
    assertThat(new ProposedPlan.PlannedActionView("a1", "", "t", "TOPIC_CREATE", Map.of()).effectiveResourceType()).isNull();
    assertThat(new ProposedPlan.PlannedActionView("a1", null, "t", "TOPIC_CREATE", null).effectiveResourceType()).isNull();
  }

  @Test
  void anActionWithoutAResourceTypeDoesNotMatchTheContract() {
    ProposedPlan untyped = new ProposedPlan("plan-1", "req-1", "b".repeat(64), DIGEST, 4,
        List.of(new ProposedPlan.PlannedActionView("a1", "", "team-a.orders", "TOPIC_CREATE", Map.of("partitions", "6"), "CREATE",
            "development/team-a.orders", null, List.of())), "evt-1", Instant.EPOCH, facts(), "st-1");
    assertThat(validate(schema("v4/input.schema.json"), OpaInputAssembler.base(context(GovernanceStage.ACTION_PLAN, team(), untyped)))).isNotEmpty();
    assertThat(untyped.untypedActions()).containsExactly("a1");
    assertThat(plan(facts()).untypedActions()).isEmpty();
  }

  @Test
  void actionsOfTheFirstContractGetTheirOperationAndKeyDerived() {
    ProposedPlan old = new ProposedPlan("plan-1", "req-1", "b".repeat(64), DIGEST, 4, List.of(
        new ProposedPlan.PlannedActionView("a1", "TOPIC", "team-a.old", "TOPIC_DELETE", Map.of()),
        new ProposedPlan.PlannedActionView("a2", "RBAC", "u#r#DeveloperRead", "RBAC_ASSIGN", Map.of())), "evt-1", Instant.EPOCH);
    @SuppressWarnings("unchecked") List<Map<String, Object>> actions =
        (List<Map<String, Object>>) at(OpaInputAssembler.base(context(GovernanceStage.ACTION_PLAN, team(), old)), "plan").get("actions");
    assertThat(actions.get(0)).containsEntry("operation", "DELETE");
    assertThat(at(actions.get(0), "resource")).containsEntry("key", "development/team-a.old");
    assertThat(actions.get(1)).containsEntry("operation", "CREATE");
  }

  @Test
  void finalInputAddsGrantsAndKeepsTheBaseContext() {
    Map<String, Object> base = OpaInputAssembler.base(context(GovernanceStage.REQUEST, team(), null));
    PolicyException exception = new PolicyException("exc-1", "AUTHORIZED_PREFIX_REQUIRED", null, "team-a", "*", "legacy.*", List.of("TOPIC_CREATE", "RBAC_REVOKE"), "r",
        Instant.parse("2027-01-01T00:00:00Z"), "admin-1", Instant.EPOCH, null, null, null);
    Map<String, Object> grant = ExceptionGrantMapper.toGrant(exception).orElseThrow();
    ResourceExemption exemption = new ResourceExemption("rex-1", "team-a", "TOPIC", "development/legacy-orders", "inc-1", "repo-1", "ACTIVE", 2, "ticket-1",
        Instant.EPOCH, null, null, null, List.of());
    ResourceExemption.Rule rule = new ResourceExemption.Rule("rule-1", "rex-1", "AUTHORIZED_PREFIX_REQUIRED", "1", "AUTHORIZED_PREFIX", "/name", "PRESERVE_EXACT",
        "legacy-orders", "ACTIVE", Instant.EPOCH, null, 4, Instant.EPOCH);
    Map<String, Object> legacy = ExceptionGrantMapper.toGrant(new ResourceExemption.Candidate(exemption, rule));
    Map<String, Object> input = OpaInputAssembler.finalInput(base, List.of(grant), List.of(legacy), List.of());
    assertThat(validate(schema("v4/input.schema.json"), input)).isEmpty();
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
    Map<String, Object> input = new java.util.LinkedHashMap<>(OpaInputAssembler.base(context(GovernanceStage.REQUEST, team(), null)));
    input.put("configuration", Map.of("teamRevision", 1));
    assertThat(validate(schema("v4/input.schema.json"), input)).isNotEmpty();
  }

  @Test
  void schemaRejectsAnAllowThatStillBlocks() throws Exception {
    String decision = """
        {"contractVersion":4,"evaluationComplete":true,"evaluatedPolicyGroups":["core"],"outcome":"ALLOW",
         "blockingFindings":[{"findingKey":"k","policyId":"TEAM_QUOTA_EXCEEDED","policySemanticsVersion":"1","constraintKey":"TOPICS","effect":"DENY",
                              "grantKindsAccepted":[],"subjectKind":"TEAM_QUOTA","subjectKey":"team-a:TOPICS:ENV:development"}],
         "exemptedFindings":[],"approvalRequirements":[],"satisfiedRequirements":[],"warnings":[],"missingContext":[]}
        """;
    assertThat(schema("v4/decision.schema.json").validate(JACKSON2.readTree(decision))).isNotEmpty();
    assertThat(schema("v4/decision.schema.json").validate(JACKSON2.readTree(decision.replace("\"ALLOW\"", "\"DENY\"")))).isEmpty();
  }
}
