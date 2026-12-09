# Governance tables and policies, explained

A plain-language guide to the tables that manage policies, exceptions, exemptions and quotas, and to the vocabulary
of the policy catalogue. It answers four questions:

1. What is each table for, and when is it filled?
2. How do the tables point at each other?
3. What is the difference between a rule and a policy, and what is a `policyId`?
4. What does each field of a catalogue entry mean?

The example rows are written by hand (team `payments`, made-up ids). They are illustrations, not an extract of a
database. Counts and file references were read from the code on 2026-12-09.

Related pages: [`opa-payloads-and-tables.md`](opa-payloads-and-tables.md) maps each table to the OPA input and
output; [`../policies/docs/rules-reference.md`](../policies/docs/rules-reference.md) describes every policy;
[`../policies/docs/bundle-authoring.md`](../policies/docs/bundle-authoring.md) explains how to write one.

## Contents

- [1. The big picture](#1-the-big-picture)
- [2. How the tables relate](#2-how-the-tables-relate)
- [3. The story, step by step, with data](#3-the-story-step-by-step-with-data)
- [4. Quotas](#4-quotas)
- [5. Team profile and prefixes](#5-team-profile-and-prefixes)
- [6. Approvals](#6-approvals)
- [7. Field reference per table](#7-field-reference-per-table)
- [8. Rules, policies and the policyId](#8-rules-policies-and-the-policyid)
- [9. The catalogue entry, field by field](#9-the-catalogue-entry-field-by-field)
- [10. How a grant is matched to a finding](#10-how-a-grant-is-matched-to-a-finding)
- [11. All 21 policies at a glance](#11-all-21-policies-at-a-glance)
- [12. Things to know](#12-things-to-know)

---

## 1. The big picture

The Rego rules are **not** in the database. The database holds three things: the parameters the rules use, the
permissions to break a rule, and the evidence of what the rules answered.

The tables are filled at three different moments:

| Moment | Who writes | Tables |
|---|---|---|
| **Setup**: before any request, changes rarely | A platform admin, or Governance itself | `policy_configuration`, `policy_bundle_version`, `policy_release`, `policy_release_selection`, `team_governance_config`, `team_authorized_prefix`, `quota_definition`, `team_quota_override`, `approval_configuration` |
| **Grants**: when someone is allowed to break a rule | A platform admin | `policy_exception`, `resource_exemption`, `resource_exemption_rule` |
| **Every request**: each time a team submits a manifest | Governance, automatically | `policy_evaluation`, `policy_finding`, `governance_decision`, `shadow_finding`, `approval_case`, `approval_action` |

Setup and grants are **inputs**: Governance reads them to build what it sends to OPA. The last group is the
**output**: what OPA answered, kept as evidence.

Four patterns repeat in almost every table:

| Pattern | Meaning |
|---|---|
| `revision` | A counter that goes up on every change. An evaluation records the revision it used, so a past decision can prove which version of a row it was based on. |
| `status` with `revoked_at` / `revoked_by` | Rows are switched off, never deleted, so the history stays auditable. |
| `valid_from` / `expires_at` | A grant has a time window. A database check enforces `expires_at > valid_from`. |
| `created_by` as JSON | An actor reference such as `{"type":"USER","id":"alice"}` or `{"type":"SYSTEM","id":"migration"}`, so people and automation can be told apart. |

---

## 2. How the tables relate

```mermaid
flowchart TB
  subgraph Setup
    PBV[policy_bundle_version]
    PR[policy_release]
    PRS[policy_release_selection]
    PC[policy_configuration]
    TGC[team_governance_config]
    TAP[team_authorized_prefix]
    QD[quota_definition]
    TQO[team_quota_override]
  end
  subgraph Grants
    PE[policy_exception]
    RE[resource_exemption]
    RER[resource_exemption_rule]
  end
  subgraph Evidence
    PEV[policy_evaluation]
    PF[policy_finding]
  end
  PBV -. the ACTIVE ones form .-> PR
  PRS == release_id ==> PR
  TAP == team_id ==> TGC
  TQO == team_id ==> TGC
  TQO == metric and scope_key ==> QD
  RER == resource_exemption_id ==> RE
  PF == evaluation_id ==> PEV
  PEV -. policy_release_id .-> PR
  PEV -. version inside configuration_revisions .-> PC
  PF -. policy_exception_id .-> PE
  PF -. resource_exemption_rule_id .-> RER
```

Thick arrows are real foreign keys in the database. Dotted arrows are ids stored as plain text.

Why plain text for some links? Because they point at **a past version** of something. A finding written in December
must still say which exception lifted it, even if that exception is revoked in January. A foreign key would not add
anything, and the revision number stored next to the id (`applied_grant_revision`) says exactly which version was used.

---

## 3. The story, step by step, with data

One story links all the tables: team `payments` wants a topic with more partitions than allowed.

### Step 1. Installation: `policy_configuration`

**What it is for.** The numbers the rules use. The Rego says "partitions must not exceed the limit"; this table says
the limit is 64. A number can change without touching Rego.

**When it is filled.** The migration seeds the first row. Later an admin adds rows with
`POST /api/v1/admin/policy-configurations`, then `/{id}/activate`.

| id | version | status | content (extract) | created_by | activated_at |
|---|---|---|---|---|---|
| `cfg-initial` | 1 | `RETIRED` | `{"limits":{"maxPartitionsPerTopic":64}}` | system | 1 Dec |
| `cfg-8f2a` | 2 | `ACTIVE` | `{"limits":{"maxPartitionsPerTopic":96}}` | alice | 5 Dec |
| `cfg-c41d` | 3 | `DRAFT` | `{"limits":{"maxPartitionsPerTopic":128}}` | alice | |

- `content` has the sections `naming`, `rbac`, `limits`, `destructive`, `approvals`, and optionally `enforcement`
  (which policies run in shadow mode).
- Exactly one row can be `ACTIVE` (a unique index enforces it). That row is sent to OPA.
- A change is a **new row**, not an edit. Version 1 is kept so you can roll back, and so an old decision can still
  say "I was made with version 1".

### Step 2. Loading the rules: `policy_bundle_version`

**What it is for.** The Rego code itself, stored as uploaded archives. It is used in **local mode**, where Governance
serves the bundles to OPA. In release mode (OpenShift, where the OPA sidecar downloads signed bundles from
Artifactory) it is not used.

**When it is filled.** An admin uploads with `POST /api/v1/admin/policy-bundles`, then activates.

| id | bundle_name | revision | status | uploaded_by |
|---|---|---|---|---|
| `bv-01` | naming | 1.2.0 | `RETIRED` | bob |
| `bv-02` | naming | 1.2.1 | `ACTIVE` | bob |
| `bv-03` | resources | 2.0.0 | `ACTIVE` | bob |
| `bv-04` | core | 1.4.0 | `ACTIVE` | bob |
| ... | quotas, changes, manifests | ... | `ACTIVE` | ... |

One `ACTIVE` row per bundle name. Six active rows make the running rule set.

### Step 3. Naming the rule set: `policy_release` and `policy_release_selection`

**What they are for.** Six bundle revisions are awkward to quote. A **release** is one name for one exact
combination, so a decision can say "made with `rel-3fa9c1d20b7e`".

**When they are filled.** Nobody writes them by hand. Every 30 seconds Governance looks at what should be running
(the six `ACTIVE` rows in local mode, or the release manifest file in release mode). If that combination was never
seen, it inserts a row in `policy_release`. Then it points this installation at it in `policy_release_selection`.

`policy_release`: one row per combination ever seen, never modified.

| id | bundle_manifest (shortened) | source | created_at |
|---|---|---|---|
| `rel-77b0e4a1c935` | `{"naming":"1.2.0","resources":"2.0.0","core":"1.4.0",...}` | local | 1 Dec |
| `rel-3fa9c1d20b7e` | `{"naming":"1.2.1","resources":"2.0.0","core":"1.4.0",...}` | local | 5 Dec |

The id is a hash of the revisions, so the same combination always gets the same id.

`policy_release_selection`: one row per installation, updated in place.

| deployment_realm | release_id | revision | selected_by |
|---|---|---|---|
| `local` | `rel-3fa9c1d20b7e` | 2 | `{"type":"SYSTEM","id":"release-source:local"}` |

Why two tables? `policy_release` is **history** (every rule set this installation ever ran).
`policy_release_selection` is **the present** (the one it runs now). The selection is the expectation; what OPA
really loaded is verified at every evaluation.

```mermaid
sequenceDiagram
  autonumber
  actor Admin
  participant Gov as Governance
  participant DB as Database
  participant OPA
  Admin->>Gov: create and activate a configuration
  Gov->>DB: policy_configuration (new row ACTIVE, previous one RETIRED)
  Admin->>Gov: upload and activate bundle naming 1.2.1
  Gov->>DB: policy_bundle_version (new row ACTIVE, previous one RETIRED)
  OPA->>Gov: poll bundles
  Gov-->>OPA: the six ACTIVE bundles
  loop every 30 seconds
    Gov->>DB: read the expected set of bundle revisions
    Gov->>DB: policy_release (insert only if this combination is new)
    Gov->>DB: policy_release_selection (point this realm at it)
  end
```

### Step 4. Monday, a request is denied: `policy_evaluation` and `policy_finding`

Team `payments` submits a manifest creating topic `payments.orders` with 100 partitions in production. Governance
builds the input from steps 1 to 3, asks OPA, and stores the answer.

`policy_evaluation`: one row per time OPA was asked.

| id | request_id | stage | attempt_number | state | outcome | policy_release_id | configuration_revisions |
|---|---|---|---|---|---|---|---|
| `ev-100` | `req-55` | `MANIFEST` | 1 | `COMPLETED` | `DENY` | `rel-3fa9c1d20b7e` | `{"policyConfiguration":2,"team":7}` |

This row is the **proof**: request 55 was denied, with release `rel-3fa9...` and configuration version 2. If the
limit changes next week, the row still shows what was true on Monday.

`policy_finding`: one row per problem a rule found.

| id | evaluation_id | policy_id | resource_key | property_path | operation | effect | disposition | policy_exception_id |
|---|---|---|---|---|---|---|---|---|
| 9001 | `ev-100` | `MAX_PARTITIONS_PER_TOPIC` | `production/payments.orders` | `/partitions` | `CREATE` | `DENY` | `BLOCKING` | |

Why two tables? One evaluation can give many findings (ten topics, three bad ones: three rows). The evaluation holds
the overall answer; the findings hold the reasons, one searchable row each.

`effect` and `disposition` are different:

- `effect` is what the rule **wanted** (`DENY`).
- `disposition` is what **finally happened** to the finding (`BLOCKING`: nobody had waived it).

```mermaid
sequenceDiagram
  autonumber
  actor Team
  participant Gov as Governance
  participant DB as Database
  participant OPA
  Team->>Gov: submit manifest
  Gov->>DB: read policy_configuration, team profile, prefixes, quotas, release selection
  Gov->>OPA: pass 1 detection (base input)
  OPA-->>Gov: raw findings
  Gov->>DB: look for grants matching the findings (policy_exception, resource_exemption_rule)
  Gov->>OPA: pass 2 final (same input plus the grants found)
  OPA-->>Gov: outcome and the disposition of each finding
  Gov->>DB: one transaction writes governance_decision, policy_evaluation, policy_finding, request_artifact
  alt outcome DENY
    Gov-->>Team: request refused, with the blocking findings
  else outcome REQUIRE_APPROVAL
    Gov->>DB: approval_case opened
  else outcome ALLOW at the plan stage
    Gov->>DB: execution_authorization issued
  end
```

### Step 5. Tuesday, the admin grants an exception: `policy_exception`

The team has a good reason. An admin creates an exception with `POST /api/v1/admin/exceptions`.

| id | policy_id | subject_type | subject_ref | scope (shortened) | status | valid_from | expires_at | reason |
|---|---|---|---|---|---|---|---|---|
| `exc-12` | `MAX_PARTITIONS_PER_TOPIC` | `TEAM` | `{"teamId":"payments"}` | production, topics with prefix `payments.orders` | `ACTIVE` | 8 Dec | 8 Mar | Black Friday load |

In words: until 8 March, team payments may exceed the partition limit in production for topics starting with
`payments.orders`. An exception always has an end date.

### Step 6. Tuesday, the request is retried: a new evaluation and a new finding

| id | request_id | stage | attempt_number | outcome | exception_versions |
|---|---|---|---|---|---|
| `ev-101` | `req-56` | `MANIFEST` | 1 | `ALLOW` | `[{"kind":"PRINCIPAL_EXCEPTION","id":"exc-12","revision":1}]` |

| id | evaluation_id | policy_id | effect | disposition | policy_exception_id | applied_grant_revision |
|---|---|---|---|---|---|---|
| 9002 | `ev-101` | `MAX_PARTITIONS_PER_TOPIC` | `DENY` | `EXEMPTED` | `exc-12` | 1 |

The rule **still fired** (`effect = DENY`), but the finding is `EXEMPTED` and names the exception that lifted it. An
auditor reads finding 9002, follows `exc-12`, and sees who approved it and why.

```mermaid
sequenceDiagram
  autonumber
  actor Team
  actor Admin
  participant Gov as Governance
  participant DB as Database
  participant OPA
  Note over Team,OPA: Monday
  Team->>Gov: create payments.orders with 100 partitions
  Gov->>OPA: detection, then final (no grant found)
  Gov->>DB: policy_evaluation ev-100 DENY, policy_finding 9001 BLOCKING
  Gov-->>Team: denied by MAX_PARTITIONS_PER_TOPIC
  Note over Team,OPA: Tuesday
  Admin->>Gov: create an exception for team payments
  Gov->>DB: policy_exception exc-12 ACTIVE until 8 March
  Team->>Gov: submit the same manifest again
  Gov->>OPA: detection
  Gov->>DB: find exc-12 for this finding
  Gov->>OPA: final, with exc-12
  Gov->>DB: policy_evaluation ev-101 ALLOW, policy_finding 9002 EXEMPTED by exc-12
  Gov-->>Team: allowed
```

### Step 7. The other kind of grant: `resource_exemption`

An exception is for something a team **wants to do**. An exemption is for something that **already exists** and
breaks a rule: a topic `legacy-orders` created years ago, whose name does not start with a payments prefix. Without
an exemption, every future change to that topic would be denied for its name.

`resource_exemption`: one row per old resource.

| id | team_id | resource_type | resource_key | incarnation_id | status | evidence_reference |
|---|---|---|---|---|---|---|
| `rex-3` | payments | `TOPIC` | `production/legacy-orders` | `inc-2019` | `ACTIVE` | inventory-2026-11 |

`resource_exemption_rule`: one row per rule that resource may break.

| id | resource_exemption_id | policy_id | property_path | comparison_strategy | tolerated_condition | status |
|---|---|---|---|---|---|---|
| `rxr-8` | `rex-3` | `AUTHORIZED_PREFIX_REQUIRED` | `/name` | `PRESERVE_EXACT` | `{"value":"legacy-orders"}` | `ACTIVE` |
| `rxr-9` | `rex-3` | `MAX_PARTITIONS_PER_TOPIC` | `/partitions` | `MAXIMUM_BOUND` | `{"value":200}` | `ACTIVE` |

In words: `legacy-orders` may keep its name as long as it stays exactly `legacy-orders`, and may keep up to 200
partitions.

When payments later updates this topic, the finding gets `disposition = EXEMPTED` with
`resource_exemption_rule_id = rxr-8`: the same mechanism as step 6, with the other id column.

These rows are **updated automatically** after a successful execution:

| What happened | Effect on the rule row |
|---|---|
| The topic went from 200 to 150 partitions | `rxr-9` tightens: tolerated value becomes 150. It cannot go back to 200. |
| The topic became compliant | status `REMEDIATED` |
| The topic was deleted | the exemption goes `RETIRED` |

```mermaid
sequenceDiagram
  autonumber
  actor Team
  participant Gov as Governance
  participant DB as Database
  participant OPA
  participant Orch as Orchestrator
  Team->>Gov: reduce legacy-orders from 200 to 150 partitions
  Gov->>OPA: detection (bad name, and 150 is above the limit of 96)
  Gov->>DB: find rules rxr-8 and rxr-9 for this resource
  Gov->>OPA: final, with both exemption rules
  OPA-->>Gov: ALLOW, findings EXEMPTED, proposed update: tighten rxr-9 to 150
  Gov->>DB: policy_evaluation, policy_finding (EXEMPTED, rule id and revision)
  Gov->>Orch: execute the plan
  Orch-->>Gov: execution confirmed
  Gov->>DB: resource_exemption_rule rxr-9 tolerated value 150, revision + 1
```

### Exception versus exemption

| | `policy_exception` | `resource_exemption` |
|---|---|---|
| Granted to | a team or a person | one existing resource |
| Covers | future actions matching a scope | the state the resource is already in |
| Ends | always, at `expires_at` | when the resource is fixed, deleted, or the exemption revoked |
| Created by | admin API | **no path in production code yet** (see section 12) |
| Grant kind name | `PRINCIPAL_EXCEPTION` | `RESOURCE_LEGACY` |
| Example | "payments may create big topics until March" | "`legacy-orders` may keep its old name" |

---

## 4. Quotas

Two tables: a default for everyone, and an override per team.

`quota_definition`: the default limit.

| metric | scope_key | unit | default_limit | enabled |
|---|---|---|---|---|
| `TOPICS` | `EACH_ENVIRONMENT` | `TOPIC` | 25 | true |
| `TOPIC_PARTITIONS` | `EACH_ENVIRONMENT` | `PARTITION` | 450 | true |
| `TOPICS` | `ENV:production` | `TOPIC` | 15 | true |

`team_quota_override`: one team's own limit.

| id | team_id | metric | scope_key | limit_value | status | valid_from | expires_at | reason |
|---|---|---|---|---|---|---|---|---|
| `qov-1` | payments | `TOPICS` | `ENV:production` | 100 | `ACTIVE` | 1 Dec | | Large domain |

- `metric` is what is counted: `TOPICS`, `TOPIC_PARTITIONS`, `SCHEMAS`, `IDENTITY_POOLS`, `SERVICE_ACCOUNTS`,
  `CONNECTORS`, `RBAC_BINDINGS`, `FLINK_STATEMENTS`.
- `scope_key` is `EACH_ENVIRONMENT` (the limit applies separately in every environment) or `ENV:<name>` (that
  environment only).
- `enabled = false` means the default is not enforced. All defaults were seeded disabled with limit 0.
- `expires_at` empty means the override is permanent; a date makes it a temporary raise.

**Which limit applies?** The first match in this order:

1. the team override for `ENV:<environment>`
2. the team override for `EACH_ENVIRONMENT`
3. the enabled definition for `ENV:<environment>`
4. the enabled definition for `EACH_ENVIRONMENT`
5. otherwise, no limit

With the rows above: payments gets 100 topics in production (rule 1) and 25 elsewhere (rule 4). Another team gets 15
in production (rule 3) and 25 elsewhere.

**There is no usage table.** Current usage arrives as a fact with each plan from the Orchestrator. The older tables
`quota_reservation` and `repository_usage` were dropped in migration V17.

---

## 5. Team profile and prefixes

`team_governance_config`: the team profile.

| team_id | status | policy_parameters | revision | source |
|---|---|---|---|---|
| payments | `ACTIVE` | `{"allowedRoles":["DeveloperRead","DeveloperWrite"]}` | 7 | governance |

- `status`: `PENDING_REGISTRATION`, `ACTIVE`, `SUSPENDED`, `DISABLED`. A team that is not active is refused by the
  policy `TEAM_NOT_ACTIVE`.
- `policy_parameters`: team-specific parameters passed to OPA.
- `source`, `source_version`, `synced_at`: who owns the row, `governance` or an external registry.

`team_authorized_prefix`: one row per prefix. This is what ownership rests on.

| id | team_id | resource_type | scope_key | prefix | status |
|---|---|---|---|---|---|
| `pfx-1` | payments | `ALL` | `GLOBAL` | `payments.` | `ACTIVE` |
| `pfx-2` | payments | `ALL` | `GLOBAL` | `orders.` | `ACTIVE` |

A unique index blocks the same active prefix twice **for one team**. Nothing in the database stops two teams from
holding the same prefix: uniqueness across teams is guaranteed outside the code, by decision.

---

## 6. Approvals

`approval_configuration` holds the defaults handed to the rules: `approverRoles`, `requiredApprovals`,
`separationOfDuties`, `ttlHours`. Like `policy_configuration`, it is versioned with one `ACTIVE` row.

`approval_case`: one approval round on one exact target.

| id | request_id | stage | round_number | target_digest | status_projection | deadline_at |
|---|---|---|---|---|---|---|
| `apc-4` | `req-60` | `ACTION_PLAN` | 1 | `sha256:9c1e...` | `PENDING` | 12 Dec |

- `target_digest`: hash of what is being approved. If the content changes, the approval no longer applies.
- `requirements`: the requirements exactly as OPA returned them, never modified.
- `status_projection`: a copy of the workflow state (`PENDING`, `APPROVED`, `REJECTED`, `EXPIRED`, `CANCELLED`,
  `SUPERSEDED`). It is written by the workflow only, never through the API.
- `flowable_*`, `business_key`: the link to the Flowable process, which owns the tasks and the deadline timer.
- A unique index allows only one `PENDING` case per request and stage.

`approval_action`: one vote.

| id | approval_case_id | requirement_id | actor_key | action | comment |
|---|---|---|---|---|---|
| `apa-9` | `apc-4` | `PROD_TOPIC_DELETE_REQUIRES_APPROVAL` | carol | `APPROVE` | Confirmed with the team |

- `authorization_evidence`: the groups that made the voter eligible at that moment.
- A unique index allows one vote per person per requirement, so a repeated delivery never adds to the quorum.

```mermaid
sequenceDiagram
  autonumber
  actor Team
  actor Approver
  participant Gov as Governance
  participant DB as Database
  participant OPA
  Team->>Gov: plan deletes a production topic
  Gov->>OPA: detection, then final
  OPA-->>Gov: REQUIRE_APPROVAL with the requirements
  Gov->>DB: policy_evaluation, policy_finding (APPROVAL_PENDING)
  Gov->>DB: approval_case opened (PENDING), workflow started
  Approver->>Gov: approve
  Gov->>DB: approval_action (one vote)
  Gov->>DB: approval_case becomes APPROVED when the quorum is reached
  Gov->>OPA: evaluate again, with the approval evidence
  OPA-->>Gov: ALLOW
  Gov->>DB: policy_evaluation attempt 2, policy_finding (APPROVAL_SATISFIED)
```

---

## 7. Field reference per table

### `policy_configuration`

| Field | Meaning |
|---|---|
| `id`, `version` | Identity, and a number that goes up with each new row |
| `content` | The parameters as one JSON document |
| `status` | `DRAFT`, `ACTIVE` or `RETIRED`; one `ACTIVE` at most |
| `comment`, `created_by`, `created_at`, `activated_at`, `retired_at` | Who, why, when |

### `policy_bundle_version`

| Field | Meaning |
|---|---|
| `bundle_name`, `revision` | Which bundle and its version |
| `sha256`, `bundle` | Hash and bytes of the archive |
| `manifest` | The bundle's own manifest (roots, revision) |
| `test_report`, `failure_reason` | Result of the checks at upload |
| `status` | `UPLOADED`, `ACTIVE`, `RETIRED`, `FAILED`; one `ACTIVE` per bundle name |

### `policy_release` and `policy_release_selection`

| Field | Meaning |
|---|---|
| `policy_release.id` | `rel-` plus a hash of the bundle revisions |
| `bundle_manifest` | The revision of each bundle in the release |
| `manifest_digest` | Hash of that list, unique |
| `input_contract_version`, `output_contract_version` | The shape of OPA input and output the release expects |
| `source`, `source_commit` | Where the release came from |
| `policy_release_selection.deployment_realm` | The installation name (default `local`) |
| `release_id`, `revision`, `selected_at`, `selected_by` | The release expected there, and the trace of the last switch |

### `policy_exception`

| Field | Meaning |
|---|---|
| `policy_id` | The policy waived |
| `constraint_key` | Which check inside the policy; `*` covers all of them |
| `policy_semantics_version` | The version of the policy's meaning the grant was given for |
| `subject_type`, `subject_ref` | Who benefits: `TEAM` or `PRINCIPAL` |
| `scope` | Where it applies: environments, repositories, resource type, resource selector (`ANY`, `EXACT`, `PREFIX`), stages, operations |
| `effect` | Always `WAIVE_VIOLATION` |
| `status` | `PENDING`, `ACTIVE`, `REVOKED` |
| `valid_from`, `expires_at` | The window; expiry is mandatory |
| `reason`, `approved_by`, `replaces_exception_id` | Justification, approver, the grant it supersedes |
| `review_note` | Why a migrated exception was left `PENDING` |
| `principal_id`, `environment`, `resource_pattern`, `action_types` | The original simpler form, kept because the API still shows it. The `scope` JSON is what counts. |

### `resource_exemption` and `resource_exemption_rule`

| Field | Meaning |
|---|---|
| `team_id`, `resource_type`, `resource_key` | The resource |
| `incarnation_id` | This particular lifetime of the resource. Delete and recreate it: the new one inherits nothing. |
| `evidence_reference` | Pointer to the proof that it existed in this state |
| `original_repository_id` | Provenance only; the exemption follows the resource, not the repository |
| `status` (exemption) | `ACTIVE`, `RETIRED` (resource gone), `REVOKED` |
| `policy_id`, `constraint_key`, `policy_semantics_version` | The policy being tolerated |
| `property_path` | The property, e.g. `/partitions`; `@constraint` when no single property applies |
| `tolerated_condition` | The accepted value, e.g. `{"schemaVersion":1,"value":200}` |
| `comparison_strategy` | How a proposed value is compared with the tolerated one (section 9.3) |
| `original_evidence` | The value observed when the exemption was granted |
| `status` (rule) | `ACTIVE`, `REMEDIATED`, `RETIRED`, `REVOKED` |
| `last_confirmed_*` | The last time the real state was confirmed to still match |

### `policy_evaluation`

| Field | Meaning |
|---|---|
| `stage` | `MANIFEST`, `ACTION_PLAN` or `TEAM_REGISTRATION` |
| `attempt_number` | Retry counter, unique per request and stage |
| `state` | `PENDING`, `DETECTING`, `RESOLVING`, `FINALIZING`, then `COMPLETED`, `FAILED` or `SUPERSEDED` |
| `outcome` | `ALLOW`, `DENY`, `REQUIRE_APPROVAL`, `ERROR` |
| `policy_release_id`, `configuration_revisions`, `exception_versions` | Exactly which rules, parameters and grants were used |
| `detector_*`, `final_*` | Evidence of the two OPA passes |
| `*_artifact_id` | Pointers to the stored input and output payloads |
| `approval_requirements`, `requirements_digest` | The approvals OPA asked for, and their hash |

A check enforces that `COMPLETED` carries a business outcome and `FAILED` carries `ERROR`, so a technical failure can
never be read as a deny.

### `policy_finding`

| Field | Meaning |
|---|---|
| `evaluation_id` | The evaluation it belongs to |
| `finding_key` | Unique key of the finding inside the evaluation |
| `policy_id`, `constraint_key`, `policy_semantics_version` | Which policy, which check, which meaning |
| `subject_kind`, `subject_key`, `resource_type`, `resource_key`, `property_path` | What it is about |
| `operation` | `CREATE`, `UPDATE`, `DELETE`, `UNCHANGED` |
| `effect` | What the rule wanted: `DENY`, `REQUIRE_APPROVAL`, `WARN` |
| `disposition` | What finally happened (table below) |
| `policy_exception_id` or `resource_exemption_rule_id`, `applied_grant_revision` | The grant that lifted it, and at which revision |
| `approval_case_id` | The approval case that covers it |
| `message_code`, `message`, `details` | Stable code, readable text, extra data |

| `disposition` | Meaning |
|---|---|
| `BLOCKING` | The request is denied because of it |
| `EXEMPTED` | Lifted by an exception or an exemption |
| `APPROVAL_PENDING` | Waiting for an approval |
| `APPROVAL_SATISFIED` | Covered by a granted approval |
| `WARNING` | Informational |
| `SHADOW` | The policy runs in shadow mode: recorded, never blocking |
| `DEFERRED` | The manifest stage left the check to the plan stage |

A check enforces that an `EXEMPTED` finding names exactly one grant, and that no other finding names any.

### `governance_decision` and `shadow_finding`

`governance_decision` is the short summary of an evaluation, the form the request lifecycle and the API read. It
shares its id with the matching `policy_evaluation`. `shadow_finding` is the earlier log of shadow-mode findings.
Both are still written.

---

## 8. Rules, policies and the policyId

A **policy** is a named business requirement. A **rule** is the piece of Rego that checks it. The `policyId` is the
name that ties them together.

| | Policy | Rule |
|---|---|---|
| What it is | A requirement in business words: "a topic must start with one of the team's prefixes" | The Rego block that detects when the requirement is broken |
| Who cares | Admins, auditors, teams | Whoever writes Rego |
| How it is identified | By its `policyId`, e.g. `AUTHORIZED_PREFIX_REQUIRED` | It has no name of its own: it is a `violations contains ... if { ... }` block |
| Where it shows up | The database, the admin console, the exception form, messages | Only inside the bundle |

In practice there is one rule per policy, which is why the two words are used interchangeably in the docs.

"Rule" is also Rego's word for any statement. In `naming.rego`, `named`, `spec` and `prefix_list` are Rego rules too,
but they are helpers. Only the `violations contains ...` blocks are rules in the policy sense.

### Where the policyId is defined

There is no central registry file and no database table. The id is a plain string written **twice in the bundle that
owns it**. Example from `policies/bundles/naming/naming.rego`.

**In the rule (the logic).** It runs on every evaluation and stamps the id on each finding:

```rego
violations contains h.finding(spec(s, "AUTHORIZED_PREFIX_REQUIRED", "AUTHORIZED_PREFIX", msg)) if {
	h.config.naming.requireTeamPrefix == true
	some s in named
	not h.has_authorized_prefix("TOPIC", s.name)
	msg := sprintf("topic '%s' must start with an authorised prefix ...", [...])
}
```

In words: for every topic name in the request, if it does not start with one of the team's prefixes, emit a finding
labelled `AUTHORIZED_PREFIX_REQUIRED`.

**In the `catalog` (the description).** Static data; it checks nothing:

```rego
catalog := [
	{"policyId": "AUTHORIZED_PREFIX_REQUIRED", "bundle": "naming", "kind": "VIOLATION",
	 "section": "naming", "severity": "DENY", "bypassable": true,
	 "stages": ["MANIFEST", "ACTION_PLAN"], "resourceType": "TOPIC",
	 "semanticsVersion": "1", "constraintKey": "AUTHORIZED_PREFIX",
	 "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY"],
	 "legacyComparisonStrategy": "PRESERVE_EXACT", "evaluationScope": "RESOURCE",
	 "description": "..."},
]
```

The rule is the policy's **behaviour**; the catalogue entry is its **identity card**.

### What the catalogue is for

Each bundle has its own `catalog`. The core bundle joins them into one list,
`data.governance.core.policy_catalog` (`policies/bundles/core/core.rego:56`). That merged list is used four ways:

| Use | How |
|---|---|
| Admin console | `GET /api/v1/admin/policies` returns it. The exception form offers only the bypassable ids. |
| Deferred checks | At the manifest stage, a plan-only policy is reported as "will be checked later". |
| Exemption clean-up | An exemption is marked `REMEDIATED` only if its policy is still in the catalogue. |
| Tests | `tests/core_test.rego` fails if a rule emits a `policyId` that has no catalogue entry. |

### How the id links to the tables

```mermaid
flowchart LR
  R[Rule in naming.rego] -- emits a finding with policyId --> F[policy_finding.policy_id]
  C[catalog entry in naming.rego] -- same policyId --> M[merged catalogue, admin console]
  F -. compared with .- E[policy_exception.policy_id]
  F -. compared with .- X[resource_exemption_rule.policy_id]
  P[policy_configuration.content.enforcement] -. shadow mode per policyId .- R
```

OPA matches a finding to a grant by comparing these strings. That is why a policy id must never be reused for a
different check: old exceptions and exemptions would silently apply to the new meaning.

### Adding a policy

Two steps, in the same bundle: write the `violations contains ...` rule with a new id, and add its entry to that
bundle's `catalog`. No Java change, no database change. The test suite catches a missing catalogue entry.

---

## 9. The catalogue entry, field by field

| Field | Question it answers |
|---|---|
| `policyId` | What is the policy called? |
| `bundle`, `section`, `resourceType`, `description` | Where does it live, what family, what kind of resource, in words |
| `kind` | Does it block (`VIOLATION`) or ask for approval (`APPROVAL`)? |
| `severity` | How strongly does it block? |
| `bypassable`, `acceptedGrantKinds` | Can a permission lift it, and which kind? |
| `legacyComparisonStrategy` | How may an old resource keep breaking it? |
| `evaluationScope` | What does it judge: a resource, the manifest, the plan, the team? |
| `stages` | When can it run? |
| `semanticsVersion` | Which version of its meaning is in force? |
| `constraintKey` | Which exact check inside it? |

### 9.1 `severity`

| Value | When the policy fires | Can a grant lift it? | Count |
|---|---|---|---|
| `DENY` | The request is refused | Yes, if the policy accepts a grant kind | 16 |
| `HARD_DENY` | The request is refused | Never | 2: `RBAC_ADMIN_ROLE_FORBIDDEN`, `TEAM_NOT_ACTIVE` |
| `REQUIRE_APPROVAL` | The request waits for approvers | No; approval is the only way through | 3 |

Examples:

- **`DENY`**: 100 partitions where the limit is 96. Refused, but an admin can grant an exception.
- **`HARD_DENY`**: someone asks for the `OrganizationAdmin` role. Refused, and the exception form does not offer this
  policy.
- **`REQUIRE_APPROVAL`**: a production topic is deleted. Nothing is wrong, but a person must say yes first.

The schema (`policies/contracts/catalog.schema.json`) keeps the fields consistent:

- `HARD_DENY` forces `bypassable: false` and an empty `acceptedGrantKinds`.
- `kind: APPROVAL` forces `severity: REQUIRE_APPROVAL`, also not bypassable.
- `kind: VIOLATION` allows only `DENY` or `HARD_DENY`.

The catalogue `severity` becomes `policy_finding.effect`. What finally happened is the separate `disposition`.

### 9.2 `acceptedGrantKinds`

A grant is a permission to break a rule. There are two kinds:

| Grant kind | Backed by | Meaning |
|---|---|---|
| `PRINCIPAL_EXCEPTION` | `policy_exception` | A team or person may break the policy for a while |
| `RESOURCE_LEGACY` | `resource_exemption_rule` | One existing resource may stay as it is |

| Value | Meaning | Count |
|---|---|---|
| `[]` | Nothing can lift it | 5: the two hard denials and the three approvals |
| `["PRINCIPAL_EXCEPTION"]` | An exception can; no legacy exemption | 11 |
| `["PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY"]` | Both | 5: the three naming policies, `MAX_PARTITIONS_PER_TOPIC`, `TOPIC_RETENTION_LIMIT` |

Why only five accept a legacy exemption: an exemption needs **a property of one resource that can be frozen** (a
name, a partition count, a retention). "The team is over quota" is not a state of one old resource.

`bypassable` is simply "the list is not empty".

**The catalogue gives the maximum; each finding can narrow it.** Each finding carries its own list,
`grantKindsAccepted` (`policies/bundles/core/lib.rego:127`):

- For a `CREATE`, only `PRINCIPAL_EXCEPTION`. A resource being created now cannot be legacy.
- For an `UPDATE`, both.

Example with `AUTHORIZED_PREFIX_REQUIRED`: creating a new topic `orders-v2` with a bad name can only be saved by an
exception; updating the old topic `legacy-orders` can use its exemption.

### 9.3 `legacyComparisonStrategy`

"Legacy" means a resource that existed before the rule and has a row in `resource_exemption_rule`. The exemption
stores a tolerated value. The strategy is the comparison between the value the request **proposes** and that
**tolerated** value (`policies/bundles/core/exceptions.rego:146`).

| Strategy | The exemption holds when | Example | Policies |
|---|---|---|---|
| `PRESERVE_EXACT` | proposed = tolerated | Tolerated name `legacy-orders`: any change is fine as long as the name stays exactly that | the three naming policies |
| `MAXIMUM_BOUND` | proposed <= tolerated | Tolerated 200 partitions: 200 or 150 is fine, 250 is refused | `MAX_PARTITIONS_PER_TOPIC`, `TOPIC_RETENTION_LIMIT` |
| `MINIMUM_BOUND` | proposed >= tolerated | The mirror, for a rule that demands "at least N" | none today |
| `PERMISSION_SUBSET` | every proposed item is in the tolerated list | Tolerated roles `[A, B]`: `[A]` is fine, `[A, C]` is refused | none today |
| `NOT_EXEMPTABLE` | never | | the other 16 |

The idea behind all of them: **an old resource may stay as bad as it is, or get better, but never get worse.**

- **Tightening.** With the two bound strategies, when a confirmed execution improves the value, the tolerated value
  follows it and cannot go back.
- **`NOT_EXEMPTABLE` does not mean "nothing can lift it".** It only rules out the legacy exemption.
  `MAX_TOPICS_PER_MANIFEST` is `NOT_EXEMPTABLE` and can still be waived by an ordinary exception.

The strategy is written in three places that must agree: the catalogue entry, the finding
(`details.legacyStrategy` with `details.proposed`), and `resource_exemption_rule.comparison_strategy`.

### 9.4 `evaluationScope`

What unit the policy judges.

| Value | The policy judges | Example | Count |
|---|---|---|---|
| `RESOURCE` | each resource on its own | "this topic has too many partitions": three bad topics, three findings | 15 |
| `MANIFEST` | the submitted manifest as a whole | `MAX_TOPICS_PER_MANIFEST` | 1 |
| `PLAN` | the whole plan of actions | `MAX_PARTITIONS_PER_PLAN`, `HIGH_IMPACT_CHANGE_REQUIRES_APPROVAL` | 2 |
| `TEAM` | the team's overall situation | `TEAM_QUOTA_EXCEEDED`, `TEAM_NOT_ACTIVE` | 2 |
| `REPOSITORY` | the repository | `REPOSITORY_OWNED_BY_OTHER_TEAM` | 1 |

It tells you how many findings to expect (one per offending resource, or one for the whole request), and why legacy
exemptions are limited to `RESOURCE` policies.

This field is **descriptive only**. No Rego rule and no Java code reads it to decide anything. The real subject of a
finding is set by the rule, in `subject_kind` and `subject_key`.

### 9.5 `stages`

A request is evaluated at two moments:

- **`MANIFEST`**: the team submits what it wants. Only the manifest is known.
- **`ACTION_PLAN`**: the Orchestrator has computed the plan. The concrete actions and the facts (current usage,
  existing resources) are known.

| Value | Why | Count |
|---|---|---|
| `["MANIFEST", "ACTION_PLAN"]` | Checked early on the manifest, and again on the plan | 10 |
| `["MANIFEST"]` | Needs only the manifest, or the caller's roles (empty at the plan stage) | 5 |
| `["ACTION_PLAN"]` | Needs to know what will really happen | 6 |

Example: `TOPIC_DELETE_RESTRICTED` is plan-only. A manifest lists the topics the team wants; a deletion is something
the Orchestrator deduces when a topic is missing from it. The policy cannot fire before the plan exists.

Why check twice: a bad name is refused immediately, without waiting for a plan; the plan stage then confirms it
against the real actions, and is the only stage where a legacy exemption can apply.

Mechanical use: at the manifest stage, every policy without `MANIFEST` in its list is reported as a **deferred
check** (`policies/bundles/core/lib.rego:150`), so a manifest-stage `ALLOW` says honestly what has not been checked
yet.

### 9.6 `semanticsVersion`

The version of **what the policy means**. It is `"1"` for all 21 policies today.

A grant is given against a specific meaning. Each grant stores the version it was given for
(`policy_exception.policy_semantics_version`, `resource_exemption_rule.policy_semantics_version`), and it applies
only if the versions are equal.

Example:

1. Today `MAX_PARTITIONS_PER_TOPIC` means "partitions <= the limit". Exception `exc-12` was granted for version `"1"`.
2. Next year the policy changes to "partitions x replication factor <= limit". The catalogue goes to `"2"`.
3. Findings now carry `"2"`. `exc-12` says `"1"`, so it stops matching, and the policy blocks until an admin reviews
   and grants again.

Bump it only when the meaning changes incompatibly. Changing a number in `policy_configuration` or fixing a message
does not need a bump.

### 9.7 `constraintKey`

The exact check inside the policy. Most policies have one fixed key:

| Policy | `constraintKey` |
|---|---|
| `AUTHORIZED_PREFIX_REQUIRED` | `AUTHORIZED_PREFIX` |
| `MAX_PARTITIONS_PER_TOPIC` | `MAX_PARTITIONS` |
| `TOPIC_RETENTION_LIMIT` | `MAX_RETENTION` |
| `TOPIC_DELETE_RESTRICTED` | `ENVIRONMENT_ALLOWED` |

One policy shows why the field exists: **`TEAM_QUOTA_EXCEEDED`**. Its catalogue entry has `constraintKey: "*"`, and
the rule sets the key to the quota metric on each finding (`policies/bundles/quotas/quotas.rego:13`). One policy,
eight possible constraints.

| Exception on `TEAM_QUOTA_EXCEEDED` with `constraint_key` | Effect |
|---|---|
| `TOPICS` | The team may exceed its topic quota, and is still blocked on partitions |
| `*` | The team may exceed every quota |

So `policyId` picks the policy, and `constraintKey` lets a grant be as narrow as one check inside it. The key is also
part of `policy_finding.constraint_key`, of the finding's unique key, and of the unique index of
`resource_exemption_rule`.

---

## 10. How a grant is matched to a finding

For a grant to lift a finding, every line must hold:

```
the finding accepts this kind of grant   (grantKindsAccepted)
AND the finding's effect is DENY
AND same policyId
AND same semanticsVersion                (the meaning has not changed since the grant)
AND constraintKey equal, or '*'          (the grant covers this check)
AND the grant is in force now            (status ACTIVE, inside valid_from .. expires_at)
```

Then, depending on the kind:

| For a `policy_exception` | For a `resource_exemption_rule` |
|---|---|
| the subject matches: the team, or the principal | same team, resource type, resource key and incarnation |
| the scope matches: environment, repository, resource selector, stage, operation | same property path |
| | the comparison strategy holds: the proposed value is no worse than the tolerated one |

```mermaid
sequenceDiagram
  autonumber
  participant Gov as Governance
  participant DB as Database
  participant OPA
  Gov->>OPA: pass 1 detection
  OPA-->>Gov: findings, each with grantKindsAccepted
  alt a finding accepts PRINCIPAL_EXCEPTION
    Gov->>DB: active policy_exception rows of the team for those policies
  end
  alt a finding accepts RESOURCE_LEGACY and names a resource
    Gov->>DB: active resource_exemption_rule rows for those resources
  end
  Gov->>OPA: pass 2 final, with the candidate grants
  Note over OPA: OPA applies the matching conditions above
  OPA-->>Gov: each finding is BLOCKING or EXEMPTED (grant id and revision)
  Gov->>Gov: refuse a grant of a kind the finding did not accept
  Gov->>DB: policy_finding rows
```

Governance only **selects candidates**; OPA decides whether a grant really applies.

---

## 11. All 21 policies at a glance

Stages: **M** = `MANIFEST`, **P** = `ACTION_PLAN`. Grants: **E** = `PRINCIPAL_EXCEPTION`, **L** = `RESOURCE_LEGACY`.
`semanticsVersion` is `"1"` everywhere.

| policyId | Bundle | Severity | Stages | Grants | Legacy strategy | Scope | constraintKey |
|---|---|---|---|---|---|---|---|
| `RBAC_ADMIN_ROLE_FORBIDDEN` | core | `HARD_DENY` | M, P | none | not exemptable | RESOURCE | `FORBIDDEN_ROLE` |
| `TEAM_NOT_ACTIVE` | core | `HARD_DENY` | M, P | none | not exemptable | TEAM | `TEAM_STATUS` |
| `TOPIC_NAME_PATTERN` | naming | `DENY` | M, P | E, L | `PRESERVE_EXACT` | RESOURCE | `TOPIC_PATTERN` |
| `AUTHORIZED_PREFIX_REQUIRED` | naming | `DENY` | M, P | E, L | `PRESERVE_EXACT` | RESOURCE | `AUTHORIZED_PREFIX` |
| `ENV_NAME_RESTRICTION` | naming | `DENY` | M, P | E, L | `PRESERVE_EXACT` | RESOURCE | `ENV_FORBIDDEN_PATTERN` |
| `MAX_PARTITIONS_PER_TOPIC` | resources | `DENY` | M, P | E, L | `MAXIMUM_BOUND` | RESOURCE | `MAX_PARTITIONS` |
| `TOPIC_RETENTION_LIMIT` | resources | `DENY` | M, P | E, L | `MAXIMUM_BOUND` | RESOURCE | `MAX_RETENTION` |
| `MAX_TOPICS_PER_MANIFEST` | resources | `DENY` | M | E | not exemptable | MANIFEST | `MAX_TOPICS` |
| `RBAC_ROLE_ALLOWED` | resources | `DENY` | M | E | not exemptable | RESOURCE | `ALLOWED_ROLE` |
| `RBAC_ENV_RESTRICTED` | resources | `DENY` | M | E | not exemptable | RESOURCE | `ENVIRONMENT_ROLE` |
| `RBAC_TEAM_ROLE_ALLOWED` | resources | `DENY` | M | E | not exemptable | RESOURCE | `TEAM_ROLE` |
| `TEAM_QUOTA_EXCEEDED` | quotas | `DENY` | M, P | E | not exemptable | TEAM | `*` (the metric) |
| `MAX_PARTITIONS_PER_PLAN` | quotas | `DENY` | P | E | not exemptable | PLAN | `MAX_PARTITIONS_PER_PLAN` |
| `TOPIC_DELETE_RESTRICTED` | changes | `DENY` | P | E | not exemptable | RESOURCE | `ENVIRONMENT_ALLOWED` |
| `RBAC_REVOKE_RESTRICTED` | changes | `DENY` | P | E | not exemptable | RESOURCE | `ENVIRONMENT_ALLOWED` |
| `IDENTITY_POOL_DELETE_RESTRICTED` | changes | `DENY` | P | E | not exemptable | RESOURCE | `ENVIRONMENT_ALLOWED` |
| `PROD_TOPIC_DELETE_REQUIRES_APPROVAL` | changes | `REQUIRE_APPROVAL` | P | none | not exemptable | RESOURCE | `SENSITIVE_ENVIRONMENT_DELETE` |
| `HIGH_IMPACT_CHANGE_REQUIRES_APPROVAL` | changes | `REQUIRE_APPROVAL` | P | none | not exemptable | PLAN | `PARTITIONS_CREATED` |
| `SENSITIVE_PERMISSION_REQUIRES_APPROVAL` | changes | `REQUIRE_APPROVAL` | M | none | not exemptable | RESOURCE | `SENSITIVE_ROLE` |
| `RESOURCE_OWNED_BY_OTHER_REPOSITORY` | manifests | `DENY` | M, P | E | not exemptable | RESOURCE | `RESOURCE_OWNER` |
| `REPOSITORY_OWNED_BY_OTHER_TEAM` | manifests | `DENY` | M, P | E | not exemptable | REPOSITORY | `REPOSITORY_OWNER` |

---

## 12. Things to know

1. **Nothing in production code creates a `resource_exemption`.** The admin API only lists and revokes them ("no
   enrolment here"), and only the integration tests insert them, with direct SQL. Enrolling existing resources is a
   procedure still to be built or scripted. Until then these two tables stay empty outside tests.
2. **Prefix uniqueness across teams is not enforced by the database.** The unique index is per team. It is guaranteed
   outside the code, by decision.
3. **There is no usage table.** Usage is a fact reported with each plan.
4. **`policy_bundle_version` is only used in local mode.** In release mode the bundles come from Artifactory and the
   release is read from the mounted release manifest.
5. **`policy_release_selection` is the expectation, not proof.** What OPA really loaded is checked at every
   evaluation.
6. **`evaluationScope` is descriptive.** Nothing decides on it.
7. **The stage has two spellings.** `governance_decision.stage` holds `REQUEST`; `policy_evaluation.stage` and the
   OPA input hold `MANIFEST`. They are the same stage.
8. **A policy id is never reused, and `semanticsVersion` is bumped when the meaning changes.** Otherwise old grants
   would apply to a requirement they were never given for.
