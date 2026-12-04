# Kafka contract: Governance ↔ Orchestrator

Exactly two topics. Both keyed by **`teamId`** (string), values Avro `SpecificRecord`, Schema Registry subject naming **RecordNameStrategy** (`com.itland.platform.avro.ManifestCommand`, `com.itland.platform.avro.ManifestEvent`).

| Topic | Producer | Consumer | Record |
|---|---|---|---|
| `requests.manifest` | Governance | Orchestrator | `ManifestCommand` |
| `response.manifest` | Orchestrator | Governance | `ManifestEvent` |

## ManifestCommand (`contracts/src/main/avro/ManifestCommand.avsc`)

`commandId, commandType ∈ {SUBMIT_MANIFEST, AUTHORIZE_PLAN, REJECT_PLAN}, requestId, teamId, repositoryId, environment, planId?, planDigest?, decisionId?, occurredAt, payload`

| commandType | payload | semantics |
|---|---|---|
| SUBMIT_MANIFEST | `SubmitManifestPayload{manifest: RepoDesired, manifestDigest}` | Stage 1 passed; plan it. Duplicate requestId ⇒ the same plan is re-proposed. |
| AUTHORIZE_PLAN | `AuthorizePlanPayload{stateVersion, authorizationExpiresAt}` + `planId, planDigest, decisionId` | Stage 2 passed. Orchestrator releases only if planId+digest match the stored plan, decisionId is present, authorization not expired and `stateVersion` equals the current confirmed state version. Duplicates are no-ops. |
| REJECT_PLAN | `RejectPlanPayload{reasonCode, violations[]}` | Drop the pending plan. |

## ManifestEvent (`ManifestEvent.avsc`)

`eventId, eventType ∈ {PLAN_PROPOSED, MANIFEST_COMPLETED, MANIFEST_FAILED, MANIFEST_REJECTED}, requestId, teamId, repositoryId, environment, planId?, planDigest?, decisionId?, stateVersion?, occurredAt, payload`

| eventType | payload |
|---|---|
| PLAN_PROPOSED | `PlanProposedPayload{actions[PlannedAction], manifestDigest}` (+ `planId`, `planDigest`, `stateVersion`) |
| MANIFEST_COMPLETED | `ManifestCompletedPayload{results[ActionResult]}` (+ new `stateVersion`) |
| MANIFEST_FAILED | `ManifestFailedPayload{reasonCode, message, results[]}` |
| MANIFEST_REJECTED | `ManifestRejectedPayload{reasonCode ∈ UNKNOWN_PLAN, DIGEST_MISMATCH, MISSING_DECISION, AUTHORIZATION_EXPIRED, STALE_PLAN, INVALID_COMMAND, message}` |

Headers on every record: `requestId`, `planId` (when known), `commandType` / `eventType`.

## Digests and versions

- `manifestDigest` = SHA-256 of a canonical, order-independent rendering of `RepoDesired` (`Digests.manifestDigest`).
- `planDigest` = SHA-256 over the sorted action list + `manifestDigest` + `stateVersion` (`Digests.planDigest`). Governance recomputes it on PLAN_PROPOSED and rejects mismatches.
- `stateVersion` = `RepoConfirmed.stateVersion`, incremented by the Orchestrator on every reconcile. Governance records the latest version it saw per (team, repository, environment) and refuses to release an approved plan computed against an older version (`STALE_PLAN`).

## Routing and correlation on the Orchestrator side

Authorization responses must reach the owner of the pending plan. Required design (see `orchestrator-integration.md`): re-key commands to `teamId|repoId|environment` through one explicit repartition and process SUBMIT and AUTHORIZE for a request on the same task, next to the pending-plan and confirmed-state stores. Co-location must rely on store connectivity, not on the `teamId` key itself, and `requests.manifest` and `teams.repo.manifest` need equal partition counts. The stand-in keeps the same state in memory.

## Delivery semantics

