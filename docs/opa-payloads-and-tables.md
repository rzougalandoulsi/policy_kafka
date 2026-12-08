# OPA payloads and the Governance tables

Which table does each field sent to OPA come from, and where does each field of the answer go?

This page follows the code, not the target specification. Paths without a prefix are under
`governance/src/main/java/com/itland/governance/`. The payload shapes are the contract 4 schemas in
`policies/contracts/v4/`. The tables themselves are specified in `docs/libre-service-governance-data-model.md`; the
rules that read the input are explained in `policies/docs/rules-reference.md`.

## Contents

1. [The picture](#1-the-picture)
2. [Where the input comes from](#2-where-the-input-comes-from)
3. [What differs between the two passes](#3-what-differs-between-the-two-passes)
4. [Where the output goes](#4-where-the-output-goes)
5. [What the outcome triggers](#5-what-the-outcome-triggers)
6. [Reverse index: from a table to the payloads](#6-reverse-index-from-a-table-to-the-payloads)
7. [One evaluation followed end to end](#7-one-evaluation-followed-end-to-end)
8. [Tables OPA never sees](#8-tables-opa-never-sees)
9. [Things that may surprise you](#9-things-that-may-surprise-you)

## 1. The picture

One evaluation is two calls to OPA with almost the same input, and one transaction that stores everything.

```
 READ (before the first call)             OPA                          WRITE (one transaction)
 ----------------------------             ---                          -----------------------
 governance_request      ─┐
 proposed_plan            │  base input   POST .../violations
 team_governance_config   ├─────────────▶ (phase DETECT)  ──┐
 team_authorized_prefix   │                                 │ findings
 quota_definition         │                                 ▼
 team_quota_override      │         policy_exception ───── select the grants
 policy_configuration     │         resource_exemption      the findings could use
 approval_configuration   │         resource_exemption_rule │
 approval_case ──▶        │                                 ▼
   request_artifact      ─┘  final input  POST .../decision                governance_decision
   (approval evidence)      ────────────▶ (phase FINAL)   ───────────────▶ policy_evaluation
                                                                           policy_finding
                                                                           shadow_finding
                                                                           request_artifact (4 rows)
```

- The code that builds the input is `application/evaluation/OpaInputAssembler.java` (`base()` line 47, `finalInput()`
  line 85).
- The code that reads the tables, calls OPA twice and builds the decision is
  `application/evaluation/PolicyEvaluationService.java` (`evaluate()` line 129, `run()` line 163, `conclude()`
  line 265).
- The code that stores the result is `infrastructure/persistence/DecisionRepository.java` (`insert()`), which also
  calls `PolicyEvaluationRepository.insertFor()` and `ShadowFindingRepository.insertFor()`.

An evaluation runs at two stages. The stage decides which parts of the input are filled:

| Stage | When | `input.manifest` | `input.plan` and `input.facts` |
|---|---|---|---|
| `MANIFEST` | the manifest is submitted | filled | no plan; facts are empty and marked complete |
| `ACTION_PLAN` | the Orchestrator has proposed a plan | filled (same manifest) | filled from the stored plan |

## 2. Where the input comes from

The input has four kinds of source. Only the first is "a Governance table that an administrator maintains".

| Kind of source | Input blocks |
|---|---|
| A. Configuration tables of Governance | `configuration`, `exceptions`, `resourceExemptions`, `approvalEvidence` |
| B. The request, stored as submitted | `request`, `manifest`, part of `principal` |
| C. The Orchestrator's plan, stored as received | `plan`, `facts` |
| D. Runtime values (clock, generated id, JWT, application settings, release source) | `evaluation`, `contractVersion`, part of `principal` |

Nothing privileged is copied from the body of the client request: the team's limits, prefixes, grants and facts
always come from sources A, C and D.

### 2.1 `contractVersion` and `evaluation`

| Input path | Source | Notes |
|---|---|---|
| `contractVersion` | constant `4` in `OpaInputAssembler.CONTRACT_VERSION` | not stored in a table |
| `evaluation.id` | generated: `"dec-" + UUID` | becomes `governance_decision.id` and `policy_evaluation.id` (same value) |
| `evaluation.stage` | the stage being evaluated | `MANIFEST` or `ACTION_PLAN` |
| `evaluation.phase` | `DETECT` in the first call, `FINAL` in the second | |
| `evaluation.time` | the clock, read once per attempt | stored in `policy_evaluation.evaluation_time`; both passes and every time-based rule see the same instant |
| `evaluation.expectedPolicyRelease` | the active policy release id | local mode: computed from the `ACTIVE` rows of `policy_bundle_version` (`LocalPolicyReleaseSource`); release mode: read from the mounted release manifest file (`FilePolicyReleaseSource`). The literal `unverified` when revision verification is off and no release is defined |

### 2.2 `request`

One row of `governance_request` (`ManifestRequestRepository`).

| Input path | Table.column |
|---|---|
| `request.id` | `governance_request.id` |
| `request.mode` | `governance_request.mode` (`APPLY` or `DRY_RUN`) |
| `request.kind` | constant `MANIFEST_SUBMISSION` |
| `request.teamId` | `governance_request.team_id` |
| `request.repositoryId` | `governance_request.repository_id` |
| `request.environmentId` | `governance_request.environment` |
| `request.manifestDigest` | `governance_request.manifest_digest` |

### 2.3 `principal`

| Input path | Source | Notes |
|---|---|---|
| `principal.issuer` | application setting `governance.security.issuer-uri` | `governance` when unset |
| `principal.subject` | `governance_request.principal_id` | the caller who submitted, taken from the JWT at submission |
| `principal.authorizedTeamIds` | `[governance_request.team_id]` | always the single team of the request |
| `principal.roles` | the caller's JWT roles at the `MANIFEST` stage | **empty at the `ACTION_PLAN` stage**: the plan arrives as a Kafka event and there is no caller (`ManifestEventHandler.evaluatePlan`) |

### 2.4 `configuration`

This is the block that links most directly to the administration tables.

| Input path | Table.column | How it is read |
|---|---|---|
| `configuration.teamRevision` | `team_governance_config.revision` | `0` when the team has no row (defaults are used) |
| `configuration.teamStatus` | `team_governance_config.status` | `ACTIVE` when the team has no row |
| `configuration.authorizedPrefixes[].prefix` | `team_authorized_prefix.prefix` | rows with `status = 'ACTIVE'` for the team |
| `configuration.authorizedPrefixes[].resourceType` | constant `TOPIC` | see section 9 |
| `configuration.authorizedPrefixes[].scopeKey` | constant `GLOBAL` | see section 9 |
| `configuration.quotas.<METRIC>.limit` | `team_quota_override.limit_value`, else `quota_definition.default_limit` | the limit that applies in the environment of the request; order below |
| `configuration.quotas.<METRIC>.scope` | computed: `ENV:<environment>` | |
| `configuration.quotas.<METRIC>.definitionRevision` | `quota_definition.revision` or `team_quota_override.revision` | the revision of whichever row supplied the limit, at least 1 |
| `configuration.quotas.<METRIC>.overrideId` | `team_quota_override.id` | only when an override supplied the limit |
| `configuration.quotas.<METRIC>.overrideRevision` | `team_quota_override.revision` | same |
| `configuration.quotas.<METRIC>.overrideExpiresAt` | `team_quota_override.expires_at` | same |
| `configuration.parameters.*` | `policy_configuration.content` | the single row with `status = 'ACTIVE'`; the JSON document is passed as is, minus its `enforcement` section |
| `configuration.parameters.team.allowedRoles` | `team_governance_config.policy_parameters -> 'allowedRoles'` | the team's own parameters are placed under `team` |
| `configuration.parameters.team.environments` | `team_governance_config.policy_parameters -> 'environments'` | |
| `configuration.parameters.approvals.defaults` | `approval_configuration.content` (row with `status = 'ACTIVE'`) | only when the policy configuration has an `approvals` section without its own `defaults`; mapping below |
| `configuration.enforcement.<POLICY_ID>` | `policy_configuration.content -> 'enforcement'` | `enforce` or `shadow` per policy; empty object when absent |

**Which limit wins** (`TeamGovernanceService.effectiveLimits`, line 103). For each metric, the first that exists:

1. an active override of the team for this environment (`team_quota_override`, `scope_key = ENV:<environment>`);
2. an active override of the team for every environment (`scope_key = EACH_ENVIRONMENT`);
3. the enabled global definition for this environment (`quota_definition`);
4. the enabled global definition for every environment.

A team override always wins over a global definition, whatever their scopes.

An override counts only while `status = 'ACTIVE'` and the evaluation time is inside `valid_from` .. `expires_at`.

**Approval defaults** (`PolicyEvaluationService.withApprovalDefaults`, line 375):

| `parameters.approvals.defaults` | From the active approval configuration |
|---|---|
| `eligibleGroups` | approver roles |
| `quorum` | required approvals |
| `requesterMayApprove` | the opposite of "separation of duties" |
| `expiresAfterSeconds` | time to live in hours × 3600 |

**Which rules read this block:**

| Field | Rules |
|---|---|
| `teamStatus` | `TEAM_NOT_ACTIVE` |
| `authorizedPrefixes` | `AUTHORIZED_PREFIX_REQUIRED` |
| `quotas` | `TEAM_QUOTA_EXCEEDED` |
| `parameters.naming.*` | `TOPIC_NAME_PATTERN`, `AUTHORIZED_PREFIX_REQUIRED`, `ENV_NAME_RESTRICTION` |
| `parameters.rbac.*`, `parameters.team.allowedRoles` | `RBAC_ROLE_ALLOWED`, `RBAC_ENV_RESTRICTED`, `RBAC_TEAM_ROLE_ALLOWED` |
| `parameters.limits.*` | `MAX_TOPICS_PER_MANIFEST`, `MAX_PARTITIONS_PER_TOPIC`, `MAX_PARTITIONS_PER_PLAN`, `TOPIC_RETENTION_LIMIT` |
| `parameters.destructive.*`, `parameters.approvals.*` | the destructive-change and approval rules of the `changes` bundle |
| `enforcement` | every rule, through `lib.enforcement` (see `policies/docs/lib-reference.md`) |

### 2.5 `manifest`

The manifest as the caller submitted it: `governance_request.manifest` (a JSON column), parsed and written back field
for field (`OpaInputAssembler.manifest`, line 241).

| Input path | Source |
|---|---|
| `manifest.teamId`, `.repositoryId`, `.environment` | the same fields inside `governance_request.manifest` |
| `manifest.topics[]` (`name`, `partitions`, `retentionMs`, `config`) | `governance_request.manifest -> resources -> topics` |
| `manifest.rbac[]` (`principal`, `role`, `resource`) | `... -> resources -> rbac` |
| `manifest.identityPools[]` (`name`, `principals`, `rbac`) | `... -> resources -> identityPools` |
| `manifest.schemas`, `.serviceAccounts`, `.connectors`, `.flinkStatements` | always empty lists: the contracts do not carry these types yet |

### 2.6 `plan`

One row of `proposed_plan`, written when the `PLAN_PROPOSED` event of the Orchestrator arrives
(`ProposedPlanRepository`). At the `MANIFEST` stage `input.plan` is `null`.

| Input path | Table.column |
|---|---|
| `plan.id` | `proposed_plan.plan_id` |
| `plan.digest` | `proposed_plan.plan_digest` |
| `plan.actions[]` | `proposed_plan.actions` (JSON array), one entry per action |
| `plan.actions[].actionId`, `.actionType`, `.dependsOn` | same fields of the stored action |
| `plan.actions[].operation` | the stored operation (`CREATE`, `UPDATE`, `DELETE`) |
| `plan.actions[].resource.key` | the stored resource key; when the action has none, `<environment>/<resource name>` |
| `plan.actions[].resource.name`, `.incarnationId` | same fields of the stored action |
| `plan.actions[].payload` | the stored payload; `resourceType` is added to it when an older record kept it beside the payload |

`request_plan` holds one row per plan attempt (its status, its validity, a pointer to the plan artifact). It is not
read to build the input.

### 2.7 `facts`

Facts are what the Orchestrator reported with the plan. Governance keeps no copy of the cluster state and adds no
fact of its own: it stores them in `proposed_plan.facts` and hands them to OPA unchanged
(`OpaInputAssembler.facts`, line 173).

| Input path | Table.column | Rules that read it |
|---|---|---|
| `facts.complete`, `facts.missing` | `proposed_plan.facts -> 'complete'`, `'missing'` | the completeness check of `core` (an incomplete set of facts gives `DENY`) |
| `facts.stateToken.stateVersion` | `proposed_plan.state_version` | |
| `facts.stateToken.opaque` | `proposed_plan.state_token` | |
| `facts.ownership` | `proposed_plan.facts -> 'ownership'` | `REPOSITORY_OWNED_BY_OTHER_TEAM` |
| `facts.resourceOwners` | `proposed_plan.facts -> 'resourceOwners'` | `RESOURCE_OWNED_BY_OTHER_REPOSITORY` |
| `facts.usage.<METRIC>` (`before`, `after`, `executionPeak`) | `proposed_plan.facts -> 'usage'` | `TEAM_QUOTA_EXCEEDED`, `MAX_PARTITIONS_PER_PLAN` |
| `facts.principals` | `proposed_plan.facts -> 'principals'` | |
| `facts.unchangedResources` | `proposed_plan.facts -> 'unchangedResources'` | |

Two special cases:

- **`MANIFEST` stage:** there is no plan, so `facts` is `{complete: true, missing: [], usage: {}, resourceOwners: {}}`.
  The rules that need facts wait for the plan stage.
- **Plan stored without facts:** `facts.complete` is `false` and `facts.missing` is `["facts"]`. The evaluation is
  incomplete and the outcome cannot be `ALLOW`.

So a quota check compares a number from a Governance table with a number from the Orchestrator:

```
configuration.quotas.TOPIC_PARTITIONS.limit   ◀── team_quota_override / quota_definition   (Governance decides)
facts.usage.TOPIC_PARTITIONS.after            ◀── proposed_plan.facts                      (Orchestrator reports)
```

### 2.8 `exceptions`, `resourceExemptions`, `approvalEvidence`

These three lists are **empty in the detection pass** and filled only in the final pass. Section 3 explains how the
rows are chosen. This section gives the field mapping (`application/evaluation/ExceptionGrantMapper.java`).

**`exceptions[]`**: one entry per selected row of `policy_exception`.

| Input path | Table.column |
|---|---|
| `id`, `revision` | `policy_exception.id`, `.revision` |
| `type` | constant `PRINCIPAL_EXCEPTION` |
| `teamId` | `policy_exception.team_id` |
| `policyId`, `policySemanticsVersion`, `constraintKey` | `.policy_id`, `.policy_semantics_version`, `.constraint_key` |
| `subjectType` | `.subject_type` (`TEAM` or a principal) |
| `subject` | `.subject_ref` (JSON) |
| `scope` | `.scope` (JSON: stages, operations, resources the exception covers) |
| `validFrom`, `expiresAt` | `.valid_from`, `.expires_at` |

**`resourceExemptions[]`**: one entry per selected row of `resource_exemption_rule`, joined to its parent
`resource_exemption`.

| Input path | Table.column |
|---|---|
| `id`, `revision` | `resource_exemption_rule.id`, `.revision` |
| `type` | constant `RESOURCE_LEGACY` |
| `parentId`, `parentRevision` | `resource_exemption.id`, `.revision` |
| `teamId` | `resource_exemption.team_id` |
| `resourceType`, `resourceKey`, `incarnationId` | `resource_exemption.resource_type`, `.resource_key`, `.incarnation_id` |
| `policyId`, `policySemanticsVersion`, `constraintKey`, `propertyPath` | same columns of `resource_exemption_rule` |
| `comparisonStrategy` | `resource_exemption_rule.comparison_strategy` (`PRESERVE_EXACT`, `MAXIMUM_BOUND`, ...) |
| `toleratedCondition` | `resource_exemption_rule.tolerated_condition` |
| `status` | `resource_exemption_rule.status` |
| `validFrom`, `expiresAt` | `resource_exemption_rule.valid_from`, `.expires_at` |

**`approvalEvidence[]`**: read from `request_artifact.payload` of the artifact that `approval_case` points to. The
artifact is written once, when the case is approved, from the recorded votes
(`application/approvals/ApprovalEvidenceService.java`, `record()`).

| Input path | Where the value was taken from when the evidence was written |
|---|---|
| `approvalCaseId` | `approval_case.id` |
| `requirementId`, `requirementVersion`, `target` | one entry of `approval_case.requirements` (JSON) |
| `requirementsDigest` | `approval_case.requirements_digest` |
| `approvers[].subject` | `approval_action.actor_ref -> 'subject'`, else `approval_action.actor_key`, for each `APPROVE` action on that requirement |
| `approvers[].issuer` | `approval_action.actor_ref -> 'issuer'` |
| `approvers[].groups` | `approval_action.authorization_evidence -> 'groups'` |
| `approvers[].decidedAt` | `approval_action.created_at` |
| `completedAt` | the time the case was approved |
| `expiresAt` | `completedAt` + setting `governance.workflow.approval-evidence-ttl`; also in `approval_case.evidence_expires_at` |

## 3. What differs between the two passes

| | Detection pass | Final pass |
|---|---|---|
| OPA document | `governance.core.evaluation.violations` | `governance.core.evaluation.decision` |
| `evaluation.phase` | `DETECT` | `FINAL` |
| `exceptions` | `[]` | the selected rows of `policy_exception` |
| `resourceExemptions` | `[]` | the selected rows of `resource_exemption_rule` |
| `approvalEvidence` | `[]` | the evidence of the approved cases for this exact content |
| everything else | identical | identical (Governance checks it with a digest, see below) |

Between the two calls Governance selects the grants (`application/evaluation/ExemptionResolver.java`, `select()`).
A team may hold thousands of exemptions, so only those a finding could use are sent.

**Exceptions.** Take the policy ids of the `DENY` findings whose `grantKindsAccepted` contains
`PRINCIPAL_EXCEPTION`, then (`PolicyExceptionRepository.findCandidates`):

```sql
SELECT * FROM policy_exception
WHERE team_id = :team AND policy_id IN (:policies) AND status = 'ACTIVE'
  AND valid_from <= :now AND expires_at > :now
  AND (subject_type = 'TEAM' OR subject_ref ->> 'subject' = :principal)
```

**Resource exemptions.** For each `DENY` finding that accepts `RESOURCE_LEGACY` and names a resource and a property,
look up the rule with the same seven values (`ResourceExemptionRepository.findCandidates`):

| Finding field | Matched against |
|---|---|
| `resourceType`, `resourceKey` | `resource_exemption.resource_type`, `.resource_key` |
| `incarnationId` (when the finding has one) | `resource_exemption.incarnation_id` |
| `policyId`, `policySemanticsVersion` | `resource_exemption_rule.policy_id`, `.policy_semantics_version` |
| `constraintKey`, `propertyPath` | `resource_exemption_rule.constraint_key`, `.property_path` |

At the plan stage one more lookup adds the rules of every resource the plan **updates or deletes**, even when no
finding names them. OPA needs them to propose what the execution would change about them (section 5).

**Approval evidence.** Read before the first call, used only in the second (`ApprovalRepository.findApprovedForTarget`):

```sql
SELECT * FROM approval_case
WHERE request_id = :r AND stage = :stage AND target_digest = :target
  AND status_projection = 'APPROVED' AND approval_evidence_artifact_id IS NOT NULL
```

`target_digest` is the manifest digest at the `MANIFEST` stage and the plan digest at the `ACTION_PLAN` stage. A
replacement plan has another digest, so an approval given for the previous plan is not found.

**Selection is not the decision.** Governance only chooses which rows to send. OPA checks the scope, the lifetime,
the operation and the comparison strategy of each grant, and decides whether it applies.

**The digest check.** Governance computes a SHA-256 of the input without `phase`, `exceptions`, `resourceExemptions`
and `approvalEvidence`, for both inputs. If the two differ, the attempt ends in error `CONTEXT_CHANGED`. The value is
stored in `policy_evaluation.base_context_digest`.

## 4. Where the output goes

### 4.1 The raw payloads

Both inputs and both answers are kept word for word in `request_artifact` (`PolicyEvaluationRepository.insertFor`).
`policy_evaluation` points to the four rows.

| Payload | `request_artifact.artifact_type` | `schema_name` | Pointer in `policy_evaluation` |
|---|---|---|---|
| detection input | `EVALUATION_CONTEXT` | `governance.opa.input` | `context_artifact_id` |
| final input | `EVALUATION_CONTEXT` | `governance.opa.input.final` | `final_input_artifact_id` |
| `violations` document | `DETECTION_RESULT` | `governance.opa.detection` | `detector_result_artifact_id` |
| `decision` document | `FINAL_RESULT` | `governance.opa.decision` | `final_result_artifact_id` |

To see exactly what OPA received and answered for a request:

```sql
SELECT e.stage, e.attempt_number, e.outcome, a.schema_name, a.payload
FROM policy_evaluation e
JOIN request_artifact a ON a.id IN (e.context_artifact_id, e.final_input_artifact_id,
                                    e.detector_result_artifact_id, e.final_result_artifact_id)
WHERE e.request_id = :request_id
ORDER BY e.evaluation_time, a.schema_name;
```

### 4.2 The envelope of the OPA answer

OPA is queried with `provenance=true`, so each answer carries the revisions of the loaded bundles.

| OPA answer | Stored in | Use |
|---|---|---|
| `provenance.bundles.<name>.revision` (detection) | `policy_evaluation.detector_bundle_revisions` | must equal the active release for all six bundles, else error `POLICY_RELEASE_MISMATCH` |
| `provenance.bundles.<name>.revision` (final) | `policy_evaluation.final_bundle_revisions` | must equal the detection revisions, else error `POLICY_RELEASE_CHANGED` |
| `decision_id` (detection, final) | `policy_evaluation.detector_opa_decision_id`, `.final_opa_decision_id` | joins the row to OPA's decision log |

### 4.3 The `violations` document (detection)

| Output path | Stored in | What Governance does with it |
|---|---|---|
| `contractVersion` | not stored on its own (kept in the raw artifact) | must be a supported major (`governance.opa.supported-contract-majors`), else error |
| `evaluationComplete` | raw artifact | `false` gives error `EVALUATION_INCOMPLETE` |
| `missingContext[]` | raw artifact; quoted in `policy_evaluation.error_detail` | explains what was missing |
| `findings[]` | one row each in `policy_finding` (section 4.5) | also drive the grant selection of section 3 |
| `approvalRequirements[]` | raw artifact | compared with the final answer: each must end up outstanding or satisfied |
| `deferredChecks[]` | raw artifact | a `DENY` finding of a deferred policy may be left for the plan stage |

### 4.4 The `decision` document (final)

| Output path | Stored in | What Governance does with it |
|---|---|---|
| `outcome` | `governance_decision.decision_type`, `policy_evaluation.outcome` | `ALLOW`, `DENY` or `REQUIRE_APPROVAL`; drives section 5 |
| `blockingFindings[]` | `policy_finding.disposition = 'BLOCKING'`; summary in `governance_decision.violations` | the reasons of a `DENY` |
| `exemptedFindings[]` (`findingKey`, `grantKind`, `grantId`, `grantRevision`) | `policy_finding.disposition = 'EXEMPTED'`, `.policy_exception_id` or `.resource_exemption_rule_id`, `.applied_grant_revision`; ids in `governance_decision.applied_exceptions` | the grant must be one Governance sent, of a kind the finding accepts |
| `approvalRequirements[]` | `policy_evaluation.approval_requirements` (as returned) and `.requirements_digest`; summary in `governance_decision.approval_requirements`; findings get `disposition = 'APPROVAL_PENDING'` | copied into `approval_case.requirements` when a case is opened |
| `satisfiedRequirements[]` (`requirementId`, `approvalCaseId`) | `policy_finding.disposition = 'APPROVAL_SATISFIED'`, `.approval_case_id` | |
| `warnings[]` | `policy_finding.disposition = 'WARNING'` | |
| `shadowFindings[]` | `policy_finding.disposition = 'SHADOW'`; one row each in `shadow_finding` | recorded, never blocking |
| `deferredChecks[]` | `policy_finding.disposition = 'DEFERRED'` for the findings concerned | `MANIFEST` stage only |
| `proposedExemptionUpdates[]` | only in the raw `FINAL_RESULT` artifact | read back after the execution (section 5) |
| `evaluationComplete`, `missingContext[]` | raw artifact, `policy_evaluation.error_code` / `.error_detail` when incomplete | same checks as the detection answer |

Governance does not recompute the outcome. It checks that the answer is coherent
(`application/evaluation/DecisionAggregator.java`): every detected finding has exactly one disposition, an exemption
names a grant that was sent, and the outcome agrees with the lists. An incoherent answer is stored as error
`RESULT_CONTRACT_VIOLATION`.

### 4.5 One finding, one row of `policy_finding`

The row is built from the finding as the **detection** pass returned it, plus the disposition the **final** pass
gave it.

| Finding field (detection) | `policy_finding` column |
|---|---|
| `findingKey` | `finding_key` |
| `policyId`, `policySemanticsVersion`, `constraintKey` | `policy_id`, `policy_semantics_version`, `constraint_key` |
| `subjectKind`, `subjectKey` | `subject_kind`, `subject_key` |
| `resourceType`, `resourceKey`, `incarnationId` | `resource_type`, `resource_key`, `incarnation_id` |
| `propertyPath`, `operation`, `actionId` | `property_path`, `operation`, `action_id` |
| `effect` (`DENY`, `REQUIRE_APPROVAL`, `WARN`) | `effect` |
| `messageCode`, `message`, `details` | `message_code`, `message`, `details` |
| (from the final answer) | `disposition`, `policy_exception_id`, `resource_exemption_rule_id`, `applied_grant_revision`, `approval_case_id` |
| (the evaluation) | `evaluation_id` = `policy_evaluation.id` |

Possible values of `disposition`: `BLOCKING`, `EXEMPTED`, `APPROVAL_PENDING`, `APPROVAL_SATISFIED`, `WARNING`,
`SHADOW`, `DEFERRED`.

### 4.6 `governance_decision` and `policy_evaluation`

Both rows have the same id (the `evaluation.id` sent to OPA). `governance_decision` is the short form the API and the
request lifecycle use; `policy_evaluation` is the evidence.

| `governance_decision` column | Comes from |
|---|---|
| `id` | `input.evaluation.id` |
| `request_id`, `plan_id` | the request and plan evaluated |
| `stage` | `REQUEST` or `ACTION_PLAN` (the Java name of the stage) |
| `decision_type` | `decision.outcome`, or `ERROR` when the attempt failed |
| `policy_revision` | the release id sent as `evaluation.expectedPolicyRelease` |
| `policy_revisions` | the revision of each bundle in that release |
| `configuration_version` | `policy_configuration.version` of the row that supplied `configuration.parameters` |
| `digest` | the manifest digest (`MANIFEST` stage) or the plan digest (`ACTION_PLAN` stage) |
| `matched_policies` | the distinct `policyId` of all findings |
| `violations` | one entry per `DENY` finding: policy, message, resource, whether it is exemptable, exempted and by which grant, enforcement, disposition, `findingKey` |
| `approval_requirements` | one entry per `REQUIRE_APPROVAL` finding that is not yet satisfied |
| `applied_exceptions` | the `grantId` of every exempted finding |
| `error_message` | filled only for `ERROR` |
| `opa_latency_ms`, `evaluated_at` | duration of the attempt, time it ended |

| `policy_evaluation` column | Comes from |
|---|---|
| `stage` | `MANIFEST` or `ACTION_PLAN` (the contract name) |
| `attempt_number` | 1 + the highest attempt of this request and stage |
| `state` | `COMPLETED` or `FAILED` |
| `policy_release_id` | same as `governance_decision.policy_revision` |
| `base_context_digest` | the digest of section 3 |
| `configuration_revisions` | what the input was built from: `policyConfiguration` (version), `team` (revision), `teamSource`, `quotas.<METRIC>` (source, id, revision), `approvalConfiguration` (version) |
| `exception_versions` | one entry per grant sent in the final input: kind, id, revision, expiry, and the parent exemption for a rule |
| `approval_evidence_refs` | the `approval_case.id` of every case whose evidence was sent |
| `error_code`, `error_detail` | filled only when `decision_type = 'ERROR'` |

`configuration_revisions` is what makes a decision checkable later. Just before a plan is authorized, Governance
reads the same tables again and compares (`PolicyEvaluationService.configurationChangedSince`, line 333). If the
release, the parameters, the team, a limit or the approver settings changed since the decision, the plan is not
authorized on it.

## 5. What the outcome triggers

| Outcome | `MANIFEST` stage | `ACTION_PLAN` stage |
|---|---|---|
| `ALLOW` | the request is handed to the Orchestrator for planning | a row is inserted in `execution_authorization` and the authorization command is queued in `kafka_outbox` |
| `DENY` | the request ends, denied | the plan is rejected, `request_plan.status = 'DISCARDED'` |
| `REQUIRE_APPROVAL` | a row is inserted in `approval_case` | a row is inserted in `approval_case` |
| `ERROR` | retried; after the retry budget the request fails. Never an approval | same |

**`approval_case`** (`application/approvals/workflow/ApprovalWorkflowService.java`, line 108):

| Column | From |
|---|---|
| `opening_evaluation_id` | `governance_decision.id` |
| `requirements`, `requirements_digest` | `decision.approvalRequirements[]` as OPA returned them, and their digest |
| `target_digest` | manifest digest or plan digest |
| `policy_release_id` | `governance_decision.policy_revision` |
| `configuration_digest` | digest of `policy_evaluation.configuration_revisions` |
| `deadline_at` | now + the shortest `expiresAfterSeconds` of the requirements |
| `requester_id` | `governance_request.principal_id` |

When the case is approved, its evidence is written to `request_artifact` and the request is evaluated again. That
second evaluation finds the evidence (section 3) and OPA returns the requirement under `satisfiedRequirements`.

**`execution_authorization`** (`application/execution/ExecutionCoordinator.java`):

| Column | From |
|---|---|
| `evaluation_id` | `governance_decision.id` of the `ALLOW` decision |
| `plan_id`, `plan_digest` | `proposed_plan.plan_id`, `.plan_digest` |
| `state_token` | `proposed_plan.state_version` and `.state_token` (the same values sent as `facts.stateToken`) |
| `approval_case_ids` | `policy_evaluation.approval_evidence_refs` |

**`resource_exemption_rule` after the execution**
(`application/exceptions/ResourceExemptionLifecycleService.java`). When the Orchestrator reports the execution
result, Governance finds the evaluation through `execution_authorization.evaluation_id`, reads
`proposedExemptionUpdates` from the stored `FINAL_RESULT` artifact, and applies each update whose action succeeded:

| Field of an update | Use |
|---|---|
| `grantId`, `grantRevision` | the row of `resource_exemption_rule` to change; skipped if its `revision` moved since the evaluation |
| `actionId` | the action whose success confirms the update |
| `transition` | `TIGHTEN` (a bound moves closer to the policy), `REMEDIATED` (the rule is no longer needed), `RETIRED` (the resource is gone) |
| `newToleratedCondition` | for `TIGHTEN`: the new value of `resource_exemption_rule.tolerated_condition` |
| `confirmWhen` | the value the execution result must confirm before anything is changed |

## 6. Reverse index: from a table to the payloads

| Table | Feeds the input | Receives from the output |
|---|---|---|
| `governance_request` | `request.*`, `manifest.*`, `principal.subject`, `principal.authorizedTeamIds` | status only (through the lifecycle) |
| `proposed_plan` | `plan.*`, `facts.*` | |
| `team_governance_config` | `configuration.teamRevision`, `.teamStatus`, `.parameters.team.*` | |
| `team_authorized_prefix` | `configuration.authorizedPrefixes[]` | |
| `quota_definition` | `configuration.quotas.<METRIC>` (default limit) | |
| `team_quota_override` | `configuration.quotas.<METRIC>` (team limit) | |
| `policy_configuration` | `configuration.parameters.*`, `configuration.enforcement.*` | |
| `approval_configuration` | `configuration.parameters.approvals.defaults` | |
| `policy_bundle_version` | `evaluation.expectedPolicyRelease` (local mode) | |
| `policy_exception` | `exceptions[]` (final pass) | referenced by `policy_finding.policy_exception_id` |
| `resource_exemption`, `resource_exemption_rule` | `resourceExemptions[]` (final pass) | referenced by `policy_finding.resource_exemption_rule_id`; updated from `proposedExemptionUpdates` |
| `approval_case`, `approval_action` | `approvalEvidence[]` (final pass, through `request_artifact`) | opened from `approvalRequirements[]`; referenced by `policy_finding.approval_case_id` |
| `request_artifact` | `approvalEvidence[]` | the two inputs and the two answers, word for word |
| `governance_decision` | | `outcome` and the summary lists |
| `policy_evaluation` | | revisions, digests, requirements, pointers to the artifacts |
| `policy_finding` | | one row per finding with its disposition |
| `shadow_finding` | | one row per shadow finding |
| `execution_authorization` | | created on `ALLOW` at the plan stage |

## 7. One evaluation followed end to end

The payloads below are the contract examples in `policies/contracts/v4/examples/` (`input.json`, `detection.json`,
`decision.json`). The table rows are written by hand to match them; they are not an extract of a running database.

**The situation.** Team `team-a` updates the retention of a topic named `legacy-orders` in `development`. The name
does not start with one of the team's prefixes (`orders.`, `payments.`), but the topic existed before the rule and
has a legacy exemption. The policy id `TOPIC_NAMING` is the illustrative id of the contract example; the shipped
rule for this check is `AUTHORIZED_PREFIX_REQUIRED`.

**Step 1. Rows read to build the base input.**

| Table | Row (relevant columns) | Becomes |
|---|---|---|
| `governance_request` | `team_id = team-a`, `repository_id = repo-orders`, `environment = development` | `request.*` |
| `team_governance_config` | `team_id = team-a`, `status = ACTIVE`, `revision = 7` | `configuration.teamStatus`, `.teamRevision` |
| `team_authorized_prefix` | `prefix = orders.` and `prefix = payments.`, both `ACTIVE` | `configuration.authorizedPrefixes` |
| `quota_definition` | `metric = TOPIC_PARTITIONS`, `default_limit = 450`, `revision = 3` | `configuration.quotas.TOPIC_PARTITIONS` |
| `proposed_plan` | `plan_id = backend-plan-example`, three actions, `facts.usage.TOPIC_PARTITIONS = {before: 120, after: 132}` | `plan.*`, `facts.*` |

**Step 2. Detection.** OPA returns one finding:

```json
{
  "findingKey": "TOPIC_NAMING:AUTHORIZED_PREFIX:ACTION_PLAN:TOPIC:development/legacy-orders:existing-incarnation:/name:UPDATE:action-001",
  "policyId": "TOPIC_NAMING",
  "constraintKey": "AUTHORIZED_PREFIX",
  "effect": "DENY",
  "grantKindsAccepted": ["PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY"],
  "resourceType": "TOPIC",
  "resourceKey": "development/legacy-orders",
  "incarnationId": "existing-incarnation",
  "propertyPath": "/name",
  "operation": "UPDATE",
  "actionId": "action-001"
}
```

**Step 3. Grant selection.** The finding accepts both kinds of grant.

- `policy_exception`: no active row for `team-a` and `TOPIC_NAMING`. `exceptions` stays `[]`.
- `resource_exemption` joined to `resource_exemption_rule`: one row matches the seven values of the finding.

| Table | Row |
|---|---|
| `resource_exemption` | `team_id = team-a`, `resource_type = TOPIC`, `resource_key = development/legacy-orders`, `incarnation_id = existing-incarnation` |
| `resource_exemption_rule` | `id = exemption-rule-uuid`, `revision = 4`, `policy_id = TOPIC_NAMING`, `constraint_key = AUTHORIZED_PREFIX`, `property_path = /name`, `comparison_strategy = PRESERVE_EXACT`, `tolerated_condition = "legacy-orders"`, `status = ACTIVE` |

It is sent as the single entry of `resourceExemptions` in the final input.

**Step 4. Final.** OPA checks the rule (`PRESERVE_EXACT`: the name is still exactly `legacy-orders`) and answers:

```json
{
  "outcome": "ALLOW",
  "blockingFindings": [],
  "exemptedFindings": [
    { "findingKey": "TOPIC_NAMING:AUTHORIZED_PREFIX:...:action-001",
      "grantKind": "RESOURCE_LEGACY", "grantId": "exemption-rule-uuid", "grantRevision": 4 }
  ]
}
```

**Step 5. Rows written, in one transaction.**

| Table | Row |
|---|---|
| `governance_decision` | `decision_type = ALLOW`, `stage = ACTION_PLAN`, `matched_policies = ["TOPIC_NAMING"]`, `applied_exceptions = ["exemption-rule-uuid"]`, `violations` = one entry marked exempted |
| `policy_evaluation` | same id, `state = COMPLETED`, `outcome = ALLOW`, `exception_versions = [{kind: RESOURCE_LEGACY, id: exemption-rule-uuid, revision: 4, ...}]`, `configuration_revisions = {team: 7, quotas: {TOPIC_PARTITIONS: {source: ..., revision: 3}}, ...}` |
| `policy_finding` | `policy_id = TOPIC_NAMING`, `effect = DENY`, `disposition = EXEMPTED`, `resource_exemption_rule_id = exemption-rule-uuid`, `applied_grant_revision = 4` |
| `request_artifact` | four rows: the two inputs and the two answers |

**Step 6. Consequence.** The outcome is `ALLOW` at the plan stage, so a row is inserted in
`execution_authorization` with `evaluation_id` = the decision id and `plan_digest` = the digest of the plan.

## 8. Tables OPA never sees

These tables carry no policy data. Nothing in them reaches the input, and the output is never written to them
directly.

| Table | Role |
|---|---|
| `kafka_inbox`, `kafka_outbox`, `kafka_dead_letter` | reliable exchange of events and commands with the Orchestrator |
| `governance_work_item` | durable queue of the work Governance still has to do (evaluate, re-evaluate, publish) |
| `request_status_history` | the status changes of a request |
| `audit_event` | who changed which administrative object |
| `team_execution_slot`, `team_slot_waiter` | one execution at a time per team |
| `team_configuration_history` | past versions of a team's configuration |
| `request_plan` | the plan attempts of a request and their status |
| `policy_release`, `policy_release_selection` | the record of the releases seen and the one selected per realm (administration and audit) |

## 9. Things that may surprise you

Observed in the code on 2026-12-08. None is changed by this document.

1. **`principal.roles` is empty at the plan stage.** A rule that depends on the caller's roles can only decide at the
   `MANIFEST` stage.
2. **`authorizedPrefixes[].resourceType` and `.scopeKey` are constants** (`TOPIC`, `GLOBAL`). The columns
   `team_authorized_prefix.resource_type` and `.scope_key` exist but their values are not sent
   (`OpaInputAssembler.java:133`).
3. **`quotas.<METRIC>.definitionRevision` is the revision of the override** when an override supplied the limit, not
   the revision of the global definition (`OpaInputAssembler.java:145`).
4. **The stage has two spellings.** `governance_decision.stage` and `shadow_finding.stage` hold `REQUEST`;
   `policy_evaluation.stage` and the OPA input hold `MANIFEST`. They are the same stage.
5. **`policy_evaluation.release_selection_revision` is never written.** The column exists; the insert does not set it.
6. **`governance_decision.approval_requirements` and `policy_evaluation.approval_requirements` differ.** The first is
   a summary per finding (policy, message, resource). The second is the list of requirements exactly as OPA returned
   it (groups, quorum, target, expiry); approval cases are opened from the second.
7. **Usage is never read from a Governance table.** The old tables `repository_usage` and `quota_reservation` were
   dropped (migration V17). Usage is whatever the Orchestrator reported with the plan.
8. **A team without a row is still evaluated**, with status `ACTIVE`, revision `0`, no prefixes, and the global
   limits.

## Keeping this page right

This page is written by hand and nothing checks it against the code. Update it when you change
`OpaInputAssembler`, `ExceptionGrantMapper`, `ApprovalEvidenceService`, `PolicyEvaluationService.conclude`, the three
repositories of section 1, a contract schema, or a migration that touches a table named here.
