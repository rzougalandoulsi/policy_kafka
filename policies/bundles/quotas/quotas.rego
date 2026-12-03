package governance.quotas

import data.governance.quotas.lib as h

# Team quotas (input contract 3.0). Governance supplies the effective limit of every metric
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

# Partitions a topic action adds: all of them for a creation, the increase for an update.
added(a) := after - before if {
	a.resource.type == "TOPIC"
	a.operation in {"CREATE", "UPDATE"}
	after := h.number(h.fact(a, "after", "partitions"))
	after != null
	before := confirmed_partitions(a)
	after > before
}

confirmed_partitions(a) := n if {
	n := h.number(h.fact(a, "before", "partitions"))
	n != null
} else := 0

# MAX_PARTITIONS_PER_PLAN: partitions added by one plan
violations contains h.finding({
	"policyId": "MAX_PARTITIONS_PER_PLAN",
	"constraintKey": "MAX_PARTITIONS_PER_PLAN",
	"subjectKind": "REPOSITORY",
	"subjectKey": input.request.repositoryId,
	"resourceType": "PLAN",
	"grantKinds": h.ordinary_grant_kind,
	"message": sprintf("plan creates %d partitions, maximum is %d", [total, h.limit("maxPartitionsPerPlan")]),
	"details": {"resourceName": input.plan.id, "proposed": total, "limit": h.limit("maxPartitionsPerPlan")},
}) if {
	h.stage_plan
	total := sum([added(a) | some a in h.actions])
	total > h.limit("maxPartitionsPerPlan")
}

# ---- bundle contract

contract_version := "3.0"

approval_requirements := set()

deferred_checks := h.deferred(catalog)

missing_context := h.missing_parameters([["limits", "maxPartitionsPerPlan"]])

catalog := [
	{"policyId": "TEAM_QUOTA_EXCEEDED", "bundle": "quotas", "kind": "VIOLATION", "section": "limits", "severity": "DENY", "bypassable": true, "stages": ["MANIFEST", "ACTION_PLAN"], "resourceType": "QUOTA", "semanticsVersion": "1", "constraintKey": "*", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION"], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "TEAM", "description": "Team usage after the change, and at the peak of its execution, must stay within the team's quota for every limited metric."},
	{"policyId": "MAX_PARTITIONS_PER_PLAN", "bundle": "quotas", "kind": "VIOLATION", "section": "limits", "severity": "DENY", "bypassable": true, "stages": ["ACTION_PLAN"], "resourceType": "PLAN", "semanticsVersion": "1", "constraintKey": "MAX_PARTITIONS_PER_PLAN", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION"], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "PLAN", "description": "One plan may add at most limits.maxPartitionsPerPlan partitions in total."},
]
