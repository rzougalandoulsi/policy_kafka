# OPA contract changelog

The JSON schemas in this directory are the contract between Governance (`OpaInputAssembler`, `OpaDocuments`) and the
policy bundles (`data.governance.core.evaluation`). Additive changes (new optional fields, new quota keys) bump the minor;
renamed or removed fields bump the major. A major bump ships Governance first (it must accept both majors through
`governance.opa.supported-contract-majors`), then the domain bundles, then core. Governance keeps its own pinned copy
(`contracts/opa/` in policy_kafka, packaged in the contracts jar); `scripts/check-contract-sync.sh` keeps both copies
equal while the two code bases share one repository.

## 4.0 (2026-12-03)
Breaking: an action is a verb and a payload, with no state of its resource. Schemas moved to `v4/`.
- `facts.actionFacts` (`before` and `after` per action) is removed and no longer required at the plan stage.
- `plan.actions[].resource.type` is removed; `plan.actions[].payload.resourceType` is required. Payload values are
  strings (`partitions: "12"`, `config.retention.ms: "259200000"`); an update payload is a patch.
- Rules read what an action sets from its payload (`h.rtype`, `h.prop`); an update is judged on the properties it sets.
  An action without `payload.resourceType` is missing context (`resourceType:<actionId>`).
- `MAX_PARTITIONS_PER_PLAN` reads `facts.usage.TOPIC_PARTITIONS` (`executionPeak - before`); that usage fact is
  needed in every plan and its absence is missing context (`usage:TOPIC_PARTITIONS`).
- Legacy exemptions compare the proposed value with `toleratedCondition` only; findings no longer carry
  `details.confirmed`. `REMEDIATED` is proposed only when the update sets the exempted property.
- The detection and decision documents are unchanged apart from `contractVersion: 4`.

## 3.0, exemption updates (2026-12-03)
No schema change (`REMEDIATED` and `RETIRED` were already allowed transitions). The final result now proposes them:
`REMEDIATED` for an exemption rule whose constraint an update no longer violates, `RETIRED` for the rules of a deleted
resource. `input.resourceExemptions` may contain rules that no finding names (the rules of resources the plan touches).

## 3.0, parameters (2026-12-03)
No schema change. `configuration.parameters.approvals.defaults` is read by the `changes` bundle as the base of every
approval requirement (`eligibleGroups`, `quorum`, `requesterMayApprove`, `expiresAfterSeconds`);
`approvals.requirements[policyId]` still overrides it per policy. Governance now sends `approvalEvidence` in the final
input (it was always empty before) for the approved cases of the same request, stage and target.

## 3.0 (2026-12-02)
Breaking. The six bundles and Governance moved together; the 2.0 schemas (`input.schema.json`, `output.schema.json`) and
the single document `data.governance.core.decision` are gone. Schemas live under `v3/`, with the worked example of the
target specifications under `v3/examples/`.
- Two documents instead of one: `data.governance.core.evaluation.violations` (`v3/detection.schema.json`) returns the raw
  findings, `data.governance.core.evaluation.decision` (`v3/decision.schema.json`) returns the outcome once the selected
  grants and approval evidence are in the input. Both calls carry the same base context.
- Input (`v3/input.schema.json`): `evaluation{id, stage, phase, time, expectedPolicyRelease}` with stage `MANIFEST`
  (was `REQUEST`) or `ACTION_PLAN`; `request.mode` (`APPLY` | `DRY_RUN`); `configuration` holds the team revision and
  status, prefixes, quota limits, the policy parameters and the shadow switches; `facts` holds what the Orchestrator
  reported (`actionFacts` by action id with `before` and effective `after`, ownership, principals, `stateToken`), the
  usage of every limited metric (`usage{before, after, executionPeak}`) and `resourceOwners`; `plan.actions[]` with
  `operation`, `resource{type, key, name, incarnationId}`, `payload`, `dependsOn`; `exceptions` with explicit scope
  selectors (`ANY`, `EXACT`, `PREFIX`); `resourceExemptions` and `approvalEvidence`.
- Findings carry `findingKey`, `constraintKey`, `policySemanticsVersion`, `grantKindsAccepted`, `propertyPath`,
  `actionId`. Results carry `evaluationComplete`, `evaluatedPolicyGroups`, `missingContext`, `deferredChecks`.
- The decision schema refuses `ALLOW` together with a blocking finding, an open approval requirement or missing context.
- Domain bundles export `violations`, `approval_requirements`, `deferred_checks`, `missing_context`, `catalog` and
  `contract_version` (was `violations`, `approvals`, `catalog`, `contract_version`).
- Catalogue (`catalog.schema.json`): `semanticsVersion`, `constraintKey`, `acceptedGrantKinds`,
  `legacyComparisonStrategy`, `evaluationScope`; stages are `MANIFEST` and `ACTION_PLAN`; new section `teams`.
- New policy `TEAM_NOT_ACTIVE` (core). Topic naming, partition and retention rules also run at `ACTION_PLAN` on the
  effective state of created and updated topics. A missing policy parameter or fact is reported as missing context.
- `configuration.teamRevision` may be 0 (a team without a stored profile); `facts.resourceOwners` added.

## 2.0 (2026-11-01)
- Input: `contractVersion`, `now`, `team{id, authorizedPrefixes, quotas, allowedRoles, environments, configurationVersion, source}`,
  `repository{id, ownedByTeam, stateVersion}`, `usage{current, reserved, delta, byRepository, asOfStateVersions, snapshotAge}`,
  `ownership{resources}`, `configuration.enforcement`, empty `schemas`, `serviceAccounts`, `connectors`, `flinkStatements` arrays.
- Output: `ready`, `bundles`, `contractVersion`, `enforcement` on every violation and approval requirement.
- New: `catalog.schema.json` (merged policy catalogue entries) and `release-manifest.schema.json` (tested set of revisions).

## 1.0
- Single bundle `governance`; `{stage, principal, team{id}, environment, manifest, actions, plan, request, configuration, exceptions}`.
