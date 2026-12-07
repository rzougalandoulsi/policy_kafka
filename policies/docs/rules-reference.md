# Governance rules reference

What every policy checks and how the decision is made, in words, for a reader who does not read Rego. Each entry names
the file and the rule so the code can be found, but the entry is meant to be enough on its own.

Read `docs/lib-reference.md` first if you want to follow the code: the rules are written with its helpers (`h.`).
`docs/contract.md` describes the JSON that goes in and comes out.

Every example was produced by evaluating the bundles with `scripts/opa.sh eval`. Unless stated otherwise the starting
point is `tests/fixtures/inputs/request-allow.json` (team `team-a`, repository `repo-orders`, environment
`development`, manifest stage, one topic `team-a.orders` with 6 partitions) with one value changed.

## Contents

1. [Vocabulary](#1-vocabulary)
2. [Parameters used in the examples](#2-parameters-used-in-the-examples)
3. [The 21 policies at a glance](#3-the-21-policies-at-a-glance)
4. [Hard denials (`core`)](#4-hard-denials-core)
5. [Names (`naming`)](#5-names-naming)
6. [Quotas (`quotas`)](#6-quotas-quotas)
7. [Roles (`resources`)](#7-roles-resources)
8. [Resource limits (`resources`)](#8-resource-limits-resources)
9. [Ownership (`manifests`)](#9-ownership-manifests)
10. [Destructive changes (`changes`)](#10-destructive-changes-changes)
11. [Changes that need approval (`changes`)](#11-changes-that-need-approval-changes)
12. [How the decision is made (`core`)](#12-how-the-decision-is-made-core)
13. [How an exception lifts a denial](#13-how-an-exception-lifts-a-denial)
14. [How a legacy exemption lifts a denial](#14-how-a-legacy-exemption-lifts-a-denial)
15. [How an approval requirement is satisfied](#15-how-an-approval-requirement-is-satisfied)
16. [Updates proposed to legacy exemptions](#16-updates-proposed-to-legacy-exemptions)

## 1. Vocabulary

| Term | Meaning |
|---|---|
| Stage | `MANIFEST`: the team's request is being admitted; only the declared manifest is known. `ACTION_PLAN`: the Orchestrator has compared the manifest with the real state and proposed the actions to execute. Every request is evaluated at both stages. |
| Manifest | What the team declares: topics, role bindings, identity pools. |
| Plan, action | The plan is the list of actions to execute. An action is a verb (`CREATE`, `UPDATE`, `DELETE`), a resource and a payload holding what the action sets. |
| Finding | One objection: one policy, on one subject. |
| Effect | What a finding asks for: `DENY` or `REQUIRE_APPROVAL`. (`WARN` exists in the contract; no rule uses it today.) |
| Enforcement | `enforce` (the default) or `shadow`. A shadow finding is recorded and blocks nothing. Set per policy in `configuration.enforcement`. |
| Grant | Something that lifts a denial: an ordinary exception (`PRINCIPAL_EXCEPTION`) or a legacy exemption (`RESOURCE_LEGACY`). A finding states which kinds it accepts. |
| Incarnation | One lifetime of a resource. Deleting a topic and creating it again gives a new incarnation. |
| Facts | What the Orchestrator knows about the real state: usage figures, who owns what. |
| Parameter | A setting of a policy, under `configuration.parameters`. Supplied by Governance, never by the team. |
| Missing context | Something a rule needs and did not receive. Any missing context makes the evaluation incomplete and the outcome `DENY`. |

## 2. Parameters used in the examples

These are the values of the fixtures. They are examples, not the production configuration.

| Parameter | Value |
|---|---|
| `naming.topicPattern` | `^[a-z][a-z0-9]*([.-][a-z0-9]+)*$` (lower case letters and digits, parts separated by `.` or `-`) |
| `naming.requireTeamPrefix` | `true` |
| `naming.environmentRestrictions.production.forbiddenPatterns` | `^[a-z0-9-]+\.(tmp\|test\|scratch)(\.\|$)` |
| authorised prefixes of `team-a` | `team-a.` for topics, everywhere |
| `rbac.allowedRoles` | `DeveloperRead`, `DeveloperWrite`, `DeveloperManage`, `ResourceOwner` |
| `rbac.forbiddenRoles` | `CloudClusterAdmin`, `EnvironmentAdmin`, `OrganizationAdmin` |
| `rbac.environmentRoles.production` | `DeveloperRead`, `DeveloperWrite`, `DeveloperManage` |
| `rbac.sensitiveRoles` | `DeveloperManage`, `ResourceOwner` |
| `limits.maxTopicsPerManifest` | 50 |
| `limits.maxPartitionsPerTopic` | 64, overridden to 12 in `development` |
| `limits.maxPartitionsPerPlan` | 100 |
| `limits.maxRetentionMs` | 604800000 (7 days) |
| `destructive.topicDeleteAllowedEnvironments` | `development`, `staging`, `production` |
| `destructive.rbacRevokeAllowedEnvironments` | `development`, `staging` |
| `destructive.identityPoolDeleteAllowedEnvironments` | `development` |
| `approvals.productionTopicDeletion`, `approvals.sensitiveRoleAssignment` | `true` |
| `approvals.highImpactPartitionThreshold` | 500 |
| `approvals.sensitiveEnvironments` | `production` |

## 3. The 21 policies at a glance

| Policy | Effect | Stage | Can be lifted by |
|---|---|---|---|
| `RBAC_ADMIN_ROLE_FORBIDDEN` | deny | both | nothing |
| `TEAM_NOT_ACTIVE` | deny | both | nothing |
| `TOPIC_NAME_PATTERN` | deny | both | exception; legacy exemption (existing topic) |
| `AUTHORIZED_PREFIX_REQUIRED` | deny | both | exception; legacy exemption (existing topic) |
| `ENV_NAME_RESTRICTION` | deny | both | exception; legacy exemption (existing topic) |
| `TEAM_QUOTA_EXCEEDED` | deny | both | exception |
| `MAX_PARTITIONS_PER_PLAN` | deny | plan | exception |
| `RBAC_ROLE_ALLOWED` | deny | manifest | exception |
| `RBAC_ENV_RESTRICTED` | deny | manifest | exception |
| `RBAC_TEAM_ROLE_ALLOWED` | deny | manifest | exception |
| `MAX_TOPICS_PER_MANIFEST` | deny | manifest | exception |
| `MAX_PARTITIONS_PER_TOPIC` | deny | both | exception; legacy exemption (existing topic) |
| `TOPIC_RETENTION_LIMIT` | deny | both | exception; legacy exemption (existing topic) |
| `RESOURCE_OWNED_BY_OTHER_REPOSITORY` | deny | both | exception |
| `REPOSITORY_OWNED_BY_OTHER_TEAM` | deny | both | exception |
| `TOPIC_DELETE_RESTRICTED` | deny | plan | exception |
| `RBAC_REVOKE_RESTRICTED` | deny | plan | exception |
| `IDENTITY_POOL_DELETE_RESTRICTED` | deny | plan | exception |
| `PROD_TOPIC_DELETE_REQUIRES_APPROVAL` | approval | plan | an approval |
| `HIGH_IMPACT_CHANGE_REQUIRES_APPROVAL` | approval | plan | an approval |
| `SENSITIVE_PERMISSION_REQUIRES_APPROVAL` | approval | manifest | an approval |

## 4. Hard denials (`core`)

File `bundles/core/authz.rego`. These two policies accept no grant: no exception, exemption or approval lifts them.

### RBAC_ADMIN_ROLE_FORBIDDEN

- **Checks:** nobody is granted an administrative role.
- **Runs at:** both stages.
- **Reads:** the role bindings of the manifest; at the plan stage also the `role` in the payload of each `RBAC` action
  that creates or updates a binding; parameter `rbac.forbiddenRoles`.
- **Logic:**
  1. For every binding of the manifest (top level or inside an identity pool): if its role is in the forbidden list,
     raise a finding on that binding.
  2. At the plan stage, for every `CREATE` or `UPDATE` action on an `RBAC` resource: if the role it assigns is in the
     forbidden list, raise a finding on that action. This second check does not rely on the manifest, so a forbidden
     role cannot reach execution through a plan that differs from it.
- **Example:** a binding with role `OrganizationAdmin` gives outcome `DENY` and the message *role 'OrganizationAdmin' is
  an administrative role and can never be granted through manifests*.
- **Code:** the two first `violations contains` rules of `authz.rego`.

### TEAM_NOT_ACTIVE

- **Checks:** the team's governance profile is active.
- **Runs at:** both stages.
- **Reads:** `configuration.teamStatus`.
- **Logic:** if the status is anything other than `ACTIVE`, raise one finding on the team.
- **Example:** with `teamStatus` set to `SUSPENDED`: `DENY`, *team 'team-a' is SUSPENDED; only an ACTIVE team can submit
  changes*.
- **Code:** the third `violations contains` rule of `authz.rego`.

## 5. Names (`naming`)

File `bundles/naming/naming.rego`. The three policies check the same list of topic names, built by the rule `named`:

- At the manifest stage: every topic the manifest declares.
- At the plan stage: the topic targeted by every `CREATE` or `UPDATE` action on a `TOPIC`.

Checking at the manifest stage refuses a bad new name early. Checking again at the plan stage is the only place where
an existing topic can keep a name that a legacy exemption tolerates, because only the plan knows which incarnation of
the topic is concerned. For all three policies a legacy exemption uses the strategy `PRESERVE_EXACT`: it tolerates
exactly one name. A topic being created accepts only an ordinary exception.

### TOPIC_NAME_PATTERN

- **Checks:** the topic name has the required shape.
- **Reads:** parameter `naming.topicPattern` (a regular expression).
- **Logic:** for each name in the list, if it does not match the pattern, raise a finding on property `/name`.
- **Example:** topic `team-a.Orders_V2` (upper case and underscore): `DENY`, with the message
  `topic 'team-a.Orders_V2' does not match pattern ^[a-z][a-z0-9]*([.-][a-z0-9]+)*$`.

### AUTHORIZED_PREFIX_REQUIRED

- **Checks:** the topic name starts with a prefix the team is allowed to use.
- **Reads:** parameter `naming.requireTeamPrefix`; `configuration.authorizedPrefixes`.
- **Logic:**
  1. If `requireTeamPrefix` is not `true`, the policy does nothing.
  2. Take the team's prefixes for resource type `TOPIC` whose scope covers this environment (`GLOBAL`,
     `EACH_ENVIRONMENT` or `ENV:<environment>`).
  3. For each name in the list, if it starts with none of them (ignoring case), raise a finding. A team with no prefix
     at all fails for every topic; the message then says *none configured*.
- **Example:** topic `payments.orders`: `DENY`, *topic 'payments.orders' must start with an authorised prefix of team
  'team-a' (team-a.)*.

### ENV_NAME_RESTRICTION

- **Checks:** the topic name is not one of the kinds of name forbidden in this environment.
- **Reads:** parameter `naming.environmentRestrictions.<environment>.forbiddenPatterns` (a list of regular
  expressions; an environment without an entry has no restriction).
- **Logic:** for each name in the list, collect the forbidden patterns it matches. If there is at least one, raise one
  finding that lists them.
- **Example:** topic `team-a.tmp.orders` in `production`: `DENY`, with the message
  `topic 'team-a.tmp.orders' is not allowed in environment 'production' (matches ^[a-z0-9-]+\.(tmp|test|scratch)(\.|$))`.
  The same name in `development` passes.

## 6. Quotas (`quotas`)

File `bundles/quotas/quotas.rego`. Both policies work on usage figures, not on the manifest. For each metric the
Orchestrator reports three numbers in `facts.usage.<METRIC>`:

- `before`: what the team uses now.
- `after`: what it will use once the change is fully applied.
- `executionPeak`: the highest value reached while the change is being applied. Removals are not credited before they
  are confirmed, so the peak can be higher than `after`.

### TEAM_QUOTA_EXCEEDED

- **Checks:** the team stays within its quota for every limited metric.
- **Runs at:** both stages, whenever the usage figures are present.
- **Reads:** `configuration.quotas.<METRIC>.limit` and `.scope`; `facts.usage.<METRIC>`.
- **Logic:**
  1. For each metric that has a quota and usage figures, take the worst of `after` and `executionPeak`.
  2. If the worst value is greater than the limit, raise a finding on the team's quota for that metric.
  3. A metric with no quota is not checked. At the plan stage a quota without usage figures is missing context
     (`usage:<METRIC>`), never an unlimited quota.
- **Example:** `tests/fixtures/inputs/request-team-quota-exceeded.json`, quota 100 partitions, usage 96 before and 108
  after: `DENY`, *team 'team-a' would use 108 TOPIC_PARTITIONS but its quota is 100 (96 before this change, 108 after,
  108 at the peak of its execution)*.

### MAX_PARTITIONS_PER_PLAN

- **Checks:** a single plan does not add too many partitions.
- **Runs at:** the plan stage only.
- **Reads:** `facts.usage.TOPIC_PARTITIONS`; parameter `limits.maxPartitionsPerPlan` (with per-environment override).
- **Logic:**
  1. Partitions added by the plan = `executionPeak` minus `before`. The actions cannot give this number: an update says
     how many partitions a topic gets, not how many it had.
  2. If that number is greater than the limit, raise one finding on the plan.
  3. Every plan must carry the `TOPIC_PARTITIONS` usage figures; without them the evaluation is incomplete
     (`usage:TOPIC_PARTITIONS`).
- **Example:** `tests/fixtures/inputs/plan-partitions-over-plan-limit.json`: `DENY`, *plan creates 120 partitions,
  maximum is 100*.

## 7. Roles (`resources`)

File `bundles/resources/rbac.rego`. Three policies decide which roles a manifest may request. All three run at the
manifest stage only, on every binding of the manifest, and all three skip a role that is on the forbidden list: that
case belongs to `RBAC_ADMIN_ROLE_FORBIDDEN`, and reporting it twice would suggest that an exception could help.

### RBAC_ROLE_ALLOWED

- **Checks:** the role is on the general allow-list.
- **Reads:** parameter `rbac.allowedRoles`.
- **Logic:** for each binding, if its role is not in the list, raise a finding on property `/role`.
- **Example:** role `Operator`: `DENY`, *role 'Operator' is not an authorized role*.

### RBAC_ENV_RESTRICTED

- **Checks:** the role is permitted in this environment.
- **Reads:** parameter `rbac.environmentRoles.<environment>`.
- **Logic:** if the environment has a list, every binding whose role is not in it raises a finding. An environment
  without a list has no extra restriction.
- **Example:** role `ResourceOwner` in `production`: `DENY`, *role 'ResourceOwner' is not permitted in environment
  'production'*. The same request also raises `SENSITIVE_PERMISSION_REQUIRES_APPROVAL`; the denial decides the outcome.

### RBAC_TEAM_ROLE_ALLOWED

- **Checks:** the team itself is allowed to grant the role.
- **Reads:** parameter `team.allowedRoles` (the team's own setting); if that list is empty, parameter
  `rbac.teamRoles.<teamId>`.
- **Logic:**
  1. Take the team's own list when it is not empty, otherwise the global list for this team.
  2. If neither exists, the policy does not apply to this team.
  3. Otherwise every binding whose role is not in the list raises a finding.
- **Example:** with `team.allowedRoles` set to `DeveloperRead`, a binding with `DeveloperWrite`: `DENY`, *team 'team-a'
  may not grant role 'DeveloperWrite'*. With no list configured for the team, the same binding passes.

## 8. Resource limits (`resources`)

File `bundles/resources/limits.rego`. The topic rules work on a list built by the rule `topics`, the same way as the
names: declared topics at the manifest stage, `CREATE` and `UPDATE` actions on topics at the plan stage. For each topic
the list holds its partitions and its retention.

At the plan stage these values come from the payload of the action. An update is a patch: when it does not set a
property, the value is absent and the property is not judged again. Limits are read with `h.limit`, so each may have a
per-environment override.

### MAX_TOPICS_PER_MANIFEST

- **Checks:** a manifest does not declare too many topics.
- **Runs at:** the manifest stage only.
- **Reads:** the number of topics in the manifest; parameter `limits.maxTopicsPerManifest`.
- **Logic:** if the count is greater than the limit, raise one finding on the manifest.
- **Example:** two topics with the limit lowered to 1: `DENY`, *manifest declares 2 topics, maximum is 1*.

### MAX_PARTITIONS_PER_TOPIC

- **Checks:** a topic does not have too many partitions.
- **Runs at:** both stages.
- **Reads:** the partitions of each topic; parameter `limits.maxPartitionsPerTopic`.
- **Logic:** for each topic whose partitions are known and greater than the limit, raise a finding on property
  `/partitions`.
- **Legacy exemption:** strategy `MAXIMUM_BOUND`. An existing topic may keep a tolerated number of partitions or go
  below it, never above.
- **Example:** 24 partitions in `development`, where the limit is 12: `DENY`, *topic 'team-a.orders' requests 24
  partitions, maximum is 12*. In an environment without override the limit is 64 and the same topic passes.

### TOPIC_RETENTION_LIMIT

- **Checks:** a topic does not keep data longer than allowed.
- **Runs at:** both stages.
- **Reads:** at the manifest stage `retentionMs` of the topic or, when it is absent, `config["retention.ms"]`; at the
  plan stage `config.retention.ms` in the payload; parameter `limits.maxRetentionMs`.
- **Logic:**
  1. Normalise the retention: `-1` means unlimited and is replaced by the largest possible number, so it exceeds any
     limit.
  2. For each topic whose retention is known and greater than the limit, raise a finding on property
     `/configuration/retention.ms`.
- **Legacy exemption:** strategy `MAXIMUM_BOUND`.
- **Example:** retention `-1`: `DENY`, *topic 'team-a.orders' retention unlimited exceeds limit 604800000 ms*. Retention
  of 14 days: *retention 1209600000 ms exceeds limit 604800000 ms*. A topic that sets no retention is not flagged.

## 9. Ownership (`manifests`)

File `bundles/manifests/manifests.rego`. Both policies rely on facts from the Orchestrator about the confirmed state of
the environment. The facts normally arrive with the plan, so the policies decide at the plan stage; they also decide at
the manifest stage when the facts are already present.

### RESOURCE_OWNED_BY_OTHER_REPOSITORY

- **Checks:** a repository does not declare a topic or identity pool that another repository already owns.
- **Reads:** `facts.resourceOwners`, a map from `TYPE:name` to the owning repository; `request.repositoryId`.
- **Logic:**
  1. Build the list of resources this request introduces (rule `introduced`): at the manifest stage every declared
     topic and identity pool; at the plan stage every `CREATE` action on a topic or identity pool.
  2. For each of them, if the facts name an owner and the owner is a different repository, raise a finding.
  3. Resources the request does not introduce are ignored, even if the facts mention them.
- **Example:** facts say `TOPIC:team-a.orders` belongs to `repo-billing`: `DENY`, *topic 'team-a.orders' is owned by
  repository 'repo-billing'; repository 'repo-orders' cannot declare it*.

### REPOSITORY_OWNED_BY_OTHER_TEAM

- **Checks:** a team does not manage a repository whose resources belong to another team.
- **Reads:** `facts.ownership.ownerTeamId`; the team of the request.
- **Logic:** if the facts give an owner team and it is not the requesting team, raise one finding on the repository.
- **Example:** owner team `team-b`: `DENY`, *repository 'repo-orders' has confirmed state under another team; team
  'team-a' cannot manage it*.

## 10. Destructive changes (`changes`)

File `bundles/changes/destructive.rego`. One rule produces three policies. It runs at the plan stage only, because a
removal only exists as an action: a manifest never says "delete", it just stops declaring the resource.

| Policy | Action concerned | Parameter listing the environments where it is allowed |
|---|---|---|
| `TOPIC_DELETE_RESTRICTED` | `DELETE` on a `TOPIC` | `destructive.topicDeleteAllowedEnvironments` |
| `RBAC_REVOKE_RESTRICTED` | `DELETE` on an `RBAC` binding | `destructive.rbacRevokeAllowedEnvironments` |
| `IDENTITY_POOL_DELETE_RESTRICTED` | `DELETE` on an `IDENTITY_POOL` | `destructive.identityPoolDeleteAllowedEnvironments` |

- **Logic:** for every `DELETE` action whose resource type is in the table, if the request's environment is not in the
  corresponding list, raise a finding on that action. A deletion of any other resource type is not restricted by this
  rule.
- **Examples**, in `production`:
  - Revoking a binding: `DENY`, *revoking binding 'sa-123#orders#DeveloperRead' is not allowed in environment
    'production'*.
  - Deleting an identity pool: `DENY`, *deleting identity pool 'pool-orders' is not allowed in environment
    'production'*.
  - Deleting a topic is allowed in production by the example parameters. With `production` removed from the list:
    `DENY`, *deleting topic 'team-a.old' is not allowed in environment 'production'*.

## 11. Changes that need approval (`changes`)

Files `bundles/changes/approval.rego` (the three policies) and `bundles/changes/changes.rego` (the requirements).

These policies never deny. Each produces a finding with effect `REQUIRE_APPROVAL`, which accepts no grant: an exception
cannot replace a human decision. Two of them apply only in a *sensitive environment*: one listed in parameter
`approvals.sensitiveEnvironments`, which defaults to `production` when the parameter is absent.

### PROD_TOPIC_DELETE_REQUIRES_APPROVAL

- **Checks:** deleting a topic in a sensitive environment is approved by someone.
- **Runs at:** the plan stage.
- **Logic:** if parameter `approvals.productionTopicDeletion` is `true` and the environment is sensitive, every `DELETE`
  action on a topic raises a finding.
- **Example:** `tests/fixtures/inputs/plan-prod-topic-deletion-requires-approval.json`: `REQUIRE_APPROVAL`, *deleting
  topic 'team-a.old' in production requires approval*.

### HIGH_IMPACT_CHANGE_REQUIRES_APPROVAL

- **Checks:** a plan that creates a large number of partitions at once is approved.
- **Runs at:** the plan stage, in any environment.
- **Logic:**
  1. Add up the `partitions` of every `CREATE` action on a topic.
  2. If the total is greater than or equal to parameter `approvals.highImpactPartitionThreshold`, raise one finding on
     the plan.
- **Note:** this counts partitions of new topics from the actions. `MAX_PARTITIONS_PER_PLAN` counts every added
  partition, including those added to existing topics, from the usage figures. The two numbers can differ.
- **Example:** one new topic with 48 partitions and the threshold lowered to 40: `REQUIRE_APPROVAL`, *plan creates 48
  partitions (threshold 40) and requires approval*.

### SENSITIVE_PERMISSION_REQUIRES_APPROVAL

- **Checks:** granting a sensitive role in a sensitive environment is approved.
- **Runs at:** the manifest stage.
- **Logic:** if parameter `approvals.sensitiveRoleAssignment` is `true` and the environment is sensitive, every binding
  whose role is in parameter `rbac.sensitiveRoles` raises a finding.
- **Example:** role `DeveloperManage` in `production`: `REQUIRE_APPROVAL`, *granting sensitive role 'DeveloperManage' in
  production requires approval*.

### From findings to approval requirements

Rule `approval_requirements` in `changes.rego`. A finding says *what* needs approval; a requirement says *who* must
approve.

1. Keep the approval findings that are enforced. A policy in shadow mode creates no requirement.
2. Create one requirement per policy, covering all its findings. Three topic deletions in one plan give one
   requirement, not three.
3. Fill in who may approve. The settings come from parameter `approvals.requirements.<policyId>`, over
   `approvals.defaults`, over built-in values:

   | Setting | Meaning | Built-in value |
   |---|---|---|
   | `eligibleGroups` | groups whose members may approve | `governance-approver` |
   | `quorum` | number of distinct approvers needed | 1 |
   | `requesterMayApprove` | whether the person who made the request may approve it | `false` |
   | `expiresAfterSeconds` | how long the approval case stays open | 86400 (one day) |

4. Bind the requirement to an exact target: at the manifest stage the digest of the manifest; at the plan stage the
   digests of the manifest and of the plan. If either changes, an earlier approval no longer matches.

## 12. How the decision is made (`core`)

File `bundles/core/evaluation.rego`. Governance calls OPA twice per evaluation: `violations` (detection) and `decision`
(final). Both read the same input and run the same rules. The final call additionally receives the grants and the
approval records Governance found for the detected findings.

### Step 1: gather the findings

Rule `raw_findings`. The findings are the hard denials of `core/authz.rego` plus the `violations` of each of the five
domain bundles (`manifests`, `naming`, `quotas`, `resources`, `changes`). `core` does not import the bundles; it reads
`data.governance.<bundle>.violations` by name, and a bundle that is not loaded contributes nothing. The findings are
sorted by key so the result is the same on every run.

### Step 2: check that nothing is missing

Rule `missing_context`. The evaluation is complete only if this list is empty. It contains:

| Entry | Raised when |
|---|---|
| `bundle:<name>` | one of the five domain bundles is not loaded |
| `bundle-contract:<name>` | a bundle is written for another major version of the contract than `core` |
| `parameter:<path>` | a policy parameter a bundle needs is absent |
| `plan` | the stage is `ACTION_PLAN` and there is no plan |
| `facts.complete` | at the plan stage, the Orchestrator did not mark its facts as complete |
| anything in `facts.missing` | at the plan stage, the Orchestrator itself lists a fact it could not provide |
| `operation:<actionId>` | an action's verb is not `CREATE`, `UPDATE` or `DELETE` |
| `resourceType:<actionId>` | an action's payload does not name a resource type |
| `usage:<METRIC>` | at the plan stage, a quota is defined for a metric with no usage figures, or the `TOPIC_PARTITIONS` figures are absent |

This is the safety net of the whole design. A rule that lacks data produces no finding, which on its own would look
like a pass. The list turns "could not check" into an explicit, blocking answer.

### Step 3 (detection): return the `violations` document

The findings, the approval requirements, the missing context, the deferred checks (policies that need the plan, listed
at the manifest stage) and `evaluationComplete`.

### Step 4 (final): sort the findings

| List in the decision | What goes in |
|---|---|
| `shadowFindings` | every finding of a policy in shadow mode |
| `warnings` | enforced findings with effect `WARN` |
| `exemptedFindings` | enforced denials that a grant lifts (sections 13 and 14), with the grant that did |
| `blockingFindings` | enforced denials that no grant lifts |
| `approvalRequirements` | requirements not yet satisfied (section 15) |
| `satisfiedRequirements` | requirements satisfied, with the approval case that did |
| `deferredChecks` | policies waiting for the plan, plus denials set aside at the manifest stage because a legacy exemption names them (section 14) |

### Step 5 (final): choose the outcome

Rule `outcome`, in this order:

1. The evaluation is incomplete: `DENY`.
2. There is at least one blocking finding: `DENY`.
3. There is at least one unsatisfied requirement: `REQUIRE_APPROVAL`.
4. Otherwise: `ALLOW`.

Examples: `plan-incomplete-facts.json` gives `DENY` with no blocking finding at all, because `facts.complete` is not
true. A topic deletion in production that is also forbidden by `TOPIC_DELETE_RESTRICTED` gives `DENY`, not
`REQUIRE_APPROVAL`: there is nothing to approve while a denial stands.

## 13. How an exception lifts a denial

File `bundles/core/exceptions.rego`, rule `exception_applies`. An ordinary exception is an explicit permission to
deviate from one policy, given to a team or a person. Governance selects candidates from its database and passes them
in `input.exceptions`; the Rego decides whether each one applies. An exception lifts a finding when **all** of these
hold:

1. The finding accepts `PRINCIPAL_EXCEPTION` and its effect is `DENY`. Approval findings are never lifted this way.
2. Same policy, and same version of the policy's meaning (`policySemanticsVersion`). When the meaning of a policy
   changes, old exceptions stop applying.
3. Same constraint, or the exception's constraint is `*`.
4. The exception belongs to the team of the request, or names no team.
5. The subject matches: for a `TEAM` exception, the team; for a `PRINCIPAL` exception, the caller's subject and issuer.
6. The evaluation time is on or after `validFrom` and before `expiresAt`.
7. The scope matches. Each part of the scope is optional and means "any" when absent:

   | Scope part | Matches when |
   |---|---|
   | `environments` | mode `ANY`, or mode `EXACT` and the environment is in `ids` |
   | `repositories` | mode `ANY`, or mode `EXACT` and the repository is in `ids` |
   | `resourceType` | equal to the finding's resource type |
   | `resourceSelector` | type `ANY`; or `EXACT` and the value is the resource name; or `PREFIX` and the name starts with the value |
   | `stages` | empty, or contains the current stage |
   | `operations` | empty, or contains the finding's operation. A finding at the manifest stage has no operation and is not excluded by this part. |

**Example:** `tests/fixtures/inputs/request-unauthorized-prefix-exempted.json`. Topic `payments.orders` violates
`AUTHORIZED_PREFIX_REQUIRED`. The input carries a `TEAM` exception for `team-a` on that policy, limited to
`development`, to topics, and to names starting with `payments.`, valid from 1 November to 31 December 2026. All seven
conditions hold: the finding moves to `exemptedFindings` with grant `exc-fixture` and the outcome is `ALLOW`. Without
the exception the same request is `DENY`.

**Which grant is chosen.** Rule `grant`. When several grants apply to one finding, a legacy exemption is preferred, then
the ordinary exception with the lowest id. Exactly one grant is recorded per finding.

## 14. How a legacy exemption lifts a denial

File `bundles/core/exceptions.rego`, rules `legacy_applies`, `identifies`, `preserved`. A legacy exemption records that
one existing resource is allowed to keep a condition that no longer complies, for example a topic created before the
naming policy. It is attached to a resource lifetime and may only be kept or improved. Governance passes the candidates
in `input.resourceExemptions`. An exemption lifts a finding when **all** of these hold:

1. The stage is `ACTION_PLAN` and the finding is about an action that is not a `CREATE`.
2. The exemption is for the same incarnation as the action.
3. The exemption names this finding (rule `identifies`): the finding accepts `RESOURCE_LEGACY`; the exemption is
   `ACTIVE`, belongs to the team and the environment, and has the same resource type, resource key, policy, version of
   the policy's meaning, constraint and property; it has started and has not expired.
4. The exemption's comparison strategy is the one the rule declares for this finding (`details.legacyStrategy`).
5. The value the action proposes (`details.proposed`) respects what the exemption tolerates (`toleratedCondition`):

   | Strategy | The proposed value is accepted when | Used by |
   |---|---|---|
   | `PRESERVE_EXACT` | it equals the tolerated value | the three naming policies |
   | `MAXIMUM_BOUND` | it is a number less than or equal to the tolerated value | `MAX_PARTITIONS_PER_TOPIC`, `TOPIC_RETENTION_LIMIT` |
   | `MINIMUM_BOUND` | it is a number greater than or equal to the tolerated value | no rule today |
   | `PERMISSION_SUBSET` | it is a list with no element outside the tolerated list | no rule today |

**Example:** `tests/fixtures/inputs/plan-legacy-topic-update-exempted.json`. The plan updates the retention of topic
`legacy-orders`, whose name has no authorised prefix. The update raises `AUTHORIZED_PREFIX_REQUIRED` on `/name`. The
input carries an active exemption for that topic, that incarnation, that policy and that property, with strategy
`PRESERVE_EXACT` and tolerated value `legacy-orders`. The name is unchanged, so the finding moves to `exemptedFindings`
with grant kind `RESOURCE_LEGACY` and the outcome is `ALLOW`.

**At the manifest stage** there is no incarnation yet, so an exemption cannot be applied. Rule `deferred`: a denial that
an active exemption names (condition 3) is neither blocking nor exempted; it is listed in `deferredChecks` and decided
at the plan stage. Without this, a team could never submit a manifest that still contains a grandfathered topic.

## 15. How an approval requirement is satisfied

File `bundles/core/approvals.rego`, rule `satisfies`. Once people have voted on an approval case, Governance passes the
record in `input.approvalEvidence`. A requirement is satisfied by a record when **all** of these hold:

1. Same requirement id and same requirement version.
2. Same target: same kind (`MANIFEST` or `PLAN`), same manifest digest, same plan digest. An approval given for one
   plan does not carry over to a different plan.
3. The record has not expired at the evaluation time.
4. Counting only approvers who belong to one of the requirement's eligible groups and, unless
   `requesterMayApprove` is `true`, who are not the person who made the request: the number of distinct approvers
   reaches the quorum.

A satisfied requirement moves from `approvalRequirements` to `satisfiedRequirements`, with the id of the approval case.
When several records satisfy it, the case with the lowest id is reported. With no requirement left outstanding and no
blocking finding, the outcome becomes `ALLOW`.

## 16. Updates proposed to legacy exemptions

File `bundles/core/exceptions.rego`, rules `tightening`, `deleted_resource`, `remediated`; collected by
`exemption_updates` in `evaluation.rego` and returned as `proposedExemptionUpdates`.

A legacy exemption should shrink over time and disappear when it is no longer needed. At the plan stage the decision
proposes changes to the exemptions of the resources the plan touches. Each proposal names the action that must succeed
first: Governance applies it only after the backend confirms that action on the same incarnation.

| Transition | Proposed when | Effect once confirmed |
|---|---|---|
| `TIGHTEN` | a finding is lifted by an exemption with a numeric bound (`MAXIMUM_BOUND` or `MINIMUM_BOUND`) and the proposed value is different from the tolerated one, hence better | the tolerated value becomes the new value. A topic allowed 40 partitions that goes down to 30 is from then on allowed 30. |
| `REMEDIATED` | the plan updates the resource and sets the exempted property, and no finding (enforced or shadow) reports the exempted constraint on it any more, while the policy is still in the catalogue | the exemption ends: the resource became compliant |
| `RETIRED` | the plan deletes the resource | the exemption ends with the resource's lifetime |

Two cautions built into `REMEDIATED`: an update that does not set the exempted property proves nothing about it, and an
exemption whose policy has left the catalogue is left alone, because the silence of a removed policy proves nothing
either.