- Governance publishes through a **transactional outbox** (same DB transaction as the state change) with an idempotent producer; consumes with manual commits and an **inbox** keyed by `eventId` (duplicates ignored, out-of-order events recorded as `IGNORED`). The consumer only stores the event and a work item in one transaction, then commits the offset; processing, retries with backoff and quarantine after exhaustion happen from that work item. An `eventId` received again with another content is a contract violation: the first copy stays authoritative and the second is dead-lettered as `MESSAGE_ID_REUSED`. Each command keeps its `commandId` across publication retries (`kafka_outbox.message_id`), and the commands of one team are published in the order they were stored; a command can still be delivered twice after a crash, so the Orchestrator must deduplicate on `commandId`.
- The Orchestrator must treat a duplicate `AUTHORIZE_PLAN` as a no-op (plan already released); the stand-in does.
- Existing topics (`teams.changes`, `request.status`, `teams.repo.manifest`) keep their contracts; only additive, defaulted fields were added (`EndOfBatch.requestId/planId/teamId/repoId/environment`, `RepoConfirmed.stateVersion/environment`, `RepoDesired.environment/topics/identityPools/rbacs`).

## Confirmed state

`teams.repo.manifest` (compacted, `RepoConfirmed`, keyed `teamId|repoId|environment` per ADR 0005) is the Orchestrator's own record. Governance no longer reads it: usage, repository ownership and resource owners reach Governance as facts of each proposed plan (`PlanFacts.usage`, `.ownership`, `.resourceOwners`), and Governance keeps no copy of the resource state.

## ACLs (deploy/kafka/acls.sh)

Only `User:governance` may write `requests.manifest`; only `User:orchestrator` may write `response.manifest` and `teams.repo.manifest`; Governance reads `response.manifest` only (group `governance`); the Processor principal can read `teams.changes` and write `request.status` only.

## Contract version 2 (additive, 2026-12-02)

Version 2 extends both envelopes and payloads without renaming or removing anything; a version 1 record is still read
by the new schemas (`SchemaCompatibilityTest`). A sender marks a version 2 message with `contractVersion = 2`. The
Orchestrator answers a version 1 command exactly as before and a version 2 command as described here. Governance sends
version 2 for every command since the execution consistency work (plan Phase 6): plans therefore carry update
actions, facts, the state token and the version 2 digest, an authorized plan is acknowledged with
`EXECUTION_STARTED`, a stale one is refused with `PLAN_STALE`, and `GET_PLAN_STATUS` is used for recovery. The
orchestrator simulator still serves both versions.

### Envelope
`ManifestCommand` and `ManifestEvent` gain `contractVersion` (default 1), `producerId`, `causationId` (the message this
one answers) and `sequence` (monotonic per team for the producer). Both type enums gain an `UNKNOWN` reader default:
a consumer on an older schema resolves a newer symbol to it and must refuse the command or quarantine the event.

### Commands on `requests.manifest`
| Type | Payload | Meaning |
|---|---|---|
| `SUBMIT_MANIFEST` | + `dryRun` | Plan only. With `dryRun` the plan can never be authorized. |
| `AUTHORIZE_PLAN` | + `expectedStateToken`, `teamFencingToken`, `authorizationReference` | Execute the exact stored plan. Both tokens are required in version 2. |
| `REJECT_PLAN` | unchanged | Discard a pending plan. |
| `GET_PLAN_STATUS` | `GetPlanStatusPayload{executeCommandId?}`, envelope `planId` | Ask what happened to a plan. |
| `GET_CONTEXT` | `GetContextPayload{queryId, scopes[], resourceKeys[]}` | Facts without planning. |
| `REGISTER_TEAM` | `RegisterTeamPayload{displayName, metadata}` | Identity and general metadata only; never prefixes, quotas or exceptions. |

