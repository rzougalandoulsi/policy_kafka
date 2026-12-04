package governance.core.exceptions

import data.governance.core.lib as h

# Grant resolution. Governance selects candidate grants from its database (ordinary exceptions for the caller and
# team, resource exemptions for the resources the detection pass reported) and passes them in input; whether one
# applies is decided here. A finding accepts only the grant kinds its policy lists, and one grant is chosen per
# finding: a legacy exemption first, then the ordinary exception with the lowest id.

now_ns := time.parse_rfc3339_ns(input.evaluation.time)

grant(f) := {"findingKey": f.findingKey, "grantKind": g[3], "grantId": g[1], "grantRevision": g[2]} if {
	candidates := legacy(f) | ordinary(f)
	count(candidates) > 0
	g := sort(candidates)[0]
}

legacy(f) := {[0, x.id, x.revision, "RESOURCE_LEGACY"] |
	some x in input.resourceExemptions
	legacy_applies(x, f)
}

ordinary(f) := {[1, e.id, e.revision, "PRINCIPAL_EXCEPTION"] |
	some e in input.exceptions
	exception_applies(e, f)
}

# ---- ordinary exceptions: explicit permission to deviate, for a principal or a team, inside a scope

exception_applies(e, f) if {
	"PRINCIPAL_EXCEPTION" in f.grantKindsAccepted
	f.effect == "DENY"
	e.policyId == f.policyId
	e.policySemanticsVersion == f.policySemanticsVersion
	constraint_matches(e.constraintKey, f.constraintKey)
	object.get(e, "teamId", h.team_id) == h.team_id
	subject_matches(e)
	now_ns >= time.parse_rfc3339_ns(e.validFrom)
	now_ns < time.parse_rfc3339_ns(e.expiresAt)
	scope_matches(e.scope, f)
}

constraint_matches(key, _) if key == "*"

constraint_matches(key, constraint) if key == constraint

subject_matches(e) if {
	e.subjectType == "TEAM"
	e.subject.teamId == h.team_id
}

subject_matches(e) if {
	e.subjectType == "PRINCIPAL"
	e.subject.subject == input.principal.subject
	object.get(e.subject, "issuer", input.principal.issuer) == input.principal.issuer
}

scope_matches(s, f) if {
	selects(object.get(s, "environments", {"mode": "ANY"}), h.env)
	selects(object.get(s, "repositories", {"mode": "ANY"}), object.get(input.request, "repositoryId", null))
	object.get(s, "resourceType", f.resourceType) == f.resourceType
	resource_matches(object.get(s, "resourceSelector", {"type": "ANY"}), f)
	listed(object.get(s, "stages", []), h.stage)
	operation_matches(object.get(s, "operations", []), f.operation)
}

selects(selector, _) if selector.mode == "ANY"

selects(selector, value) if {
	selector.mode == "EXACT"
	value in selector.ids
}

# Selectors apply to the name of the subject (the resource key without its environment namespace).
subject_name(f) := object.get(f.details, "resourceName", f.subjectKey)

resource_matches(selector, _) if selector.type == "ANY"

resource_matches(selector, f) if {
	selector.type == "EXACT"
	selector.value == subject_name(f)
}

resource_matches(selector, f) if {
	selector.type == "PREFIX"
	selector.value != ""
	startswith(subject_name(f), selector.value)
}

listed(values, _) if count(values) == 0

listed(values, value) if value in values

# A finding on the manifest has no operation yet; an operation restriction then does not exclude it.
operation_matches(operations, _) if count(operations) == 0

operation_matches(operations, operation) if {
	count(operations) > 0
	operation == null
}

operation_matches(operations, operation) if operation in operations

# ---- resource exemptions: an already accepted condition of one resource lifetime, kept or improved, never worse

legacy_applies(x, f) if {
	h.stage_plan
	f.actionId != null
	f.operation != "CREATE"
	f.incarnationId != null
	x.incarnationId == f.incarnationId
	identifies(x, f)
	x.comparisonStrategy == object.get(f.details, "legacyStrategy", "NOT_EXEMPTABLE")
	preserved(x.comparisonStrategy, object.get(x, "toleratedCondition", null), f.details)
}

# The exemption names this finding: same team, resource, policy meaning, constraint and property, and is in force.
identifies(x, f) if {
	"RESOURCE_LEGACY" in f.grantKindsAccepted
	f.effect == "DENY"
	x.status == "ACTIVE"
	x.teamId == h.team_id
	object.get(x, "environmentId", h.env) == h.env
	x.resourceType == f.resourceType
	x.resourceKey == f.resourceKey
	x.policyId == f.policyId
	x.policySemanticsVersion == f.policySemanticsVersion
	x.constraintKey == f.constraintKey
	x.propertyPath == f.propertyPath
	started(x)
	not ended(x)
}

