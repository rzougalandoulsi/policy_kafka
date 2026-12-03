package governance.fixtures

# Shared builders for the policy tests (excluded from the bundles by build.sh). Shapes follow contracts/v3.

config := {
	"naming": {
		"topicPattern": "^[a-z][a-z0-9]*([.-][a-z0-9]+)*$",
		"requireTeamPrefix": true,
		"teamPrefixSeparator": ".",
		"environmentRestrictions": {"production": {"forbiddenPatterns": ["^[a-z0-9-]+\\.(tmp|test|scratch)(\\.|$)"]}},
	},
	"rbac": {
		"allowedRoles": ["DeveloperRead", "DeveloperWrite", "DeveloperManage", "ResourceOwner"],
		"forbiddenRoles": ["CloudClusterAdmin", "EnvironmentAdmin", "OrganizationAdmin"],
		"environmentRoles": {"production": ["DeveloperRead", "DeveloperWrite", "DeveloperManage"]},
		"teamRoles": {"team-locked": ["DeveloperRead"]},
		"sensitiveRoles": ["DeveloperManage", "ResourceOwner"],
	},
	"limits": {
		"maxTopicsPerManifest": 3,
		"maxPartitionsPerTopic": 64,
		"maxPartitionsPerPlan": 100,
		"maxRetentionMs": 604800000,
		"environmentOverrides": {"development": {"maxPartitionsPerTopic": 12}},
	},
	"destructive": {
		"topicDeleteAllowedEnvironments": ["development", "staging", "production"],
		"rbacRevokeAllowedEnvironments": ["development", "staging"],
		"identityPoolDeleteAllowedEnvironments": ["development"],
	},
	"approvals": {
		"productionTopicDeletion": true,
		"highImpactPartitionThreshold": 50,
		"sensitiveRoleAssignment": true,
		"sensitiveEnvironments": ["production"],
	},
	"team": {"allowedRoles": [], "environments": {}},
}

time := "2026-06-01T00:00:00Z"

manifest_digest := "1111111111111111111111111111111111111111111111111111111111111111"

plan_digest := "2222222222222222222222222222222222222222222222222222222222222222"

day := 86400000

base(stage, env) := {
	"contractVersion": 3,
	"evaluation": {"id": "eval-1", "stage": stage, "phase": "FINAL", "time": time, "expectedPolicyRelease": "test"},
	"request": {
		"id": "req-1", "mode": "APPLY", "kind": "MANIFEST_SUBMISSION", "teamId": "team-a", "repositoryId": "repo-a",
		"environmentId": env, "manifestDigest": manifest_digest,
	},
	"principal": {"issuer": "idp", "subject": "alice", "authorizedTeamIds": ["team-a"], "roles": []},
	"configuration": {
		"teamRevision": 1,
		"teamStatus": "ACTIVE",
		"authorizedPrefixes": [{"prefix": "team-a.", "resourceType": "TOPIC", "scopeKey": "GLOBAL"}],
		"quotas": {},
		"parameters": config,
		"enforcement": {},
	},
	"facts": {"complete": true},
	"plan": null,
	"manifest": manifest([], []),
	"exceptions": [],
	"resourceExemptions": [],
	"approvalEvidence": [],
}

manifest(topics, rbac) := {
	"teamId": "team-a",
	"repositoryId": "repo-a",
	"topics": topics,
	"rbac": rbac,
	"identityPools": [],
}

topic(name, partitions) := {"name": name, "partitions": partitions, "retentionMs": null, "config": {}}

binding(principal, resource, role) := {"principal": principal, "resource": resource, "role": role}

# Admission of a manifest.
request(env, topics, rbac) := object.union(base("MANIFEST", env), {"manifest": manifest(topics, rbac)})

# One step of a plan: the executable action with the confirmed state before it and the effective state after it.
create_topic(name, partitions) := {
	"action": action(sprintf("create-%s", [name]), "CREATE", "TOPIC", name, null),
	"before": null,
	"after": {"name": name, "partitions": partitions},
}

update_topic(name, incarnation, before, after) := {
	"action": action(sprintf("update-%s", [name]), "UPDATE", "TOPIC", name, incarnation),
	"before": object.union({"name": name}, before),
	"after": object.union({"name": name}, after),
}

delete_topic(name) := {
	"action": action(sprintf("delete-%s", [name]), "DELETE", "TOPIC", name, sprintf("inc-%s", [name])),
	"before": {"name": name, "partitions": 6},
	"after": null,
}

grant_role(principal, resource, role) := {
	"action": action(sprintf("assign-%s", [role]), "CREATE", "RBAC", sprintf("%s#%s#%s", [principal, resource, role]), null),
	"before": null,
	"after": {"name": sprintf("%s#%s#%s", [principal, resource, role]), "principal": principal, "resource": resource, "role": role},
}

remove(rtype, name) := {
	"action": action(sprintf("remove-%s", [name]), "DELETE", rtype, name, sprintf("inc-%s", [name])),
	"before": {"name": name},
	"after": null,
}

action(id, operation, rtype, name, incarnation) := {
	"actionId": id,
	"operation": operation,
	"resource": {"type": rtype, "key": sprintf("development/%s", [name]), "name": name, "incarnationId": incarnation},
	"payload": {},
	"dependsOn": [],
}

# Evaluation of a proposed plan built from steps.
plan(env, steps) := object.union(base("ACTION_PLAN", env), {
	"plan": {"id": "plan-1", "digest": plan_digest, "attempt": 1, "actions": [s.action | some s in steps]},
	"facts": {
		"complete": true,
		"stateToken": {"opaque": "st-1"},
		"ownership": {"teamId": "team-a", "repositoryId": "repo-a", "ownerTeamId": "team-a"},
		"actionFacts": {s.action.actionId: {"before": s.before, "after": s.after} | some s in steps},
		"usage": {},
	},
})

with_parameters(inp, patch) := object.union(inp, {"configuration": object.union(inp.configuration, {"parameters": object.union(inp.configuration.parameters, patch)})})

with_configuration(inp, patch) := object.union(inp, {"configuration": object.union(inp.configuration, patch)})

decide(inp) := d if {
	d := data.governance.core.evaluation.decision with input as inp
}

detect(inp) := d if {
	d := data.governance.core.evaluation.violations with input as inp
}

blocked(inp) := {f.policyId | some f in decide(inp).blockingFindings}

found(inp) := {f.policyId | some f in detect(inp).findings}

# An ordinary exception of team-a for one policy, valid around the evaluation time.
exception(id, policy_id, scope) := {
	"id": id, "revision": 1, "type": "PRINCIPAL_EXCEPTION", "teamId": "team-a", "policyId": policy_id,
	"policySemanticsVersion": "1", "constraintKey": "*", "subjectType": "TEAM", "subject": {"teamId": "team-a"},
	"scope": object.union({"schemaVersion": 1}, scope), "validFrom": "2026-01-01T00:00:00Z", "expiresAt": "2026-12-31T00:00:00Z",
}

# A legacy exemption of one topic incarnation for one constraint.
exemption(id, name, incarnation, policy_id, constraint, path, strategy, tolerated) := {
	"id": id, "revision": 4, "type": "RESOURCE_LEGACY", "teamId": "team-a", "environmentId": "development",
	"resourceType": "TOPIC", "resourceKey": sprintf("development/%s", [name]), "incarnationId": incarnation,
	"policyId": policy_id, "policySemanticsVersion": "1", "constraintKey": constraint, "propertyPath": path,
	"comparisonStrategy": strategy, "toleratedCondition": tolerated, "status": "ACTIVE",
}
