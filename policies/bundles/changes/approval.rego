package governance.changes.approval

import data.governance.changes.lib as h

# Changes that need a human decision. Each one is a finding with effect REQUIRE_APPROVAL; changes.rego turns the
# enforced ones into approval requirements. They never deny by themselves and no exception lifts them.

sensitive_envs := object.get(h.config.approvals, "sensitiveEnvironments", ["production"])

# PROD_TOPIC_DELETE_REQUIRES_APPROVAL
findings contains h.finding(object.union(h.acted(a), {
	"policyId": "PROD_TOPIC_DELETE_REQUIRES_APPROVAL",
	"constraintKey": "SENSITIVE_ENVIRONMENT_DELETE",
	"effect": "REQUIRE_APPROVAL",
	"message": sprintf("deleting topic '%s' in %s requires approval", [h.action_name(a), h.env]),
	"details": {"resourceName": h.action_name(a)},
})) if {
	h.config.approvals.productionTopicDeletion == true
	h.env in sensitive_envs
	some a in h.actions
	a.resource.type == "TOPIC"
	a.operation == "DELETE"
}

# HIGH_IMPACT_CHANGE_REQUIRES_APPROVAL: a plan creating many partitions at once
findings contains h.finding({
	"policyId": "HIGH_IMPACT_CHANGE_REQUIRES_APPROVAL",
	"constraintKey": "PARTITIONS_CREATED",
	"effect": "REQUIRE_APPROVAL",
	"subjectKind": "REPOSITORY",
	"subjectKey": input.request.repositoryId,
	"resourceType": "PLAN",
	"message": sprintf("plan creates %d partitions (threshold %d) and requires approval", [total, h.config.approvals.highImpactPartitionThreshold]),
	"details": {"resourceName": input.plan.id, "proposed": total},
}) if {
	h.stage_plan
	total := sum([p |
		some a in h.actions
		a.resource.type == "TOPIC"
		a.operation == "CREATE"
		p := h.number(h.fact(a, "after", "partitions"))
		p != null
	])
	total >= h.config.approvals.highImpactPartitionThreshold
}

# SENSITIVE_PERMISSION_REQUIRES_APPROVAL: sensitive roles in sensitive environments (manifest stage)
findings contains h.finding(object.union(h.declared("RBAC", h.binding_key(b)), {
	"policyId": "SENSITIVE_PERMISSION_REQUIRES_APPROVAL",
	"constraintKey": "SENSITIVE_ROLE",
	"effect": "REQUIRE_APPROVAL",
	"propertyPath": "/role",
	"message": sprintf("granting sensitive role '%s' in %s requires approval", [b.role, h.env]),
	"details": {"resourceName": h.binding_key(b), "role": b.role},
})) if {
	h.stage_manifest
	h.config.approvals.sensitiveRoleAssignment == true
	h.env in sensitive_envs
	some b in h.bindings
	b.role in h.config.rbac.sensitiveRoles
}
