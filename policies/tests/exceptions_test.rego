package governance.exceptions_test

import data.governance.fixtures as f

bad_prefix := f.request("development", [f.topic("other.orders", 6)], [])

granted(inp, grants) := object.union(inp, {"exceptions": grants})

exempt(inp, rules) := object.union(inp, {"resourceExemptions": rules})

# ---- ordinary exceptions

test_exception_exempts_the_finding_and_names_the_grant if {
	d := f.decide(granted(bad_prefix, [f.exception("exc-1", "AUTHORIZED_PREFIX_REQUIRED", {})]))
	d.outcome == "ALLOW"
	count(d.exemptedFindings) == 1
	g := d.exemptedFindings[0]
	g.grantKind == "PRINCIPAL_EXCEPTION"
	g.grantId == "exc-1"
	g.grantRevision == 1
}

test_exception_for_another_policy_does_not_apply if {
	f.decide(granted(bad_prefix, [f.exception("exc-1", "TOPIC_NAME_PATTERN", {})])).outcome == "DENY"
}

# T09: expired, not yet valid, or out of scope.
test_exception_outside_its_validity_does_not_apply if {
	expired := object.union(f.exception("exc-1", "AUTHORIZED_PREFIX_REQUIRED", {}), {"expiresAt": "2026-05-01T00:00:00Z"})
	f.decide(granted(bad_prefix, [expired])).outcome == "DENY"
	future := object.union(f.exception("exc-1", "AUTHORIZED_PREFIX_REQUIRED", {}), {"validFrom": "2026-07-01T00:00:00Z"})
	f.decide(granted(bad_prefix, [future])).outcome == "DENY"
}

test_exception_scope_selectors if {
	other_env := f.exception("exc-1", "AUTHORIZED_PREFIX_REQUIRED", {"environments": {"mode": "EXACT", "ids": ["production"]}})
	f.decide(granted(bad_prefix, [other_env])).outcome == "DENY"
	other_repo := f.exception("exc-1", "AUTHORIZED_PREFIX_REQUIRED", {"repositories": {"mode": "EXACT", "ids": ["repo-z"]}})
	f.decide(granted(bad_prefix, [other_repo])).outcome == "DENY"
	prefix := f.exception("exc-1", "AUTHORIZED_PREFIX_REQUIRED", {"resourceType": "TOPIC", "resourceSelector": {"type": "PREFIX", "value": "other."}, "environments": {"mode": "EXACT", "ids": ["development"]}})
	f.decide(granted(bad_prefix, [prefix])).outcome == "ALLOW"
	exact_other := f.exception("exc-1", "AUTHORIZED_PREFIX_REQUIRED", {"resourceSelector": {"type": "EXACT", "value": "other.payments"}})
	f.decide(granted(bad_prefix, [exact_other])).outcome == "DENY"
	exact := f.exception("exc-1", "AUTHORIZED_PREFIX_REQUIRED", {"resourceSelector": {"type": "EXACT", "value": "other.orders"}})
	f.decide(granted(bad_prefix, [exact])).outcome == "ALLOW"
	empty_prefix := f.exception("exc-1", "AUTHORIZED_PREFIX_REQUIRED", {"resourceSelector": {"type": "PREFIX", "value": ""}})
	f.decide(granted(bad_prefix, [empty_prefix])).outcome == "DENY"
	wrong_type := f.exception("exc-1", "AUTHORIZED_PREFIX_REQUIRED", {"resourceType": "RBAC"})
	f.decide(granted(bad_prefix, [wrong_type])).outcome == "DENY"
	plan_only := f.exception("exc-1", "AUTHORIZED_PREFIX_REQUIRED", {"stages": ["ACTION_PLAN"]})
	f.decide(granted(bad_prefix, [plan_only])).outcome == "DENY"
}

test_exception_operations_apply_to_plan_findings if {
	inp := f.plan("development", [f.create_topic("other.orders", 6)])
	updates := f.exception("exc-1", "AUTHORIZED_PREFIX_REQUIRED", {"operations": ["UPDATE"]})
	f.decide(granted(inp, [updates])).outcome == "DENY"
	creates := f.exception("exc-1", "AUTHORIZED_PREFIX_REQUIRED", {"operations": ["CREATE"]})
	f.decide(granted(inp, [creates])).outcome == "ALLOW"

	# A finding on the manifest has no operation yet: the restriction does not exclude it.
	f.decide(granted(bad_prefix, [creates])).outcome == "ALLOW"
}

