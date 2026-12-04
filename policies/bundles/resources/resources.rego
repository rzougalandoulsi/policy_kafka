package governance.resources

import data.governance.resources.lib as h
import data.governance.resources.limits
import data.governance.resources.rbac

# Resource-level restrictions: authorized RBAC roles and per-resource limits.

violations := rbac.violations | limits.violations

approval_requirements := set()

deferred_checks := h.deferred(catalog)

missing_context := h.missing_parameters([
	["limits", "maxTopicsPerManifest"], ["limits", "maxPartitionsPerTopic"], ["limits", "maxRetentionMs"],
	["rbac", "allowedRoles"], ["rbac", "forbiddenRoles"],
])

contract_version := "4.0"

catalog := [
	{"policyId": "RBAC_ROLE_ALLOWED", "bundle": "resources", "kind": "VIOLATION", "section": "rbac", "severity": "DENY", "bypassable": true, "stages": ["MANIFEST"], "resourceType": "RBAC", "semanticsVersion": "1", "constraintKey": "ALLOWED_ROLE", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION"], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "RESOURCE", "description": "Only roles on rbac.allowedRoles may be requested."},
	{"policyId": "RBAC_ENV_RESTRICTED", "bundle": "resources", "kind": "VIOLATION", "section": "rbac", "severity": "DENY", "bypassable": true, "stages": ["MANIFEST"], "resourceType": "RBAC", "semanticsVersion": "1", "constraintKey": "ENVIRONMENT_ROLE", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION"], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "RESOURCE", "description": "In environments listed under rbac.environmentRoles only those roles are permitted."},
	{"policyId": "RBAC_TEAM_ROLE_ALLOWED", "bundle": "resources", "kind": "VIOLATION", "section": "rbac", "severity": "DENY", "bypassable": true, "stages": ["MANIFEST"], "resourceType": "RBAC", "semanticsVersion": "1", "constraintKey": "TEAM_ROLE", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION"], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "RESOURCE", "description": "A team may only grant its own allowedRoles (team parameters) or, when that list is empty, the roles listed under rbac.teamRoles."},
	{"policyId": "MAX_TOPICS_PER_MANIFEST", "bundle": "resources", "kind": "VIOLATION", "section": "limits", "severity": "DENY", "bypassable": true, "stages": ["MANIFEST"], "resourceType": "MANIFEST", "semanticsVersion": "1", "constraintKey": "MAX_TOPICS", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION"], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "MANIFEST", "description": "A manifest may declare at most limits.maxTopicsPerManifest topics."},
	{"policyId": "MAX_PARTITIONS_PER_TOPIC", "bundle": "resources", "kind": "VIOLATION", "section": "limits", "severity": "DENY", "bypassable": true, "stages": ["MANIFEST", "ACTION_PLAN"], "resourceType": "TOPIC", "semanticsVersion": "1", "constraintKey": "MAX_PARTITIONS", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY"], "legacyComparisonStrategy": "MAXIMUM_BOUND", "evaluationScope": "RESOURCE", "description": "A topic may have at most limits.maxPartitionsPerTopic partitions (per-environment override)."},
	{"policyId": "TOPIC_RETENTION_LIMIT", "bundle": "resources", "kind": "VIOLATION", "section": "limits", "severity": "DENY", "bypassable": true, "stages": ["MANIFEST", "ACTION_PLAN"], "resourceType": "TOPIC", "semanticsVersion": "1", "constraintKey": "MAX_RETENTION", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY"], "legacyComparisonStrategy": "MAXIMUM_BOUND", "evaluationScope": "RESOURCE", "description": "Retention must not exceed limits.maxRetentionMs; unlimited retention (-1) never passes."},
]
