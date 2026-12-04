package governance.quotas

import data.governance.quotas.lib as h

# Team quotas (input contract 4.0). Governance supplies the effective limit of every metric
# (configuration.quotas[metric]); the usage facts say what the team consumes before the change, after it, and at the
# worst moment of its execution (removals are not credited before they are confirmed). A metric without a limit is not
# checked; a limit without usage facts is missing context at the plan stage, never an unlimited quota.

# TEAM_QUOTA_EXCEEDED
violations contains h.finding({
	"policyId": "TEAM_QUOTA_EXCEEDED",
	"constraintKey": metric,
	"subjectKind": "TEAM_QUOTA",
	"subjectKey": sprintf("%s:%s:%s", [h.team_id, metric, q.scope]),
	"resourceType": "QUOTA",
	"grantKinds": h.ordinary_grant_kind,
	"message": sprintf("team '%s' would use %v %s but its quota is %v (%v before this change, %v after, %v at the peak of its execution)", [
		h.team_id, worst, metric, q.limit, u.before, u.after, u.executionPeak,
	]),
	"details": {"resourceName": metric, "limit": q.limit, "scope": q.scope, "before": u.before, "after": u.after, "executionPeak": u.executionPeak},
}) if {
	some metric, q in input.configuration.quotas
	u := input.facts.usage[metric]
	worst := max([u.after, u.executionPeak])
	worst > q.limit
}

# MAX_PARTITIONS_PER_PLAN: partitions added by one plan
violations contains h.finding({
	"policyId": "MAX_PARTITIONS_PER_PLAN",
	"constraintKey": "MAX_PARTITIONS_PER_PLAN",
	"subjectKind": "REPOSITORY",
	"subjectKey": input.request.repositoryId,
	"resourceType": "PLAN",
	"grantKinds": h.ordinary_grant_kind,
	"message": sprintf("plan creates %d partitions, maximum is %d", [partitions_added, h.limit("maxPartitionsPerPlan")]),
	"details": {"resourceName": input.plan.id, "proposed": partitions_added, "limit": h.limit("maxPartitionsPerPlan")},
}) if {
	h.stage_plan
	partitions_added > h.limit("maxPartitionsPerPlan")
}

# Partitions the plan adds, read from the usage facts: the peak of the execution is the confirmed usage plus every
# allocation of the plan, removals not credited. The actions cannot tell: an update says how many partitions the topic
# gets, not how many it had.
partitions_added := u.executionPeak - u.before if {
	u := input.facts.usage.TOPIC_PARTITIONS
}

usage_missing contains "usage:TOPIC_PARTITIONS" if {
	h.stage_plan
	not is_object(object.get(input.facts, ["usage", "TOPIC_PARTITIONS"], null))
}

# ---- bundle contract

contract_version := "4.0"

approval_requirements := set()

deferred_checks := h.deferred(catalog)

missing_context := h.missing_parameters([["limits", "maxPartitionsPerPlan"]]) | usage_missing

catalog := [
	{"policyId": "TEAM_QUOTA_EXCEEDED", "bundle": "quotas", "kind": "VIOLATION", "section": "limits", "severity": "DENY", "bypassable": true, "stages": ["MANIFEST", "ACTION_PLAN"], "resourceType": "QUOTA", "semanticsVersion": "1", "constraintKey": "*", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION"], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "TEAM", "description": "Team usage after the change, and at the peak of its execution, must stay within the team's quota for every limited metric."},
	{"policyId": "MAX_PARTITIONS_PER_PLAN", "bundle": "quotas", "kind": "VIOLATION", "section": "limits", "severity": "DENY", "bypassable": true, "stages": ["ACTION_PLAN"], "resourceType": "PLAN", "semanticsVersion": "1", "constraintKey": "MAX_PARTITIONS_PER_PLAN", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION"], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "PLAN", "description": "One plan may add at most limits.maxPartitionsPerPlan partitions in total."},
]
