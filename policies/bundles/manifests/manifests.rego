package governance.manifests

import data.governance.manifests.lib as h

# Manifest governance: repository ownership and cross-repository resource conflicts (input contract 3.0).
# facts.resourceOwners maps "TYPE:name" to the repository that owns the resource in the confirmed state of the
# environment; facts.ownership says which team owns the repository. Only resources this request introduces are checked.
# Both facts are the Orchestrator's and arrive with the plan, so these rules decide at ACTION_PLAN; they also run at
# MANIFEST and decide there whenever the facts are already present.

# RESOURCE_OWNED_BY_OTHER_REPOSITORY
violations contains h.finding(object.union(h.declared(rtype, name), {
	"policyId": "RESOURCE_OWNED_BY_OTHER_REPOSITORY",
	"constraintKey": "RESOURCE_OWNER",
	"grantKinds": h.ordinary_grant_kind,
	"message": sprintf("%s '%s' is owned by repository '%s'; repository '%s' cannot declare it", [lower(rtype), name, owner, input.request.repositoryId]),
	"details": {"resourceName": name, "ownerRepositoryId": owner},
})) if {
	some key, owner in object.get(input.facts, "resourceOwners", {})
	owner != input.request.repositoryId
	key in introduced
	[rtype, name] := split_key(key)
}

# REPOSITORY_OWNED_BY_OTHER_TEAM
violations contains h.finding({
	"policyId": "REPOSITORY_OWNED_BY_OTHER_TEAM",
	"constraintKey": "REPOSITORY_OWNER",
	"subjectKind": "REPOSITORY",
	"subjectKey": input.request.repositoryId,
	"resourceType": "REPOSITORY",
	"grantKinds": h.ordinary_grant_kind,
	"message": sprintf("repository '%s' has confirmed state under another team; team '%s' cannot manage it", [input.request.repositoryId, h.team_id]),
	"details": {"resourceName": input.request.repositoryId, "ownerTeamId": owner},
}) if {
	owner := object.get(input.facts, ["ownership", "ownerTeamId"], null)
	owner != null
	owner != h.team_id
}

# Resources this request introduces: declared topics and pools at MANIFEST, created ones at ACTION_PLAN.
introduced contains sprintf("TOPIC:%s", [t.name]) if {
	h.stage_manifest
	some t in input.manifest.topics
}

introduced contains sprintf("IDENTITY_POOL:%s", [p.name]) if {
	h.stage_manifest
	some p in input.manifest.identityPools
}

introduced contains sprintf("%s:%s", [a.resource.type, h.action_name(a)]) if {
	some a in h.actions
	a.operation == "CREATE"
	a.resource.type in {"TOPIC", "IDENTITY_POOL"}
}

split_key(key) := [rtype, name] if {
	idx := indexof(key, ":")
	rtype := substring(key, 0, idx)
	name := substring(key, idx + 1, -1)
}

# ---- bundle contract

contract_version := "3.0"

approval_requirements := set()

deferred_checks := h.deferred(catalog)

missing_context := set()

catalog := [
	{"policyId": "RESOURCE_OWNED_BY_OTHER_REPOSITORY", "bundle": "manifests", "kind": "VIOLATION", "section": "manifests", "severity": "DENY", "bypassable": true, "stages": ["MANIFEST", "ACTION_PLAN"], "resourceType": "TOPIC", "semanticsVersion": "1", "constraintKey": "RESOURCE_OWNER", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION"], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "RESOURCE", "description": "A topic or identity pool already owned by another repository (confirmed state) cannot be declared again."},
	{"policyId": "REPOSITORY_OWNED_BY_OTHER_TEAM", "bundle": "manifests", "kind": "VIOLATION", "section": "manifests", "severity": "DENY", "bypassable": true, "stages": ["MANIFEST", "ACTION_PLAN"], "resourceType": "REPOSITORY", "semanticsVersion": "1", "constraintKey": "REPOSITORY_OWNER", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION"], "legacyComparisonStrategy": "NOT_EXEMPTABLE", "evaluationScope": "REPOSITORY", "description": "A repository id whose confirmed state belongs to another team cannot be managed by this team."},
]
