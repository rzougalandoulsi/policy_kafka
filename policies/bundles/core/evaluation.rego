package governance.core.evaluation

import data.governance.core
import data.governance.core.approvals
import data.governance.core.authz
import data.governance.core.exceptions
import data.governance.core.lib as h

# The two documents Governance queries for every evaluation (contract 3.0):
#   POST /v1/data/governance/core/evaluation/violations   detection: raw findings, obligations, coverage
#   POST /v1/data/governance/core/evaluation/decision     final: the same rules again, plus grants and approval evidence
# Both read the same base input. The final call does not trust a list of findings from the caller: it re-evaluates
# every rule and then resolves the grants and the approval evidence Governance added to the input.
#
# Outcome: any blocking denial gives DENY; otherwise any unsatisfied approval requirement gives REQUIRE_APPROVAL;
# otherwise ALLOW. An incomplete evaluation (missing bundle, parameter or fact) is never ALLOW: it reports
# evaluationComplete == false with the missing context, and Governance records a technical error.

output_contract := 3

bundle_findings(ns) := x if {
	x := data.governance[ns].violations
} else := set()

bundle_requirements(ns) := x if {
	x := data.governance[ns].approval_requirements
} else := set()

bundle_deferred(ns) := x if {
	x := data.governance[ns].deferred_checks
} else := set()

bundle_missing(ns) := x if {
	x := data.governance[ns].missing_context
} else := set()

raw_findings := authz.violations | union({bundle_findings(ns) | some ns in core.required})

findings := [pair[1] | some pair in sort([[f.findingKey, f] | some f in raw_findings])]

requirements := [pair[1] | some pair in sort([[r.requirementId, r] | some r in union({bundle_requirements(ns) | some ns in core.required})])]

groups := array.concat(["core"], [ns | some ns in core.required; core.loaded(ns); core.compatible(ns)])

# ---- coverage: anything the rules need and did not get

missing_context contains sprintf("bundle:%s", [ns]) if some ns in core.missing

missing_context contains sprintf("bundle-contract:%s", [ns]) if some ns in core.incompatible

missing_context contains m if some m in authz.missing_context

missing_context contains m if {
	some ns in core.required
	some m in bundle_missing(ns)
}

missing_context contains "plan" if {
	h.stage_plan
	not is_object(input.plan)
}

missing_context contains "facts.complete" if {
	h.stage_plan
	object.get(input.facts, "complete", false) != true
}

missing_context contains m if {
	h.stage_plan
	some m in object.get(input.facts, "missing", [])
}

missing_context contains sprintf("operation:%s", [a.actionId]) if {
	some a in h.actions
	not a.operation in {"CREATE", "UPDATE", "DELETE"}
}

missing_context contains sprintf("actionFacts:%s", [a.actionId]) if {
	some a in h.actions
	not is_object(object.get(input.facts, ["actionFacts", a.actionId], null))
}

missing_context contains sprintf("after:%s", [a.actionId]) if {
	some a in h.actions
	a.operation in {"CREATE", "UPDATE"}
	not is_object(object.get(input.facts, ["actionFacts", a.actionId, "after"], null))
}

missing_context contains sprintf("before:%s", [a.actionId]) if {
	some a in h.actions
	a.operation in {"UPDATE", "DELETE"}
	not is_object(object.get(input.facts, ["actionFacts", a.actionId, "before"], null))
}

missing_context contains sprintf("usage:%s", [metric]) if {
	h.stage_plan
	some metric, _ in input.configuration.quotas
	not is_object(object.get(input.facts, ["usage", metric], null))
}

default complete := false

complete if count(missing_context) == 0

static_deferred := union({bundle_deferred(ns) | some ns in core.required})

# ---- detection document

violations := {
	"contractVersion": output_contract,
	"evaluationComplete": complete,
	"evaluatedPolicyGroups": groups,
	"findings": findings,
	"approvalRequirements": requirements,
	"missingContext": sort(missing_context),
	"deferredChecks": sort(static_deferred),
}

# ---- final document

enforced(f) if f.enforcement == "enforce"

denials := [f | some f in findings; enforced(f); f.effect == "DENY"]

exempted := [g | some f in denials; g := exceptions.grant(f)]

legacy_deferred(f) if {
	exceptions.deferred(f)
	not exceptions.grant(f)
}

blocking := [f |
	some f in denials
	not exceptions.grant(f)
	not legacy_deferred(f)
]

outstanding := [r | some r in requirements; not approvals.satisfied_by(r)]

satisfied := [{"requirementId": r.requirementId, "approvalCaseId": c} |
	some r in requirements
	c := approvals.satisfied_by(r)
]

deferred := static_deferred | {{"policyId": f.policyId, "reason": sprintf("%s holds an active legacy exemption for this constraint; decided at ACTION_PLAN", [f.subjectKey])} |
	some f in denials
	legacy_deferred(f)
}

outcome := "DENY" if not complete

outcome := "DENY" if {
	complete
	count(blocking) > 0
}

outcome := "REQUIRE_APPROVAL" if {
	complete
	count(blocking) == 0
	count(outstanding) > 0
}

outcome := "ALLOW" if {
	complete
	count(blocking) == 0
	count(outstanding) == 0
}

decision := {
	"contractVersion": output_contract,
	"evaluationComplete": complete,
	"evaluatedPolicyGroups": groups,
	"outcome": outcome,
	"blockingFindings": blocking,
	"exemptedFindings": exempted,
	"approvalRequirements": outstanding,
	"satisfiedRequirements": satisfied,
	"warnings": [f | some f in findings; enforced(f); f.effect == "WARN"],
	"shadowFindings": [f | some f in findings; not enforced(f)],
	"missingContext": sort(missing_context),
	"deferredChecks": sort(deferred),
	"proposedExemptionUpdates": exemption_updates,
}

# What the plan would change about the exemptions it touches, each with the fact that must be confirmed first.
# Governance applies them from the evaluation that authorized the plan, after the backend confirmed the action.
exemption_updates := [pair[1] |
	some pair in sort([[sprintf("%s:%s:%s", [u.grantId, u.transition, u.confirmWhen.actionId]), u] |
		some u in ({u | some f in denials; u := exceptions.tightening(f)} | exceptions.retirements(raw_findings, core.catalog_ids))
	])
]
