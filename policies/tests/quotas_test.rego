package governance.quotas_test

import data.governance.fixtures as f

quota(limit) := {"quotas": {"TOPIC_PARTITIONS": {"scope": "ENV:development", "limit": limit, "definitionRevision": 1}}}

usage(inp, before, after, peak) := f.with_usage(inp, before, after, peak)

test_within_quota if {
	inp := usage(f.with_configuration(f.plan("development", [f.create_topic("team-a.orders", 6)]), quota(100)), 90, 96, 96)
	f.decide(inp).outcome == "ALLOW"
}

test_quota_exceeded_after_the_change if {
	inp := usage(f.with_configuration(f.plan("development", [f.create_topic("team-a.orders", 6)]), quota(100)), 96, 102, 102)
	d := f.decide(inp)
	some b in d.blockingFindings
	b.policyId == "TEAM_QUOTA_EXCEEDED"
	b.subjectKind == "TEAM_QUOTA"
	b.subjectKey == "team-a:TOPIC_PARTITIONS:ENV:development"
	b.details.limit == 100
}

# A11: a removal is not credited before it is confirmed, so the peak decides.
test_execution_peak_decides if {
	inp := usage(f.with_configuration(f.plan("development", [f.create_topic("team-a.new", 10), f.delete_topic("team-a.old")]), quota(100)), 95, 99, 105)
	"TEAM_QUOTA_EXCEEDED" in f.blocked(inp)
}

test_quota_is_checked_at_admission_when_usage_is_known if {
	inp := usage(f.with_configuration(f.request("development", [f.topic("team-a.orders", 6)], []), quota(100)), 96, 102, 102)
	"TEAM_QUOTA_EXCEEDED" in f.blocked(inp)
}

test_limit_without_usage_is_missing_context_at_plan_stage if {
	inp := f.with_configuration(f.plan("development", [f.create_topic("team-a.orders", 6)]), quota(100))
	d := f.decide(json.remove(inp, ["/facts/usage/TOPIC_PARTITIONS"]))
	d.outcome == "DENY"
	"usage:TOPIC_PARTITIONS" in d.missingContext
}

# The plan limit needs the usage facts even when the team has no partition quota: an update says what it sets, not
# how many partitions it adds.
test_plan_limit_without_usage_is_missing_context if {
	d := f.decide(json.remove(f.plan("development", [f.create_topic("team-a.orders", 6)]), ["/facts/usage/TOPIC_PARTITIONS"]))
	d.outcome == "DENY"
	d.missingContext == ["usage:TOPIC_PARTITIONS"]
}

# Two creations of 12 and an update from 2 to 12: the peak of the execution is 34 above the confirmed usage.
test_partitions_added_by_one_plan if {
	actions := [
		f.create_topic("team-a.one", 12),
		f.create_topic("team-a.two", 12),
		f.update_topic("team-a.three", "inc-3", {"partitions": "12"}),
	]
	inp := usage(f.with_parameters(f.plan("staging", actions), {"limits": object.union(f.config.limits, {"maxPartitionsPerPlan": 30})}), 40, 74, 74)
	some b in f.decide(inp).blockingFindings
	b.policyId == "MAX_PARTITIONS_PER_PLAN"
	b.details.proposed == 34
}

test_update_without_more_partitions_adds_nothing if {
	actions := [f.update_topic("team-a.three", "inc-3", {"partitions": "12"})]
	inp := usage(f.with_parameters(f.plan("staging", actions), {"limits": object.union(f.config.limits, {"maxPartitionsPerPlan": 1})}), 40, 40, 40)
	not "MAX_PARTITIONS_PER_PLAN" in f.blocked(inp)
}

# A removal frees nothing before it is confirmed: only what the plan adds counts.
test_removals_do_not_offset_the_partitions_a_plan_adds if {
	actions := [f.create_topic("team-a.new", 10), f.delete_topic("team-a.old")]
	inp := usage(f.with_parameters(f.plan("staging", actions), {"limits": object.union(f.config.limits, {"maxPartitionsPerPlan": 8})}), 40, 38, 50)
	"MAX_PARTITIONS_PER_PLAN" in f.blocked(inp)
}
