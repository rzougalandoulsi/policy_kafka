package governance.core_test

import data.governance.core
import data.governance.fixtures as f

test_ready_with_all_bundles if {
	core.ready
	count(core.missing) == 0
	count(core.bundles) == 5
}

test_clean_manifest_is_complete_and_allowed if {
	d := f.decide(f.request("development", [f.topic("team-a.orders", 6)], []))
	d.outcome == "ALLOW"
	d.contractVersion == 4
	d.evaluationComplete == true
	d.evaluatedPolicyGroups == ["core", "manifests", "naming", "quotas", "resources", "changes"]
	count(d.missingContext) == 0
}

# T12 / A14: a missing bundle is never read as "no findings".
test_missing_bundle_is_incomplete_and_denied if {
	d := f.decide(f.request("development", [f.topic("team-a.orders", 6)], [])) with data.governance.quotas as {}
	d.outcome == "DENY"
	d.evaluationComplete == false
	"bundle:quotas" in d.missingContext
	not "quotas" in d.evaluatedPolicyGroups
}

test_incompatible_contract_major_is_incomplete if {
	not core.ready with data.governance.resources.contract_version as "9.0"
	d := f.decide(f.request("development", [], [])) with data.governance.resources.contract_version as "9.0"
	d.outcome == "DENY"
	"bundle-contract:resources" in d.missingContext
}

test_minor_contract_difference_is_compatible if {
	core.ready with data.governance.resources.contract_version as "4.7"
}

test_admin_role_is_never_exemptable if {
	inp := f.request("development", [], [f.binding("User:sa", "Cluster:x", "OrganizationAdmin")])
	granted := object.union(inp, {"exceptions": [f.exception("exc-1", "RBAC_ADMIN_ROLE_FORBIDDEN", {})]})
	d := f.decide(granted)
	d.outcome == "DENY"
	some b in d.blockingFindings
	b.policyId == "RBAC_ADMIN_ROLE_FORBIDDEN"
	b.grantKindsAccepted == []
	count(d.exemptedFindings) == 0
}

test_admin_role_in_plan_action if {
	"RBAC_ADMIN_ROLE_FORBIDDEN" in f.blocked(f.plan("development", [f.grant_role("User:sa", "Cluster:x", "EnvironmentAdmin")]))
}

test_inactive_team_is_denied if {
	inp := f.with_configuration(f.request("development", [], []), {"teamStatus": "SUSPENDED"})
	"TEAM_NOT_ACTIVE" in f.blocked(inp)
}

# T23: a plan without the facts its actions need can never be allowed.
test_incomplete_facts_fail_closed if {
	inp := f.plan("development", [f.create_topic("team-a.orders", 6)])
	d := f.decide(object.union(inp, {"facts": object.union(inp.facts, {"complete": false, "missing": ["partitions:development/x"]})}))
	d.outcome == "DENY"
	d.evaluationComplete == false
	{"facts.complete", "partitions:development/x"} & {m | some m in d.missingContext} == {"facts.complete", "partitions:development/x"}
}

test_action_without_resource_type_fails_closed if {
	inp := f.plan("development", [f.create_topic("team-a.orders", 6), f.update_topic("team-a.old", "inc-1", {})])
	d := f.decide(json.remove(inp, ["/plan/actions/0/payload/resourceType"]))
	d.outcome == "DENY"
	d.evaluationComplete == false
	d.missingContext == ["resourceType:create-team-a.orders"]
}

# An action carries no confirmed or resulting state: a plan is complete with the actions alone.
test_actions_need_no_state_facts if {
	d := f.decide(f.plan("development", [f.create_topic("team-a.orders", 6), f.update_topic("team-a.old", "inc-1", {"partitions": "8"}), f.delete_topic("team-a.gone")]))
	d.evaluationComplete == true
	d.outcome == "ALLOW"
}

test_unknown_operation_fails_closed if {
	step := f.create_topic("team-a.orders", 6)
	odd := object.union(step, {"operation": "RENAME"})
	"operation:create-team-a.orders" in f.decide(f.plan("development", [odd])).missingContext
}

test_plan_stage_without_plan_fails_closed if {
	inp := object.union(f.plan("development", []), {"plan": null})
	d := f.decide(inp)
	d.outcome == "DENY"
	"plan" in d.missingContext
}

# T30 / A28: a plan without actions is allowed only after every check ran.
test_empty_plan_is_allowed_when_complete if {
	d := f.decide(f.plan("development", []))
	d.outcome == "ALLOW"
	d.evaluationComplete == true
}

# A26 / T28: one denied action denies the plan; nothing is filtered out.
test_one_denied_action_denies_the_plan if {
	d := f.decide(f.plan("development", [f.create_topic("team-a.orders", 6), f.create_topic("other.orders", 6)]))
	d.outcome == "DENY"
	count(d.blockingFindings) == 1
}

test_detection_and_decision_report_the_same_findings if {
	inp := f.plan("development", [f.create_topic("other.orders", 6)])
	{x.findingKey | some x in f.detect(inp).findings} == {x.findingKey | some x in f.decide(inp).blockingFindings}
}

test_manifest_stage_declares_plan_only_policies_deferred if {
	d := f.detect(f.request("development", [], []))
	{c.policyId | some c in d.deferredChecks} == {
		"TOPIC_DELETE_RESTRICTED", "RBAC_REVOKE_RESTRICTED", "IDENTITY_POOL_DELETE_RESTRICTED",
		"PROD_TOPIC_DELETE_REQUIRES_APPROVAL", "HIGH_IMPACT_CHANGE_REQUIRES_APPROVAL", "MAX_PARTITIONS_PER_PLAN",
	}
	count(f.detect(f.plan("development", [])).deferredChecks) == 0
}

test_finding_keys_are_unique if {
	inp := f.plan("production", [f.create_topic("Other.tmp.x", 200), f.delete_topic("team-a.old"), f.remove("RBAC", "a#b#c")])
	found := f.detect(inp).findings
	count(found) == count({x.findingKey | some x in found})
	count(found) > 5
}

test_catalogue_covers_every_emitted_policy if {
	inputs := [
		f.request("production", [f.topic("Other.tmp.x", 200)], [f.binding("u", "r", "OrganizationAdmin"), f.binding("u", "r", "SuperUser"), f.binding("u", "r", "ResourceOwner")]),
		f.with_usage(f.plan("production", [f.create_topic("Other.tmp.x", 200), f.delete_topic("team-a.old"), f.remove("RBAC", "a#b#c"), f.remove("IDENTITY_POOL", "pool")]), 10, 204, 210),
	]
	emitted := {x.policyId | some inp in inputs; some x in f.detect(inp).findings}
	count(emitted) >= 12
	count(emitted - core.catalog_ids) == 0
}

test_catalogue_entries_are_consistent if {
	every p in core.policy_catalog {
		consistent(p)
		count(p.stages) > 0
	}
	count(core.policy_catalog) == count(core.catalog_ids)
}

consistent(p) if {
	p.bypassable == true
	count(p.acceptedGrantKinds) > 0
}

consistent(p) if {
	p.bypassable == false
	count(p.acceptedGrantKinds) == 0
}
