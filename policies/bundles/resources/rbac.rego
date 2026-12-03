package governance.resources.rbac

import data.governance.resources.lib as h

# Roles a manifest may request. Checked on the declared bindings while the manifest is admitted.

spec(b, policy_id, constraint, msg) := object.union(h.declared("RBAC", h.binding_key(b)), {
	"policyId": policy_id,
	"constraintKey": constraint,
	"propertyPath": "/role",
	"grantKinds": h.ordinary_grant_kind,
	"message": msg,
	"details": {"resourceName": h.binding_key(b), "role": b.role},
})

# RBAC_ROLE_ALLOWED: only roles on the allow-list.
violations contains h.finding(spec(b, "RBAC_ROLE_ALLOWED", "ALLOWED_ROLE", msg)) if {
	h.stage_manifest
	some b in h.bindings
	not b.role in h.config.rbac.forbiddenRoles
	not b.role in h.config.rbac.allowedRoles
	msg := sprintf("role '%s' is not an authorized role", [b.role])
}

# RBAC_ENV_RESTRICTED: environment-specific role restrictions.
violations contains h.finding(spec(b, "RBAC_ENV_RESTRICTED", "ENVIRONMENT_ROLE", msg)) if {
	h.stage_manifest
	allowed := h.config.rbac.environmentRoles[h.env]
	some b in h.bindings
	not b.role in allowed
	not b.role in h.config.rbac.forbiddenRoles
	msg := sprintf("role '%s' is not permitted in environment '%s'", [b.role, h.env])
}

# RBAC_TEAM_ROLE_ALLOWED: team-specific role permissions when configured. The team's own allowedRoles (team
# parameters) win; an empty list falls back to rbac.teamRoles[teamId].
violations contains h.finding(spec(b, "RBAC_TEAM_ROLE_ALLOWED", "TEAM_ROLE", msg)) if {
	h.stage_manifest
	some b in h.bindings
	not b.role in team_allowed_roles
	not b.role in h.config.rbac.forbiddenRoles
	msg := sprintf("team '%s' may not grant role '%s'", [h.team_id, b.role])
}

team_allowed_roles := roles if {
	roles := object.get(h.config, ["team", "allowedRoles"], [])
	count(roles) > 0
} else := roles if {
	roles := h.config.rbac.teamRoles[h.team_id]
}
