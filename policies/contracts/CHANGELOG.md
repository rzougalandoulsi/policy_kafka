# OPA contract changelog

The JSON schemas in this directory are the contract between Governance (`OpaInputAssembler`, decision parsing) and the
policy bundles (`data.governance.core.decision`). Additive changes (new optional fields, new quota keys) bump the minor;
renamed or removed fields bump the major. A major bump ships Governance first (it must accept both majors through
`governance.opa.supported-contract-majors`), then the domain bundles, then core. Governance keeps its own pinned copy
(`contracts/opa/` in policy_kafka, packaged in the contracts jar); `scripts/check-contract-sync.sh` keeps both copies
equal while the two code bases share one repository.

## 3.0 (2026-12-02, schemas published; bundles and Governance still run 2.0)
Schemas under `v3/`, with the worked example of the target specifications under `v3/examples/`. Nothing evaluates
against them yet: the six bundles move to 3.0 together in one release (ADR 0007, ADR 0012), after Governance speaks it.
- Two documents instead of one: `data.governance.core.evaluation.violations` (`v3/detection.schema.json`) returns the raw
  findings, `data.governance.core.evaluation.decision` (`v3/decision.schema.json`) returns the outcome once the selected
  grants and approval evidence are in the input. Both calls carry the same base context.
- Input (`v3/input.schema.json`): `evaluation{id, stage, phase, time, expectedPolicyRelease}` with stage `MANIFEST`
  (was `REQUEST`) or `ACTION_PLAN`; `request.mode` (`APPLY` | `DRY_RUN`); `configuration` holds the team revision,
  prefixes and quota limits; `facts` holds what the Orchestrator reported (`actionFacts` by action id with `before` and
  effective `after`, `usage{before, after, executionPeak}`, ownership, principals, `stateToken`); `plan.actions[]` with
  `operation`, `resource{type, key, incarnationId}`, `payload`, `dependsOn`; `resourceExemptions` and `approvalEvidence`.
- Findings carry `findingKey`, `constraintKey`, `policySemanticsVersion`, `grantKindsAccepted`, `propertyPath`,
  `actionId`. Results carry `evaluationComplete`, `evaluatedPolicyGroups`, `missingContext`, `deferredChecks`.
- The decision schema refuses `ALLOW` together with a blocking finding, an open approval requirement or missing context.

## 2.0 (2026-11-01)
- Input: `contractVersion`, `now`, `team{id, authorizedPrefixes, quotas, allowedRoles, environments, configurationVersion, source}`,
  `repository{id, ownedByTeam, stateVersion}`, `usage{current, reserved, delta, byRepository, asOfStateVersions, snapshotAge}`,
  `ownership{resources}`, `configuration.enforcement`, empty `schemas`, `serviceAccounts`, `connectors`, `flinkStatements` arrays.
- Output: `ready`, `bundles`, `contractVersion`, `enforcement` on every violation and approval requirement.
- New: `catalog.schema.json` (merged policy catalogue entries) and `release-manifest.schema.json` (tested set of revisions).

## 1.0
- Single bundle `governance`; `{stage, principal, team{id}, environment, manifest, actions, plan, request, configuration, exceptions}`.
