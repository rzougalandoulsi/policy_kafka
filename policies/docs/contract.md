# Contract guide: Governance and the policy bundles

The contract is the JSON that crosses the OPA Data API. Since contract 3.0 (4.0 for the present action shape) Governance queries two documents of package
`governance.core.evaluation` for every evaluation, both with `?provenance=true&strict-builtin-errors=true`:

| Call | Document | Returns |
|---|---|---|
| `POST /v1/data/governance/core/evaluation/violations` | detection | the raw findings, the approval requirements and what the evaluation could not cover |
| `POST /v1/data/governance/core/evaluation/decision` | final | the outcome, after the same rules ran again with the grants and approval evidence Governance added to the input |

The second call does not trust a list of findings from the caller: it carries the same base context and re-evaluates
every rule. The contract is written down as JSON Schemas in `contracts/` and carried as a version string in every bundle.

| File | Validates | Who checks it |
|---|---|---|
| `contracts/v4/input.schema.json` | every `tests/fixtures/inputs/*.json` | Workflow A (`scripts/check-schemas.sh`); Governance's `OpaInputContractTest` validates real `OpaInputAssembler` output against its pinned copy |
| `contracts/v4/detection.schema.json` | the detection document of every fixture | Workflow A |
| `contracts/v4/decision.schema.json` | the final document of every fixture and every `expected/*.json` | Workflow A |
| `contracts/catalog.schema.json` | the merged catalogue `data.governance.core.policy_catalog` | Workflow A |
| `contracts/release-manifest.schema.json` | candidate and promotion manifests, `dist/release.json`, the application release files | Workflows A and B, the local build |
| `contracts/CHANGELOG.md` | the history of the contract | reviewers |

## Versions

- `contract_version := "MAJOR.MINOR"` is declared by `core` and by every domain bundle. Core is `ready` only when every
  required bundle declares the same **major** as core (`tests/core_test.rego`); minors may differ. The two result
  documents carry the major as the integer `contractVersion`.
- Governance emits `input.contractVersion` 4 and accepts the result majors listed in
  `governance.opa.supported-contract-majors` (4). A result with another major is an `ERROR` (fail closed).
- **Minor bump (additive)**: a new optional input field, a new quota metric, a new optional output field. Governance may
  start emitting the field before any bundle reads it; bundles read it with `object.get` and a default. Update the
  schema, the fixtures that should exercise the field and the changelog; bump the minor in every bundle in the same pull
  request (they share one `lib.rego`).
- **Major bump (breaking)**: a renamed or removed field, a changed meaning. All six bundles move in one release; a
  release never mixes majors, core refuses the set. The 2.0 to 3.0 move changes the queried documents themselves, so
  Governance and the bundles switch together (`docs/runbook.md` in policy_kafka, "Contract major bump").

## Input (4.0) in one screen

Where Governance takes each of these fields from (which table and column), and where it stores the output, is in
policy_kafka's `docs/opa-payloads-and-tables.md`.

```
contractVersion: 4
evaluation    {id, stage (MANIFEST | ACTION_PLAN), phase (DETECT | FINAL), time (RFC 3339, set by Governance), expectedPolicyRelease}
request       {id, mode (APPLY | DRY_RUN), kind, teamId, repositoryId, environmentId, manifestDigest}
principal     {issuer, subject, authorizedTeamIds[], roles[]}
configuration {teamRevision, teamStatus, authorizedPrefixes[] {prefix, resourceType, scopeKey},
               quotas {METRIC: {scope, limit, definitionRevision, overrideId?, overrideRevision?, overrideExpiresAt?}},
               parameters {naming, rbac, limits, destructive, approvals, team{allowedRoles, environments}},
               enforcement {policyId: enforce | shadow}}
facts         {complete, missing[], stateToken, ownership {teamId, repositoryId, ownerTeamId},
               unchangedResources{}, principals[],
               usage {METRIC: {scope, before, after, executionPeak}}, resourceOwners {"TYPE:name": repositoryId}}
plan          null at MANIFEST; {id, digest, actions[] {actionId, operation (CREATE | UPDATE | DELETE), actionType,
               resource {key, name, incarnationId}, payload {resourceType, ...what the action sets, as strings},
               dependsOn[]}} at ACTION_PLAN
manifest      {teamId, repositoryId, environment, topics[], identityPools[], rbac[], schemas[], serviceAccounts[], connectors[], flinkStatements[]}
exceptions[]          ordinary exceptions selected by Governance {id, revision, policyId, policySemanticsVersion, constraintKey,
                      subjectType (TEAM | PRINCIPAL), subject, scope {environments, repositories, resourceType,
                      resourceSelector {type: ANY | EXACT | PREFIX, value}, stages[], operations[]}, validFrom, expiresAt}
resourceExemptions[]  legacy exemptions of the resources detection reported {id, revision, teamId, resourceType, resourceKey,
                      incarnationId, policyId, policySemanticsVersion, constraintKey, propertyPath, comparisonStrategy,
                      toleratedCondition, status, validFrom?, expiresAt?}
approvalEvidence[]    {approvalCaseId, requirementId, requirementVersion, target, approvers[], completedAt, expiresAt}
```

Everything privileged comes from Governance's own sources (the JWT, the team profile, prefixes and quota tables, the
Orchestrator's correlated response, the exception and exemption tables, the approval records); bundles never fetch
anything and a client manifest can supply none of it. An action is a verb and a payload: the payload names the resource
type and carries what the action sets (`partitions`, `config.retention.ms`, `role`, ...), as strings. No confirmed
state before the action and no resulting state after it is part of the input, so an update, whose payload is a patch,
is judged on the properties it sets and on nothing else. The partitions a plan adds are read from
`facts.usage.TOPIC_PARTITIONS` (`executionPeak - before`), which every plan must carry. A missing fact, or an action
whose payload names no resource type, is never read as "nothing to check": core reports it in `missingContext`.

