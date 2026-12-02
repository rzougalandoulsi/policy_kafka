# Libre Service — Governance Data Model and Implementation Specification

**Version:** 1.1  
**Date:** 2026-12-01  
**Status:** Proposed implementation baseline, consolidated from the architecture discussion  
**Audience:** Engineers implementing the Governance service, OPA policies, Flowable integration, and Orchestrator contracts

## How to use this document

This document specifies what Governance owns, what it persists, how its records relate, and how those records change during a request. It is intended to be directly usable when creating Java domain models, PostgreSQL migrations, REST DTOs, Kafka schemas, and integration tests.

The design preserves your existing resource-state architecture. **Governance stores permissions, requests, decisions, and approval evidence. The Orchestrator remains the authority for resource state, internal diff calculation, and generation of executable resource actions.**

No application source repository was supplied for this document. Table names, DTOs, additional message discriminators, and SQL examples below are proposed contracts, not descriptions of inspected implementation code. Existing Avro schemas and application conventions must be checked before implementation.

**Migration is outside this document's scope.** It does not specify inventory scanning, migration campaigns, exemption imports, repository splitting, cutoff validation, or migration activation. It does specify how already registered legacy exemptions behave at runtime, because ordinary manifest evaluation depends on them. Their enrollment procedure will be documented separately.

### Reading order

1. Read sections 1–4 to understand ownership and the overall model.
2. Use sections 5–11 as the persistence data dictionary.
3. Use sections 12–16 to implement evaluation, APIs, messaging, and transactions.
4. Use sections 17–20 for module boundaries, implementation order, tests, and decisions to resolve against the existing backend.

### Contents

