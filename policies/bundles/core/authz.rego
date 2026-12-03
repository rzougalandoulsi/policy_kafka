package governance.core.authz

import data.governance.core.lib as h

# Global prohibitions: findings that no exception, exemption or approval can lift (no grant kind is accepted).

# RBAC_ADMIN_ROLE_FORBIDDEN: administrative roles can never be requested. Checked on the manifest at both stages.
violations contains h.finding(object.union(h.declared("RBAC", h.binding_key(b)), {
	"policyId": "RBAC_ADMIN_ROLE_FORBIDDEN",
	"constraintKey": "FORBIDDEN_ROLE",
	"propertyPath": "/role",
	"message": sprintf("role '%s' is an administrative role and can never be granted through manifests", [b.role]),
	"details": {"resourceName": h.binding_key(b), "role": b.role},
})) if {
	some b in h.bindings
	b.role in h.config.rbac.forbiddenRoles
}

# Plan-stage counterpart: an action that grants a forbidden role, read from the effective state (defence in depth).
violations contains h.finding(object.union(h.acted(a), {
	"policyId": "RBAC_ADMIN_ROLE_FORBIDDEN",
	"constraintKey": "FORBIDDEN_ROLE",
	"propertyPath": "/role",
	"message": sprintf("action assigns forbidden administrative role '%s'", [role]),
	"details": {"resourceName": h.action_name(a), "role": role},
})) if {
	some a in h.actions
	a.resource.type == "RBAC"
	a.operation in {"CREATE", "UPDATE"}
	role := h.fact(a, "after", "role")
	role in h.config.rbac.forbiddenRoles
}

# TEAM_NOT_ACTIVE: a team whose governance profile is not active cannot change anything.
violations contains h.finding({
	"policyId": "TEAM_NOT_ACTIVE",
	"constraintKey": "TEAM_STATUS",
	"subjectKind": "IDENTITY",
	"subjectKey": h.team_id,
	"resourceType": "TEAM",
	"message": sprintf("team '%s' is %s; only an ACTIVE team can submit changes", [h.team_id, input.configuration.teamStatus]),
	"details": {"resourceName": h.team_id, "teamStatus": input.configuration.teamStatus},
}) if {
	input.configuration.teamStatus != "ACTIVE"
}

missing_context := h.missing_parameters([["rbac", "forbiddenRoles"]])

catalog := [
	{"policyId": "RBAC_ADMIN_ROLE_FORBIDDEN", "bundle": "core", "kind": "VIOLATION", "section": "rbac", "severity": "HARD_DENY", "bypassable": false, "stages": ["MANIFEST", "ACTION_PLAN"], "resourceType": "RBAC", "semanticsVersion": "1", "constraintKey": "FORBIDDEN_ROLE", "acceptedGrantKinds": [], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "RESOURCE", "description": "Administrative roles (rbac.forbiddenRoles) can never be granted; no exception, exemption or approval applies."},
	{"policyId": "TEAM_NOT_ACTIVE", "bundle": "core", "kind": "VIOLATION", "section": "teams", "severity": "HARD_DENY", "bypassable": false, "stages": ["MANIFEST", "ACTION_PLAN"], "resourceType": "TEAM", "semanticsVersion": "1", "constraintKey": "TEAM_STATUS", "acceptedGrantKinds": [], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "TEAM", "description": "Only a team whose governance profile is ACTIVE can submit or execute changes."},
]
