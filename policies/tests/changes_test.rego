package governance.changes_test

import data.governance.fixtures as f

test_topic_deletion_allowed_where_enabled if {
	f.decide(f.plan("development", [f.delete_topic("team-a.old")])).outcome == "ALLOW"
}

test_removals_restricted_by_environment if {
	inp := f.plan("production", [f.remove("RBAC", "a#b#c"), f.remove("IDENTITY_POOL", "pool-a")])
	f.blocked(inp) == {"RBAC_REVOKE_RESTRICTED", "IDENTITY_POOL_DELETE_RESTRICTED"}
	limited := f.with_parameters(f.plan("staging", [f.delete_topic("team-a.old")]), {"destructive": object.union(f.config.destructive, {"topicDeleteAllowedEnvironments": ["development"]})})
	f.blocked(limited) == {"TOPIC_DELETE_RESTRICTED"}
}

test_production_topic_deletion_requires_approval if {
	d := f.decide(f.plan("production", [f.delete_topic("team-a.old")]))
	d.outcome == "REQUIRE_APPROVAL"
	count(d.approvalRequirements) == 1
	r := d.approvalRequirements[0]
	r.requirementId == "PROD_TOPIC_DELETE_REQUIRES_APPROVAL"
	r.target == {"kind": "PLAN", "manifestDigest": f.manifest_digest, "planDigest": f.plan_digest}
	r.quorum == 1
	r.requesterMayApprove == false
	count(r.findingKeys) == 1
}

test_requirement_settings_come_from_parameters if {
	inp := f.with_parameters(f.plan("production", [f.delete_topic("team-a.old")]), {"approvals": object.union(f.config.approvals, {"requirements": {"PROD_TOPIC_DELETE_REQUIRES_APPROVAL": {"quorum": 2, "eligibleGroups": ["platform-admin"], "expiresAfterSeconds": 3600}}})})
	r := f.decide(inp).approvalRequirements[0]
	r.quorum == 2
	r.eligibleGroups == ["platform-admin"]
	r.expiresAfterSeconds == 3600
}

test_approval_defaults_apply_to_every_policy_and_one_policy_can_override_them if {
	defaults := {"eligibleGroups": ["team-lead"], "quorum": 2, "requesterMayApprove": true, "expiresAfterSeconds": 600}
	inp := f.with_parameters(f.plan("production", [f.delete_topic("team-a.old")]), {"approvals": object.union(f.config.approvals, {"defaults": defaults})})
	r := f.decide(inp).approvalRequirements[0]
	r.eligibleGroups == ["team-lead"]
	r.quorum == 2
	r.requesterMayApprove == true
	r.expiresAfterSeconds == 600

	overridden := f.with_parameters(f.plan("production", [f.delete_topic("team-a.old")]), {"approvals": object.union(f.config.approvals, {
		"defaults": defaults,
		"requirements": {"PROD_TOPIC_DELETE_REQUIRES_APPROVAL": {"quorum": 1}},
	})})
	o := f.decide(overridden).approvalRequirements[0]
	o.quorum == 1
	o.eligibleGroups == ["team-lead"]
}

test_high_impact_plan_requires_approval if {
	d := f.decide(f.plan("staging", [f.create_topic("team-a.one", 30), f.create_topic("team-a.two", 30)]))
	d.outcome == "REQUIRE_APPROVAL"
	d.approvalRequirements[0].requirementId == "HIGH_IMPACT_CHANGE_REQUIRES_APPROVAL"
}

test_sensitive_role_requires_approval_bound_to_the_manifest if {
	d := f.decide(f.request("production", [], [f.binding("User:sa", "Topic:team-a.orders", "DeveloperManage")]))
	d.outcome == "REQUIRE_APPROVAL"
	d.approvalRequirements[0].target == {"kind": "MANIFEST", "manifestDigest": f.manifest_digest, "planDigest": null}
}

test_denial_wins_over_approval if {
	d := f.decide(f.plan("production", [f.delete_topic("team-a.old"), f.create_topic("other.orders", 6)]))
	d.outcome == "DENY"
	count(d.approvalRequirements) == 1
}

test_shadow_approval_policy_opens_no_requirement if {
	inp := f.with_configuration(f.plan("production", [f.delete_topic("team-a.old")]), {"enforcement": {"PROD_TOPIC_DELETE_REQUIRES_APPROVAL": "shadow"}})
	d := f.decide(inp)
	d.outcome == "ALLOW"
	count(d.approvalRequirements) == 0
	{s.policyId | some s in d.shadowFindings} == {"PROD_TOPIC_DELETE_REQUIRES_APPROVAL"}
}

# ---- approval evidence

evidence(approvers, overrides) := object.union(
	{
		"approvalCaseId": "case-1", "requirementId": "PROD_TOPIC_DELETE_REQUIRES_APPROVAL", "requirementVersion": 1,
		"target": {"kind": "PLAN", "manifestDigest": f.manifest_digest, "planDigest": f.plan_digest},
		"approvers": approvers, "completedAt": "2026-05-31T00:00:00Z", "expiresAt": null,
	},
	overrides,
)

approver(subject) := {"issuer": "idp", "subject": subject, "decidedAt": "2026-05-31T00:00:00Z", "groups": ["governance-approver"]}

with_evidence(ev) := object.union(f.plan("production", [f.delete_topic("team-a.old")]), {"approvalEvidence": [ev]})

# T17: a satisfied requirement lets the same plan through.
test_matching_evidence_satisfies_the_requirement if {
	d := f.decide(with_evidence(evidence([approver("bob")], {})))
	d.outcome == "ALLOW"
	d.satisfiedRequirements == [{"requirementId": "PROD_TOPIC_DELETE_REQUIRES_APPROVAL", "approvalCaseId": "case-1"}]
}

# A18 / T18: evidence for another plan does not authorize this one.
test_evidence_for_another_plan_does_not_count if {
	other := evidence([approver("bob")], {"target": {"kind": "PLAN", "manifestDigest": f.manifest_digest, "planDigest": "3333333333333333333333333333333333333333333333333333333333333333"}})
	f.decide(with_evidence(other)).outcome == "REQUIRE_APPROVAL"
}

# A16: the requester's own approval does not count.
test_requester_cannot_approve_own_request if {
	f.decide(with_evidence(evidence([approver("alice")], {}))).outcome == "REQUIRE_APPROVAL"
}

test_expired_or_ineligible_evidence_does_not_count if {
	f.decide(with_evidence(evidence([approver("bob")], {"expiresAt": "2026-05-31T12:00:00Z"}))).outcome == "REQUIRE_APPROVAL"
	outsider := object.union(approver("bob"), {"groups": ["someone-else"]})
	f.decide(with_evidence(evidence([outsider], {}))).outcome == "REQUIRE_APPROVAL"
	f.decide(with_evidence(evidence([approver("bob")], {"requirementVersion": 2}))).outcome == "REQUIRE_APPROVAL"
}

test_quorum_counts_distinct_approvers if {
	inp := f.with_parameters(with_evidence(evidence([approver("bob"), approver("bob")], {})), {"approvals": object.union(f.config.approvals, {"requirements": {"PROD_TOPIC_DELETE_REQUIRES_APPROVAL": {"quorum": 2}}})})
	f.decide(inp).outcome == "REQUIRE_APPROVAL"
	two := f.with_parameters(with_evidence(evidence([approver("bob"), approver("carol")], {})), {"approvals": object.union(f.config.approvals, {"requirements": {"PROD_TOPIC_DELETE_REQUIRES_APPROVAL": {"quorum": 2}}})})
	f.decide(two).outcome == "ALLOW"
}