test_exception_subjects if {
	base := f.exception("exc-1", "AUTHORIZED_PREFIX_REQUIRED", {})
	other_team := object.union(base, {"subject": {"teamId": "team-b"}})
	f.decide(granted(bad_prefix, [other_team])).outcome == "DENY"
	alice := object.union(base, {"subjectType": "PRINCIPAL", "subject": {"issuer": "idp", "subject": "alice"}})
	f.decide(granted(bad_prefix, [alice])).outcome == "ALLOW"
	bob := object.union(base, {"subjectType": "PRINCIPAL", "subject": {"subject": "bob"}})
	f.decide(granted(bad_prefix, [bob])).outcome == "DENY"
	other_issuer := object.union(base, {"subjectType": "PRINCIPAL", "subject": {"issuer": "elsewhere", "subject": "alice"}})
	f.decide(granted(bad_prefix, [other_issuer])).outcome == "DENY"
}

test_exception_constraint_and_semantics_must_match if {
	base := f.exception("exc-1", "AUTHORIZED_PREFIX_REQUIRED", {})
	f.decide(granted(bad_prefix, [object.union(base, {"constraintKey": "AUTHORIZED_PREFIX"})])).outcome == "ALLOW"
	f.decide(granted(bad_prefix, [object.union(base, {"constraintKey": "SOMETHING_ELSE"})])).outcome == "DENY"
	f.decide(granted(bad_prefix, [object.union(base, {"policySemanticsVersion": "2"})])).outcome == "DENY"
}

test_lowest_exception_id_is_chosen if {
	d := f.decide(granted(bad_prefix, [f.exception("exc-9", "AUTHORIZED_PREFIX_REQUIRED", {}), f.exception("exc-2", "AUTHORIZED_PREFIX_REQUIRED", {})]))
	d.exemptedFindings[0].grantId == "exc-2"
}

test_exception_never_waives_an_approval if {
	inp := granted(f.plan("production", [f.delete_topic("team-a.old")]), [f.exception("exc-1", "PROD_TOPIC_DELETE_REQUIRES_APPROVAL", {})])
	f.decide(inp).outcome == "REQUIRE_APPROVAL"
}

# ---- legacy exemptions of existing resources

legacy_name := f.exemption("rule-1", "legacy-orders", "inc-1", "AUTHORIZED_PREFIX_REQUIRED", "AUTHORIZED_PREFIX", "/name", "PRESERVE_EXACT", "legacy-orders")

update_legacy := f.plan("development", [f.update_topic("legacy-orders", "inc-1", {"partitions": "8"})])

# A05 / T05: an existing non-compliant name is kept under its exact exemption, and only that finding is exempted.
test_existing_name_is_preserved_by_its_exemption if {
	d := f.decide(exempt(update_legacy, [legacy_name]))
	d.outcome == "ALLOW"
	d.exemptedFindings == [{
		"findingKey": "AUTHORIZED_PREFIX_REQUIRED:AUTHORIZED_PREFIX:ACTION_PLAN:TOPIC:development/legacy-orders:inc-1:/name:UPDATE:update-legacy-orders",
		"grantKind": "RESOURCE_LEGACY", "grantId": "rule-1", "grantRevision": 4,
	}]
}

test_exemption_covers_only_its_own_constraint if {
	both := f.plan("development", [f.update_topic("Legacy_Orders", "inc-1", {"partitions": "8"})])
	rule := f.exemption("rule-1", "Legacy_Orders", "inc-1", "AUTHORIZED_PREFIX_REQUIRED", "AUTHORIZED_PREFIX", "/name", "PRESERVE_EXACT", "Legacy_Orders")
	d := f.decide(exempt(both, [rule]))
	d.outcome == "DENY"
	{b.policyId | some b in d.blockingFindings} == {"TOPIC_NAME_PATTERN"}
}

# A06 / T08: the same name recreated is a new lifetime; the old exemption does not apply.
test_recreated_resource_gets_no_legacy_exemption if {
	recreated := f.plan("development", [f.create_topic("legacy-orders", 6)])
	f.decide(exempt(recreated, [legacy_name])).outcome == "DENY"
	other_lifetime := f.plan("development", [f.update_topic("legacy-orders", "inc-2", {"partitions": "8"})])
	f.decide(exempt(other_lifetime, [legacy_name])).outcome == "DENY"
}