- [1. Decisions and scope](#1-decisions-and-scope)
- [2. Data ownership and external state](#2-data-ownership-and-external-state)
- [3. Vocabulary, identities, and shared conventions](#3-vocabulary-identities-and-shared-conventions)
- [4. Logical model and relationships](#4-logical-model-and-relationships)
- [5. Team governance configuration and quotas](#5-team-governance-configuration-and-quotas)
- [6. Policy releases and bundle metadata](#6-policy-releases-and-bundle-metadata)
- [7. Exceptions and resource exemptions](#7-exceptions-and-resource-exemptions)
- [8. Requests, immutable artifacts, and proposed plans](#8-requests-immutable-artifacts-and-proposed-plans)
- [9. Evaluations, findings, and decision evidence](#9-evaluations-findings-and-decision-evidence)
- [10. Flowable approvals and execution authorization](#10-flowable-approvals-and-execution-authorization)
- [11. Coordination, integration, and audit tables](#11-coordination-integration-and-audit-tables)
- [12. OPA input, output, and two-pass evaluation](#12-opa-input-output-and-two-pass-evaluation)
- [13. REST contracts](#13-rest-contracts)
- [14. Kafka contracts and factual context](#14-kafka-contracts-and-factual-context)
- [15. Lifecycles and transaction boundaries](#15-lifecycles-and-transaction-boundaries)
- [16. Constraints, indexes, and large evaluations](#16-constraints-indexes-and-large-evaluations)
- [17. Java implementation boundaries](#17-java-implementation-boundaries)
- [18. Implementation sequence and acceptance criteria](#18-implementation-sequence-and-acceptance-criteria)
- [19. Worked runtime example](#19-worked-runtime-example)
- [20. Integration decisions to verify](#20-integration-decisions-to-verify)
- [21. Official references](#21-official-references)

---

## 1. Decisions and scope

### 1.1 Established project decisions

| Decision | Consequence for the model |
|---|---|
| Clients submit complete repository manifests through Governance REST APIs | Persist each submission as a request with an immutable input artifact and an asynchronous status |
| A team can own several repositories | Team quotas span repositories; a repository manifest replaces only its own defined ownership scope |
| Orchestrator calculates the diff internally, generates the executable action plan, and maintains resource state | Governance receives the immutable plan and bounded factual context; it never builds or edits actions and does not maintain resource inventory tables |
| Governance and Orchestrator communicate through `requests.manifest` and `response.manifest` | Plan, execution, and recovery exchanges use typed messages on these same topics |
| Processor executes resource actions through its existing request/response topics | Governance does not produce processor actions directly |
| OPA is the decision engine and runs as a sidecar | Policy evaluation is a local HTTP integration, separate from database/workflow state |
| Flowable replaces custom approval orchestration | Embedded engine tables own tasks, timers, process instances, and workflow history |
| Policy bundles come from GitHub and Artifactory in deployed environments | PostgreSQL stores release references and evaluation provenance, not an independently editable copy of production Rego |
| Prefixes move to Governance | Prefix grants are editable governance configuration, referenced by external `team_id` |
| Ordinary exceptions and existing-resource exemptions remain in Governance | Store narrowly scoped entitlements and their lifecycle |
| Existing resources can be updated without introducing or worsening exempted violations | Policies need resource identity, current/proposed values, and specific exemption conditions |
| The topic capacity metric is team-wide partition count | No separate topic-count quota in the initial model |
| Initial partition quota is a normal global allocation derived from the inventory maximum | No legacy quota-exemption mechanism is required for the initial quota design |

### 1.2 Recommendations selected for this specification

These are concrete implementation choices, not previously inspected code facts:

- PostgreSQL contains application tables in `governance` and engine-owned tables in a separately managed Flowable schema.
- Governance initially obtains the executable action plan and its resource and ownership context through the Orchestrator response. It does not subscribe to and materialize the full compacted resource topics.
- Manifest admission is followed by authoritative plan evaluation. Admission never authorizes execution.
- Each final evaluation may use two OPA calls: raw finding detection, then final evaluation with selected exceptions and approval evidence.
- Apply operations are serialized per team for the initial quota-consistency model.
- One request can have several plan attempts, evaluation attempts, and approval rounds.
- Configurations remain editable current records; immutable evaluation artifacts preserve the exact values and revisions actually used. There is no second editable configuration history.
- Final findings are normalized for filtering and reporting. Full request-specific evidence remains in immutable artifacts with retention.
- Generic plan execution preconditions belong to Orchestrator. Policy logic, exemption eligibility, and approval rules remain in Governance/OPA.

### 1.3 Included and excluded

Included: normal team registration, prefixes, quota allocations, policy release references, ordinary exceptions, runtime legacy exemptions, request lifecycle, OPA evidence, approval correlation, execution authorization, inbox/outbox, concurrency, and audit.

Excluded: migration procedures; a complete Rego implementation; detailed BPMN XML; GitHub Actions and OpenShift manifests; provider-specific resource schemas; implementation of resource reconciliation; and a wholesale backend rewrite. Those integrations are referenced where they impose data requirements.

---

## 2. Data ownership and external state

### 2.1 Existing Kafka state

Your backend has four logical compacted state topics. The names below reflect the names used during the discussion; verify them against the deployed configuration.

| Logical store | Discussed topic name | Authoritative information |
|---|---|---|
| Team directory | `teams` | Team identity and general metadata |
| Repository configurations | `teams.repositories.manifest` | Resources configured per repository, including team association |
| Principal directory | `resources.principals` | Group mappings, identity pools, service accounts, and users |
| Aggregated team state | `teams.store` | Aggregated resources across repositories; its confirmed-versus-desired semantics must be verified |

Compacted state is useful for reconstructing current keyed values, but it is not an immutable history of every earlier request. Compaction can remove superseded values. This is why a historical decision cannot be reconstructed from a hash plus today's compacted topic alone. [S4]

### 2.2 Ownership matrix

| Information | Authority | Governance persistence |
|---|---|---|
| Team identity, display name, general metadata | Existing team-registration/backend state | External ID; submitted registration metadata only as request evidence |
| Repository identity and ownership | Existing backend state | External ID and ownership evidence used by a request |
| Resource configurations and current existence | Orchestrator state | Request-specific snapshot only |
| Principal registry | Existing backend/identity source | Stable actor references and relevant factual context only |
| Current partition usage | Orchestrator confirmed team state | Included in an immutable evaluation snapshot; no live usage counter |
| Authorized prefixes and runtime policy parameters | Governance configuration | Yes |
| Default quota and team override allocations | Governance configuration | Yes |
| Exception/exemption eligibility rules | Versioned OPA policies | Release/catalog metadata only |
| Granted exceptions and resource exemptions | Governance | Yes |
| Rego code and published bundle bytes | GitHub/Artifactory | Immutable artifact references and hashes only |
| Request progress and submitted intent | Governance | Yes |
| Human task/workflow state | Flowable | Engine tables; application correlation/evidence only |
| Decision and execution authorization evidence | Governance | Yes |

Do not add `topic`, `connector`, `schema_subject`, `service_account_inventory`, `repository_inventory`, or `team_current_usage` tables to Governance.

### 2.3 Architecture

```mermaid
flowchart TD
    C["Workflow clients"] -->|"REST"| G["Governance application"]
    G <-->|"Local HTTP"| OPA["OPA sidecar"]
    G <-->|"Application and Flowable state"| DB[("PostgreSQL")]
    G -->|"requests.manifest"| O["Orchestrator"]
    O -->|"response.manifest"| G
    O <-->|"Resource facts"| K[("Four compacted state topics")]
    O -->|"processor.request"| P["Processor"]
    P -->|"processor.response"| O
    B["GitHub and Artifactory"] -->|"Six policy bundles"| OPA
```

Flowable is embedded in the Governance application. It is not a fourth business microservice. The exact existing Processor response topic is an integration setting, not changed by this design.

### 2.4 What a factual snapshot must mean

The Orchestrator response must distinguish:

- **Submitted desired state:** what the client wants.
- **Confirmed state:** what the backend has confirmed was applied, with any drift/reconciliation qualifications.
- **Projected state:** what would exist if the proposed plan completed.

Quota enforcement cannot use the incoming manifest as though it were additional consumption. It needs team-wide confirmed usage plus the plan's effect, including resources in other repositories.

Use an opaque `state_token` or a versioned read-set covering all facts relevant to the plan: repository state, team-wide resources/usage, ownership, and referenced principals where applicable. A single Kafka offset from one topic is not a complete version across four topics. The Orchestrator creates and checks this token; Governance stores and forwards it without interpreting Kafka internals.

---

## 3. Vocabulary, identities, and shared conventions

### 3.1 Domain vocabulary

| Term | Meaning | Persisted where |
|---|---|---|
| Policy | Stable governance requirement, such as `TOPIC_NAMING` | Rego release; referenced in findings and grants |
| Rule implementation | Rego logic implementing a policy | Bundle |
| Policy parameter | Dynamic value, such as allowed prefixes | Governance configuration |
| Bundle | Deployable package of policies and optional static data | Artifactory and OPA |
| Policy release | Tested set of all required bundle revisions | Immutable release metadata |
| Finding | One policy result for an action, resource/property, or aggregate | `policy_finding` |
| Violation | Finding that would block unless an eligible exception applies | Finding with denial effect |
| Ordinary exception | Explicitly granted deviation for a principal/team and scope | `policy_exception` |
| Resource exemption | Permission to preserve a specific existing noncompliant condition | `resource_exemption` and `resource_exemption_rule` |
| Diff | Internal comparison of confirmed and desired state | Not a separate Governance artifact |
| Execution action | Concrete CREATE, UPDATE or DELETE operation with parameters and dependencies | Orchestrator plan; immutable request evidence in Governance |
| Execution plan | Exact set of executable actions, identities, dependencies and preconditions | Orchestrator; `request_plan` and its immutable artifact in Governance |
| Plan context | Factual ownership, before/effective-after values, usage and read-set | Request-specific immutable evidence |
| Approval requirement | Human authorization obligation returned by policy | Evaluation/case snapshot |
| Approval evidence | Authenticated decisions satisfying an exact requirement set | `approval_action` and the completed case's evidence artifact |
| Execution authorization | Governance's decision to issue an execution command for one exact plan | `execution_authorization` |

An approval does not waive an unrelated violation. A naming exception does not grant team access. An exemption does not prove that a resource exists.

### 3.2 Identifier conventions

- Use application-generated UUIDs for Governance-owned entities.
- Preserve external team and repository identifiers as `text`; do not substitute display names.
- Represent authenticated users/services with an issuer-qualified subject, for example `{ "issuer": "enterprise-idp", "subject": "stable-subject-id" }`.
- Preserve Orchestrator plan IDs as opaque strings. Do not assume they are UUIDs.
- Use stable `message_id`/`command_id` values for logical messages. Kafka offsets are transport coordinates, not business identifiers.
- Reference external entities by ID without foreign keys to nonexistent local copies. A foreign key to `team_governance_config` means a local governance profile exists; it does not prove current backend ownership.

### 3.3 Resource identity

Use a canonical `ResourceRef`:

```json
{
  "provider": "CONFLUENT_CLOUD",
  "organizationId": "org-example",
  "environmentId": "env-example",
  "namespaceId": "cluster-or-registry-or-other-parent",
  "resourceType": "TOPIC",
  "resourceKey": "canonical-scoped-resource-key",
  "incarnationId": "backend-observed-resource-incarnation"
}
```

This is a platform abstraction. It does not assert that every Confluent resource exposes an immutable provider ID. Each resource adapter must define how `resourceKey` and `incarnationId` are established.

A resource name alone cannot distinguish an old topic from a newly created topic with the same name. If the backend cannot establish incarnation continuity, it must report that uncertainty; Governance must not automatically apply an old resource exemption.

Reuse the existing backend's resource-type vocabulary for topics, schema subjects/versions, identity pools, service accounts, group mappings, users, connectors, RBAC bindings, and Flink statements. Separate a principal used as an identity reference from a principal resource being changed. Some objects, such as RBAC bindings, need a composite canonical key instead of a user-provided name. These mappings belong in resource adapters and the shared contract, not in separate Governance inventory tables.

Repository ownership can change within a team. Therefore a resource exemption is normally bound to **team + scoped resource identity + incarnation**, with the original repository retained only as provenance. Ordinary exceptions may explicitly be repository-scoped.

### 3.4 Values, timestamps, and versions

| Convention | Implementation |
|---|---|
| Times | PostgreSQL `timestamptz`; Java `Instant`; API ISO-8601 UTC |
| Validity intervals | `valid_from <= evaluation_time < expires_at`; null expiry permitted only where explicitly defined |
| Counts | Nonnegative PostgreSQL `bigint`; Java `long`, with overflow validation |
| Mutable-row version | `bigint` optimistic-lock revision incremented on every relevant change |
| JSON | `jsonb` only for versioned structured values; validate against explicit DTO/schema contracts |
| Property identity | JSON Pointer, e.g. `/configuration/retention.ms`; use stable binding IDs for collection members |
| Digests | SHA-256 over a documented canonical representation, plus `canonicalization_version` |
| Enumerations | Java enum and database text check constraint; unknown API values rejected |
| Unknown scope | Explicit error/unknown marker; never silently interpreted as unrestricted |

Hashing arbitrary JSON serialization in one service and Avro bytes in another will not produce comparable digests. Agree on a canonical execution representation. Hashes establish content identity; they are not authentication or signatures.

---

## 4. Logical model and relationships

### 4.1 Table catalog

This is the complete target application model. Implement it in phases; do not create parallel editable authorities for the same concept.

| Domain | Table | Role |
|---|---|---|
| Configuration | `team_governance_config` | Team governance status, parameters, and revision |
| Configuration | `team_authorized_prefix` | Typed literal prefix allocations |
| Configuration | `quota_definition` | Global allocations and quota scope |
| Configuration | `team_quota_override` | Optional team allocation overrides |
| Policy metadata | `policy_release` | Immutable six-bundle release manifest |
| Policy metadata | `policy_release_selection` | Selected release for a deployment realm |
| Exceptions | `policy_exception` | Scoped ordinary grants |
| Exemptions | `resource_exemption` | Existing-resource identity and lifecycle |
| Exemptions | `resource_exemption_rule` | Specific tolerated violation and allowed bound |
| Requests | `governance_request` | Public request, idempotency, progress |
| Evidence | `request_artifact` | Immutable input, plan, evaluation, and execution evidence |
| Plans | `request_plan` | One proposed plan attempt and its state preconditions |
| Decisions | `policy_evaluation` | One evaluation attempt, including both OPA passes |
| Decisions | `policy_finding` | Final searchable findings and applied grant references |
| Approvals | `approval_case` | Public correlation and exact approval target |
| Approvals | `approval_action` | Immutable authenticated approval/rejection evidence |
| Execution | `execution_authorization` | Exact approved plan and dispatch lifecycle |
| Coordination | `team_execution_slot` | Durable team-level apply serialization |
| Reliability | `kafka_inbox` | Durable inbound messages and deduplication |
| Reliability | `kafka_outbox` | Durable outbound commands |
| Reliability | `governance_work_item` | Durable asynchronous application work and recovery |
| Audit | `audit_event` | Administrative changes and business transitions |
| Workflow engine | Flowable-managed tables | Processes, tasks, jobs, timers, variables, history |

There are **22 application tables** plus the engine-managed tables in this reference design. No resource-inventory tables are included. If the initial implementation stores final findings as versioned JSON on `policy_evaluation`, `policy_finding` can be deferred; do not maintain two editable finding stores.

### 4.2 Request and decision relationships

```mermaid
erDiagram
    GOVERNANCE_REQUEST ||--o{ REQUEST_PLAN : proposes
    GOVERNANCE_REQUEST ||--o{ REQUEST_ARTIFACT : retains
    GOVERNANCE_REQUEST ||--o{ POLICY_EVALUATION : evaluates
    REQUEST_PLAN o|--o{ POLICY_EVALUATION : supplies
    POLICY_EVALUATION ||--o{ POLICY_FINDING : explains
    GOVERNANCE_REQUEST ||--o{ APPROVAL_CASE : requires
    APPROVAL_CASE ||--o{ APPROVAL_ACTION : records
    REQUEST_PLAN ||--o{ EXECUTION_AUTHORIZATION : binds
    POLICY_EVALUATION ||--o{ EXECUTION_AUTHORIZATION : supports
```

The optional plan relationship allows Stage 1 evaluations and manifest approvals before a plan exists. Current pointers on a request are conveniences; historical rows are retained.

### 4.3 Configuration and exemption relationships

```mermaid
erDiagram
    TEAM_GOVERNANCE_CONFIG ||--o{ TEAM_AUTHORIZED_PREFIX : grants
    TEAM_GOVERNANCE_CONFIG ||--o{ TEAM_QUOTA_OVERRIDE : allocates
    QUOTA_DEFINITION ||--o{ TEAM_QUOTA_OVERRIDE : specializes
    TEAM_GOVERNANCE_CONFIG ||--o{ POLICY_EXCEPTION : scopes
    TEAM_GOVERNANCE_CONFIG ||--o{ RESOURCE_EXEMPTION : scopes
    RESOURCE_EXEMPTION ||--|{ RESOURCE_EXEMPTION_RULE : tolerates
    POLICY_RELEASE ||--o{ POLICY_EVALUATION : identifies
```

---

## 5. Team governance configuration and quotas

### 5.1 `team_governance_config`

One row per registered governance profile. This is not a relational team-directory replica.

| Field | Type / constraint | Meaning |
|---|---|---|
| `team_id` | `text` PK | External team identifier |
| `status` | `text` | `PENDING_REGISTRATION`, `ACTIVE`, `SUSPENDED`, `DISABLED` |
| `policy_parameters` | `jsonb`, object, not null | Versioned dynamic parameters other than normalized prefixes/quotas |
| `parameters_schema_version` | `integer`, positive | Contract for `policy_parameters` |
| `revision` | `bigint`, positive | Incremented for profile and team-entitlement changes, including prefixes, overrides, and grants |
| `registration_request_id` | nullable UUID FK | Standard registration request, if created through this service |
| `created_at`, `updated_at` | `timestamptz` | Audit times |
| `created_by`, `updated_by` | `jsonb` actor reference | Authenticated administrator |

Do not include team description, owners, repository lists, current resources, or current consumption. Resolve those from their authoritative source when needed.

Example parameters could include environment-specific allowed connector classes or policy thresholds. The supported parameter keys are part of the policy input contract; arbitrary JSON must not silently enable or disable hard restrictions.

### 5.2 `team_authorized_prefix`

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | UUID PK | Prefix allocation ID |
| `team_id` | `text` FK | Governance profile |
| `resource_type` | `text` | Specific resource type or explicit `ALL` |
| `scope_key` | `text`, not null | Canonical namespace scope; explicit `GLOBAL` if applicable |
| `prefix` | `text`, nonempty | Literal authorized prefix |
| `status` | `text` | `ACTIVE` or `REVOKED` |
| `created_at`, `created_by` | time and actor | Allocation evidence |
| `revoked_at`, `revoked_by` | nullable time and actor | Revocation evidence |

Rules:

1. Prefixes are literal strings, not regexes or globs. `orders.` means names starting with exactly that string under the resource adapter's documented comparison rules.
2. Reject empty prefixes. Do not lowercase identifiers unless the resource naming contract explicitly does so.
3. One generic policy can evaluate several authorized prefixes for a team.
4. Resource-specific syntax still applies. A prefix usable for topics is not automatically valid for every other resource type.
5. Update prefixes and increment the parent configuration revision in one transaction. The same parent guard is used for exception and exemption-entitlement changes.
6. Enforce uniqueness of active allocations within `(team_id, resource_type, scope_key, prefix)`.

Whether prefixes must also be exclusive between different teams is a separate product rule. If required, check overlapping prefixes, not merely exact equality, within the actual namespace. Serialize that allocation check. Prefix access never replaces resource ownership checks.

### 5.3 `quota_definition`

| Field | Type / constraint | Meaning |
|---|---|---|
| `metric` | `text`, PK component | Initially `TOPIC_PARTITIONS` |
| `scope_key` | `text`, PK component | Initially `TEAM_ALL_MANAGED_RESOURCES` |
| `unit` | `text` | `PARTITION` for the initial metric |
| `default_limit` | `bigint >= 0` | Allowed allocation per team |
| `enabled` | `boolean` | Whether this allocation is enforced |
| `revision` | `bigint > 0` | Definition revision |
| `updated_at`, `updated_by`, `reason` | audit fields | Why/how allocation changed |

For this document, the proposed scope is all managed topics belonging to the team across its repositories and target namespaces. Confirm whether your product instead requires a separate quota per environment or cluster before freezing the contract.

The value is configured normally. How the inventory-derived initial number is produced is outside scope. Do not automatically recompute and increase it whenever current usage grows.

There is no initial `TOPIC_COUNT` quota and no `TEAM_QUOTA_LEGACY` table. Other resource metrics can be introduced later through explicit definitions with precise counting semantics.

### 5.4 `team_quota_override`

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | UUID PK | Allocation override |
| `team_id` | `text` FK | Team |
| `metric`, `scope_key` | composite FK | Quota definition |
| `limit_value` | `bigint >= 0` | Replacement allocation, not an additive bonus |
| `status` | `text` | `ACTIVE`, `REVOKED` |
| `valid_from`, `expires_at` | time; expiry nullable | Effective interval |
| `revision` | `bigint > 0` | Override revision |
| `reason`, actor/time fields | audit metadata | Approval/administrative justification |

At most one active override per team/metric/scope in the first implementation. Scheduled overlapping overrides are not supported. An expired override is ineffective even if a housekeeping job has not updated its display state.

```text
effective_limit = valid active override, if present; otherwise default_limit
```

This calculation does not require OPA to query PostgreSQL. Governance supplies the effective limit, source ID, revision, and validity alongside factual usage.

### 5.5 Consistent configuration snapshots

Read the team profile, prefixes, quota definitions, and overrides in a short consistent database transaction. Record a revision map rather than one misleading global version:

```json
{
  "teamConfigRevision": 7,
  "quotaDefinitions": {
    "TOPIC_PARTITIONS|TEAM_ALL_MANAGED_RESOURCES": 3
  },
  "quotaOverrides": {}
}
```

Persist the exact effective values as part of the evaluation context artifact. Before issuing an execution authorization, check that the relevant rows still match these revisions and their validity windows. Expiration is time-dependent even when no row revision changes.

Changing a limit or revoking a prefix can affect existing resources. Do not silently create exemptions or rewrite resource state during a configuration update. Report the effect and apply the chosen administrative policy explicitly.

---

## 6. Policy releases and bundle metadata

### 6.1 Six bundles

| Bundle | Owned root | Responsibility |
|---|---|---|
| `governance-core` | `governance/core` | Common checks, exemption helpers, evaluation aggregation |
| `governance-manifests` | `governance/manifests` | Repository/manifest scope and ownership constraints |
| `governance-naming` | `governance/naming` | Resource-specific naming and authorized prefixes |
| `governance-quotas` | `governance/quotas` | Team allocation checks |
| `governance-resources` | `governance/resources` | Resource configuration restrictions |
| `governance-changes` | `governance/changes` | Destructive changes and approval obligations |

OPA can load multiple bundles and update them while running. Distribution is eventually consistent. Your publishing pipeline must validate the six roots and the compatibility of a complete release set. Do not treat independent bundle activation as an atomic six-bundle deployment. [S2]

### 6.2 `policy_release`

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | `text` PK | Immutable release identifier |
| `manifest_digest` | `text`, unique | Digest of the release manifest |
| `bundle_manifest` | `jsonb` object | Six bundle names, roots, revisions, artifact digests/references |
| `input_contract_version` | `integer` | Accepted evaluation input version |
| `output_contract_version` | `integer` | Expected result version |
| `policy_catalog_ref` | `text` | Immutable catalog of policy IDs and semantics |
| `created_at`, `source_commit` | metadata | Release provenance |

Once inserted, a release row is immutable. A new bundle combination creates a new release. The manifest is an authenticated copy/reference of deployment metadata; Rego remains in the published artifacts.

Example bundle entry, repeated for all six. The manifest keys are the short bundle names used in the OPA configuration (`core`, `manifests`, `naming`, `quotas`, `resources`, `changes`), because those are the keys OPA reports in `provenance.bundles`:

```json
{
  "naming": {
    "revision": "naming-commit-example",
    "root": "governance/naming",
    "artifactRef": "approved-artifactory-reference",
    "sha256": "artifact-digest"
  }
}
```

### 6.3 `policy_release_selection`

| Field | Type / constraint | Meaning |
|---|---|---|
| `deployment_realm` | `text` PK | Deployment realm, e.g. the Governance service's staging installation |
| `release_id` | FK | Intended policy release |
| `revision` | `bigint` | Selection version |
| `selected_at`, `selected_by` | audit fields | Activation intent |

This is the **expected** set, not proof that every sidecar has activated it. Deployment realm and a resource's Confluent environment are different concepts.

A database change alone cannot install a bundle in OPA. Deployment/bundle configuration must point OPA to the corresponding artifacts. Runtime evaluation verifies what was actually loaded; operational status is separate. OPA's status information includes bundle activation information and errors. [S8]

### 6.4 Policy catalog semantics

For each `policy_id`, the published catalog must describe:

- Its semantic version, stages, and resource/aggregate scope.
- Required factual context.
- Possible effects: deny, require approval, warning.
- Accepted grant kinds, if any.
- The property/constraint identity used in findings.
- How legacy preservation or improvement is measured, where supported.

Do not let a database `bypassable=true` setting override a non-exemptable policy. Grant eligibility is defined by the policy release. Reusing a policy ID with fundamentally different semantics must not silently broaden existing grants.

An illustrative catalog record is:

```json
{
  "policyId": "TOPIC_NAMING",
  "semanticsVersion": "1",
  "bundle": "governance-naming",
  "constraintKey": "AUTHORIZED_PREFIX",
  "resourceTypes": ["TOPIC"],
  "stages": ["ACTION_PLAN"],
  "evaluationScope": "RESOURCE",
  "requiredContext": ["resourceIdentity", "operation", "before", "after", "authorizedPrefixes"],
  "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY"],
  "legacyComparisonStrategy": "PRESERVE_EXACT"
}
```

`acceptedGrantKinds` is the superset for the policy; the rule narrows it per operation (a `CREATE` never accepts `RESOURCE_LEGACY`). The authoritative executable behavior remains Rego. Generate or validate catalog metadata against the policy release so an independently edited catalog cannot disagree with the rules.

---

## 7. Exceptions and resource exemptions

### 7.1 Two different entitlements

| Property | Ordinary exception | Existing-resource exemption |
|---|---|---|
| Purpose | Explicit permission to deviate | Preserve an already accepted noncompliant condition |
| Subject | Principal or team, with resource/action scope | Exact resource incarnation and violation |
| New noncompliant creation | Only if explicitly permitted by policy and grant | Never |
| Worsening | Only within explicitly authorized ordinary constraints | Never |
| Expiry | Required for the initial ordinary-exception model | Optional; ends on remediation, deletion, or revocation |
| Repository eligibility | Can be explicitly scoped | Usually provenance only, within the same team |

Normal client manifests contain neither grant type. Governance loads trusted candidates; OPA verifies their applicability.

### 7.2 `policy_exception`

One row grants one policy deviation to one explicit subject/scope. Prefer new IDs for changes to grant scope; preserve previous evidence.

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | UUID PK | Exception ID |
| `team_id` | `text` FK | Mandatory team boundary |
| `policy_id` | `text` | One policy |
| `policy_semantics_version` | `text` | Semantics under which the grant was approved |
| `constraint_key` | `text` | Exact constraint/property identity or documented whole-policy marker |
| `subject_type` | `text` | `PRINCIPAL` or `TEAM` |
| `subject_ref` | `jsonb` | Issuer-qualified principal or exact team reference |
| `scope` | `jsonb`, versioned | Repository/environment/namespace/resource/stage/operation selectors |
| `effect` | `text` | Initially `WAIVE_VIOLATION` only |
| `conditions` | `jsonb`, versioned | Bounds or other policy-approved restrictions |
| `valid_from`, `expires_at` | non-null times | Finite active interval |
| `status` | `text` | `PENDING`, `ACTIVE`, `REVOKED` |
| `revision` | positive bigint | Changes on activation/revocation/administrative changes |
| `reason`, `approved_by`, `created_by` | text/actor fields | Grant evidence |
| `created_at`, `revoked_at` | times | Lifecycle |
| `replaces_exception_id` | optional self-FK | Explicit supersession |

An expired grant is not applicable regardless of its stored status. `EXPIRED` may be computed in API responses. Do not require a scheduler to revoke it before evaluation stops using it.

Example scope:

```json
{
  "schemaVersion": 1,
  "repositories": {"mode": "EXACT", "ids": ["repo-orders"]},
  "environments": {"mode": "EXACT", "ids": ["env-dev"]},
  "namespaces": {"mode": "EXACT", "ids": ["cluster-dev"]},
  "resourceType": "TOPIC",
  "resourceSelector": {"type": "PREFIX", "value": "orders.migration."},
  "stages": ["ACTION_PLAN"],
  "operations": ["CREATE", "UPDATE"]
}
```

Use explicit `ANY` only where policy and administration authorize it. Do not overload null to mean both unknown and unrestricted. The initial selector language should be `EXACT` and `PREFIX`; introduce regex/glob only with documented identical semantics in Java and Rego.

Ordinary exceptions do not waive approvals in this initial model. If that capability is added later, it requires a separate explicit effect and authorization path.

### 7.3 `resource_exemption`

One row identifies an already enrolled resource that can have several exempted violations.

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | UUID PK | Resource exemption ID |
| `team_id` | `text` FK | Owning team |
| `resource_type` | `text` | Supported resource type |
| `resource_key` | `text` | Canonical identity including its provider namespace |
| `incarnation_id` | `text`, nonempty | Exact resource lifetime |
| `identity_schema_version` | positive integer | Canonical identity contract |
| `original_repository_id` | nullable `text` | Historical provenance; not default eligibility |
| `status` | `text` | `ACTIVE`, `RETIRED`, `REVOKED` |
| `revision` | bigint | Lifecycle concurrency |
| `evidence_reference` | `text` | Opaque enrollment evidence reference; production procedure is outside scope |
| `created_at`, `retired_at`, `revoked_at` | times | Lifecycle |

Unique resource lifetime: `(team_id, resource_type, resource_key, incarnation_id)`.

No full resource configuration belongs here. A legitimate same-team repository move preserves the resource identity; a transfer to another team or a new incarnation does not inherit the exemption.

### 7.4 `resource_exemption_rule`

One row identifies one accepted violation on the parent resource.

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | UUID PK | Specific exemption entitlement |
| `resource_exemption_id` | UUID FK | Parent resource |
| `policy_id`, `policy_semantics_version` | text | Exact policy meaning |
| `constraint_key` | text | Stable constraint identity |
| `property_path` | `text NOT NULL` | JSON Pointer, or canonical marker `@constraint` when no property applies |
| `comparison_strategy` | text | Policy-supported preservation/improvement mode |
| `tolerated_condition` | versioned JSONB | Exact preserved value or monotonic permitted bound |
| `original_evidence` | bounded JSONB/ref | Original tolerated condition for audit |
| `status` | text | `ACTIVE`, `REMEDIATED`, `RETIRED`, `REVOKED` |
| `valid_from`, `expires_at` | times; expiry optional | Applicability window |
| `revision` | bigint | Revision of this entitlement |
| `last_confirmed_evidence_ref` | optional text | Evidence that last tightened or retired it |
| `last_confirmed_state_token` | optional JSONB | Identity of the factual snapshot; not an ordering value |
| `last_confirmed_source_revision` | optional JSONB | Source-defined ordering scope and monotonic revision for lifecycle evidence |
| `updated_at` | time | Last change |

Unique within a parent: `(policy_id, policy_semantics_version, constraint_key, property_path)` using a non-null canonical marker for an aggregate/non-property constraint.

### 7.5 Progressive compliance

The policy defines the comparison, not a generic Java numerical operator.

| Strategy | Example | Requirement |
|---|---|---|
| `PRESERVE_EXACT` | Noncompliant name | Preserve exactly the enrolled name or become compliant |
| `MAXIMUM_BOUND` | Excess retention | While still noncompliant, proposed normalized value must be no greater than both current confirmed value and retained upper bound |
| `MINIMUM_BOUND` | Value below a required minimum | While still noncompliant, proposed normalized value must be no smaller than both current confirmed value and retained lower bound |
| `PERMISSION_SUBSET` | Eligible grandfathered permissions | No semantic privilege expansion; raw list length is insufficient |
| `NOT_EXEMPTABLE` | Hard security restriction | No resource exemption can satisfy it |

For a retention maximum of 7 days, an accepted legacy bound can shrink from 30 to 20 to 10 days. It cannot return from 20 to 25 days. After confirmed compliance at 7 days, retire the specific violation exemption.

For a normalized maximum rule while still noncompliant, require `proposed <= min(current_confirmed, tolerated_bound)`. For a normalized minimum rule, require `proposed >= max(current_confirmed, tolerated_bound)`. A fully compliant proposed value passes that particular rule; other policies still apply.

Keep a narrow `tolerated_condition` bound so an out-of-band change cannot reset the allowance. If the last certified bound is 20 days but an external change makes the observed value 25, preserving 25 must not become newly authorized. This bound is a governance entitlement, not a replicated `current_retention` field.

Normalize semantic sentinel values before comparison. For example, a provider value meaning unlimited must not be treated as a small negative number. The applicable Rego policy owns that interpretation.

New resources, recreated resources, new violation types, and worse violations are not grandfathered. Other ordinary grant types remain subject to their separate rules.

### 7.6 Confirmed lifecycle changes only

Tighten or retire exemptions only from confirmed factual outcomes or a trusted reconciled snapshot for the same incarnation. Approval, plan generation, and `ALLOW` are not evidence of execution.

If a plan partly succeeds, some exemption rules may become remediated while others remain active. Process those outcomes individually. A late response must not loosen a bound or reactivate a retired rule. Keep all changes and their evidence references in audit history.

Opaque state tokens support equality checks, not chronological comparison. Use a source-defined resource/event revision to order evidence where available. Otherwise apply only monotonic tightening and irreversible retirement for the same incarnation, and reconcile ambiguous outcomes with Orchestrator. Never sort opaque tokens lexicographically to decide which state is newer.

OPA may return proposed exemption-maintenance transitions with explicit confirmation predicates, such as the resource incarnation and resulting property value. The lifecycle service applies a transition only after the backend confirms those facts. If observed execution differs from the proposal, retrieve fresh context and reevaluate the relevant policy. Do not implement a second policy-specific comparison engine in the lifecycle service.

### 7.7 Selection is an optimization, not authorization

The application selects candidates using team, resource identity/incarnation, policy, constraint/property, status, and validity. OPA still checks the complete match and policy eligibility.

Do not load every team exemption into each evaluation. Conversely, if a large evaluation actually has thousands of relevant violations, they must all be resolved or explicitly block the decision. Selection is not permission to truncate the list.

---

## 8. Requests, immutable artifacts, and proposed plans

### 8.1 `governance_request`

One row represents one durable client operation.

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | UUID PK | Public request ID |
| `request_kind` | text | `MANIFEST_SUBMISSION` or `TEAM_REGISTRATION` |
| `team_id` | text, not null | External team scope |
| `repository_id` | nullable text | Required for repository manifests |
| `target_scope` | versioned JSONB | Target environments/namespaces; supports manifests with multiple targets |
| `actor_ref` | JSONB | Authenticated issuer/subject and client identity |
| `mode` | text | `APPLY` or `DRY_RUN` |
| `status` | text | Client-facing lifecycle projection |
| `status_reason_code` | nullable text | Stable business/technical explanation |
| `submitted_artifact_id` | non-null UUID, deferred FK | Exact accepted submission; IDs preallocated with the request |
| `request_digest` | text | Canonical operation + mode + scope + manifest digest |
| `idempotency_scope` | text | Authenticated client, operation, and team boundary |
| `idempotency_key` | text | Client-provided key |
| `current_plan_id` | nullable UUID FK | Convenience pointer to a `request_plan` row |
| `current_evaluation_id` | nullable UUID FK | Convenience pointer |
| `source_commit` | nullable text | Git commit supplied as provenance, not proof of authorization |
| `revision` | bigint | Optimistic lock |
| `created_at`, `updated_at`, `completed_at` | timestamps | Lifecycle |

Unique `(idempotency_scope, idempotency_key)`. Same key and same digest returns the original request. Same key with different content returns `409 Conflict`. Include mode in the digest so a dry run cannot be accidentally reused as apply.

Preallocate request and artifact UUIDs. Make the request-to-submission-artifact foreign key `DEFERRABLE INITIALLY DEFERRED`, insert both rows in the same transaction, and require the link to resolve at commit. This explicitly resolves the cycle with `request_artifact.request_id` without exposing an accepted request lacking its payload.

Standard registration creates a pending profile and request together. A registration request may refer to a team that has not yet been confirmed by the backend; do not impose a foreign key that requires a replicated Kafka team row.

Do not persist bearer tokens. Preserve minimal trusted identity evidence and its source/version. Recheck authorization before execution if approval delays or identity changes can affect eligibility.

### 8.2 `request_artifact`

Artifacts are immutable evidence for a particular request, not a current-state database.

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | UUID PK | Artifact ID |
| `request_id` | UUID FK | Owning request |
| `artifact_type` | text | `SUBMISSION`, `PLAN`, `EVALUATION_CONTEXT`, `DETECTION_RESULT`, `FINAL_RESULT`, `APPROVAL_EVIDENCE`, `EXECUTION_RESULT` |
| `schema_name`, `schema_version` | text/integer | Content contract |
| `canonicalization_version` | integer | Digest normalization |
| `content_digest` | text | Exact evidence digest |
| `byte_size` | bigint | Encoded size |
| `storage_kind` | text | `INLINE_JSON` or `DURABLE_REFERENCE` |
| `payload` | nullable JSONB | Small/medium inline content |
| `storage_ref`, `storage_version` | nullable text | Immutable durable object reference/version |
| `created_at`, `retain_until`, `purged_at` | timestamps | Retention metadata |

Exactly one content location must be present while content is retained. After controlled purge, keep digest, type, size, identity, and a `purged_at` marker; APIs must report that the evidence is no longer available, not return an empty plan.

Inline JSON is sufficient initially if measured sizes fit your database/request limits. Use an immutable artifact reference for large plans. Never use a short-lived signed URL as the permanent identity. Store a stable reference and create temporary access URLs only when needed.

Snapshots may contain relevant before/after resource values. They are necessary to explain what was evaluated and recover waiting workflows. They must not be updated whenever Kafka resource state changes or presented as the latest infrastructure state.

Store secret references instead of plaintext credentials wherever the resource contracts allow it. Any retained sensitive input requires appropriate encryption and access controls. An audit-redacted snapshot may be insufficient for exact replay; distinguish audit evidence from replay-capable evidence explicitly.

### 8.3 `request_plan`

One request can have several plan attempts. A plan's execution contents and preconditions are immutable.

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | UUID PK | Local plan record |
| `request_id` | UUID FK | Request |
| `attempt_number` | positive integer | Monotonic within the request |
| `orchestrator_instance_scope` | text | Backend identity/realm for opaque plan IDs |
| `external_plan_id` | text | Orchestrator's ID |
| `plan_digest` | text | Complete execution-affecting plan digest |
| `manifest_digest` | text | Submitted intent that generated the plan |
| `state_token` | JSONB | Opaque execution preconditions/read-set token |
| `plan_artifact_id` | UUID FK | Full factual plan/context snapshot |
| `context_contract_version` | integer | Plan/context schema |
| `status` | text | `PROPOSED`, `STALE`, `EXPIRED`, `SUPERSEDED`, `DISCARDED`, `DISPATCHED`, `EXECUTING`, `SUCCEEDED`, `PARTIALLY_FAILED`, `FAILED` |
| `valid_until` | nullable time | Backend plan validity, if supported |
| `created_at`, `updated_at` | times | Lifecycle |
| `revision` | bigint | Status concurrency |

Unique `(request_id, attempt_number)` and `(orchestrator_instance_scope, external_plan_id)`. If the existing backend reuses plan IDs, add its explicit plan revision to the latter key and all execution commands.

Map `PLAN_STALE` to `STALE`; expired backend validity maps to `EXPIRED`. A replacement attempt supersedes the current pointer without erasing those historical outcomes.

Updating a plan's actions under the same digest is forbidden. Replanning creates a new row. Historical approvals and decisions continue referencing the old row.

### 8.4 Execution plan and factual context

The diff is an internal Orchestrator algorithm, not the object exchanged with Governance. Its output is an immutable **execution plan**: the operations necessary to reconcile the current state with the complete desired-state manifest. `PLAN_PROPOSED` contains two separate parts:

| Part | Required content | Purpose |
|---|---|---|
| Executable actions (`actions[]`) | Stable `actionId` within the plan, `operation` (`CREATE`, `UPDATE`, `DELETE`), typed resource identity, exact operation payload, dependencies (`dependsOn`), execution order/preconditions where applicable | The same semantic actions later dispatched to Processor |
| Factual context (`facts`) | Ownership, referenced principals, incarnation, confirmed `before` and effective projected `after` by action ID (`actionFacts`), team-wide confirmed/projected usage and safe execution peak, relevant unchanged resources, completeness and state token | Evidence for OPA; not an alternative action representation |

An UPDATE payload may be a patch, not a complete resource. The Orchestrator must supply the effective after-state including unchanged properties required by policy. CREATE has no prior incarnation and `before: null`; DELETE has `after: null`. Null has explicit operation-specific meaning and is not a substitute for missing facts. An unchanged resource has no action, but may appear in the factual context for full-state or dependency policies. Multiple actions for one resource must be disambiguated by action ID and evaluated with the correct dependency-aware pre/postconditions. Unknown operations, duplicate action IDs, dangling dependencies or missing required facts are contract errors.

Orchestrator produces and retains the exact plan, including dependencies and the relevant state token. Governance persists an immutable request artifact containing the plan and context, evaluates the entire plan, and either authorizes it unchanged, holds it for approval, or rejects it. It never removes blocked actions, alters parameters, generates replacement actions or recalculates the diff. A corrected submission or stale plan requires a new Orchestrator plan attempt and policy evaluation.

An empty action list is a valid no-op plan, not proof that full-state policies pass. If all required checks pass, complete the no-op without dispatching resource actions (use the existing request/result contract).

### 8.5 Request lifecycle

| Status | Meaning |
|---|---|
| `RECEIVED` | Submission is durably stored |
| `VALIDATING_MANIFEST` | Admission checks in progress |
| `WAITING_FOR_CONTEXT` | Required factual identity/ownership context requested |
| `WAITING_FOR_PLAN` | Planning command issued; response pending |
| `VALIDATING_PLAN` | Final plan policy evaluation in progress |
| `PENDING_APPROVAL` | Flowable has an outstanding human obligation |
| `READY_FOR_EXECUTION` | Final evaluation allows; authorization/outbox committed |
| `EXECUTING` | Backend confirms execution started |
| `COMPLETED` | Confirmed successful apply/registration |
| `DRY_RUN_COMPLETED` | Plan and policy report completed without execution |
| `REJECTED` | Business denial or explicit rejection |
| `FAILED` | Confirmed unrecoverable technical/execution failure |
| `RECOVERY_REQUIRED` | Outcome unknown or inconsistent; investigation/recovery needed |
| `CANCELLED` | Confirmed cancellation before execution, or backend-confirmed cancellation |
| `EXPIRED` | An approval/request expired before execution could begin |

Transient errors use durable work retries and a reason code; do not mark an otherwise recoverable request permanently rejected. A request timeout after dispatch is not proof that execution failed.

The request status is a projection for clients. Store transitions in `audit_event`; do not invent a second custom human-task engine around it.

---

## 9. Evaluations, findings, and decision evidence

### 9.1 Separate stage, phase, and outcome

| Dimension | Values | Meaning |
|---|---|---|
| Governance stage | `MANIFEST`, `ACTION_PLAN`, optionally `TEAM_REGISTRATION` | What is being evaluated |
| Evaluation phase | `DETECT`, `FINAL` | Which OPA query is running |
| Attempt state | `PENDING`, `DETECTING`, `RESOLVING`, `FINALIZING`, `COMPLETED`, `FAILED`, `SUPERSEDED` | Work progress |
| Final outcome | `ALLOW`, `DENY`, `REQUIRE_APPROVAL`, `ERROR` | Governance result |

Both OPA passes belong to one evaluation attempt. Stage 1 and Stage 2 are not the same thing as pass 1 and pass 2.

### 9.2 `policy_evaluation`

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | UUID PK | Governance decision/evaluation ID |
| `request_id` | UUID FK | Request |
| `plan_id` | nullable UUID FK | Required for `ACTION_PLAN` |
| `stage` | text | Evaluation stage |
| `attempt_number` | integer | Monotonic within request/stage |
| `state` | text | Evaluation work state |
| `outcome` | nullable text | Present when completed/failed |
| `policy_release_id` | text FK | Expected tested bundle set |
| `release_selection_revision` | bigint | Selection used for the attempt |
| `context_artifact_id` | UUID FK | Immutable base context and effective parameters |
| `base_context_digest` | text | Context shared by both passes |
| `final_input_artifact_id` | nullable UUID FK | Base context plus selected grants/approval evidence |
| `configuration_revisions` | JSONB | Team and quota revisions actually read |
| `exception_versions` | JSONB | Selected grant IDs, revisions, and validity information |
| `approval_evidence_refs` | JSONB | Trusted evidence used for outstanding requirements |
| `detector_result_artifact_id` | nullable UUID FK | First response |
| `final_result_artifact_id` | nullable UUID FK | Final response |
| `detector_bundle_revisions` | JSONB | Observed revisions from first response |
| `final_bundle_revisions` | JSONB | Observed revisions from final response |
| `detector_opa_decision_id`, `final_opa_decision_id` | nullable text | Optional OPA log correlation |
| `approval_requirements` | versioned JSONB | Canonical requirement set |
| `requirements_digest` | nullable text | Exact requirement-set digest |
| `evaluation_time`, `completed_at` | timestamps | Server-controlled evaluation boundary |
| `error_code`, `error_detail` | bounded nullable text | Technical failure, without secrets |

Once the attempt is finalized, its context, outcome, findings, and evidence references are immutable. Supersession is recorded without overwriting the earlier decision.

Enforce unique `(request_id, stage, attempt_number)`. Ensure a referenced plan and every evidence artifact belong to the same request.

A separate `governance_decision` table is unnecessary initially: the finalized `policy_evaluation` is the decision record. Every later revalidation creates another attempt.

### 9.3 `policy_finding`

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | UUID PK | Finding row |
| `evaluation_id` | UUID FK | Final evaluation |
| `finding_key` | text | Deterministic identity within the evaluation |
| `policy_id`, `policy_semantics_version` | text | Policy identity |
| `constraint_key` | text | Rule/constraint identity |
| `subject_kind` | text | `RESOURCE`, `TEAM_QUOTA`, `MANIFEST`, `IDENTITY`, etc. |
| `subject_key` | text | Canonical subject identity; non-null |
| `resource_type`, `resource_key`, `incarnation_id` | nullable text | Resource-specific fields |
| `property_path` | nullable text | JSON Pointer |
| `operation` | nullable text | `CREATE`, `UPDATE`, `DELETE`; `UNCHANGED` only for a state-level finding, never an executable action |
| `action_id` | nullable text | Exact action ID within the referenced plan attempt; null for manifest, aggregate or unchanged-state findings |
| `effect` | text | `DENY`, `REQUIRE_APPROVAL`, `WARN` |
| `disposition` | text | `BLOCKING`, `EXEMPTED`, `APPROVAL_PENDING`, `APPROVAL_SATISFIED`, `WARNING` |
| `policy_exception_id` | nullable UUID FK | Applied ordinary exception |
| `resource_exemption_rule_id` | nullable UUID FK | Applied resource exemption |
| `applied_grant_revision` | nullable bigint | Exact entitlement revision |
| `approval_case_id` | nullable UUID FK | Matching human approval evidence, if relevant |
| `message_code`, `message` | text | Stable code and human explanation |
| `details` | versioned bounded JSONB | Values, constraints, and diagnostic context |

Unique `(evaluation_id, finding_key)`. Choose one deterministically sufficient exception per exempted finding. If compound grants become necessary, add an application table rather than placing ambiguous mixed references in this row.

An `EXEMPTED` finding must have exactly one exception reference and its revision. A warning needs none. A requirement satisfied by approval references its approval evidence, not an exception grant.

The finding identity should include policy semantics, constraint, stage, subject identity/incarnation, property, operation and action ID where relevant. Exemption matching remains based on the resource incarnation and specific policy/constraint/property, not on the transient action ID. Do not use user-facing message text as identity.

### 9.4 Aggregation contract

OPA implements the business decision contract:

1. Missing required policy/context or incompatible evaluation output is not executable. Governance records `ERROR` for technical failures.
2. Any remaining blocking denial means `DENY`.
3. Otherwise, any unsatisfied approval obligation means `REQUIRE_APPROVAL`.
4. Otherwise the outcome is `ALLOW`.
5. Warnings do not independently block.

Do not convert `ERROR` into `ALLOW`, an empty violations list, or a permanent policy rejection. Do not assume the first pass's empty list is sufficient; the initial implementation always obtains a final decision.

### 9.5 Historical reproducibility

Record the full bundle revision set, configuration values, selected grant versions, state context, evaluation time, and approval evidence. A digest alone proves identity of content you still have; it cannot reconstruct deleted bytes.

OPA decision logs can supplement correlation and diagnostics, but application decisions must remain available even if log delivery is disabled or delayed. Do not rely on OPA logs as your only business audit store. [S7]

---

## 10. Flowable approvals and execution authorization

### 10.1 Authority boundary

Flowable owns process/task runtime state, assignments, timers, and process history. Its APIs expose those concepts, and its history behavior is configurable. The Governance model retains only public correlation, authenticated decisions, and the evidence needed by policy and audit. [S5] [S6]

Do not create a custom `workflow_step`, `task_transition`, `approval_timer`, or parallel quorum engine to duplicate Flowable.

### 10.2 Approval requirement contract

OPA can return this application-defined structure:

```json
{
  "requirementId": "PROD_TOPIC_DELETE",
  "requirementVersion": 1,
  "eligibleGroups": ["platform-approvers"],
  "quorum": 2,
  "requesterMayApprove": false,
  "expiresAfterSeconds": 86400,
  "target": {
    "kind": "PLAN",
    "manifestDigest": "sha256:manifest-example",
    "planDigest": "sha256:plan-example"
  }
}
```

The group name and durations are examples, not prescribed organization policy. Governance resolves group membership from the trusted identity source. Count distinct stable principals; membership in two groups is not two votes.

### 10.3 `approval_case`

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | UUID PK | Stable public approval ID |
| `request_id` | UUID FK | Request |
| `stage` | text | `MANIFEST` or `ACTION_PLAN` |
| `plan_id` | nullable UUID FK | Exact plan when stage requires it |
| `opening_evaluation_id` | UUID FK | Evaluation requiring approval |
| `round_number` | integer | Approval round |
| `target_digest` | text | Approved manifest/plan content |
| `requirements` | immutable versioned JSONB | Exact approval requirements |
| `requirements_digest` | text | Canonical requirement set |
| `policy_release_id` | FK | Release under which case was opened |
| `configuration_digest` | text | Governance context relevant to approval |
| `flowable_definition_id`, `flowable_definition_version` | text/integer | Exact deployed workflow definition |
| `flowable_process_instance_id` | unique nullable text | Engine correlation; populated transactionally |
| `business_key` | text | Correlation key; application uniqueness still required |
| `status_projection` | text | `PENDING`, `APPROVED`, `REJECTED`, `EXPIRED`, `CANCELLED`, `SUPERSEDED` |
| `deadline_at`, `created_at`, `completed_at` | timestamps | Case timing |
| `approval_evidence_artifact_id` | nullable UUID FK | Immutable evidence after sufficient approval |
| `evidence_expires_at` | nullable time | Last instant evidence may be used |
| `revision` | bigint | Projection/idempotency concurrency |

Enforce unique `(request_id, stage, round_number)`. Prevent duplicate open cases for the same target and requirement digest with a database constraint/transaction, not a query-then-insert race. Flowable's business key is used for correlation; do not assume it replaces your idempotency constraint.

Only engine transition handlers update `status_projection`. It can be rebuilt from engine state/evidence. Public business actions must not arbitrarily set it through an update-status API.

### 10.4 `approval_action`

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | UUID PK | Action evidence ID |
| `approval_case_id` | UUID FK | Case |
| `requirement_id` | text | Obligation being decided |
| `flowable_task_id` | text | Task acted upon |
| `actor_ref`, `actor_key` | JSONB/text | Authenticated principal and canonical identity key |
| `action` | text | `APPROVE` or `REJECT` |
| `comment` | nullable bounded text | User justification |
| `idempotency_key`, `payload_digest` | text | Request retry protection |
| `authorization_evidence` | bounded JSONB/ref | Why actor was eligible at action time |
| `created_at` | time | Decision time |

Enforce one effective vote per `(approval_case_id, requirement_id, actor_key)` for the initial immutable-vote model. Repeated delivery of the same vote must not increase quorum. If vote replacement becomes a product requirement, implement explicit supersession and recalculate through the workflow; do not silently overwrite evidence.

Also enforce API idempotency within `(approval_case_id, actor_key, idempotency_key)` and reject reuse with a different payload digest. A final approval, cancellation, and deadline timer may race: the winning engine/database transition commits evidence and follow-up work; the loser reloads the resolved case and creates no authorization. Verify this behavior with real Flowable concurrent-transition tests.

Task assignment alone is not the public authorization check. The Governance API validates current team scope, eligibility, separation of duties, target, and task state before completing a task.

### 10.5 Avoid the reapproval loop

After approval, running exactly the same policy with no evidence could return `REQUIRE_APPROVAL` forever. The final OPA input must include trusted approval evidence identifying the satisfied requirements and exact target.

Governance constructs this evidence from Flowable completion plus immutable authenticated actions. The client cannot supply `approved=true`. OPA recognizes only valid evidence matching the current obligations. A hard denial or newly introduced requirement remains blocking.

Use a conservative initial rule: manifest approval binds the exact request and manifest digest; plan approval binds the exact request, existing plan record, execution digest, and state preconditions. Both also bind the requirement set, policy release, and relevant configuration digest. Revalidate the same stored plan before reuse. A replacement plan gets a new approval case even when its actions appear similar. Any changed approved content or requirement set also requires a new case. Do not introduce implicit "similar enough" approval reuse.

At final authorization, check evidence expiry, current separation-of-duties requirements, and current approver eligibility. Historical votes remain immutable audit facts even if a principal no longer has the authority required to release execution.

### 10.6 `execution_authorization`

This is Governance's durable authorization ledger. The Orchestrator receives a generic execution command; it need not understand policy IDs, exemption details, or human approvals.

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | UUID PK | Authorization ID |
| `request_id`, `plan_id` | UUID FKs | Exact request/plan |
| `evaluation_id` | UUID FK | Completed final `ALLOW` evaluation |
| `plan_digest` | text | Exact plan content |
| `state_token` | JSONB | Preconditions to check before dispatching actions |
| `approval_case_ids` | JSONB array | Required evidence references, if any |
| `team_fencing_token` | bigint | Team apply-ownership generation |
| `issued_at`, `expires_at` | times | Execution acceptance window |
| `status` | text | `ISSUED`, `PUBLISHED`, `ACKNOWLEDGED`, `COMPLETED`, `INVALIDATED`, `EXPIRED`, `OUTCOME_UNKNOWN` |
| `command_id` | UUID, unique | Stable logical execution message |
| `outbox_id` | UUID FK | Durable publication |
| `revision` | bigint | Lifecycle concurrency |

An `ALLOW` dry run never creates this entity. Permit at most one live authorization for a plan. A Kafka retry reuses the same command ID; it does not issue a second authorization.

The execution deadline applies to accepting/starting the command, not automatically cancelling a running resource operation.

Set `expires_at` to the earliest of the configured authorization TTL, backend plan validity, each applied grant's expiry, and approval-evidence expiry, ignoring absent optional bounds. Do not issue when any necessary bound has already expired. This preserves validity through the permitted command-acceptance window; revocation after issuance follows the explicit in-flight boundary in section 12.6.

### 10.7 Transaction integration

Use the same transactional datasource and Spring transaction manager for application writes and embedded Flowable operations when they must commit together. Two schemas can share a datasource. Two independent datasources pointing at the same database are not automatically one transaction. Flowable's Spring integration can join an enclosing Spring transaction. [S9]

For an approval action, commit task completion, authenticated action evidence, audit, and durable follow-up work together. Perform subsequent HTTP OPA evaluation outside that transaction, then use a short final transaction to check versions and write authorization/outbox.

With WebFlux, run synchronous JDBC/Flowable transactional work on a bounded blocking executor. Do not spread a thread-bound transaction across arbitrary reactive callbacks.

---

## 11. Coordination, integration, and audit tables

### 11.1 `team_execution_slot`

The initial model serializes apply operations at the same team scope used by the quota.

| Field | Type / constraint | Meaning |
|---|---|---|
| `team_id` | text PK | Serialization scope |
| `owner_request_id` | nullable UUID FK | Active apply request |
| `owner_plan_id` | nullable UUID FK | Plan when known |
| `fencing_token` | bigint, monotonic | Increments on ownership acquisition |
| `state` | text | `IDLE`, `HELD`, `RECOVERY_REQUIRED` |
| `acquired_at`, `updated_at` | timestamps | Coordination |
| `revision` | bigint | Compare-and-set protection |

Acquire before requesting the final execution candidate plan. Hold until execution reaches a confirmed terminal outcome. This is a persistent logical slot, not an open SQL transaction or lock held for hours.

For human approval, release the slot while waiting; after approval, reacquire it and request fresh factual planning/context, then revalidate. Content changes can require renewed approval. This avoids blocking every repository in a team during a long human wait.

If a command was dispatched and its outcome is unknown, **do not release the slot just because a timeout elapsed**. Enter recovery and query the backend using the original command/plan identity.

A fencing token prevents stale work only if the backend execution path checks it. Orchestrator checks stale tokens and state preconditions as generic execution-integrity requirements, without interpreting quota policies.

### 11.2 `kafka_inbox`

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | UUID PK | Inbox item |
| `producer_id`, `message_id` | text, unique pair | Logical deduplication identity |
| `topic`, `partition_number`, `offset_value` | transport coordinates | First durable receipt |
| `payload_digest` | text | Detect same ID reused with different content |
| `message_type`, `schema_ref` | text | Typed decoding context |
| `request_id` | nullable UUID FK | Correlation after validation |
| `payload` or `artifact_id` | one durable content location | Received event |
| `status` | text | `RECEIVED`, `PROCESSED`, `RETRY`, `QUARANTINED` |
| `attempt_count`, `next_attempt_at`, `last_error_code` | retry metadata | Recovery |
| `received_at`, `processed_at` | times | Lifecycle |

Offset deduplication alone misses the same event republished at a new offset. Logical message IDs are mandatory in the proposed contract. Same producer/message ID with another digest is quarantined as a contract violation.

There are two safe processing boundaries; use one consistently:

1. Complete inbox + domain transaction, then commit Kafka offsets.
2. Durably store inbox + work item, commit, then commit Kafka offsets; a database worker completes business processing later.

The second is recommended when OPA/Flowable work would otherwise delay the consumer. Offsets advance only after every earlier record in that partition has reached the chosen durable handoff boundary. An unfinished earlier record must not be skipped by a later completion.

### 11.3 `kafka_outbox`

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | UUID PK | Outbox row |
| `message_id` | UUID, unique | Stable command ID across retries |
| `request_id` | UUID FK | Owning request |
| `aggregate_key` | text | Team-based ordering/routing identity |
| `aggregate_sequence` | bigint | Monotonic intended publication order |
| `topic` | text | Normally `requests.manifest` |
| `record_key`, `routing_key` | text/bytes | Preserve existing key versus custom partitioning contract |
| `message_type`, `schema_ref` | text | Avro record/discriminator |
| `payload` or `artifact_id` | exactly one | Immutable command content |
| `payload_digest` | text | Command integrity |
| `status` | text | `PENDING`, `CLAIMED`, `PUBLISHED`, `CANCELLED`, `BLOCKED` |
| `claim_owner`, `claim_expires_at` | nullable fields | Worker coordination |
| `attempt_count`, `next_attempt_at`, `last_error_code` | retry metadata | Operational recovery |
| `created_at`, `published_at` | timestamps | Lifecycle |

A publisher may crash after Kafka acknowledges but before the row is marked published. The same command can therefore be sent again. Orchestrator must deduplicate by `message_id`, independently of producer idempotence. Database and Kafka commits are separate integration boundaries. [S4]

Preserve per-team order when parallel publishers claim work; `SKIP LOCKED` alone does not guarantee ordering of rows for the same team. Do not publish a later team command while an earlier required command remains unresolved.

### 11.4 `governance_work_item`

This is a durable queue for short application coordination work, not a replacement for Flowable human workflows.

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | UUID PK | Work ID |
| `deduplication_key` | text, unique | Logical scheduling identity |
| `request_id` | UUID FK | Request |
| `work_type` | text | `EVALUATE_MANIFEST`, `PROCESS_PLAN`, `REVALIDATE_APPROVAL`, `RECOVER_EXECUTION`, `RECONCILE_EXEMPTIONS` |
| `subject_ref` | JSONB | Inbox/plan/case reference and expected revision |
| `status` | text | `READY`, `RUNNING`, `RETRY`, `DONE`, `BLOCKED` |
| `available_at`, `claim_expires_at` | timestamps | Scheduling/recovery |
| `claim_owner`, `attempt_count`, `last_error_code` | worker metadata | Ownership and diagnosis |
| `created_at`, `updated_at` | timestamps | Lifecycle |

Insert work in the same transaction that makes it necessary. Do not persist a request and rely on an untracked in-memory callback to start evaluation.

An existing durable job facility can implement this role instead. If Flowable asynchronous service jobs are deliberately selected for this coordination, omit this application table and document the exact transactional job creation path. Do not operate two unrelated queues for the same work.

### 11.5 `audit_event`

| Field | Type / constraint | Meaning |
|---|---|---|
| `id` | UUID PK | Append-only event |
| `occurred_at` | time | Event time |
| `actor_ref` | JSONB | Human/service actor; explicit system actor for automation |
| `action` | text | Stable action code |
| `target_type`, `target_id`, `target_revision` | identity fields | Affected entity/version |
| `team_id`, `request_id` | nullable scope/correlation | Query boundaries |
| `causation_id`, `correlation_id` | text | Message/API/workflow causality |
| `reason` | bounded text | Business justification |
| `change_summary` | bounded JSONB | Sanitized old/new governance values or evidence references |

Record prefix/limit changes, exception creation/revocation, exemption tightening/retirement, policy selection, request transitions, approval actions, and execution dispatch/recovery. Avoid copying tokens, secrets, or full manifests into log messages.

### 11.6 Retention and deletion

Define retention by category, not one global TTL:

- Open requests, approvals, required artifacts, and unknown executions cannot be purged while needed for recovery.
- Inbox/outbox deduplication identities must outlive the supported replay window. Otherwise an old replay may look new.
- Historical decisions require their policy/config/grant evidence for the agreed audit period.
- Retired resource-exemption identities must remain long enough to prevent reuse and explain retirement.
- Flowable history and application evidence retention must be coordinated; cleaning one must not break the other.

The retention duration is an organization decision. This document does not invent a regulatory duration or assume compacted topics can replace retained request evidence.

---

## 12. OPA input, output, and two-pass evaluation

### 12.1 Two decision documents

Use package `governance.core.evaluation` and expose `violations` and `decision` through the Data API:

```http
POST http://127.0.0.1:8181/v1/data/governance/core/evaluation/violations?provenance=true&strict-builtin-errors=true
POST http://127.0.0.1:8181/v1/data/governance/core/evaluation/decision?provenance=true&strict-builtin-errors=true
```

OPA maps queried data documents to these paths; there are no custom REST controllers. Each POST carries its own `input`. `provenance=true` reports loaded bundle revisions; it does not pin an older revision. An undefined document may return HTTP 200 without `result`, and must be handled as an error. [S1]

Use these same entry points with a stage discriminator. A separate manifest endpoint is optional, not required to implement the model.

### 12.2 Trusted input contract

The following is an abbreviated shape, not a complete executable sample:

```json
{
  "input": {
    "contractVersion": 1,
    "evaluation": {
      "id": "evaluation-uuid",
      "stage": "ACTION_PLAN",
      "time": "2026-11-26T15:00:00Z",
      "expectedPolicyRelease": "release-example"
    },
    "request": {
      "id": "request-uuid",
      "mode": "APPLY",
      "teamId": "team-A",
      "repositoryId": "repo-orders",
      "manifestDigest": "sha256:manifest-example"
    },
    "principal": {
      "issuer": "enterprise-idp",
      "subject": "workflow-service-subject",
      "authorizedTeamIds": [
        "team-A"
      ]
    },
    "configuration": {
      "teamRevision": 7,
      "authorizedPrefixes": [
        "orders.",
        "payments."
      ],
      "quotas": {
        "TOPIC_PARTITIONS": {
          "scope": "TEAM_ALL_MANAGED_RESOURCES",
          "limit": 450,
          "definitionRevision": 3
        }
      }
    },
    "facts": {
      "complete": true,
      "stateToken": {
        "opaque": "backend-token-example"
      },
      "ownership": {
        "teamId": "team-A",
        "repositoryId": "repo-orders",
        "ownerTeamId": "team-A"
      },
      "principals": [
        {
          "principalId": "sa-123",
          "type": "SERVICE_ACCOUNT",
          "ownerTeamId": "team-A"
        }
      ],
      "actionFacts": {
        "action-001": {
          "before": {
            "name": "legacy-orders",
            "partitions": 6,
            "configuration": {
              "retention.ms": 604800000
            }
          },
          "after": {
            "name": "legacy-orders",
            "partitions": 6,
            "configuration": {
              "retention.ms": 259200000
            }
          }
        },
        "action-002": {
          "before": null,
          "after": {
            "name": "orders.events",
            "partitions": 12
          }
        },
        "action-003": {
          "before": {
            "role": "DeveloperRead",
            "principalId": "sa-123",
            "resourcePattern": "orders.old"
          },
          "after": null
        }
      },
      "usage": {
        "TOPIC_PARTITIONS": {
          "scope": "TEAM_ALL_MANAGED_RESOURCES",
          "before": 120,
          "after": 132,
          "executionPeak": 132
        }
      }
    },
    "plan": {
      "id": "backend-plan-example",
      "digest": "sha256:plan-example",
      "actions": [
        {
          "actionId": "action-001",
          "operation": "UPDATE",
          "resource": {
            "type": "TOPIC",
            "key": "lkc-123/legacy-orders",
            "incarnationId": "existing-incarnation"
          },
          "payload": {
            "configuration": {
              "retention.ms": 259200000
            }
          },
          "dependsOn": []
        },
        {
          "actionId": "action-002",
          "operation": "CREATE",
          "resource": {
            "type": "TOPIC",
            "key": "lkc-123/orders.events"
          },
          "payload": {
            "name": "orders.events",
            "partitions": 12
          },
          "dependsOn": []
        },
        {
          "actionId": "action-003",
          "operation": "DELETE",
          "resource": {
            "type": "RBAC",
            "key": "lkc-123/rbac-001",
            "incarnationId": "binding-incarnation"
          },
          "payload": {},
          "dependsOn": []
        }
      ]
    },
    "manifest": {},
    "exceptions": [],
    "resourceExemptions": [],
    "approvalEvidence": []
  }
}
```

Empty objects/arrays above abbreviate required content; they are not an instruction to omit facts. Stage 1 supplies the full manifest and admission context. Stage 2 supplies `input.plan.actions` and `input.facts.actionFacts` keyed by action ID, plus all relevant factual scope. Governance maps the Kafka response to this normalized OPA input without changing the executable actions. Policies use the operation payload and effective after-state, not an independently calculated diff.

Governance constructs identity, parameters, usage facts, exemption grants, and approval evidence. Clients supply desired configuration only. OPA does not own these external business facts. [S3]

### 12.3 Detection output

Return an object with coverage information, not a bare array:

```json
{
  "result": {
    "contractVersion": 1,
    "evaluationComplete": true,
    "evaluatedPolicyGroups": [
      "core",
      "manifests",
      "naming",
      "quotas",
      "resources",
      "changes"
    ],
    "findings": [
      {
        "findingKey": "TOPIC_NAMING:action-001:lkc-123/legacy-orders",
        "policyId": "TOPIC_NAMING",
        "policySemanticsVersion": "1",
        "constraintKey": "AUTHORIZED_PREFIX",
        "effect": "DENY",
        "grantKindsAccepted": [
          "PRINCIPAL_EXCEPTION",
          "RESOURCE_LEGACY"
        ],
        "resourceType": "TOPIC",
        "resourceKey": "lkc-123/legacy-orders",
        "incarnationId": "existing-incarnation",
        "propertyPath": "/name",
        "operation": "UPDATE",
        "actionId": "action-001"
      }
    ],
    "approvalRequirements": [],
    "missingContext": []
  }
}
```

The result is your Rego contract. Coverage is stage-aware: a declared deferred Stage 2 quota check is legitimate at admission, but silently missing a required plan evaluator is not.

Persist the raw response artifact, including the actual provenance map. Validate all required evaluators and output fields before using the findings to look up grants.

### 12.4 Final output

```json
{
  "result": {
    "contractVersion": 1,
    "evaluationComplete": true,
    "outcome": "ALLOW",
    "blockingFindings": [],
    "exemptedFindings": [
      {
        "findingKey": "TOPIC_NAMING:action-001:lkc-123/legacy-orders",
        "grantKind": "RESOURCE_LEGACY",
        "grantId": "exemption-rule-uuid",
        "grantRevision": 4
      }
    ],
    "approvalRequirements": [],
    "warnings": [],
    "missingContext": []
  }
}
```

The second call receives the same base context plus the selected grants and trusted approval evidence. Its Rego implementation reevaluates the applicable rules. It does not authorize from a caller-supplied list of alleged violations.

The example assumes the RBAC deletion does not require approval under the selected release and that the exact naming exemption is supplied in the final input. The example abbreviates finding details. In the implementation, return complete final findings or join their stable keys to the retained detailed evidence from the same coherent evaluation. An unknown final key, missing finding detail, or newly discovered grant-dependent finding must trigger resolution/retry or a technical error; it must never disappear from persistence or aggregation.

The contract may additionally carry `proposedExemptionUpdates`, retained in the final-result artifact. They are conditional maintenance instructions for confirmed outcomes, never permission to modify exemptions merely because the policy evaluation allowed a plan.

### 12.5 Evaluation algorithm

1. Create a durable evaluation attempt for the request and exact plan, if applicable.
2. Read current trusted configuration and intended policy release. Build and persist the immutable base context.
3. Call the detection document. Validate schema, completeness, and bundle provenance against the selected release.
4. Collect grant lookup keys from potentially exemptable findings. Preserve hard denials, warnings, and approval obligations.
5. Bulk-load eligible ordinary exceptions and exact resource exemptions. Capture the selected row revisions and current validity.
6. Build the final input from the same base context plus selected grants/verified approval evidence.
7. Call the final document. Validate schema and require the same approved bundle revision map as detection.
8. Persist final evidence and searchable findings. `ERROR` is recorded for transport, undefined output, incomplete context, incompatible bundles, or malformed results.
9. Before creating an authorization, lock the relevant release-selection, quota, team-profile/entitlement, selected-grant, approval, and slot records using the shared ordering protocol in section 15.3. Validate revisions, time windows, identity, and plan binding while holding those guards. Administrative writers use the same guards. If stale, schedule a new evaluation.
10. Publish execution only from a committed authorization/outbox transaction.

If bundle versions change between calls, mark the incomplete attempt `SUPERSEDED` or `FAILED`, retain its evidence, and create a new attempt against one coherent approved set. Use bounded retries; keep the request recoverable when a rollout has not converged.

No prior HTTP evaluation creates a retained OPA session. Do not put all exemptions into mutable OPA data as an alternative hidden source of truth.

### 12.6 Authorization freshness boundary

The initial contract authorizes at the transaction that writes `execution_authorization` and its outbox command, with a short explicit acceptance deadline. Recheck pending unsent work when relevant configuration changes are known.

A database revocation cannot atomically recall a command already sent to Kafka. Immediate cancellation of already dispatched or running work requires a separate backend cancellation/fencing protocol. Do not advertise instantaneous revocation beyond the defined authorization boundary.

### 12.7 Bundle dependency discipline

`governance.core.evaluation` can aggregate findings from the other bundles. Shared helpers can live under `governance.core.common`. Helpers must not depend back on the final aggregator and create a Rego rule recursion.

All six named bundles must be present in the expected set. Never substitute an empty findings set for an undefined required bundle. Verify root ownership, input/output compatibility, and the combined release in policy CI.

---

## 13. REST contracts

### 13.1 Public manifest API

| Endpoint | Behavior | Main records |
|---|---|---|
| `POST /api/v1/manifests` | Persist complete submission and schedule admission; return `202` | Request, artifact, audit, work item |
| `GET /api/v1/requests/{id}` | Current status and safe result summary | Request projection |
| `GET /api/v1/requests/{id}/plans` | Plan attempt metadata | Request plans |
| `GET /api/v1/requests/{id}/plan` | Current proposed plan, with pagination/reference for large content | Plan artifact |
| `GET /api/v1/requests/{id}/decisions` | Evaluation attempts and provenance | Evaluations |
| `GET /api/v1/requests/{id}/findings` | Filtered/paginated findings | Findings |
| `POST /api/v1/requests/{id}/cancel` | Cancel before execution or request supported backend cancellation | Request, workflow, work/outbox |

Recommended submission shape:

```json
{
  "mode": "APPLY",
  "teamId": "team-A",
  "repositoryId": "repo-orders",
  "source": {"gitCommit": "commit-reference"},
  "manifest": {
    "resources": {}
  }
}
```

The resource shape is your existing manifest contract; this example only shows its API wrapper. Do not invent a replacement provider model.

Required headers include authentication and `Idempotency-Key`. The API validates structure and authorization to submit before persistence; resource-context-dependent governance can complete asynchronously.

```http
HTTP/1.1 202 Accepted
Location: /api/v1/requests/request-uuid
```

```json
{
  "requestId": "request-uuid",
  "status": "RECEIVED",
  "statusUrl": "/api/v1/requests/request-uuid"
}
```

`202` means durable receipt for processing. It is not policy approval or execution success. Clients poll until a terminal result, or until `PENDING_APPROVAL` requires their configured workflow behavior.

Use ordinary HTTP errors for invalid syntax, missing credentials, unauthorized API scope, conflicting idempotency, or failed optimistic concurrency. Report policy outcomes through the durable request result; do not make HTTP timeouts the request's outcome.

### 13.2 Team registration and governance administration

| Endpoint | Purpose |
|---|---|
| `POST /api/v1/admin/teams` | Standard team onboarding: metadata plus initial governance settings |
| `GET /api/v1/admin/teams/{teamId}/governance` | Governance configuration, without a copied resource inventory |
| `PATCH /api/v1/admin/teams/{teamId}/governance` | Version-checked parameter update |
| `POST /api/v1/admin/teams/{teamId}/prefixes` | Allocate a prefix |
| `DELETE /api/v1/admin/teams/{teamId}/prefixes/{id}` | Revoke a prefix with the required impact policy |
| `PUT /api/v1/admin/quotas/{metric}` | Update a global quota definition for an explicit scope |
| `PUT /api/v1/admin/teams/{teamId}/quotas/{metric}` | Create/replace a team override |
| `DELETE /api/v1/admin/teams/{teamId}/quotas/{metric}` | Revoke the override |
| `GET /api/v1/admin/policy-releases` | Inspect available release metadata |
| `GET /api/v1/admin/policy-releases/active` | Inspect expected release and runtime observations |

Use an expected revision, such as `If-Match`, for mutable configuration updates. A successful administrative change increments revisions and appends audit in the same transaction.

Standard team registration remains one administrative client operation:

1. Persist the registration request, metadata artifact, pending governance profile, initial prefixes/quotas, and backend command in one local transaction.
2. Send only identity/general metadata through the existing team registration mechanism over the agreed request channel.
3. Activate the governance profile after confirmed registration.
4. Recover incomplete activation idempotently if the backend succeeded but the local activation initially failed.

Do not send prefix entitlements, exceptions, or OPA policies to Orchestrator as part of its team state. The backend should retain only the facts it owns.

### 13.3 Exception and exemption administration

| Endpoint | Purpose |
|---|---|
| `POST /api/v1/admin/exceptions` | Request/create a scoped ordinary grant under administrative authorization |
| `GET /api/v1/admin/exceptions` | Filtered list by team, policy, subject, status |
| `GET /api/v1/admin/exceptions/{id}` | Grant and its audit history references |
| `POST /api/v1/admin/exceptions/{id}/revoke` | Revoke with reason and expected revision |
| `GET /api/v1/admin/resource-exemptions` | Inspect existing runtime exemptions |
| `GET /api/v1/admin/resource-exemptions/{id}` | Resource and individual exempted violations |
| `POST /api/v1/admin/resource-exemptions/{id}/revoke` | Explicit administrative revocation |

Creating the initial existing-resource exemption population is deliberately absent. It belongs to the later migration/enrollment specification.

Normal submitters cannot add grants to a manifest. Admin APIs validate the target policy, permitted grant types, subject/scope, validity, conditions, and administrator authority.

### 13.4 Approval API

| Endpoint | Purpose |
|---|---|
| `GET /api/v1/approvals` | Cases/tasks visible to the authenticated actor |
| `GET /api/v1/approvals/{id}` | Exact proposed changes, findings, requirements, deadline |
| `POST /api/v1/approvals/{id}/decisions` | Idempotent approve/reject action |

Example decision body:

```json
{
  "action": "APPROVE",
  "requirementId": "PROD_TOPIC_DELETE",
  "expectedTargetDigest": "sha256:plan-example",
  "comment": "Reviewed the proposed deletion."
}
```

The API may require a task/requirement reference when a case has several pending tasks. It never accepts arbitrary Flowable variables, approver identity, quorum totals, or `approved=true` flags.

Apply team-scoped authorization to every read endpoint, including artifacts and findings. A guessed request UUID is not permission to see another team's configuration.

---

## 14. Kafka contracts and factual context

### 14.1 Two topics, multiple operations

Preserve the exact two-topic boundary:

| Topic | Producer | Consumer |
|---|---|---|
| `requests.manifest` | Governance | Orchestrator |
| `response.manifest` | Orchestrator | Governance |

The following are required logical capabilities. Map them to compatible Avro records/discriminators after inspecting existing schemas; these names are not assertions that the records already exist.

| Logical operation | Suggested existing/new discriminator | Meaning |
|---|---|---|
| Plan a manifest | `SUBMIT_MANIFEST` | Calculate the diff internally, generate and return executable actions; **do not execute** |
| Return a proposed plan | `PLAN_PROPOSED` | Immutable executable actions plus separate factual context |
| Execute an exact plan | `AUTHORIZE_PLAN` or existing equivalent | Generic execute command with digest/preconditions |
| Discard a pending plan | `REJECT_PLAN` or existing equivalent | No execution; close/discard pending work |
| Obtain factual context | `GET_CONTEXT` / `CONTEXT_RESULT` | Ownership/identity/context when needed before planning |
| Recover/check a plan | `GET_PLAN_STATUS` / `PLAN_STATUS` | Known execution state and freshness information |
| Reject stale execution preconditions | `PLAN_STALE` | Replanning required; no actions dispatched |
| Report execution progress/final result | Existing status types | `MANIFEST_COMPLETED`, `MANIFEST_FAILED`, etc. |
| Register a team | Existing registration operation or `REGISTER_TEAM` | Factual identity/metadata creation |

An Orchestrator that receives `AUTHORIZE_PLAN` does not need to know how Governance obtained authorization. It checks generic command authenticity, deduplication, exact plan identity, expiry, fencing, and state preconditions.

### 14.2 Common message envelope

```json
{
  "contractVersion": 1,
  "messageId": "message-uuid",
  "messageType": "PLAN_PROPOSED",
  "producerId": "orchestrator",
  "requestId": "request-uuid",
  "correlationId": "request-uuid",
  "causationId": "planning-command-uuid",
  "teamId": "team-A",
  "repositoryId": "repo-orders",
  "occurredAt": "2026-11-26T15:01:00Z",
  "sequence": 2,
  "payload": {}
}
```

The body is typed by the message contract. Use Avro SpecificRecord and your existing RecordNameStrategy/Schema Registry conventions. JSON examples describe logical content only.

Preserve the distinction between the serialized record key and the team routing key. If current repository records keep `repositoryId` as the key and use a custom `teamId` partitioner, do not casually change that contract.

Partition alignment does not make independent Kafka Streams subtopologies share a plan store. Plan lookup/routing must use the backend's explicit state-store ownership design.

### 14.3 Proposed plan response

```json
{
  "planId": "backend-plan-example",
  "manifestDigest": "sha256:manifest-example",
  "planDigest": "sha256:plan-example",
  "canonicalizationVersion": 1,
  "stateToken": {
    "opaque": "backend-token-example"
  },
  "actions": [
    {
      "actionId": "action-001",
      "operation": "UPDATE",
      "resource": {
        "type": "TOPIC",
        "key": "lkc-123/legacy-orders",
        "incarnationId": "existing-incarnation"
      },
      "payload": {
        "configuration": {
          "retention.ms": 259200000
        }
      },
      "dependsOn": []
    },
    {
      "actionId": "action-002",
      "operation": "CREATE",
      "resource": {
        "type": "TOPIC",
        "key": "lkc-123/orders.events"
      },
      "payload": {
        "name": "orders.events",
        "partitions": 12
      },
      "dependsOn": []
    },
    {
      "actionId": "action-003",
      "operation": "DELETE",
      "resource": {
        "type": "RBAC",
        "key": "lkc-123/rbac-001",
        "incarnationId": "binding-incarnation"
      },
      "payload": {},
      "dependsOn": []
    }
  ],
  "facts": {
    "complete": true,
    "ownership": {
      "teamId": "team-A",
      "repositoryId": "repo-orders",
      "ownerTeamId": "team-A"
    },
    "principals": [
      {
        "principalId": "sa-123",
        "type": "SERVICE_ACCOUNT",
        "ownerTeamId": "team-A"
      }
    ],
    "actionFacts": {
      "action-001": {
        "before": {
          "name": "legacy-orders",
          "partitions": 6,
          "configuration": {
            "retention.ms": 604800000
          }
        },
        "after": {
          "name": "legacy-orders",
          "partitions": 6,
          "configuration": {
            "retention.ms": 259200000
          }
        }
      },
      "action-002": {
        "before": null,
        "after": {
          "name": "orders.events",
          "partitions": 12
        }
      },
      "action-003": {
        "before": {
          "role": "DeveloperRead",
          "principalId": "sa-123",
          "resourcePattern": "orders.old"
        },
        "after": null
      }
    },
    "usage": {
      "TOPIC_PARTITIONS": {
        "scope": "TEAM_ALL_MANAGED_RESOURCES",
        "before": 120,
        "after": 132,
        "executionPeak": 132
      }
    }
  }
}
```

The outer Kafka envelope carries request/team/repository correlation. `actions` is the exact proposed execution plan; `facts` is its separate evidence. Normalize `planId`/`planDigest`/`actions` into `input.plan.id`/`digest`/`actions` and move `stateToken` into `input.facts` for OPA. The sample uses generic logical operations and illustrative typed payloads; reuse the actual Processor action schemas, including provider-specific operation names and required parameters. `DELETE` payload is empty only where the existing delete contract needs no further arguments. The backend must supply any required dependency graph and confirmed before/effective-after facts.

The quota **limit**, prefixes, exceptions, and approval requirements are absent because they are governance data. The Orchestrator supplies quantities and resource facts.

The digest contract must cover all execution-affecting content: resource identities/incarnations, operations, parameters, dependencies, scope, and relevant state preconditions. Exclude incidental transport timestamps. A backend plan ID can be opaque metadata, but its association with the digest is immutable.

### 14.4 Execute command

```json
{
  "planId": "opaque-backend-plan-id",
  "planDigest": "sha256:plan-example",
  "expectedStateToken": {"opaque": "backend-state-token"},
  "teamFencingToken": 81,
  "notAfter": "2026-11-26T15:06:00Z",
  "authorizationReference": "governance-authorization-uuid"
}
```

`authorizationReference` is for correlation/audit. Orchestrator need not fetch a Governance row or evaluate a policy. Only the authenticated Governance producer may issue execution commands through this channel.

On acceptance, dispatch the exact persisted action set with its original IDs, parameters and dependency semantics. Do not regenerate or filter the actions. If the plan is stale, reject before sending processor actions. If a duplicate command arrives, return the existing command outcome. If execution is already running, report that state rather than dispatch again.

### 14.5 Quotas during execution

Projected final usage alone can miss a transient or partial-failure overshoot. A plan that deletes 20 partitions and creates 20 may temporarily increase usage if creation runs first or deletion fails.

For the initial implementation, use one of these explicitly supported contracts:

- **Conservative default:** evaluate current confirmed usage plus all planned positive allocations. Do not credit planned deletions until confirmed.
- **Dependency-aware alternative:** accept a lower execution peak only if the plan ensures deletion succeeds before dependent creation, and stops dependent actions on failure.

OPA compares the appropriate usage/peak facts with the allocation. Orchestrator manages generic action dependencies and reports outcomes; it does not need to know the quota.

Team serialization protects requests passing through this platform. It does not freeze external Confluent changes. External writers require reconciliation and precondition handling, and may limit the strength of any quota guarantee.

### 14.6 Final outcome requirements

The response must identify the request, plan, execution command, resulting state token, and confirmed outcome. Each reported action outcome references the original `actionId` and resource incarnation (including newly assigned incarnation for CREATE) and supplies confirmed resulting facts needed for exemption maintenance. For partial failure it must distinguish succeeded, failed, and unknown resource actions.

Governance uses this evidence to update its request, release the team slot when safe, and tighten/retire affected exemptions. It does not recompute or persist a second live aggregate resource state.

---

## 15. Lifecycles and transaction boundaries

### 15.1 Normal apply sequence

```mermaid
sequenceDiagram
    participant C as Workflow client
    participant G as Governance
    participant D as PostgreSQL
    participant P as OPA
    participant O as Orchestrator
    C->>G: Submit complete manifest
    G->>D: Request, artifact, audit, durable work
    G-->>C: 202 and request ID
    G->>P: Admission context and selected grants
    P-->>G: Admission decision
    G->>D: Acquire team slot and persist planning outbox
    G->>O: requests.manifest - SUBMIT_MANIFEST
    O->>O: Calculate diff internally
    O->>O: Generate and persist executable actions and dependencies
    O-->>G: response.manifest - PLAN_PROPOSED with actions and facts
    G->>D: Inbox, immutable plan, evaluation work
    G->>P: Detect applicable findings
    P-->>G: Findings and requirements
    G->>D: Bulk-select matching exemptions
    G->>P: Final evaluation with trusted context
    P-->>G: Final decision
    alt Allowed
        G->>D: Decision, authorization, execution outbox
        G->>O: requests.manifest - AUTHORIZE_PLAN for exact actions
        O-->>G: response.manifest - Confirmed outcome
        G->>D: Request outcome and exemption reconciliation
    else Approval needed
        G->>D: Start Flowable case and release pre-execution slot
    else Denied or technical error
        G->>D: Reject or schedule bounded recovery
    end
```

The sequence omits Processor details because Governance does not call it. Each arrow to Kafka represents publication from an already committed outbox row.

### 15.2 Admission and deferred checks

Stage 1 checks authenticated submission scope, request shape, team governance status, and rules whose needed context is available. If ownership/context is not yet trusted, request it before admitting the relevant operation.

Do not reject a complete manifest merely because it contains a potentially grandfathered name before the authoritative existing-versus-new classification is available. Either resolve authoritative context at Stage 1 or declare that check deferred to Stage 2.

At Stage 2, the required policy coverage must be complete. The final authorization cannot inherit an unresolved admission deferral.

Full-manifest policies, change-only policies, aggregate policies, and dependency checks need explicit scopes. A new hard rule may require examining unchanged resources; evaluation cannot always be reduced to the diff.

### 15.3 Database transaction map

| Transaction | Atomic writes | Network operations outside transaction |
|---|---|---|
| Accept submission | Request, submission artifact, audit, work item | None required for persistence |
| Request plan | Slot ownership, request progress, planning outbox | Kafka publish later |
| Accept plan response | Inbox handoff, plan/artifact, evaluation work | OPA later |
| Start approval | Approval case, Flowable process start, audit/projection | No human wait/network call |
| Record approval action | Eligibility/version check, Flowable task completion, action evidence, follow-up work | Revalidation HTTP later |
| Authorize execution | Final version checks, durable decision, authorization, outbox, status | Kafka publish later |
| Apply final result | Inbox/domain transition, evidence, audit, reconciliation work, safe slot handling | No new execution without explicit work |
| Update configuration | Parent revision, child allocations, audit | Policy evaluations later |

Do not hold SQL transactions open for OPA HTTP calls, Kafka acknowledgments, or human approvals.

Use a short consistent snapshot read for related configuration. At final authorization, lock/check relevant mutable records in a consistent order and verify revisions/validity. A snapshot read alone does not prevent a concurrent administrative update after the snapshot. PostgreSQL provides transaction-isolation and row-locking mechanisms, but the application must define the boundary and retry conflicts. [S10]

For the initial implementation, use this concrete guard protocol:

1. Lock the selected-release row and relevant global quota rows for shared read, in deterministic key order.
2. Lock the team's governance-profile row for update. All mutations to that team's prefixes, overrides, exceptions, or exemption entitlements acquire this same row and increment its revision.
3. Lock/check selected grants and parent exemption lifecycles, approval cases, request/plan, and execution slot in a documented deterministic order.
4. Verify the captured versions, validity windows, active team status, and exact approval/plan binding.
5. Insert the authorization and outbox command, then commit and release database locks.

Global quota/release administrative writers take the corresponding conflicting row locks. Team administrative writers use the shared parent guard. A concurrent change therefore either commits before validation and is detected, or waits until the authorization boundary has committed. Ordinary reads followed by an insert are not equivalent to this protocol. Handle deadlocks/serialization conflicts with bounded retries.

### 15.4 State-transition guards

- Only the current plan attempt can be authorized. A late result for a superseded plan is historical evidence, not a request rollback.
- A request may become `EXECUTING` only from a matching execution acknowledgment.
- A terminal successful apply cannot be moved back to waiting because an older message arrives.
- An approval for a manifest does not approve the actions generated later; Stage 2 still evaluates the plan.
- A rejected/expired approval creates no execution authorization.
- A completed dry run creates no apply command. A later apply is a new idempotent request.
- A partial execution failure is retained as partial execution evidence; do not report it as though nothing changed.
- Cancellation after publication requires knowledge of backend state. A local status update cannot undo a dispatched operation.

### 15.5 Approval resumption

1. Flowable reaches the required approved outcome and durable follow-up work is recorded.
2. Governance verifies the approval deadline and current approver eligibility according to policy.
3. Acquire the team slot.
4. Ask Orchestrator to validate the existing immutable plan and return fresh factual context, or request a replacement plan if it is stale.
5. Rebuild current configuration/exemption context and run final policy evaluation with verified approval evidence.
6. Reuse evidence only for the same stored target and matching current obligations. A replacement plan or changed required policy/configuration binding creates a new approval round under the conservative initial rule.
7. Commit execution authorization and outbox, or release the slot when no command can execute.

This can delay execution if the team changes frequently while approvals are pending. That is the explicit trade-off of exact approval binding. More permissive semantic approval scopes would require a separate policy design.

### 15.6 Crash and failure handling

| Failure | Required behavior |
|---|---|
| HTTP reply lost after request commit | Same idempotency key returns original request |
| Service crashes before scheduling in-memory work | Durable work item was committed with request; recovery picks it up |
| Kafka event delivered twice | Inbox identity/digest prevents duplicate domain transition |
| Outbox publish acknowledged, DB update lost | Republish same command ID; backend deduplicates |
| OPA unavailable or malformed/undefined result | Record technical failure; bounded retry; no authorization |
| Sidecar has mixed/unexpected bundle revisions | No executable decision; retry after release convergence |
| Exception revoked during evaluation | Final revision/validity check fails; reevaluate |
| Approval succeeds but follow-up crashes | Engine/action/work evidence recovers; no lost approval |
| Plan changes while waiting | Revalidate/replan; old approval does not authorize new target |
| Processor partly succeeds | Preserve real outcome and refresh backend-confirmed state; reconcile exemptions per action |
| Final execution response missing | Keep outcome unknown and slot in recovery; query original command |
| Poison message | Quarantine durably, expose operational reason, repair/replay with stable identity |

No additional Governance–Orchestrator dead-letter topic is required by this model. A durable quarantine state is sufficient initially and preserves the two-topic contract.

---

## 16. Constraints, indexes, and large evaluations

### 16.1 Database-enforced invariants

Implement primary keys, foreign keys, non-null fields, check constraints, and unique indexes for identities that cannot safely depend on application checks alone. PostgreSQL constraints and partial indexes support these building blocks. [S11]

The following are illustrative index definitions against the proposed tables, not a complete ready-to-run schema migration:

```sql
CREATE UNIQUE INDEX uq_request_idempotency
ON governance.governance_request (idempotency_scope, idempotency_key);

CREATE UNIQUE INDEX uq_active_team_prefix
ON governance.team_authorized_prefix
    (team_id, resource_type, scope_key, prefix)
WHERE status = 'ACTIVE';

CREATE UNIQUE INDEX uq_active_quota_override
ON governance.team_quota_override (team_id, metric, scope_key)
WHERE status = 'ACTIVE';

CREATE UNIQUE INDEX uq_resource_exemption_lifetime
ON governance.resource_exemption
    (team_id, resource_type, resource_key, incarnation_id);

CREATE INDEX ix_active_resource_exemption_lookup
ON governance.resource_exemption
    (team_id, resource_type, resource_key, incarnation_id)
WHERE status = 'ACTIVE';

CREATE UNIQUE INDEX uq_resource_exemption_rule
ON governance.resource_exemption_rule
    (resource_exemption_id, policy_id, policy_semantics_version,
     constraint_key, property_path);

CREATE UNIQUE INDEX uq_plan_attempt
ON governance.request_plan (request_id, attempt_number);

CREATE UNIQUE INDEX uq_evaluation_attempt
ON governance.policy_evaluation (request_id, stage, attempt_number);

CREATE UNIQUE INDEX uq_final_finding
ON governance.policy_finding (evaluation_id, finding_key);

CREATE UNIQUE INDEX uq_approval_vote
ON governance.approval_action
    (approval_case_id, requirement_id, actor_key);

CREATE UNIQUE INDEX uq_approval_round
ON governance.approval_case (request_id, stage, round_number);

CREATE UNIQUE INDEX uq_approval_action_idempotency
ON governance.approval_action
    (approval_case_id, actor_key, idempotency_key);

CREATE UNIQUE INDEX uq_live_execution_for_plan
ON governance.execution_authorization (plan_id)
WHERE status IN ('ISSUED', 'PUBLISHED', 'ACKNOWLEDGED', 'OUTCOME_UNKNOWN');

CREATE UNIQUE INDEX uq_inbox_logical_message
ON governance.kafka_inbox (producer_id, message_id);

CREATE UNIQUE INDEX uq_outbox_message
ON governance.kafka_outbox (message_id);

CREATE UNIQUE INDEX uq_outbox_team_sequence
ON governance.kafka_outbox (aggregate_key, aggregate_sequence);

CREATE INDEX ix_ready_work
ON governance.governance_work_item (available_at, created_at)
WHERE status IN ('READY', 'RETRY');

CREATE INDEX ix_request_team_created
ON governance.governance_request (team_id, created_at DESC, id);

CREATE INDEX ix_findings_policy
ON governance.policy_finding (policy_id, disposition, evaluation_id);
```

For unique columns with optional scope, choose explicit non-null scope keys or an intentional database null-uniqueness strategy. Default SQL uniqueness with nullable components may not implement your business identity.

Do not put `now()`-dependent expiry logic in a partial-index predicate. The database query and policy evaluate validity at the current trusted time. When replacing an expired active override, revoke/supersede it in the same transaction before inserting the new active row.

Add checks for nonnegative allocations, positive revisions, valid intervals, one artifact storage location, stage-to-plan consistency, and finding-to-grant consistency. Local relationships must also prevent linking a plan or artifact from another request/team; use composite foreign keys or verified transactional invariants with negative tests.

Circular convenience references such as `request.current_plan_id` and `plan.request_id` require migration/insert ordering. Insert the request first, insert its dependent rows, then update current pointers in the same transaction. Alternatively use deferrable constraints where justified.

### 16.2 Bulk exemption lookup

Use a typed recordset of detected finding identities; do not execute one SQL query per resource. Example for exact resource exemptions:

```sql
WITH wanted AS (
    SELECT *
    FROM jsonb_to_recordset(CAST(:lookup_keys AS jsonb)) AS k(
        resource_type text,
        resource_key text,
        incarnation_id text,
        policy_id text,
        policy_semantics_version text,
        constraint_key text,
        property_path text
    )
)
SELECT e.id AS resource_exemption_id,
       r.id AS rule_id,
       r.revision,
       r.tolerated_condition,
       r.comparison_strategy,
       r.valid_from,
       r.expires_at
FROM wanted w
JOIN governance.resource_exemption e
  ON e.team_id = :team_id
 AND e.resource_type = w.resource_type
 AND e.resource_key = w.resource_key
 AND e.incarnation_id = w.incarnation_id
JOIN governance.resource_exemption_rule r
  ON r.resource_exemption_id = e.id
 AND r.policy_id = w.policy_id
 AND r.policy_semantics_version = w.policy_semantics_version
 AND r.constraint_key = w.constraint_key
 AND r.property_path = w.property_path
WHERE e.status = 'ACTIVE'
  AND r.status = 'ACTIVE'
  AND r.valid_from <= :evaluation_time
  AND (r.expires_at IS NULL OR :evaluation_time < r.expires_at);
```

Bind parameters through the persistence layer. The query selects candidates; the final input must include their full trusted scope and parent lifecycle revision, not only the projected columns shown here.

Ordinary exceptions require a separate bounded query by team, policy, subject, and indexed exact scope before evaluating approved selectors. Avoid fetching every exception into Java and filtering after the fact.

### 16.3 Large repositories and finding sets

The design must handle a large manifest even when nearly all its resources have relevant exemptions. Violation-driven selection helps typical updates but does not guarantee small payloads.

Implementation rules:

- Configure maximum uncompressed request/evaluation/artifact sizes and explicit errors. Do not depend on proxy defaults.
- Bulk-fetch grants and stream or page the database results within bounded memory.
- Paginate findings in REST; do not embed thousands in every status response.
- Store large evidence once and reference it from work/outbox rows. Do not duplicate the same large JSON into every table.
- If the plan exceeds Kafka record limits, agree on authenticated immutable artifact references or an explicit chunking contract. Do not split a message ad hoc and assume consumers can reconstruct it.
- If policy evaluation is batched, batch only policies declared resource-local. Evaluate quotas and cross-resource rules against complete relevant context.
- Bind every batch to one plan digest, state token, policy release, configuration snapshot, and evaluation time contract.
- Store coverage/count/digest evidence so missing batches cannot look like success.
- Produce one final plan authorization. A successful resource batch cannot independently release processor actions.

Benchmark one-pass resource-filtered evaluation against two-pass finding-filtered evaluation using realistic manifests. The two-pass model is a deliberate design choice for selection and explainability, not a guaranteed performance improvement.

### 16.4 Authorization and data access

Enforce team access on every domain query, including approval listings, artifacts, findings, and administrative reads. Database row-level security is optional defense in depth; it does not replace correct application authorization.

Separate permissions for submission, approval, configuration changes, exception grants, policy-release selection, and operational recovery. Sensitive grants should record who approved them even when the creator is authorized to apply them directly.

---

## 17. Java implementation boundaries

Use the existing Java 21 / Spring Boot target and Maven conventions. Verify exact Flowable and Spring dependencies against the real repository before adding starters. This document does not select unverified library versions.

### 17.1 Suggested application services

| Component | Responsibility | Does not own |
|---|---|---|
| `ManifestSubmissionService` | Authenticate scope, idempotency, persist submission/work | Resource diff |
| `TeamGovernanceService` | Profile/prefix/parameter management | Team-directory replication |
| `QuotaAllocationService` | Default/override limits and effective allocation | Current consumption counters |
| `PolicyContextBuilder` | Combine trusted facts, configuration, actor, and snapshots | Policy allow/deny logic |
| `PolicyEvaluationService` | Coordinate two OPA passes and persist results | Java reimplementation of Rego |
| `ExemptionResolver` | Bulk-select candidate grants | Final eligibility decision |
| `ApprovalApplicationService` | Secure task actions and evidence through Flowable | Custom timer/task state machine |
| `ExecutionAuthorizationService` | Version checks, plan binding, slot, authorization/outbox | Provider resource execution |
| `ResourceExemptionLifecycleService` | Tighten/retire entitlements from confirmed evidence | Current resource inventory |
| `OrchestratorGateway` | Typed Kafka command/response mapping | Backend state-store internals |
| `InboxProcessor` / `OutboxPublisher` | Durable message handoff and replay safety | Business policy interpretation |
| `GovernanceWorkRunner` | Durable retryable application work | Human workflow definitions |

These are suggested names, not required abstractions. Keep cohesive application services and a small number of meaningful integration ports.

### 17.2 Model separation

Keep these types separate:

1. **REST DTOs:** client input and response contracts.
2. **Domain values:** IDs, scope, quota allocations, findings, grants, plan references.
3. **Persistence rows:** database mappings and concurrency fields.
4. **Kafka records:** generated Avro types and schema-compatible envelopes.
5. **OPA DTOs:** exact versioned `input`/`result`/provenance contracts.
6. **Flowable variables:** small immutable references and workflow requirements.

Use records for immutable values where appropriate. Avoid exposing persistence entities as REST bodies or passing generated Avro classes throughout domain logic.

### 17.3 Core value objects

```java
public record ActorRef(String issuer, String subject, String clientId) {}

public record PlanRef(
        String orchestratorScope,
        String planId,
        String digest,
        int canonicalizationVersion) {}

public record ExemptionLookupKey(
        String resourceType,
        String resourceKey,
        String incarnationId,
        String policyId,
        String policySemanticsVersion,
        String constraintKey,
        String propertyPath) {}

public enum GovernanceStage {
    MANIFEST, ACTION_PLAN, TEAM_REGISTRATION
}

public enum DecisionOutcome {
    ALLOW, DENY, REQUIRE_APPROVAL, ERROR
}
```

The code is illustrative. Add constructor validation/value types consistent with your project rather than accepting every string unvalidated.

### 17.4 Work performed outside OPA

Java still performs authentication, schema validation, trusted context construction, database candidate selection, concurrency control, durable messaging, and workflow coordination. Those are not policy rules.

For each policy, Rego determines findings, exemption eligibility, progressive-compliance semantics, and whether approval obligations are satisfied. Avoid conflicting allow/deny implementations in Java and Rego.

---

## 18. Implementation sequence and acceptance criteria

### Phase 1 — Freeze identities and factual contracts

**Build:** domain vocabulary; canonical resource identity/incarnation; manifest and execution-plan digest contract; executable action and factual context DTOs; state-token semantics; Avro compatibility plan.

**Verify:** the existing repository aggregate distinguishes desired and confirmed state; plan lookup works across actual Kafka Streams subtopologies; the backend can reject stale execution before publishing actions.

**Done when:** a complete manifest can produce an immutable executable action plan and complete factual context, with no execution until a separate generic command.

### Phase 2 — Durable REST request and Kafka handoff

**Build:** `governance_request`, `request_artifact`, `request_plan`, `kafka_inbox`, `kafka_outbox`, `governance_work_item`, `audit_event`; idempotent submission/status APIs; response processing.

**Verify:** crash after commit, HTTP retry, duplicate response, and publish-then-crash scenarios preserve one logical request/command.

**Done when:** requests recover across restarts and clients can retrieve reliable asynchronous status without Kafka credentials.

### Phase 3 — Configuration and policy releases

**Build:** four configuration tables; policy release/selection tables; standard team-onboarding coordination; admin endpoints with expected revisions; OPA input/provenance DTOs.

**Verify:** multiple prefixes work; effective quotas resolve deterministically; two concurrent config edits cannot silently overwrite one another; unknown bundle combinations do not authorize.

**Done when:** parameters change without Java redeployment, and each evaluation records the exact effective configuration and release.

### Phase 4 — OPA evaluations and selected exemptions

**Build:** evaluation/finding tables, ordinary exception and resource-exemption tables, two-pass coordinator, bulk resolver, immutable evidence.

**Verify:** missing output/bundle/context fails closed; no new resource receives a legacy exemption; grandfathered updates cannot worsen; policy changes between calls restart the attempt.

**Done when:** every final decision explains blocking findings, applied grant IDs/revisions, approval requirements, and exact evaluated context.

### Phase 5 — Flowable approvals

**Build:** embedded engine integration, BPMN approval definitions, `approval_case`, `approval_action`, secure API façade, evidence generation, post-approval revalidation work.

**Verify:** distinct-principal quorum, separation of duties, expiry, duplicate votes, concurrent completion, restart recovery, and changed plan/requirements.

**Done when:** approvals survive restarts and satisfy only the exact policy obligations they were obtained for, without a second custom workflow engine.

### Phase 6 — Execution consistency and recovery

**Build:** `execution_authorization`, `team_execution_slot`, stale-plan response handling, outbox ordering, backend fencing/deduplication integration, exemption reconciliation from confirmed outcomes.

**Verify:** two repositories in the same team cannot independently spend the same remaining quota; unknown execution does not release capacity; partial failures do not retire unaffected exemptions.

**Done when:** a permitted plan executes at most once per logical command at the application level under supported retries, and uncertainty leads to recovery rather than automatic redispatch.

### Phase 7 — Operational hardening

**Build:** metrics, audit access, retention, large-artifact handling, bounded batch evaluation where justified, readiness against the selected policy release, protected administration.

**Verify:** realistic large manifests, slow database/OPA/Kafka, rolling replicas, stale sidecar policies, poison events, and cleanup without breaking open workflows.

**Done when:** the service is observable, recoverable, and bounded under the expected workload.

### Acceptance scenarios

| ID | Scenario | Expected result |
|---|---|---|
| A01 | Same idempotency key and same submission repeated | Original request returned |
| A02 | Same key reused for a different manifest or mode | Conflict; original request unchanged |
| A03 | Two allowed prefixes; name matches either one | Naming passes |
| A04 | Client injects roles, quota, exemptions, or approval evidence | Untrusted fields rejected/ignored by contract; never used as authority |
| A05 | Existing noncompliant name preserved with exact active exemption | Only that naming finding exempted |
| A06 | Noncompliant resource recreated with same name | Old incarnation exemption rejected |
| A07 | Legacy retention improves 30 to 20 days, then asks for 25 | Improvement allowed; later regression denied |
| A08 | External drift worsens retention beyond certified bound | Drift does not enlarge exemption |
| A09 | Resource becomes compliant after confirmed execution | Specific exemption retired; later recurrence denied |
| A10 | Team usage 90, quota 100, simultaneous plans each add 8 | Team coordination prevents combined 106 authorization |
| A11 | Planned deletion fails before dependent creation | No unsafe quota credit from unconfirmed deletion |
| A12 | Detection returns no findings but final requires approval | No execution; Flowable case created |
| A13 | OPA HTTP 200 omits `result` | Technical error; no authorization |
| A14 | A required bundle missing or release changes between passes | Attempt invalid/retried; no mixed-set decision |
| A15 | Matching exception revoked during evaluation | Final authorization recheck forces reevaluation |
| A16 | Requester attempts prohibited self-approval | Forbidden; quorum unchanged |
| A17 | Same approval delivered twice | One effective action |
| A18 | Approval completed, plan later changes | Previous evidence does not authorize changed plan |
| A19 | Outbox publish succeeds, DB mark fails | Same command replayed; backend does not execute twice |
| A20 | Execution outcome unknown after timeout | Recovery required; team slot retained safely |
| A21 | Older event arrives after a newer plan completed | Historical evidence retained; current request not rolled backward |
| A22 | Large evaluation has more findings than page/batch limit | All required coverage retained; no silent truncation |
| A23 | Team metadata registration succeeds but local activation retries | Profile eventually activates idempotently |
| A24 | Dry run reaches an allowed final decision | Report produced; no execution authorization/outbox command |
| A25 | UPDATE action contains only a patch | OPA evaluates effective after-state supplied by Orchestrator; missing required facts fail closed |
| A26 | One action in a multi-action plan is denied | Entire plan not authorized; no action filtering or partial dispatch by Governance |
| A27 | Authorized action payload or dependency differs at dispatch | Digest/precondition check rejects execution; replan and reevaluate |
| A28 | Empty executable plan with required full-state checks | No-op only after all required checks; no Processor action |

Use real PostgreSQL, OPA, and Flowable integration tests for these boundary cases, and Kafka integration tests for handoff/replay. Mock-only tests are insufficient for transaction and engine recovery behavior.

---

## 19. Worked runtime example

Assume Team A has prefixes `orders.` and `payments.`, a quota of 450 partitions, and current confirmed usage of 120. A complete repository manifest preserves the name of `legacy-orders`, updates its compliant retention from seven to three days, adds `orders.events` with 12 partitions, and removes one RBAC binding. Orchestrator generates UPDATE, CREATE and DELETE actions respectively. The old topic has a registered naming exemption; the new one complies.

### Records created or read

| Step | Records | Effect |
|---|---|---|
| Submission | Request R1, submission artifact A1, work W1 | Durable `RECEIVED` |
| Admission | Evaluation E1, relevant context artifact | Admission passes or defers change-sensitive checks explicitly |
| Planning | Team slot, outbox C1 | Ask backend for plan without executing |
| Plan response | Inbox I1, plan P1, plan artifact A2, work W2 | Snapshot records usage 120 to 132 |
| Detection | Evaluation E2, detector artifact A3 | Finds eligible legacy naming violation on the UPDATE action |
| Exemption selection | Existing resource exemption/rule read | Only matching naming grant selected |
| Final evaluation | Final input/result artifacts, finding F1 | `ALLOW`; F1 is `EXEMPTED` with grant ID/revision |
| Authorization | Authorization X1, outbox C2, audit | Exact P1 action IDs, digest and state token authorized |
| Execution result | Inbox I2, execution evidence A6 | Backend confirms 132 partitions and success |
| Completion | R1 projection, X1, slot | Request completed, team slot released |

No `topic` row and no current usage counter is created in Governance. The values 120 and 132 are retained only within evidence for this request.

If the new topic is instead named `unapproved.events`, its finding has operation `CREATE` and no applicable resource exemption. The plan is denied even though `legacy-orders` remains exempt.

If deletion requires approval, an `approval_case` and Flowable process are added. That approval evidence is then included in a new evaluation before X1 can be created. An ordinary exception for naming does not satisfy deletion approval.

If execution only partially succeeds, keep the confirmed action results and ask the backend for fresh factual state before a new plan. Do not replay the old desired effects with a new command ID merely because the request reports failure.

---

## 20. Integration decisions to verify

These questions must be answered from the real repository/configuration before production implementation. They do not require redesigning the ownership model.

| Question | Proposed/default position | Why it matters |
|---|---|---|
| Is `teams.store` confirmed applied state or desired aggregation? | Require confirmed facts for execution/quota evaluation | Desired state alone cannot prove usage or remediation |
| What does the repository compacted value represent? | Preserve its existing semantics; make them explicit | Omission/deletion and partial failure behavior |
| How is each resource incarnation established? | Exact backend continuity proof; no guessing from names | Safe resource exemptions |
| Which facts are covered by the state token? | Team aggregate, repository ownership/state, referenced identity dependencies | Prevent stale authorizations across repositories |
| Which quota scope is intended? | Team across all managed namespaces/repositories | Calculation, slot scope, and overrides must match |
| Are there external resource writers? | Document them and reconcile; do not assume none | Limits the concurrency/freshness guarantee |
| How is team access known at admission? | Trusted identity binding or factual context exchange | Body `teamId` is a selection, not proof of authority |
| Must prefixes be exclusive across teams? | Not assumed; define by namespace if needed | Requires overlap validation and transactional allocation |
| Can existing Avro schemas carry plan/execute/recovery records? | Inspect compatibility; extend explicit typed envelopes | Two topics alone do not define a safe handshake |
| Does the backend preserve plan/action command idempotency? | Required for reliable retries | Producer idempotence alone is insufficient |
| Can Flowable join the application transaction manager? | Same datasource/manager; verify with rollback test | Atomic task/evidence/follow-up persistence |
| What is the allowed evidence/replay retention? | Organization-defined; retain all open/recoverable work | Prevent lost approvals and duplicate old replays |
| How are deployed release selections synchronized? | One expected release per realm, response provenance checked | Multiple sidecars update independently |
| What happens to in-flight authorization after revocation? | Bounded issuance/acceptance window; explicit cancellation for stronger behavior | No false promise of recalling already sent commands |

### Required invariants to preserve during implementation

1. Resource facts have one authoritative owner: the existing backend state.
2. Entitlements and exception lifecycle have one authoritative owner: Governance.
3. Policy decisions come from OPA using trusted, versioned context.
4. Human workflow state belongs to Flowable; application records provide correlation and evidence.
5. Every executable command binds one immutable plan and its preconditions.
6. Every durable external message has a stable logical identity and an idempotent receiver.
7. A dry run, incomplete evaluation, missing context, or unknown execution result can never become implicit permission to execute.
8. All normally submitted manifests use the current governance configuration without carrying their own exception grants.

---

## 21. Official references

The tables, entity names, APIs, lifecycle choices, and integration protocol in this document are project design recommendations. The following primary sources support the underlying platform behavior. No source-code audit or deployment validation was performed for this documentation task.

- **[S1] OPA REST API:** Data API query paths, input/result behavior, provenance, undefined results, and strict built-in error option. [Official reference](https://www.openpolicyagent.org/docs/rest-api)
- **[S2] OPA bundles:** Dynamic policy/data loading, bundle roots, and bundle distribution. [Official reference](https://www.openpolicyagent.org/docs/management-bundles)
- **[S3] OPA external data:** Separation between policy evaluation and externally owned business data. [Official reference](https://www.openpolicyagent.org/docs/external-data)
- **[S4] Apache Kafka design:** Compaction, delivery semantics, and external-system transaction boundaries. [Official reference](https://kafka.apache.org/42/design/design/)
- **[S5] Flowable API:** Process/task services and identity responsibilities. [Official reference](https://www.flowable.com/open-source/docs/bpmn/ch04-API)
- **[S6] Flowable history:** Runtime versus historical information and history configuration. [Official reference](https://www.flowable.com/open-source/docs/bpmn/ch10-History)
- **[S7] OPA decision logs:** Decision identifiers, evaluation logs, and diagnostic context. [Official reference](https://www.openpolicyagent.org/docs/management-decision-logs)
- **[S8] OPA status:** Bundle activation status and errors. [Official reference](https://www.openpolicyagent.org/docs/management-status)
- **[S9] Flowable Spring integration:** Datasource, transaction-manager integration, and participation in Spring transactions. [Official reference](https://www.flowable.com/open-source/docs/bpmn/ch05-Spring)
- **[S10] PostgreSQL concurrency:** [Transaction isolation](https://www.postgresql.org/docs/18/transaction-iso.html) and [explicit locking](https://www.postgresql.org/docs/current/explicit-locking.html)
- **[S11] PostgreSQL constraints and indexes:** [Constraints](https://www.postgresql.org/docs/current/ddl-constraints.html) and [partial indexes](https://www.postgresql.org/docs/16/indexes-partial.html)

[S1]: https://www.openpolicyagent.org/docs/rest-api
[S2]: https://www.openpolicyagent.org/docs/management-bundles
[S3]: https://www.openpolicyagent.org/docs/external-data
[S4]: https://kafka.apache.org/42/design/design/
[S5]: https://www.flowable.com/open-source/docs/bpmn/ch04-API
[S6]: https://www.flowable.com/open-source/docs/bpmn/ch10-History
[S7]: https://www.openpolicyagent.org/docs/management-decision-logs
[S8]: https://www.openpolicyagent.org/docs/management-status
[S9]: https://www.flowable.com/open-source/docs/bpmn/ch05-Spring
[S10]: https://www.postgresql.org/docs/18/transaction-iso.html
[S11]: https://www.postgresql.org/docs/current/ddl-constraints.html



