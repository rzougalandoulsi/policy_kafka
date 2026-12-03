package governance.manifests.lib

# Shared helpers (Rego v1, input contract 3.0). Every bundle carries an identical copy under its own root because a
# bundle must compile on its own (cross-bundle function calls do not compile). scripts/check-lib-sync.sh keeps the
# copies equal.

stage := input.evaluation.stage

stage_manifest if stage == "MANIFEST"

stage_plan if stage == "ACTION_PLAN"

# Global policy parameters merged with the team's own (Governance supplies both, never the client).
config := input.configuration.parameters

env := input.request.environmentId

team_id := input.request.teamId

# Authorised prefixes of the team for one resource type in this environment, lower-cased. An empty list means that
# no prefix is authorised; an empty string is never a prefix.
team_prefixes(rtype) := [lower(p.prefix) |
	some p in input.configuration.authorizedPrefixes
	p.resourceType == rtype
	p.prefix != ""
	scope_applies(p.scopeKey)
]

scope_applies(key) if key in {"GLOBAL", "EACH_ENVIRONMENT"}

scope_applies(key) if key == sprintf("ENV:%s", [env])

has_authorized_prefix(rtype, name) if {
	some p in team_prefixes(rtype)
	startswith(lower(name), p)
}

# Enforcement mode of a policy: "enforce" (default) or "shadow" (recorded, never blocking).
enforcement(policy_id) := object.get(input.configuration, ["enforcement", policy_id], "enforce")

# Effective limit with per-environment override.
limit(name) := value if {
	value := config.limits.environmentOverrides[env][name]
} else := value if {
	value := config.limits[name]
}

# All RBAC bindings of the manifest (standalone and pool-scoped).
bindings contains b if {
	some b in input.manifest.rbac
}

bindings contains b if {
	some p in input.manifest.identityPools
	some b in p.rbac
}

binding_key(b) := sprintf("%s#%s#%s", [b.principal, b.resource, b.role])

# Executable actions of the plan; none outside the plan stage.
actions contains a if {
	stage_plan
	some a in input.plan.actions
}

# Confirmed state before and effective state after one action, as supplied by the Orchestrator. Undefined when the
# fact is absent: core reports that as missing context, so a rule that cannot read a fact never hides a finding.
after(a) := input.facts.actionFacts[a.actionId].after

before(a) := input.facts.actionFacts[a.actionId].before

resource_key(name) := sprintf("%s/%s", [env, name])

part(x) := "-" if x == null

part(x) := x if x != null

# Standard finding. `s` names the policy, the constraint and the subject; everything else is optional. The key is
# the identity of the finding inside one evaluation: policy, constraint, stage, subject, property, operation, action.
finding(s) := {
	"findingKey": concat(":", [
		s.policyId, s.constraintKey, stage, part(opt(s, "resourceType")), part(object.get(s, "resourceKey", s.subjectKey)),
		part(opt(s, "incarnationId")), part(opt(s, "propertyPath")), part(opt(s, "operation")), part(opt(s, "actionId")),
	]),
	"policyId": s.policyId,
	"policySemanticsVersion": object.get(s, "semanticsVersion", "1"),
	"constraintKey": s.constraintKey,
	"effect": object.get(s, "effect", "DENY"),
	"grantKindsAccepted": object.get(s, "grantKinds", []),
	"subjectKind": s.subjectKind,
	"subjectKey": s.subjectKey,
	"resourceType": opt(s, "resourceType"),
	"resourceKey": opt(s, "resourceKey"),
	"incarnationId": opt(s, "incarnationId"),
	"propertyPath": opt(s, "propertyPath"),
	"operation": opt(s, "operation"),
	"actionId": opt(s, "actionId"),
	"enforcement": enforcement(s.policyId),
	"messageCode": s.policyId,
	"message": s.message,
	"details": object.get(s, "details", {}),
}

opt(s, key) := object.get(s, key, null)

# Subject of a finding about a resource declared in the manifest (no action, no incarnation yet).
declared(rtype, name) := {
	"subjectKind": "RESOURCE",
	"subjectKey": sprintf("%s:%s", [rtype, resource_key(name)]),
	"resourceType": rtype,
	"resourceKey": resource_key(name),
}

# Subject of a finding about one executable action.
acted(a) := {
	"subjectKind": "RESOURCE",
	"subjectKey": sprintf("%s:%s", [a.resource.type, a.resource.key]),
	"resourceType": a.resource.type,
	"resourceKey": a.resource.key,
	"incarnationId": object.get(a.resource, "incarnationId", null),
	"operation": a.operation,
	"actionId": a.actionId,
}

action_name(a) := object.get(a.resource, "name", a.resource.key)

# A new resource can only be covered by an ordinary exception; an existing one may also hold a legacy exemption.
grant_kinds(operation) := ["PRINCIPAL_EXCEPTION"] if operation == "CREATE"

grant_kinds(operation) := ["PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY"] if operation != "CREATE"

# One property of the confirmed ("before") or effective ("after") state of an action; null when the state or the
# property is absent. `path` is a key or an array of keys.
fact(a, side, path) := v if {
	doc := input.facts.actionFacts[a.actionId][side]
	is_object(doc)
	v := object.get(doc, path, null)
} else := null

number(x) := x if is_number(x)

number(x) := to_number(x) if is_string(x)

number(x) := null if x == null

# Policy parameters a bundle cannot evaluate without. A missing one is reported as missing context, never read as
# "no restriction".
missing_parameters(paths) := {sprintf("parameter:%s", [concat(".", p)]) |
	some p in paths
	object.get(config, p, null) == null
}

# Policies of a bundle that need the proposed plan are declared as deferred while the manifest is admitted.
deferred(catalog) := {{"policyId": c.policyId, "reason": "needs the proposed plan; evaluated at ACTION_PLAN"} |
	stage_manifest
	some c in catalog
	not "MANIFEST" in c.stages
}

both_grant_kinds := ["PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY"]

ordinary_grant_kind := ["PRINCIPAL_EXCEPTION"]
