package governance.naming_test

import data.governance.fixtures as f

test_compliant_topic_passes if {
	f.decide(f.request("development", [f.topic("team-a.orders", 6)], [])).outcome == "ALLOW"
}

test_pattern_violation if {
	"TOPIC_NAME_PATTERN" in f.blocked(f.request("development", [f.topic("team-a.Orders", 6)], []))
}

test_prefix_violation_names_the_prefixes if {
	d := f.decide(f.request("development", [f.topic("other.orders", 6)], []))
	d.outcome == "DENY"
	some b in d.blockingFindings
	b.policyId == "AUTHORIZED_PREFIX_REQUIRED"
	b.constraintKey == "AUTHORIZED_PREFIX"
	b.propertyPath == "/name"
	b.resourceKey == "development/other.orders"
	contains(b.message, "team-a.")
}

# A03: a team with two prefixes passes with either one.
test_either_of_two_prefixes_passes if {
	prefixes := {"authorizedPrefixes": [
		{"prefix": "orders.", "resourceType": "TOPIC", "scopeKey": "GLOBAL"},
		{"prefix": "payments.", "resourceType": "TOPIC", "scopeKey": "ENV:development"},
	]}
	inp := f.with_configuration(f.request("development", [f.topic("orders.created", 6), f.topic("payments.settled", 6)], []), prefixes)
	f.decide(inp).outcome == "ALLOW"
}

test_prefix_of_another_environment_does_not_apply if {
	prefixes := {"authorizedPrefixes": [{"prefix": "payments.", "resourceType": "TOPIC", "scopeKey": "ENV:production"}]}
	inp := f.with_configuration(f.request("development", [f.topic("payments.settled", 6)], []), prefixes)
	"AUTHORIZED_PREFIX_REQUIRED" in f.blocked(inp)
}

test_no_prefix_configured_denies if {
	inp := f.with_configuration(f.request("development", [f.topic("team-a.orders", 6)], []), {"authorizedPrefixes": []})
	some b in f.decide(inp).blockingFindings
	contains(b.message, "none configured")
}

test_prefix_not_required_when_switched_off if {
	inp := f.with_parameters(f.request("development", [f.topic("other.orders", 6)], []), {"naming": object.union(f.config.naming, {"requireTeamPrefix": false})})
	f.decide(inp).outcome == "ALLOW"
}

test_environment_restriction if {
	"ENV_NAME_RESTRICTION" in f.blocked(f.request("production", [f.topic("team-a.tmp.orders", 6)], []))
	not "ENV_NAME_RESTRICTION" in f.blocked(f.request("development", [f.topic("team-a.tmp.orders", 6)], []))
}

# A25 / T27: at the plan stage the effective name supplied by the Orchestrator is checked, for creations and updates.
test_plan_checks_effective_name_of_created_and_updated_topics if {
	inp := f.plan("development", [
		f.create_topic("other.created", 6),
		f.update_topic("other.updated", "inc-1", {"partitions": 6}, {"partitions": 6}),
		f.delete_topic("other.deleted"),
	])
	keys := {b.resourceKey | some b in f.decide(inp).blockingFindings; b.policyId == "AUTHORIZED_PREFIX_REQUIRED"}
	keys == {"development/other.created", "development/other.updated"}
}

test_created_topic_accepts_no_legacy_grant if {
	d := f.detect(f.plan("development", [f.create_topic("other.created", 6), f.update_topic("other.updated", "inc-1", {}, {})]))
	kinds := {x.operation: x.grantKindsAccepted | some x in d.findings; x.policyId == "AUTHORIZED_PREFIX_REQUIRED"}
	kinds == {"CREATE": ["PRINCIPAL_EXCEPTION"], "UPDATE": ["PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY"]}
}

test_shadow_policy_is_reported_and_never_blocks if {
	inp := f.with_configuration(f.request("development", [f.topic("other.orders", 6)], []), {"enforcement": {"AUTHORIZED_PREFIX_REQUIRED": "shadow"}})
	d := f.decide(inp)
	d.outcome == "ALLOW"
	{s.policyId | some s in d.shadowFindings} == {"AUTHORIZED_PREFIX_REQUIRED"}
}

test_missing_naming_parameter_fails_closed if {
	inp := json.remove(f.request("development", [f.topic("team-a.orders", 6)], []), ["/configuration/parameters/naming/topicPattern"])
	d := f.decide(inp)
	d.outcome == "DENY"
	d.evaluationComplete == false
	"parameter:naming.topicPattern" in d.missingContext
}
