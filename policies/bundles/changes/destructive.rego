package governance.changes.destructive

import data.governance.changes.lib as h

# Plan stage only: a removal must be enabled for the environment.

restricted := {
	"TOPIC": {"policyId": "TOPIC_DELETE_RESTRICTED", "parameter": "topicDeleteAllowedEnvironments", "verb": "deleting topic"},
	"RBAC": {"policyId": "RBAC_REVOKE_RESTRICTED", "parameter": "rbacRevokeAllowedEnvironments", "verb": "revoking binding"},
	"IDENTITY_POOL": {"policyId": "IDENTITY_POOL_DELETE_RESTRICTED", "parameter": "identityPoolDeleteAllowedEnvironments", "verb": "deleting identity pool"},
}

violations contains h.finding(object.union(h.acted(a), {
	"policyId": r.policyId,
	"constraintKey": "ENVIRONMENT_ALLOWED",
	"grantKinds": h.ordinary_grant_kind,
	"message": sprintf("%s '%s' is not allowed in environment '%s'", [r.verb, h.action_name(a), h.env]),
	"details": {"resourceName": h.action_name(a)},
})) if {
	some a in h.actions
	a.operation == "DELETE"
	r := restricted[a.resource.type]
	not h.env in h.config.destructive[r.parameter]
}