test_exemption_must_be_in_force_and_of_this_team if {
	f.decide(exempt(update_legacy, [object.union(legacy_name, {"expiresAt": "2026-05-01T00:00:00Z"})])).outcome == "DENY"
	f.decide(exempt(update_legacy, [object.union(legacy_name, {"validFrom": "2026-07-01T00:00:00Z"})])).outcome == "DENY"
	f.decide(exempt(update_legacy, [object.union(legacy_name, {"teamId": "team-b"})])).outcome == "DENY"
	f.decide(exempt(update_legacy, [object.union(legacy_name, {"toleratedCondition": "another-name"})])).outcome == "DENY"
	f.decide(exempt(update_legacy, [object.union(legacy_name, {"comparisonStrategy": "MAXIMUM_BOUND"})])).outcome == "DENY"
	f.decide(exempt(update_legacy, [object.union(legacy_name, {"validFrom": "2026-01-01T00:00:00Z", "expiresAt": "2026-12-01T00:00:00Z"})])).outcome == "ALLOW"
}

retention_rule(tolerated_days) := f.exemption("rule-2", "team-a.audit", "inc-7", "TOPIC_RETENTION_LIMIT", "MAX_RETENTION", "/configuration/retention.ms", "MAXIMUM_BOUND", tolerated_days * f.day)

retention_change(to_days) := f.plan("development", [f.update_topic("team-a.audit", "inc-7", f.retention_patch(to_days))])

# A07 / T06 / T07: under a 30-day allowance 20 days is an improvement. The allowance is the bound: once it is tightened
# to 20 days, 25 days is a regression.
test_legacy_retention_may_improve_but_not_regress if {
	improved := f.decide(exempt(retention_change(20), [retention_rule(30)]))
	improved.outcome == "ALLOW"
	improved.proposedExemptionUpdates == [{
		"grantId": "rule-2", "grantRevision": 4, "transition": "TIGHTEN", "newToleratedCondition": 20 * f.day,
		"confirmWhen": {"actionId": "update-team-a.audit", "incarnationId": "inc-7", "propertyPath": "/configuration/retention.ms", "value": 20 * f.day},
	}]
	f.decide(exempt(retention_change(25), [retention_rule(30)])).outcome == "ALLOW"
	f.decide(exempt(retention_change(25), [retention_rule(20)])).outcome == "DENY"
	unchanged := f.decide(exempt(retention_change(30), [retention_rule(30)]))
	unchanged.outcome == "ALLOW"
	count(unchanged.proposedExemptionUpdates) == 0
}

# A09: the plan brings the retention under the limit. No rule reports the constraint any more, so the exemption rule is
# proposed for remediation, to be applied once the backend confirms that update on that lifetime.
test_a_plan_that_makes_the_resource_compliant_proposes_remediation if {
	compliant := f.decide(exempt(retention_change(1), [retention_rule(30)]))
	compliant.outcome == "ALLOW"
	compliant.proposedExemptionUpdates == [{
		"grantId": "rule-2", "grantRevision": 4, "transition": "REMEDIATED",
		"confirmWhen": {"actionId": "update-team-a.audit", "incarnationId": "inc-7", "propertyPath": "/configuration/retention.ms"},
	}]

	# Another lifetime of the same name, another resource, or a policy the release no longer carries: nothing is proposed.
	other_lifetime := f.exemption("rule-2", "team-a.audit", "inc-8", "TOPIC_RETENTION_LIMIT", "MAX_RETENTION", "/configuration/retention.ms", "MAXIMUM_BOUND", 30 * f.day)
	count(f.decide(exempt(retention_change(1), [other_lifetime])).proposedExemptionUpdates) == 0
	other_resource := f.exemption("rule-2", "team-a.other", "inc-7", "TOPIC_RETENTION_LIMIT", "MAX_RETENTION", "/configuration/retention.ms", "MAXIMUM_BOUND", 30 * f.day)
	count(f.decide(exempt(retention_change(1), [other_resource])).proposedExemptionUpdates) == 0
	unknown_policy := f.exemption("rule-2", "team-a.audit", "inc-7", "POLICY_NO_LONGER_SHIPPED", "MAX_RETENTION", "/configuration/retention.ms", "MAXIMUM_BOUND", 30 * f.day)
	count(f.decide(exempt(retention_change(1), [unknown_policy])).proposedExemptionUpdates) == 0
}