started(x) if not x.validFrom

started(x) if now_ns >= time.parse_rfc3339_ns(x.validFrom)

ended(x) if {
	object.get(x, "expiresAt", null) != null
	now_ns >= time.parse_rfc3339_ns(x.expiresAt)
}

# The rule that raised the finding supplies the normalised value the action proposes. It is compared with what the
# exemption tolerates: that value is the bound, and Governance tightens it each time a confirmed execution improves it.
# No confirmed state comes with an action, so nothing else is compared.
preserved("PRESERVE_EXACT", tolerated, d) if {
	tolerated != null
	d.proposed == tolerated
}

preserved("MAXIMUM_BOUND", tolerated, d) if {
	is_number(d.proposed)
	is_number(tolerated)
	d.proposed <= tolerated
}

preserved("MINIMUM_BOUND", tolerated, d) if {
	is_number(d.proposed)
	is_number(tolerated)
	d.proposed >= tolerated
}

preserved("PERMISSION_SUBSET", tolerated, d) if {
	is_array(d.proposed)
	is_array(tolerated)
	count({p | some p in d.proposed} - {p | some p in tolerated}) == 0
}

# While the manifest is admitted there is no incarnation yet. A finding that an active exemption
# names is then deferred to the plan stage instead of rejecting a possibly grandfathered resource.
deferred(f) if {
	h.stage_manifest
	some x in input.resourceExemptions
	identifies(x, f)
}

# A bound that the plan improves can be tightened, but only once the backend confirms the new value.
tightening(f) := {
	"grantId": x.id,
	"grantRevision": x.revision,
	"transition": "TIGHTEN",
	"newToleratedCondition": f.details.proposed,
	"confirmWhen": {"actionId": f.actionId, "incarnationId": f.incarnationId, "propertyPath": f.propertyPath, "value": f.details.proposed},
} if {
	g := grant(f)
	g.grantKind == "RESOURCE_LEGACY"
	some x in input.resourceExemptions
	x.id == g.grantId
	x.comparisonStrategy in {"MAXIMUM_BOUND", "MINIMUM_BOUND"}
	f.details.proposed != x.toleratedCondition
}

# An exemption rule ends with the condition it tolerated. Two cases, both proposed here and applied by Governance only
# once the backend confirms the action on that same resource lifetime:
#   RETIRED     the plan deletes the resource: its lifetime ends and nothing of it is grandfathered any more;
#   REMEDIATED  the plan updates the exempted property of the resource and no rule reports the constraint on it any
#               more (enforced or in shadow), although the policy is still part of the evaluated release: the resource
#               became compliant. An update that does not set that property proves nothing about it.
# A rule whose policy is not in the catalogue is left alone: its silence proves nothing.
retirements(all_findings, catalog_ids) := deleted_resource | remediated(all_findings, catalog_ids)

deleted_resource contains {
	"grantId": x.id,
	"grantRevision": x.revision,
	"transition": "RETIRED",
	"confirmWhen": {"actionId": a.actionId, "incarnationId": x.incarnationId},
} if {
	h.stage_plan
	some x in input.resourceExemptions
	some a in input.plan.actions
	acts_on(a, x)
	a.operation == "DELETE"
}

remediated(all_findings, catalog_ids) := {u |
	h.stage_plan
	some x in input.resourceExemptions
	x.policyId in catalog_ids
	some a in input.plan.actions
	acts_on(a, x)
	a.operation == "UPDATE"
	sets(a, x.propertyPath)
	not still_reported(x, all_findings)
	u := {
		"grantId": x.id,
		"grantRevision": x.revision,
		"transition": "REMEDIATED",
		"confirmWhen": {"actionId": a.actionId, "incarnationId": x.incarnationId, "propertyPath": x.propertyPath},
	}
}

# The payload key that carries a property: "/partitions" is "partitions", "/configuration/retention.ms" is
# "config.retention.ms".
payload_key(path) := replace(trim_prefix(path, "/"), "configuration/", "config.")

sets(a, path) if h.prop(a, payload_key(path)) != null

acts_on(a, x) if {
	x.status == "ACTIVE"
	x.teamId == h.team_id
	h.rtype(a) == x.resourceType
	a.resource.key == x.resourceKey
	a.resource.incarnationId == x.incarnationId
}

still_reported(x, all_findings) if {
	some f in all_findings
	f.policyId == x.policyId
	f.constraintKey == x.constraintKey
	f.propertyPath == x.propertyPath
	f.resourceType == x.resourceType
	f.resourceKey == x.resourceKey
}
