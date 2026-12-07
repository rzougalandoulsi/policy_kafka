# `lib.rego` reference

Every helper of `lib.rego`, explained in words for a reader who is new to Rego. Read this before
`docs/rules-reference.md`: every rule is written with these helpers.

- The file exists six times, once per bundle (`bundles/<name>/lib.rego`), with the same content after the `package`
  line. A bundle must compile on its own, so it cannot call a function of another bundle. `scripts/check-lib-sync.sh`
  keeps the copies equal. Edit `bundles/core/lib.rego` and copy it.
- Every other file imports it under the alias `h`: `import data.governance.<bundle>.lib as h`. A call written
  `h.limit("maxRetentionMs")` in a rule is the helper `limit` described here.
- The values in the examples were obtained by evaluating the helpers against `tests/fixtures/inputs/request-allow.json`
  (team `team-a`, environment `development`, stage `MANIFEST`) unless another fixture is named.

## Contents

1. [Rego in one page](#1-rego-in-one-page)
2. [Summary of the helpers](#2-summary-of-the-helpers)
3. [Context shortcuts](#3-context-shortcuts)
4. [Prefixes](#4-prefixes)
5. [Enforcement mode and limits](#5-enforcement-mode-and-limits)
6. [RBAC bindings of the manifest](#6-rbac-bindings-of-the-manifest)
7. [Actions of the plan](#7-actions-of-the-plan)
8. [Building a finding](#8-building-a-finding)
9. [Grant kinds](#9-grant-kinds)
10. [Missing parameters and deferred policies](#10-missing-parameters-and-deferred-policies)

## 1. Rego in one page

A Rego file is a list of definitions. Nothing runs top to bottom; OPA computes a definition when something asks for it.

| You see | Read it as |
|---|---|
| `x := input.a.b` | `x` is the value found at `a.b` in the JSON Governance posted. |
| `name if cond` | `name` is true when `cond` holds. |
| `name if { a; b; c }` (one condition per line) | true when `a` **and** `b` **and** `c` all hold. |
| the same `name` defined in two blocks | true when the first block **or** the second holds. |
| `f(x) := value if { ... }` | a function. |
| `some p in list` | "there is a `p` in `list` such that the following lines hold". This is the only form of loop. |
| `[expr \| some p in list; cond]` | a list built from every `p` that passes `cond`. With `{ }` it is a set. |
| `set_name contains v if { ... }` | add `v` to the set for every way the block can hold. |
| `a := v1 if { ... } else := v2 if { ... }` | try the first block; if it gives nothing, try the second. |
| `x in collection` | membership test. |
| `not cond` | `cond` does not hold. |

**Undefined.** When a path does not exist in the input, or a condition fails, the result is not `false` or `null`: it
is *undefined*, and anything computed from it is undefined as well. A rule that meets an undefined value simply produces
nothing. Two consequences shape the whole code base:

- A rule that reads a missing policy parameter produces no finding. That would look like "no restriction", so every
  bundle lists the parameters it needs and reports a missing one (section 10). The evaluation is then incomplete and the
  outcome is `DENY`.
- `object.get(obj, key, default)` is used wherever a missing value must become a real value.

Built-ins used in the file: `object.get` (read with a default; the key may be a path given as an array),
`object.union(a, b)` (merge two objects, `b` wins), `sprintf(format, [args])`, `concat(separator, [strings])`, `lower`,
`startswith`, `to_number`, `is_number`, `is_string`.

## 2. Summary of the helpers

| Helper | Returns | Used for |
|---|---|---|
| `stage`, `stage_manifest`, `stage_plan` | the stage, and two flags | restricting a rule to one stage |
| `config` | the policy parameters | reading any parameter |
| `env`, `team_id` | environment and team of the request | messages, lookups |
| `team_prefixes(rtype)` | list of authorised prefixes | `AUTHORIZED_PREFIX_REQUIRED` |
| `scope_applies(key)` | flag | filtering prefixes by scope |
| `has_authorized_prefix(rtype, name)` | flag | `AUTHORIZED_PREFIX_REQUIRED` |
| `enforcement(policy_id)` | `"enforce"` or `"shadow"` | set on every finding |
| `limit(name)` | a number | every limit rule |
| `bindings` | set of RBAC bindings | every role rule |
| `binding_key(b)` | string | naming a binding in a finding |
| `actions` | set of plan actions | every plan-stage rule |
| `rtype(a)`, `prop(a, key)`, `action_name(a)` | type, one property, name of an action | plan-stage rules |
| `number(x)` | a number or null | payload values, which are strings |
| `resource_key(name)`, `part(x)`, `opt(s, key)` | small formatting helpers | finding keys |
| `finding(s)` | the standard finding object | every rule |
| `declared(rtype, name)`, `acted(a)` | the "subject" half of a finding | every rule |
| `grant_kinds(operation)`, `both_grant_kinds`, `ordinary_grant_kind` | list of grant kinds | which grants may lift a finding |
| `missing_parameters(paths)` | set of strings | each bundle's `missing_context` |
| `deferred(catalog)` | set of `{policyId, reason}` | each bundle's `deferred_checks` |

## 3. Context shortcuts

```rego
stage := input.evaluation.stage
stage_manifest if stage == "MANIFEST"
stage_plan if stage == "ACTION_PLAN"
config := input.configuration.parameters
env := input.request.environmentId
team_id := input.request.teamId
```

| Helper | Meaning | Example value |
|---|---|---|
| `stage` | Which of the two evaluations this is. `MANIFEST`: the request is being admitted and no plan exists. `ACTION_PLAN`: the Orchestrator has proposed the actions to execute. | `"MANIFEST"` |
| `stage_manifest` | True at the manifest stage, undefined otherwise. Written as a line in a rule body it means "this rule only applies while the manifest is admitted". | `true` |
| `stage_plan` | The same for the plan stage. | undefined |
| `config` | The policy parameters: the global ones merged with the team's own. Governance supplies them; a client manifest cannot. Sections: `naming`, `rbac`, `limits`, `destructive`, `approvals`, `team`. | an object |
| `env` | The environment the request targets. | `"development"` |
| `team_id` | The team the request belongs to. | `"team-a"` |

## 4. Prefixes

```rego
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
```

**`team_prefixes(rtype)`** returns the prefixes the team may use for one resource type in this environment, in lower
case. Line by line:

1. Take each entry `p` of `input.configuration.authorizedPrefixes`.
2. Keep it only if it is for the requested resource type.
3. Drop an empty prefix. An empty string would be a prefix of every name.
4. Keep it only if its scope covers this environment (`scope_applies`).
5. Collect the prefix in lower case.

Example: `team_prefixes("TOPIC")` is `["team-a."]`; `team_prefixes("RBAC")` is `[]`. An empty list means that no prefix
is authorised, not that every name is allowed.

**`scope_applies(key)`** is true for three scope keys: `GLOBAL`, `EACH_ENVIRONMENT`, and `ENV:<the request's
environment>`. A prefix scoped `ENV:production` is ignored for a request in `development`.

**`has_authorized_prefix(rtype, name)`** is true when at least one authorised prefix is the beginning of the name. The
comparison ignores case. `has_authorized_prefix("TOPIC", "team-a.orders")` is true; with `"payments.orders"` it is
undefined, so a rule writes `not h.has_authorized_prefix(...)` to detect the violation.

Used by `naming/naming.rego`.

## 5. Enforcement mode and limits

```rego
enforcement(policy_id) := object.get(input.configuration, ["enforcement", policy_id], "enforce")
```

**`enforcement(policy_id)`** reads `input.configuration.enforcement[policy_id]` and returns `"enforce"` when the policy
is not listed. The other value is `"shadow"`: the finding is produced and recorded but never blocks. This is how a new
policy is observed before it is switched on. `finding(s)` calls it for every finding, so no rule has to.

Example: `enforcement("TOPIC_NAME_PATTERN")` is `"enforce"`. In `request-shadow-prefix.json` the configuration contains
`"enforcement": {"AUTHORIZED_PREFIX_REQUIRED": "shadow"}` and the outcome is `ALLOW` with one shadow finding.

```rego
limit(name) := value if {
	value := config.limits.environmentOverrides[env][name]
} else := value if {
	value := config.limits[name]
}
```

**`limit(name)`** returns a numeric limit. It first looks for an override of this environment
(`limits.environmentOverrides.<env>.<name>`); if there is none it returns the global value (`limits.<name>`).

Example, with `limits.maxPartitionsPerTopic = 64` and `limits.environmentOverrides.development.maxPartitionsPerTopic =
12`: `limit("maxPartitionsPerTopic")` is `12` in development and `64` elsewhere. `limit("maxRetentionMs")` is
`604800000` (7 days) everywhere, since no environment overrides it.

Used by `resources/limits.rego` and `quotas/quotas.rego`.

## 6. RBAC bindings of the manifest

```rego
bindings contains b if {
	some b in input.manifest.rbac
}

bindings contains b if {
	some p in input.manifest.identityPools
	some b in p.rbac
}

binding_key(b) := sprintf("%s#%s#%s", [b.principal, b.resource, b.role])
```

**`bindings`** is the set of every role binding the manifest declares. A binding can be written in two places: at the
top level (`manifest.rbac`) or inside an identity pool (`manifest.identityPools[].rbac`). The two blocks add both, so a
role rule does not need to know where a binding came from. The set is read from the manifest at both stages.

**`binding_key(b)`** gives a binding a name: `principal#resource#role`, for example
`User:sa-orders#Topic:team-a.orders#DeveloperRead`. A binding has no name of its own, and a finding needs one.

Used by `core/authz.rego`, `resources/rbac.rego`, `changes/approval.rego`.

## 7. Actions of the plan

```rego
actions contains a if {
	stage_plan
	some a in input.plan.actions
}

rtype(a) := a.payload.resourceType
prop(a, key) := object.get(a.payload, key, null)
action_name(a) := object.get(a.resource, "name", a.resource.key)

number(x) := x if is_number(x)
number(x) := to_number(x) if is_string(x)
number(x) := null if x == null
```

An action is one step the Orchestrator will execute. It has a verb (`operation`: `CREATE`, `UPDATE` or `DELETE`), the
identity of the resource (`resource.key`, `resource.name`, `resource.incarnationId`) and a `payload`. The payload names
the resource type and carries what the action sets, as strings. An update payload is a patch: it contains only the
properties that change. The input carries no "before" or "after" state of the resource.

**`actions`** is the set of actions of the plan. It is empty at the manifest stage, so a rule that starts with `some a
in h.actions` produces nothing there without having to test the stage.

**`rtype(a)`** is the resource type of an action (`"TOPIC"`, `"RBAC"`, `"IDENTITY_POOL"`), read from its payload. When
the payload does not name a type, `rtype(a)` is undefined, no rule matches the action, and `core` reports
`resourceType:<actionId>` as missing context. An action nobody can classify never passes unnoticed.

**`prop(a, key)`** reads one property the action sets, or `null` when the action does not set it. Keys are the payload
keys: `"partitions"`, `"role"`, and topic configuration with a `config.` prefix such as `"config.retention.ms"`. A rule
that gets `null` does not judge the property: an update that does not touch the partitions is not checked against the
partition limit again.

**`action_name(a)`** is the name of the resource (`resource.name`), or its key when no name is given.

**`number(x)`** turns a payload value into a number: `number("12")` is `12`, `number(12)` is `12`, `number(null)` is
`null`. It exists because payload values are strings.

Example, in `plan-prod-topic-deletion-requires-approval.json`, the plan has one action. `rtype(a)` is `"TOPIC"`,
`action_name(a)` is `"team-a.old"` and `prop(a, "partitions")` is `null` (a deletion sets nothing).

## 8. Building a finding

A finding is one objection: one policy, on one subject. Every rule produces its findings through `finding(s)`, so they
all have the same fields.

```rego
finding(s) := {
	"findingKey": concat(":", [
		s.policyId, s.constraintKey, stage, part(opt(s, "resourceType")), part(object.get(s, "resourceKey", s.subjectKey)),
		part(opt(s, "incarnationId")), part(opt(s, "propertyPath")), part(opt(s, "operation")), part(opt(s, "actionId")),
	]),
	"policyId": s.policyId,
	...
	"enforcement": enforcement(s.policyId),
	"message": s.message,
	"details": object.get(s, "details", {}),
}
```

**`finding(s)`** takes a small object `s` written by the rule and returns the complete finding. What the rule must
give, what it may give, and what `finding` fills in:

| Field of the finding | Comes from | Default when the rule gives nothing |
|---|---|---|
| `policyId` | `s.policyId` (required) | |
| `constraintKey` | `s.constraintKey` (required): which constraint of the policy is violated | |
| `subjectKind`, `subjectKey` | `s` (required): what the finding is about | |
| `message` | `s.message` (required) | |
| `effect` | `s.effect` | `"DENY"`. The approval rules set `"REQUIRE_APPROVAL"`. |
| `grantKindsAccepted` | `s.grantKinds` | `[]`: nothing can lift the finding |
| `policySemanticsVersion` | `s.semanticsVersion` | `"1"` |
| `resourceType`, `resourceKey`, `incarnationId`, `propertyPath`, `operation`, `actionId` | `s` | `null` |
| `details` | `s.details` | `{}` |
| `enforcement` | computed: `enforcement(s.policyId)` | |
| `messageCode` | computed: the policy id | |
| `findingKey` | computed, see below | |

**`findingKey`** identifies the finding inside one evaluation. It is nine parts joined by `:`

```
policyId : constraintKey : stage : resourceType : resourceKey : incarnationId : propertyPath : operation : actionId
```

with `-` for a part that is absent. Two real keys:

```
AUTHORIZED_PREFIX_REQUIRED:AUTHORIZED_PREFIX:MANIFEST:TOPIC:development/payments.orders:-:/name:-:-
PROD_TOPIC_DELETE_REQUIRES_APPROVAL:SENSITIVE_ENVIRONMENT_DELETE:ACTION_PLAN:TOPIC:production/team-a.old:inc-old:-:DELETE:delete-team-a.old
```

The first is about a topic declared in a manifest: no incarnation, no operation, no action yet. The second is about an
action of a plan. Governance uses the key to check that the detection call and the final call talk about the same
findings.

Three small helpers serve the key: **`opt(s, key)`** reads an optional field of `s` and gives `null` when it is absent;
**`part(x)`** turns `null` into `"-"` and leaves any other value alone; **`resource_key(name)`** prefixes a name with
the environment, `resource_key("team-a.orders")` is `"development/team-a.orders"`, because the same name in two
environments is two resources.

### The subject: `declared` and `acted`

A rule rarely writes the subject fields by hand. It takes them from one of two helpers and merges its own fields on top
with `object.union`.

```rego
declared(rtype, name) := {
	"subjectKind": "RESOURCE",
	"subjectKey": sprintf("%s:%s", [rtype, resource_key(name)]),
	"resourceType": rtype,
	"resourceKey": resource_key(name),
}

acted(a) := {
	"subjectKind": "RESOURCE",
	"subjectKey": sprintf("%s:%s", [rtype(a), a.resource.key]),
	"resourceType": rtype(a),
	"resourceKey": a.resource.key,
	"incarnationId": object.get(a.resource, "incarnationId", null),
	"operation": a.operation,
	"actionId": a.actionId,
}
```

**`declared(rtype, name)`** describes a resource written in the manifest. There is no action and no incarnation yet.
`declared("TOPIC", "team-a.orders")` is:

```json
{"subjectKind": "RESOURCE", "subjectKey": "TOPIC:development/team-a.orders",
 "resourceType": "TOPIC", "resourceKey": "development/team-a.orders"}
```

**`acted(a)`** describes the resource one action of the plan targets, and adds what only a plan knows: the operation,
the action id and the incarnation. For the deletion of the fixture above:

```json
{"subjectKind": "RESOURCE", "subjectKey": "TOPIC:production/team-a.old",
 "resourceType": "TOPIC", "resourceKey": "production/team-a.old",
 "incarnationId": "inc-old", "operation": "DELETE", "actionId": "delete-team-a.old"}
```

The **incarnation** is one lifetime of a resource. A topic that is deleted and created again under the same name is a
new incarnation. Legacy exemptions are attached to an incarnation, so they do not survive a delete and re-create.

A typical rule therefore reads `h.finding(object.union(h.declared("TOPIC", t.name), { policy fields }))` at the
manifest stage and `h.finding(object.union(h.acted(a), { policy fields }))` at the plan stage. Rules whose subject is
not a resource (a team, a repository, a quota, the plan as a whole) write the subject fields themselves.

## 9. Grant kinds

```rego
grant_kinds(operation) := ["PRINCIPAL_EXCEPTION"] if operation == "CREATE"
grant_kinds(operation) := ["PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY"] if operation != "CREATE"

both_grant_kinds := ["PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY"]
ordinary_grant_kind := ["PRINCIPAL_EXCEPTION"]
```

A finding lists the kinds of grant that may lift it, in `grantKindsAccepted`. There are two kinds:

- `PRINCIPAL_EXCEPTION`: an ordinary exception, an explicit permission given to a team or a person.
- `RESOURCE_LEGACY`: a legacy exemption, a condition already accepted on one existing resource.

**`grant_kinds(operation)`** applies one principle: a resource that is being created cannot be "legacy". A `CREATE`
accepts only an ordinary exception; an `UPDATE` or `DELETE` also accepts a legacy exemption.

**`both_grant_kinds`** and **`ordinary_grant_kind`** are the two lists as constants, for rules that do not depend on the
operation. A rule that gives no `grantKinds` at all produces a finding nothing can lift (the hard denials of
`core/authz.rego`, and the approval findings).

## 10. Missing parameters and deferred policies

```rego
missing_parameters(paths) := {sprintf("parameter:%s", [concat(".", p)]) |
	some p in paths
	object.get(config, p, null) == null
}
```

**`missing_parameters(paths)`** takes a list of parameter paths and returns the ones that are absent from `config`,
each written as `parameter:<path>`. Each bundle calls it with the parameters its rules cannot work without and exposes
the result as its `missing_context`.

Example: `missing_parameters([["naming", "topicPattern"], ["naming", "nope"]])` is `{"parameter:naming.nope"}`.

Why it matters: a rule that reads a missing parameter produces no finding (section 1). Without this helper a deleted
parameter would silently disable a policy. With it, the evaluation is reported incomplete: removing
`naming.topicPattern` from `request-allow.json` gives outcome `DENY`, `evaluationComplete: false` and
`missingContext: ["parameter:naming.topicPattern"]`.

```rego
deferred(catalog) := {{"policyId": c.policyId, "reason": "needs the proposed plan; evaluated at ACTION_PLAN"} |
	stage_manifest
	some c in catalog
	not "MANIFEST" in c.stages
}
```

**`deferred(catalog)`** takes the catalogue of a bundle and returns, at the manifest stage only, the policies whose
`stages` do not include `MANIFEST`. These policies need the plan and cannot be evaluated yet. Each bundle exposes the
result as its `deferred_checks`, so that the decision at the manifest stage says openly which checks are still to come.

Example: at the manifest stage the decision lists six deferred policies: `MAX_PARTITIONS_PER_PLAN`,
`TOPIC_DELETE_RESTRICTED`, `RBAC_REVOKE_RESTRICTED`, `IDENTITY_POOL_DELETE_RESTRICTED`,
`PROD_TOPIC_DELETE_REQUIRES_APPROVAL` and `HIGH_IMPACT_CHANGE_REQUIRES_APPROVAL`. At the plan stage the list is empty.