### Events on `response.manifest`
| Type | Payload | Meaning |
|---|---|---|
| `PLAN_PROPOSED` | + `canonicalizationVersion`, `stateToken`, `facts`, `validUntil`, `dryRun` | Executable actions plus separate facts. |
| `EXECUTION_STARTED` | `ExecutionStartedPayload{executeCommandId, actionCount}` | The execute command was accepted once; actions are being dispatched. Not sent for a plan without actions. |
| `PLAN_STALE` | `PlanStalePayload{reasonCode, message, currentStateToken}` | Refused before any dispatch. `STATE_CHANGED`, `PLAN_EXPIRED` or `FENCED`. Replaces `MANIFEST_REJECTED(STALE_PLAN)` of version 1. |
| `MANIFEST_COMPLETED` / `MANIFEST_FAILED` | + `executeCommandId`, `resultingStateToken`; results per action | Terminal outcome. |
| `PLAN_STATUS` | `PlanStatusPayload{status, executeCommandId, fresh, currentStateToken, results[]}` | Answer to `GET_PLAN_STATUS`. Status: `UNKNOWN_PLAN`, `PROPOSED`, `DISCARDED`, `EXPIRED`, `EXECUTING`, `COMPLETED`, `FAILED`. |
| `CONTEXT_RESULT` | `ContextResultPayload{queryId, stateToken, facts}` | Answer to `GET_CONTEXT`. |
| `TEAM_REGISTERED` | `TeamRegisteredPayload{success, message}` | Registering an existing team again succeeds. |
| `MANIFEST_REJECTED` | unchanged; new reason `DRY_RUN_PLAN` | Integrity failures (`UNKNOWN_PLAN`, `DIGEST_MISMATCH`, `MISSING_DECISION`, `AUTHORIZATION_EXPIRED`, `INVALID_COMMAND`). |

### Actions and facts
`PlannedAction` gains `operation` (`CREATE`, `UPDATE`, `DELETE`), `resourceKey` (`<environment>/<name>`; the composite
binding key for RBAC), `incarnationId` (null for a create, and null when the backend cannot prove continuity) and
`dependsOn` (action ids). `actionType` keeps the Processor vocabulary and now includes `TOPIC_UPDATE`, whose payload is
a patch: only the changed properties.

An action is a verb and a payload, nothing else. The payload is a map of strings that names the resource type
(`resourceType`: `TOPIC`, `IDENTITY_POOL` or `RBAC`) and carries what the action sets: `name`, `partitions`,
`config.<key>` for a topic; `principal`, `resource`, `role` for a binding. The field `PlannedAction.resourceType` is
deprecated (default empty) and only read when a payload written before this change names no type. A plan with an
action that names no resource type is refused (`PLAN_REJECTED`, reason `PLAN_CONTRACT_VIOLATION`, `REJECT_PLAN` with
`INVALID_PLAN`). No confirmed state before an action and no resulting state after it is sent: policies judge an action
on what its payload sets.

`PlanFacts` is evidence, not a second plan:
- `usage[metric] = {scope, before, after, executionPeak}`. `before` is confirmed usage of the whole team in the scope,
  across its repositories. `executionPeak` is `before` plus every positive allocation of the plan; removals are not
  credited until confirmed. `TOPIC_PARTITIONS` is mandatory in every plan: the per-plan partition limit is
  `executionPeak - before`, because an update says how many partitions a topic gets, not how many it had.
- `ownership{teamId, repositoryId, ownerTeamId}`, `principals[]`, `unchangedResources` (only what full-state policies need).
- `complete` and `missing[]`: when a needed fact could not be resolved the plan says so. A missing fact is never an
  empty state.

`ActionResult` gains `actionId`, `status` (`SUCCEEDED`, `FAILED`, `UNKNOWN`, `SKIPPED`), `incarnationId` (the new one
for a create) and `confirmedState` (JSON), so Governance can maintain exemptions from confirmed outcomes only.

### State token, fencing and the version 2 digest
- `stateToken` is opaque and compared for equality only. It covers everything a plan of the team depends on in the
  environment, so an apply in another repository of the same team makes earlier plans stale.
- `teamFencingToken` is the generation of the Governance team execution slot. A command with a token lower than one
  already accepted for the team is answered with `PLAN_STALE(FENCED)`.
- `Digests.planDigestV2(actions, manifestDigest, stateToken)` (`canonicalizationVersion = 2`) covers, per action, the
  id, operation, resource type and key, incarnation, action type, exact payload and sorted dependencies, plus the
  manifest digest and the state token. Plan id and timestamps are excluded.

### Idempotency
A version 2 command is de-duplicated by `commandId`: delivered again, it gets the events it got the first time (same
`eventId`s) and nothing is dispatched to the Processor a second time.