## Output in one screen

```
detection (violations)
  contractVersion: 4, evaluationComplete, evaluatedPolicyGroups[], missingContext[], deferredChecks[] {policyId, reason}
  findings[] {findingKey, policyId, policySemanticsVersion, constraintKey, effect (DENY | REQUIRE_APPROVAL | WARN),
              grantKindsAccepted[], subjectKind, subjectKey, resourceType, resourceKey, incarnationId, propertyPath,
              operation, actionId, enforcement (enforce | shadow), messageCode, message, details{}}
  approvalRequirements[] {requirementId, requirementVersion, eligibleGroups[], quorum, requesterMayApprove,
              expiresAfterSeconds, target {kind, manifestDigest, planDigest}, findingKeys[], message}

final (decision)
  contractVersion, evaluationComplete, evaluatedPolicyGroups[], missingContext[], deferredChecks[]
  outcome: ALLOW | DENY | REQUIRE_APPROVAL
  blockingFindings[]        denials no grant lifted
  exemptedFindings[]        {findingKey, grantKind (PRINCIPAL_EXCEPTION | RESOURCE_LEGACY), grantId, grantRevision}
  approvalRequirements[]    requirements still to be satisfied
  satisfiedRequirements[]   {requirementId, approvalCaseId}
  warnings[], shadowFindings[]
  proposedExemptionUpdates[]  a bound an exempted update improves; applied only after the backend confirms the value
```

OPA decides. Governance checks that the two results are coherent (`DecisionAggregator`): every detected finding is
blocking, exempted, pending or satisfied approval, warning, shadow or (at `MANIFEST` only) deferred; an exemption names
a grant Governance supplied and a kind the finding accepts; the outcome matches the lists; both passes ran on the same
bundle revisions, the ones of the active release. Anything else is recorded as `ERROR` and authorizes nothing.
`ERROR` is Governance's own outcome: OPA reports an incomplete evaluation as `evaluationComplete: false` with outcome
`DENY`, and the decision schema refuses `ALLOW` together with a blocking finding, an open requirement or missing context.

## Findings, grants and stages

- `findingKey` is `policyId:constraintKey:stage:resourceType:resourceKey:incarnationId:propertyPath:operation:actionId`
  with `-` for an absent part. Exemptions are matched on the resource incarnation and the constraint, never on the
  action id, which only lives for one plan attempt.
- A policy lists the grant kinds it accepts in the catalogue (`acceptedGrantKinds`); the rule narrows them per
  operation. A `CREATE` never accepts `RESOURCE_LEGACY`. A finding with no accepted kind is a hard denial.
- A legacy exemption applies only at `ACTION_PLAN`, to the same incarnation, with the strategy the rule declares
  (`details.legacyStrategy`) and the normalised value it supplies (`details.proposed`): `PRESERVE_EXACT` keeps the
  tolerated value, `MAXIMUM_BOUND` requires `proposed <= tolerated`, `MINIMUM_BOUND` the mirror, `PERMISSION_SUBSET`
  no element outside the tolerated set. The tolerated value is the bound; Governance tightens it each time a
  confirmed execution improves it. An update that does not set the exempted property raises no finding on it and
  proposes no remediation.
- While the manifest is admitted there is no incarnation yet. A denial that an active exemption names is
  then deferred to the plan stage (`deferredChecks`) instead of refusing a possibly grandfathered resource.
- Who may approve, how many and for how long is a policy parameter: `approvals.requirements[policyId]` over
  `approvals.defaults` (`eligibleGroups`, `quorum`, `requesterMayApprove`, `expiresAfterSeconds`), with conservative
  values when neither says. Governance fills `approvals.defaults` from its approval configuration when the policy
  configuration does not set it.
- `proposedExemptionUpdates` lists what an allowed plan would change about the exemptions of the resources it touches:
  `TIGHTEN` (an improved bound, with the value to confirm), `REMEDIATED` (the plan updates the resource and no rule,
  enforced or in shadow, reports the exempted constraint on it any more, while the policy is still in the catalogue)
  and `RETIRED` (the plan deletes the resource). Governance applies one only after the backend confirms the named
  action on the same incarnation. Governance therefore sends, at the plan stage, every active rule of the resource
  lifetimes the plan updates or deletes, in addition to the rules a finding names.
- An ordinary exception never lifts an approval requirement. A requirement is satisfied only by evidence for the same
  requirement, version and exact target, with a quorum of distinct eligible approvers, the requester excluded unless
  the requirement says otherwise.

## Keeping the two copies equal

While the policies live inside policy_kafka, Governance's pinned copy under `contracts/opa/` and this directory must be
identical: `scripts/check-contract-sync.sh` (Workflow A) fails otherwise. After the extraction
(`docs/extraction-checklist.md`) the schemas are published as a versioned artifact (`opa-contracts/<version>/`, an
Artifactory input still to be confirmed) and Governance pins the version in `pom.xml`; the sync check then becomes a
no-op because the sibling directory no longer exists.

## Checklist for a contract change

1. Edit the schema(s) and `CHANGELOG.md` (version, date, what changed, additive or breaking).
2. Bump `contract_version` in all six bundles (`grep -rn 'contract_version :=' bundles/`).
3. Adapt `tests/fixtures_test.rego` helpers, the fixtures (`scripts/eval-fixtures.sh --update`, review) and the tests.
4. Governance: `OpaInputAssembler`, `OpaDocuments`, `OpaInputContractTest`, `supported-contract-majors` for a major;
   copy the schemas to `contracts/opa/` while the repositories are one.
5. `scripts/validate.sh` green; for a major, follow the runbook order across environments.
