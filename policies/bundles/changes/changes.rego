package governance.changes

import data.governance.changes.approval
import data.governance.changes.destructive
import data.governance.changes.lib as h

# Change governance: destructive operations and approval requirements.

violations := destructive.violations | approval.findings

# One requirement per approval policy, covering every enforced finding of that policy and bound to the exact target:
# the manifest while it is admitted, the plan afterwards. Who may approve, how many and for how long comes from
# approvals.requirements[policyId] over approvals.defaults, with conservative values when neither says.
approval_requirements contains {
	"requirementId": policy_id,
	"requirementVersion": 1,
	"eligibleGroups": object.get(settings(policy_id), "eligibleGroups", ["governance-approver"]),
	"quorum": object.get(settings(policy_id), "quorum", 1),
	"requesterMayApprove": object.get(settings(policy_id), "requesterMayApprove", false),
	"expiresAfterSeconds": object.get(settings(policy_id), "expiresAfterSeconds", 86400),
	"target": target,
	"findingKeys": sort(keys),
	"message": concat("; ", sort(messages)),
} if {
	some policy_id in {f.policyId | some f in enforced}
	keys := {f.findingKey | some f in enforced; f.policyId == policy_id}
	messages := {f.message | some f in enforced; f.policyId == policy_id}
}

enforced contains f if {
	some f in approval.findings
	f.enforcement == "enforce"
}

# approvals.defaults applies to every approval policy; approvals.requirements[policyId] overrides it for one.
settings(policy_id) := object.union(
	object.get(h.config.approvals, "defaults", {}),
	object.get(h.config.approvals, ["requirements", policy_id], {}),
)

target := {"kind": "PLAN", "manifestDigest": input.request.manifestDigest, "planDigest": input.plan.digest} if h.stage_plan

target := {"kind": "MANIFEST", "manifestDigest": input.request.manifestDigest, "planDigest": null} if h.stage_manifest

deferred_checks := h.deferred(catalog)

missing_context := h.missing_parameters([
	["destructive", "topicDeleteAllowedEnvironments"], ["destructive", "rbacRevokeAllowedEnvironments"],
	["destructive", "identityPoolDeleteAllowedEnvironments"],
	["approvals", "productionTopicDeletion"], ["approvals", "highImpactPartitionThreshold"], ["approvals", "sensitiveRoleAssignment"],
	["rbac", "sensitiveRoles"],
])

contract_version := "3.0"

catalog := [
	{"policyId": "TOPIC_DELETE_RESTRICTED", "bundle": "changes", "kind": "VIOLATION", "section": "destructive", "severity": "DENY", "bypassable": true, "stages": ["ACTION_PLAN"], "resourceType": "TOPIC", "semanticsVersion": "1", "constraintKey": "ENVIRONMENT_ALLOWED", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION"], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "RESOURCE", "description": "Topic deletion is only allowed in destructive.topicDeleteAllowedEnvironments."},
	{"policyId": "RBAC_REVOKE_RESTRICTED", "bundle": "changes", "kind": "VIOLATION", "section": "destructive", "severity": "DENY", "bypassable": true, "stages": ["ACTION_PLAN"], "resourceType": "RBAC", "semanticsVersion": "1", "constraintKey": "ENVIRONMENT_ALLOWED", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION"], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "RESOURCE", "description": "Revoking bindings is only allowed in destructive.rbacRevokeAllowedEnvironments."},
	{"policyId": "IDENTITY_POOL_DELETE_RESTRICTED", "bundle": "changes", "kind": "VIOLATION", "section": "destructive", "severity": "DENY", "bypassable": true, "stages": ["ACTION_PLAN"], "resourceType": "IDENTITY_POOL", "semanticsVersion": "1", "constraintKey": "ENVIRONMENT_ALLOWED", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION"], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "RESOURCE", "description": "Identity pool deletion is only allowed in destructive.identityPoolDeleteAllowedEnvironments."},
	{"policyId": "PROD_TOPIC_DELETE_REQUIRES_APPROVAL", "bundle": "changes", "kind": "APPROVAL", "section": "approvals", "severity": "REQUIRE_APPROVAL", "bypassable": false, "stages": ["ACTION_PLAN"], "resourceType": "TOPIC", "semanticsVersion": "1", "constraintKey": "SENSITIVE_ENVIRONMENT_DELETE", "acceptedGrantKinds": [], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "RESOURCE", "description": "Deleting a topic in a sensitive environment requires approval when approvals.productionTopicDeletion is true."},
	{"policyId": "HIGH_IMPACT_CHANGE_REQUIRES_APPROVAL", "bundle": "changes", "kind": "APPROVAL", "section": "approvals", "severity": "REQUIRE_APPROVAL", "bypassable": false, "stages": ["ACTION_PLAN"], "resourceType": "PLAN", "semanticsVersion": "1", "constraintKey": "PARTITIONS_CREATED", "acceptedGrantKinds": [], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "PLAN", "description": "Plans creating at least approvals.highImpactPartitionThreshold partitions require approval."},
	{"policyId": "SENSITIVE_PERMISSION_REQUIRES_APPROVAL", "bundle": "changes", "kind": "APPROVAL", "section": "approvals", "severity": "REQUIRE_APPROVAL", "bypassable": false, "stages": ["MANIFEST"], "resourceType": "RBAC", "semanticsVersion": "1", "constraintKey": "SENSITIVE_ROLE", "acceptedGrantKinds": [], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "RESOURCE", "description": "Granting rbac.sensitiveRoles in a sensitive environment requires approval when approvals.sensitiveRoleAssignment is true."},
]