# Deleting the resource ends its lifetime: every rule of that lifetime is proposed for retirement.
test_deleting_the_resource_proposes_retiring_its_exemption_rules if {
	rule := f.exemption("rule-9", "team-a.audit", "inc-team-a.audit", "TOPIC_RETENTION_LIMIT", "MAX_RETENTION", "/configuration/retention.ms", "MAXIMUM_BOUND", 30 * f.day)
	d := f.decide(exempt(f.plan("development", [f.delete_topic("team-a.audit")]), [rule]))
	d.outcome == "ALLOW"
	d.proposedExemptionUpdates == [{
		"grantId": "rule-9", "grantRevision": 4, "transition": "RETIRED",
		"confirmWhen": {"actionId": "delete-team-a.audit", "incarnationId": "inc-team-a.audit"},
	}]
}

# A08: whatever the resource was changed to out of band, the 30-day allowance is not enlarged.
test_drift_does_not_enlarge_the_exemption if {
	f.decide(exempt(retention_change(33), [retention_rule(30)])).outcome == "DENY"
	f.decide(exempt(retention_change(30), [retention_rule(30)])).outcome == "ALLOW"
}

# An update that does not set the exempted property proves nothing about it: the rule is neither used nor remediated.
test_update_of_another_property_leaves_the_exemption_alone if {
	d := f.decide(exempt(f.plan("development", [f.update_topic("team-a.audit", "inc-7", {"partitions": "8"})]), [retention_rule(30)]))
	d.outcome == "ALLOW"
	count(d.exemptedFindings) == 0
	count(d.proposedExemptionUpdates) == 0
}

test_unlimited_retention_is_never_an_improvement if {
	inp := f.plan("development", [f.update_topic("team-a.audit", "inc-7", {"config.retention.ms": "-1"})])
	f.decide(exempt(inp, [retention_rule(30)])).outcome == "DENY"
}

test_a_compliant_value_raises_no_finding if {
	d := f.decide(exempt(retention_change(7), [retention_rule(30)]))
	d.outcome == "ALLOW"
	count(d.exemptedFindings) == 0
}

# While the manifest is admitted, a name that an active exemption covers is deferred to the plan stage.
test_exempted_name_is_deferred_at_admission if {
	inp := f.request("development", [f.topic("legacy-orders", 6)], [])
	f.decide(inp).outcome == "DENY"
	d := f.decide(exempt(inp, [legacy_name]))
	d.outcome == "ALLOW"
	count(d.exemptedFindings) == 0
	some c in d.deferredChecks
	c.policyId == "AUTHORIZED_PREFIX_REQUIRED"
	contains(c.reason, "TOPIC:development/legacy-orders")
}

test_legacy_exemption_is_preferred_over_an_exception if {
	d := f.decide(granted(exempt(update_legacy, [legacy_name]), [f.exception("exc-1", "AUTHORIZED_PREFIX_REQUIRED", {})]))
	d.exemptedFindings[0].grantKind == "RESOURCE_LEGACY"
}

strategy(name, tolerated, details) := x if {
	x := data.governance.core.exceptions.preserved(name, tolerated, details)
} else := false

test_comparison_strategies if {
	strategy("PRESERVE_EXACT", "x", {"proposed": "x"})
	not strategy("PRESERVE_EXACT", "x", {"proposed": "y"})
	strategy("MAXIMUM_BOUND", 30, {"proposed": 20})
	not strategy("MAXIMUM_BOUND", 30, {"proposed": 31})
	not strategy("MAXIMUM_BOUND", 30, {"proposed": null})
	strategy("MINIMUM_BOUND", 2, {"proposed": 3})
	not strategy("MINIMUM_BOUND", 3, {"proposed": 2})
	strategy("PERMISSION_SUBSET", ["read", "write"], {"proposed": ["read"]})
	not strategy("PERMISSION_SUBSET", ["read"], {"proposed": ["read", "write"]})
	not strategy("NOT_EXEMPTABLE", 1, {"proposed": 1})
}
