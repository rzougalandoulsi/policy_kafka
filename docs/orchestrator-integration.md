# Orchestrator integration requirements

The Orchestrator is **not implemented in this repository**. Its source (the `ssengine` prototype) was analysed
(`repository-analysis.md`) and the Governance side was built against the documented Avro contract
(`kafka-contract.md`). A private local stand-in (`orchestrator-simulator/`, kept out of this
repository) behaves exactly as described below so the platform can be exercised end to end; it is not production code.

## What the real Orchestrator must add

1. **Consume `requests.manifest`** (`ManifestCommand`, key `teamId`) instead of ingesting `<team>.repo.manifest` directly.
   Direct ingestion is the governance bypass and must be disabled (or converted into SUBMIT commands that still
   require a Governance decision; Governance rejects plans for unknown requests).
2. **SUBMIT_MANIFEST** → technical validation, hydrate confirmed state, diff, build an **immutable plan**
   (`planId`, `actions[PlannedAction]`, `planDigest = Digests.planDigest(actions, manifestDigest, stateVersion)`),
   persist it keyed by `requestId`, publish `PLAN_PROPOSED` (`response.manifest`, key `teamId`) with `stateVersion`.
   A duplicate `SUBMIT_MANIFEST` for a known `requestId` re-publishes the same plan; it never re-plans.
3. **AUTHORIZE_PLAN** → release the plan to the Processor **only if all of**: a pending plan exists for `requestId`,
   `planId` and `planDigest` match, `decisionId` is present, `authorizationExpiresAt` is in the future, and the plan's
   `stateVersion` equals the current confirmed `stateVersion`. Mark the plan released **before** forwarding so a
   replayed command is a no-op. Otherwise publish `MANIFEST_REJECTED` with reason
   `UNKNOWN_PLAN | DIGEST_MISMATCH | MISSING_DECISION | AUTHORIZATION_EXPIRED | STALE_PLAN`.
   An empty plan completes immediately with `MANIFEST_COMPLETED`.
4. **REJECT_PLAN** → drop the pending plan; a later authorization is `UNKNOWN_PLAN`.
5. **Release** = existing `Action` records to `teams.changes` (header `intendedFor=processor`) plus the `EndOfBatch`
   marker carrying `correlationId = planId`, `requestId`, `planId`, `teamId`, `repoId`, `environment`.
6. **Reconcile** Processor statuses per `correlationId` (de-duplicate per resource so an at-least-once Processor cannot
   complete a batch early), apply successes (creates add, deletes/revokes remove; the stored plan tells which),
   **increment `RepoConfirmed.stateVersion`**, then publish `MANIFEST_COMPLETED` (all succeeded) or
   `MANIFEST_FAILED(PARTIAL_FAILURE)` with per-action results and the new `stateVersion`.
7. **Scope confirmed state per environment** (`teamId|repoId|environment`). Manifests now carry `environment`; a
   production manifest must not be diffed against development state. Legacy records without environment keep the
   `teamId|repoId` key.

## Schema changes already provided in `contracts/` (all additive, defaulted, backward compatible)
- `RepoDesired`: `environment`, `topics[TopicSpec]`, `identityPools[PoolSpec]`, `rbacs[RbacSpec]` (the prototype's differ already required these).
- `RepoConfirmed`: `stateVersion`, `environment`.
- `EndOfBatch`: `teamId`, `repoId`, `requestId`, `planId`, `environment`.
- `BatchState`: `requestId`, `planId`, `environment`.
- `Action`, `ProcStatus` unchanged ⇒ the Processor is untouched.

## Kafka Streams guidance (if the handshake is implemented in the existing topology)
- Re-key commands to `teamId|repoId|environment` through one explicit repartition and process them in the subtopology
  that owns the confirmed-state store and a `pending-plans` store, so SUBMIT and AUTHORIZE for a request land on the
  same task. Using `teamId` as the key does **not** by itself make stores accessible across subtopologies.
- `requests.manifest` and `teams.repo.manifest` must have the same partition count (assert at startup).
- Use `RecordNameStrategy` and configure the serdes with the Schema Registry URL; `teams.changes` carries two record types.
- Exactly-once v2 keeps "mark released" and "forward actions" atomic.

## Prototype defects to fix on the way
`RepoDesired` lacked the fields `ManifestDiffer` used (did not compile); `SpecificAvroSerde` never received the registry
URL; END_OF_BATCH was read with the `Action` serde; the diff ran twice per message; `BatchState.teamId/repoId` were
never populated; the `<team>.status` feedback stream was never written.

## ACLs for the real Orchestrator principal
Read `requests.manifest`, `request.status`, `teams`; write `response.manifest`, `teams.changes`, `teams.repo.manifest`
(read+write), `<team>.status`; all operations on its Streams-internal topics, group and transactional ids (prefixed with
the application id); `Describe` on the cluster. `deploy/kafka/acls.sh` grants the stand-in a smaller subset.

## Requirements added by contract version 2 (target architecture)

The orchestrator simulator implements all of the following (`OrchestratorLogic`, tests in `OrchestratorLogicV2Test`);
the real Orchestrator needs the same behaviour before Governance can use resource exemptions, team-wide quotas from
facts and recovery. Field-level detail is in `docs/kafka-contract.md`, section "Contract version 2".

1. **Plan with facts.** `PLAN_PROPOSED` carries the executable actions and, separately, the facts: team-wide usage
   with the conservative execution peak (`TOPIC_PARTITIONS` always), ownership, referenced principals. When a fact
   cannot be resolved, say so (`complete = false`, `missing`); never substitute an empty state.
2. **Actions.** An action is a verb (`CREATE`, `UPDATE`, `DELETE`) and a payload. The payload names the resource type
   (`resourceType`) and carries what the action sets; an update payload is a patch. No confirmed state before the
   action and no resulting state after it is sent, and policies judge an update on the properties it sets.
3. **Resource incarnation.** Every existing resource has an identifier that changes when the resource is removed and
   created again under the same name. A create reports the new incarnation in its result. Without it Governance never
   applies a legacy exemption. In the simulator the incarnation is a random id assigned on confirmed creation.
4. **State token.** One opaque token per plan covering the team aggregate, the repository, ownership and referenced
   principals. The simulator derives it from a generation counter per team and environment.
5. **Checks before dispatch**, in this order: plan exists; payload present; decision id present; plan id and digest
   equal the stored plan; not a dry-run plan; authorization not expired; fencing token not lower than the highest
   accepted for the team; plan still valid; expected and current state token equal the plan's. The last three answer
   `PLAN_STALE` and nothing reaches the Processor.
6. **Acceptance exactly once.** `EXECUTION_STARTED` is published when the execute command is accepted. The same
   `commandId` delivered again returns the earlier outcome.
7. **Exact dispatch.** The stored actions go to the Processor unchanged, dependencies before dependents. A plan
   without actions completes without dispatch.
8. **Results per action** with `actionId`, status, incarnation and confirmed state; the terminal event carries the
   resulting state token.
9. **`GET_PLAN_STATUS`** by plan id, answerable after the plan left the pending set (status, accepted execute command,
   freshness, results).
10. **`GET_CONTEXT`** for usage, ownership and resource facts without planning.
11. **`REGISTER_TEAM`**, idempotent, carrying identity and general metadata only.
12. **Dry run.** A plan requested with `dryRun` is reported and can never be executed.

Not modelled by the simulator, to settle with the real backend: where a registered team is stored (the `teams` topic
has no Avro record in this repository), action results with status `UNKNOWN` or `SKIPPED`, stopping dependents when a
dependency fails, and plan lookup across Kafka Streams subtopologies.
