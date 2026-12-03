# Governance API contract

REST surface of the governance service, derived from the controllers under `governance/src/main/java/com/itland/governance/api` on 2026-11-19. The service also publishes the machine-readable contract at runtime through springdoc: `GET /v3/api-docs` (JSON) and `/swagger-ui.html`, both unauthenticated. This document is the human-readable companion; when the two disagree, the running service wins and this file needs an update.

Base path is `/api/v1`. All bodies and responses are JSON. Handlers are reactive (WebFlux) and return a single object or a plain array, never a page envelope.

## Authentication and roles

Every `/api/v1/**` route requires a bearer JWT validated against `governance.security.issuer-uri`. Identity and entitlements come only from the token, never from request bodies.

| Claim | Default name | Meaning |
|---|---|---|
| `sub` | `sub` | Principal id. Required; a blank subject is 403. |
| teams | `teams` | Team ids the caller belongs to. Array, or a string split on commas and whitespace. |
| environments | `environments` | Environments the caller may submit to. `*` means all. |
| roles | `roles` | Role names. Mapped to Spring authorities as `ROLE_` plus the upper-cased name with dashes replaced by underscores. |

| Role | Default value | Grants |
|---|---|---|
| admin | `governance-admin` | All write endpoints under `/admin`. Implies auditor. |
| approver | `governance-approver` | List and read all approvals, record verdicts, read any request. |
| auditor | `governance-auditor` | Read endpoints under `/admin`, list approvals, read any request. |
| team member | claim membership | Submit manifests for own teams and permitted environments, read own team's requests, list own team's approvals with `teamId`. |

Unauthenticated paths: `/actuator/health/**`, `/actuator/info`, `/actuator/prometheus`, `/v3/api-docs/**`, `/swagger-ui.html`, `/swagger-ui/**`, `/webjars/**`, plus anything in `governance.security.extra-permit-paths`. The internal bundle path uses a separate static token (see below).

## Error envelope

Every error response carries the same body:

```json
{
  "code": "IDEMPOTENCY_CONFLICT",
  "message": "...",
  "timestamp": "2026-11-19T08:00:00Z",
  "errors": ["field: message"],
  "details": { "requestId": "..." }
}
```

`errors` is populated for 400s and otherwise empty. `details` is code-specific and otherwise empty.

| HTTP | code | When | details |
|---|---|---|---|
| 400 | `MANIFEST_INVALID` | Manifest failed structural validation in the submission service. | `errors` lists the problems. |
| 400 | `BAD_REQUEST` | Bean validation failure, unreadable body, bad query parameter, or an `IllegalArgumentException` from a service. | `errors` lists field messages. |
| 413 | `MANIFEST_TOO_LARGE` | The manifest is larger than `governance.limits.max-manifest-size`. It is refused whole and nothing is stored. | `size`, `limit` (bytes) |
| 413 | `PAYLOAD_TOO_LARGE` | The request body is larger than the server accepts. | |
| 422 | `EVALUATION_INPUT_TOO_LARGE`, `FINDINGS_LIMIT_EXCEEDED`, `OPA_RESULT_TOO_LARGE` | `/api/v1` submission only: the evaluation went past a size limit. The request is stored and ended as `FAILED`; sending it again gives the same result. On `/api/v2` the same code is the request's `statusReasonCode`. | `requestId`, `decisionId` |
| 403 | `FORBIDDEN` | Caller lacks the role, team membership or environment access. | |
| 404 | `NOT_FOUND` | Unknown request, approval, exception, version, or no plan yet. | |
| 409 | `IDEMPOTENCY_CONFLICT` | Same `Idempotency-Key` reused with a different manifest. | `requestId` of the original. |
| 409 | `APPROVAL_RULE`, `TARGET_MISMATCH`, `UNKNOWN_REQUIREMENT`, `IDEMPOTENCY_CONFLICT` | A vote refused: separation of duties, case not pending, opposite vote already recorded, another digest than the case's target, unknown requirement, idempotency key reused with another body. | |
| 409 | `APPROVAL_CONFLICT` | Two verdicts raced on the same workflow step. Retry. `Retry-After: 1`. | |
| 409 | `STATE_CONFLICT` | Illegal state transition, or the workflow task behind the approval is gone. | |
| 409 | `TEAM_CONFIGURATION_EXTERNAL` | Team row is owned by an external registry and the write did not take ownership back. | |
| 409 | `TEAM_NOT_ACTIVE` | Submission for a team whose governance profile is `PENDING_REGISTRATION`, `SUSPENDED` or `DISABLED`. | |
| 412 | `REVISION_MISMATCH` | `If-Match` (or `expectedRevision`) does not carry the current revision of the team, quota definition, exception or resource exemption. The current one is in `ETag`. | |
| 428 | `REVISION_REQUIRED` | A replacing change (profile edit, quota override, existing quota definition, resource exemption revocation) was sent without the expected revision. | |
| 409 | `POLICY_SOURCE_IS_GIT` | Bundle upload, activate or rollback called in release mode. | |
| 503 | `POLICY_EVALUATION_UNAVAILABLE` | Submission recorded but OPA could not evaluate it. Retry with the same key. `Retry-After: 10`. | `requestId`, `decisionId` |
| 503 | `POLICY_ENGINE_UNAVAILABLE` | OPA unreachable on any other call (catalogue, approval revalidation). `Retry-After: 10`. | |
| 500 | `INTERNAL_ERROR` | Anything unhandled. | |

## Manifests

### `POST /api/v1/manifests` — submit a complete desired-state manifest (stage 1)

Authorization: member of `teamId` with access to `environment`.

- Header `Idempotency-Key` (optional). Same key and same manifest replays the stored outcome with 200. Same key and different manifest is 409.
- Body: [ManifestRequestBody](#manifestrequestbody). `teamId`, `repositoryId`, `environment` and `resources` are required.
- 202: [AcceptedResponse](#acceptedresponse). `status` is `ACCEPTED` (RECEIVED, SUBMITTED, PLAN_PROPOSED, PLAN_AUTHORIZED), `PENDING_APPROVAL` (either stage), or the raw request status otherwise. Header `Location: /api/v1/requests/{requestId}`.
- 200: same body when replayed from the idempotency key.
- 422: [RejectedResponse](#rejectedresponse) with `status: "REJECTED"`, the violations and approval requirements. Also carries `Location`.
- 400 / 403 / 409 / 503: see the error envelope. 503 means the request exists with status EVALUATION_ERROR and should be retried with the same key.

## Requests

Readable by the requester, members of the request's team, approvers, auditors and admins.

| Method and path | Returns |
|---|---|
| `GET /api/v1/requests/{requestId}` | [RequestResponse](#requestresponse); 404 when unknown |
| `GET /api/v1/requests/{requestId}/decisions` | array of [GovernanceDecision](#governancedecision) |
| `GET /api/v1/requests/{requestId}/plan` | [ProposedPlan](#proposedplan); 404 when no plan has been proposed |

## API v2: asynchronous submission, dry run and cancellation

Added on 2026-12-02 (ADR 0012). `/api/v1` keeps working unchanged; `/api/v2` is the contract of the target
architecture. Both read and write the same requests. Authentication, roles and the error envelope are those of v1.

### `POST /api/v2/manifests`: submit a manifest for `APPLY` or `DRY_RUN`

The submission is stored (request, submission artifact, admission work item, in one transaction) and the call returns.
Admission runs afterwards from the durable work item, so the policy outcome is never in the HTTP status.

| | |
|---|---|
| Header `Idempotency-Key` | Required. 400 `IDEMPOTENCY_KEY_REQUIRED` when missing. |
| 202 | Stored; body `Accepted`, header `Location`. Means receipt, not approval. |
| 200 | The key was already used with the same team, repository, environment, manifest and mode: the original request. |
| 409 `IDEMPOTENCY_CONFLICT` | The key was used with another manifest or another mode. |
| 400 `MANIFEST_INVALID`, 403 `FORBIDDEN` | As in v1, before anything is stored. |

Body:

```json
{
  "mode": "APPLY",
  "teamId": "team-a",
  "repositoryId": "repo-orders",
  "environment": "development",
  "source": {"gitCommit": "0123abc"},
  "manifest": {"resources": {"topics": [], "rbac": [], "identityPools": []}}
}
```

`mode` defaults to `APPLY`. `manifest.resources` has the shape of the v1 `resources` object. `source.gitCommit` is kept
as provenance only.

A `DRY_RUN` request goes through admission, planning and plan evaluation, then ends. It never opens an approval, never
produces an execution command and reserves no quota; the plan is discarded at the Orchestrator. A later apply is a new
request with its own key.

### `GET /api/v2/requests`: list
Requests newest first, without their manifest. Administrators, auditors and approvers see every team; anyone else must
pass `teamId` with one of their teams (403 otherwise).

| Query | Meaning |
|---|---|
| `teamId`, `environment`, `repositoryId` | exact match |
| `status` | one status of this API (`PENDING_APPROVAL`, `FAILED`, ...); 400 for an unknown value |
| `open` | `true`: requests not ended; `false`: ended. Ignored when `status` is given |
| `limit` | 1 to 200, default 50 |
| `cursor` | `nextCursor` of the previous page |

Answer: `{ requests: [{ requestId, kind, status, statusReasonCode, terminal, mode, teamId, repositoryId, environment,
submittedBy, createdAt, updatedAt, completedAt, statusUrl }], nextCursor }`. `kind` is `MANIFEST_SUBMISSION` or
`TEAM_REGISTRATION`; `nextCursor` is null on the last page.

### `GET /api/v2/requests/{requestId}`: status

Returns `RequestView`. `status` is one of the fifteen target statuses; `statusReasonCode` qualifies it.

| `status` | Meaning | Internal status today |
|---|---|---|
| `RECEIVED` | Stored, admission not finished | `RECEIVED` |
| `VALIDATING_MANIFEST` | Admission is being retried (`POLICY_EVALUATION_RETRY`) | `EVALUATION_ERROR` without a plan |
| `WAITING_FOR_PLAN` | Planning command issued; `WAITING_FOR_TEAM_SLOT` while another apply request of the team is in flight; `PLAN_STALE_REPLANNING` while a replacement plan is requested | `SUBMITTED` |
| `VALIDATING_PLAN` | Plan received, evaluation in progress or being retried | `PLAN_PROPOSED`, `EVALUATION_ERROR` with a plan |
| `PENDING_APPROVAL` | `MANIFEST_APPROVAL_REQUIRED` or `PLAN_APPROVAL_REQUIRED` | `PENDING_APPROVAL_STAGE1`, `PENDING_APPROVAL_STAGE2` |
| `READY_FOR_EXECUTION` | Execution command issued | `PLAN_AUTHORIZED` |
| `EXECUTING` | The backend acknowledged the command. Cannot be cancelled. | `EXECUTING` |
| `RECOVERY_REQUIRED` | `EXECUTION_OUTCOME_UNKNOWN`: the command was dispatched and its outcome is not known yet. Not terminal: the backend is being asked; the request ends with what it reports. | `RECOVERY_REQUIRED` |
| `COMPLETED` | Confirmed success | `COMPLETED` |
| `DRY_RUN_COMPLETED` | Report complete: `PLAN_WOULD_BE_AUTHORIZED`, `PLAN_APPROVAL_REQUIRED` or `MANIFEST_APPROVAL_REQUIRED` | `DRY_RUN_COMPLETED` |
| `REJECTED` | `POLICY_DENIED_MANIFEST` or `POLICY_DENIED_PLAN`; also a denied dry run | `STAGE1_DENIED`, `PLAN_REJECTED` |
| `FAILED` | `EXECUTION_FAILED`, `PLAN_STALE`, `BACKEND_REJECTED`, `EXECUTION_NOT_STARTED` (recovery found that the backend never executed the plan), `POLICY_EVALUATION_UNAVAILABLE` | `FAILED`, `STALE_PLAN`, `REJECTED_BY_ORCHESTRATOR` |
| `EXPIRED` | Approval deadline passed | `APPROVAL_EXPIRED` |
| `CANCELLED` | `CANCELLED_BY_REQUESTER` | `CANCELLED` |

`WAITING_FOR_CONTEXT`, `EXECUTING` and `RECOVERY_REQUIRED` are part of the model and are not produced yet: they need
the context query, the execution-started event and the recovery worker (plan Phase 6). When the Orchestrator refuses
an authorized plan as stale, a new plan is requested automatically: the request shows `WAITING_FOR_PLAN` with
`PLAN_STALE_REPLANNING`, `/plans` lists the earlier attempt as `STALE`, and the new plan goes through validation and,
when required, a new approval. After `governance.workflow.max-plan-attempts` attempts (default 3), or when the plan
went stale while it waited for an approval, the request ends as `FAILED` with `PLAN_STALE`; nothing was dispatched.

### Other read operations

| Endpoint | Returns |
|---|---|
| `GET /api/v2/requests/{id}/plans` | Every plan attempt, oldest first: `{id, attempt, externalPlanId, digest, manifestDigest, status, validUntil, createdAt, updatedAt}`. Plan status: `PROPOSED`, `STALE`, `EXPIRED`, `SUPERSEDED`, `DISCARDED`, `DISPATCHED`, `EXECUTING`, `SUCCEEDED`, `PARTIALLY_FAILED`, `FAILED`. |
| `GET /api/v2/requests/{id}/plan` | The current plan: `{plan, stateVersion, actions[]}`. 404 before a plan exists. |
| `GET /api/v2/requests/{id}/decisions` | As v1. |
| `GET /api/v2/requests/{id}/findings` | Findings of the most recent evaluation: `{decisionId, stage, outcome, page, size, total, findings[]}`. Query: `page` (from 0), `size` (1 to 200, default 50), `policyId`, `disposition` (`BLOCKING`, `EXEMPTED`, `WARNING`, `SHADOW`, `DEFERRED`). 404 before the first evaluation. |

Read access follows v1: the requester, members of the team, approvers, auditors and administrators.

### `POST /api/v2/requests/{requestId}/cancel`: cancel before execution

Optional body `{"reason": "..."}`. Allowed for a caller who may submit for the request's team and environment, and for
administrators. Returns the `RequestView`.

| Response | When |
|---|---|
| 200 | Cancelled. Open approvals are cancelled, the team's execution slot is released and a pending plan is discarded at the Orchestrator. Repeating the call returns 200. |
| 409 `EXECUTION_ISSUED` | An execution command already exists. Its outcome is reported by the backend; a local status change could not recall it. |
| 409 `REQUEST_CLOSED` | The request already ended. |
| 409 `CONCURRENT_CHANGE` | The request moved while the call ran; read the status and decide again. |

## Approvals

An approval case is one round of human approval on one exact content: the manifest digest (stage `MANIFEST`) or the plan digest (stage `ACTION_PLAN`). Its requirements are the ones the policy evaluation left outstanding; each names the groups that may vote, a quorum and whether the requester may vote. Groups are matched against the roles of the caller's token.

### `GET /api/v1/approvals` — list approval cases

Approvers and auditors see all. Plain team members must pass `teamId` of one of their teams.

- Query: `status` ([ApprovalStatus](#enumerations), optional), `teamId` (optional), `limit` (default 100).
- 200: array of [ApprovalCase](#approvalcase). The per-requirement tally (`approvals`, `satisfied`) is only filled in by the detail endpoint.

### `GET /api/v1/approvals/{approvalId}` — case with its requirements and recorded votes

- 200: [ApprovalDetail](#approvaldetail). Readable by the requester, members of the team, approvers, auditors, and anyone holding an eligible group of one of the case's requirements.

### `POST /api/v1/approvals/{approvalId}/decisions` — record a vote

Authorization: the caller must hold at least one eligible group of a requirement of the case (403 otherwise).

- Header: `Idempotency-Key` (optional, recommended). The same key with the same body returns the recorded result; with another body it is a 409 `IDEMPOTENCY_CONFLICT`. Without a key, repeating the same action is a replay.
- Body: `{ "action": "APPROVE" | "REJECT", "requirementId": "optional", "expectedTargetDigest": "optional", "comment": "optional, max 2000 chars" }`. `verdict` is accepted as an earlier name of `action`. Without `requirementId` the vote applies to every requirement of the case the caller may decide. `expectedTargetDigest` is the digest the approver reviewed; when it is not the case's `targetDigest` the vote is refused. No other field is read: approver identity, quorum figures and workflow variables cannot be supplied.
- 200: [ApprovalDetail](#approvaldetail). One vote per principal and requirement. One `REJECT` ends the case and the request (`STAGE1_DENIED` or `PLAN_REJECTED`), and `requestStatus` in the response shows it. When every requirement has its quorum the case becomes `APPROVED`, and `requestStatus` is still `PENDING_APPROVAL_*`: the request is then evaluated again with the approval evidence, and that evaluation, not the vote, submits the manifest or authorizes the plan. Poll the request.
- 409: `APPROVAL_RULE` (separation of duties, case not pending, deadline passed, opposite vote already recorded), `TARGET_MISMATCH`, `UNKNOWN_REQUIREMENT`, `IDEMPOTENCY_CONFLICT`, `APPROVAL_CONFLICT` or `STATE_CONFLICT`.

After an approved case the request can still end otherwise: denied, if the evaluation now finds a blocking violation; replanned (`SUBMITTED`, reason code `PLAN_STALE_REPLANNING`), if the confirmed state moved past the approved plan, in which case the new plan needs its own approval; held for another round (reason code `APPROVAL_REQUIRED_AGAIN`), if a requirement is still outstanding; or `FAILED` with reason code `POLICY_EVALUATION_UNAVAILABLE`, if the evaluation could not be obtained within the retry budget.

## Administration: policy configuration, bundles and releases

Reads need auditor, writes need admin. In release mode (`openshift` profile) every bundle write answers 409 `POLICY_SOURCE_IS_GIT`.

### Policy configuration (runtime parameters passed to OPA as data)

| Method and path | Role | Body | Returns |
|---|---|---|---|
| `GET /api/v1/admin/policy-configurations` | auditor | | array of [PolicyConfiguration](#policyconfiguration) |
| `GET /api/v1/admin/policy-configurations/{id}` | auditor | | PolicyConfiguration |
| `POST /api/v1/admin/policy-configurations` | admin | `{ "content": { ... }, "comment": "optional" }` | PolicyConfiguration with status DRAFT |
| `POST /api/v1/admin/policy-configurations/{id}/activate` | admin | | PolicyConfiguration; retires the current one |
| `POST /api/v1/admin/policy-configurations/rollback` | admin | | the re-activated previous PolicyConfiguration |

### Policy bundles (one built Rego bundle per root `governance/<name>`)

| Method and path | Role | Body or query | Returns |
|---|---|---|---|
| `GET /api/v1/admin/policy-bundles` | auditor | | array of [PolicyBundleVersion](#policybundleversion) |
| `GET /api/v1/admin/policy-bundles/{id}` | auditor | | PolicyBundleVersion |
| `GET /api/v1/admin/policy-bundles/diagnostics` | auditor | | [RevisionDiagnostics](#revisiondiagnostics) (same data as `/policy-releases/current`) |
| `POST /api/v1/admin/policy-bundles` | admin | `{ "bundleBase64": "<tar.gz, base64>", "testReportJson": "<opa test JSON>", "comment": "optional" }` | PolicyBundleVersion with status UPLOADED |
| `POST /api/v1/admin/policy-bundles/{id}/activate` | admin | | PolicyBundleVersion; a version OPA does not adopt is reverted by the verification job |
| `POST /api/v1/admin/policy-bundles/rollback?bundle={name}` | admin | `bundle` required | the restored PolicyBundleVersion |

The upload body is limited by `GOVERNANCE_MAX_BODY` (8MB by default). The bundle root must match the bundle name. No endpoint accepts raw Rego.

### Policy releases (one active version per bundle, switched atomically)

| Method and path | Role | Body | Returns |
|---|---|---|---|
| `GET /api/v1/admin/policy-releases/current` | auditor | | [RevisionDiagnostics](#revisiondiagnostics) including `mode` and `source` |
| `POST /api/v1/admin/policy-releases` | admin | `{ "versionIds": ["..."] }`, one uploaded version id per bundle, all six required | [PolicyRelease](#policyrelease) |
| `GET /api/v1/admin/policy-releases` | auditor | | Recorded releases, newest first: `id`, `manifestDigest`, `bundleManifest` (`{bundle: {revision, root}}`), `inputContractVersion`, `outputContractVersion`, `source` (`local` or `release`), `createdAt`. Rows are immutable. |
| `GET /api/v1/admin/policy-releases/active` | auditor | | `{ deploymentRealm, selection: {releaseId, revision, selectedAt, selectedBy}, release, runtime }`: the release this installation is expected to run, next to what OPA reports (`runtime` is RevisionDiagnostics). |

The expected release (the mounted release manifest in release mode, the ACTIVE versions in local mode) is recorded once in
`policy_release` and selected for the deployment realm (`governance.opa.deployment-realm`, default `local`). The
selection is an expectation; it installs nothing in OPA.

### Policy catalogue

`GET /api/v1/admin/policies` (auditor) returns an array relayed from OPA's `data.governance.core.policy_catalog`. Each entry: `policyId`, `bundle`, `kind` (VIOLATION or APPROVAL), `section`, `severity`, `bypassable`, `stages` (`MANIFEST`, `ACTION_PLAN`), `resourceType`, `semanticsVersion`, `constraintKey`, `acceptedGrantKinds` (`PRINCIPAL_EXCEPTION`, `RESOURCE_LEGACY`; empty for a hard denial or an approval), `legacyComparisonStrategy`, `evaluationScope`, `description`. `bypassable` is true when the policy accepts at least one grant kind. Empty when no bundle is loaded; 503 `POLICY_ENGINE_UNAVAILABLE` when OPA is unreachable.

### Approval configuration

| Method and path | Role | Body | Returns |
|---|---|---|---|
| `GET /api/v1/admin/approval-configurations` | auditor | | array of [ApprovalConfiguration](#approvalconfiguration) |
| `POST /api/v1/admin/approval-configurations` | admin | `{ "approverRoles": ["governance-approver"], "requiredApprovals": 1..10, "separationOfDuties": true, "ttlHours": 1..720 }` | ApprovalConfiguration; audited as APPROVAL_CONFIGURATION_CREATED |
| `POST /api/v1/admin/approval-configurations/{id}/activate` | admin | | the now active ApprovalConfiguration |

## Administration: ordinary exceptions

An ordinary exception is an explicit, expiring permission for one subject (a principal, or the whole team) to deviate
from one policy inside a scope. Clients can never supply one in a manifest. It lifts a denial only when the policy
accepts the grant kind `PRINCIPAL_EXCEPTION` (see the policy catalogue), and it never lifts an approval requirement.

| Method and path | Role | Body or query | Returns |
|---|---|---|---|
| `GET /api/v1/admin/exceptions` | auditor | `teamId`, `policyId`, `status` (`PENDING`, `ACTIVE`, `REVOKED`), `includeInactive` (default false: active and unexpired only) | array of [PolicyException](#policyexception) |
| `GET /api/v1/admin/exceptions/{id}` | auditor | | PolicyException, revision in `ETag` |
| `POST /api/v1/admin/exceptions` | admin | see below | PolicyException, revision in `ETag` |
| `POST /api/v1/admin/exceptions/{id}/revoke` | admin | `{ "reason": string, "expectedRevision": long? }`; the expected revision may also come in `If-Match` | the revoked PolicyException; 412 `REVISION_MISMATCH` when the revision is stale; idempotent once revoked |
| `DELETE /api/v1/admin/exceptions/{id}?reason=` | admin | `reason` optional | the revoked PolicyException (idempotent, no revision check; kept for the admin console) |

Create body:

```json
{
  "policyId": "required",
  "teamId": "required",
  "principalId": null,
  "environment": "*",
  "resourcePattern": "orders.*",
  "actionTypes": [],
  "expiresAt": "2026-12-31T00:00:00Z",
  "reason": "required",
  "constraintKey": "*",
  "resourceType": null,
  "repositories": [],
  "stages": [],
  "operations": [],
  "validFrom": null
}
```

- `principalId` null grants the whole team; otherwise the one principal.
- `environment` is `*` or one environment; `repositories` empty means any repository of the team.
- `resourcePattern` selects by resource name and is `*` (anything), a literal name (exactly that one) or a prefix
  ending with `*`. Any other glob is refused with 400: Governance and the policies would have to agree on its meaning.
- `constraintKey` is one constraint of the policy (`constraintKey` in the policy catalogue) or `*` for all of them.
- `stages` (`MANIFEST`, `ACTION_PLAN`) and `operations` (`CREATE`, `UPDATE`, `DELETE`) restrict the grant when not
  empty. `actionTypes` of the earlier contract (`TOPIC_DELETE`, `RBAC_ASSIGN`, ...) are folded into `operations`.
  A finding on the manifest has no operation yet, so an operation restriction does not exclude it.
- `expiresAt` is required, in the future and at most 365 days ahead. `validFrom` defaults to now.

An exception that existed before this contract with a wider glob is kept with status `PENDING` and a `reviewNote`: it
applies to nothing until an administrator replaces it with exact or prefix exceptions. An `ACTIVE` exception past its
expiry applies to nothing either; no job has to touch the row.

## Administration: resource exemptions

A resource exemption is the accepted, already existing non-compliance of one resource lifetime (team, resource type,
canonical key, incarnation), with one rule per exempted violation (policy, constraint, property, comparison strategy,
tolerated condition). It lets an existing resource keep or improve its condition; it never covers a new resource, a
recreated one (another incarnation) or a worse value. Enrolling existing resources is a separate procedure: there is no
endpoint that creates an exemption.

| Method and path | Role | Body or query | Returns |
|---|---|---|---|
| `GET /api/v1/admin/resource-exemptions` | auditor | `teamId`, `status` (`ACTIVE`, `RETIRED`, `REVOKED`) | array of [ResourceExemption](#resourceexemption) with their rules |
| `GET /api/v1/admin/resource-exemptions/{id}` | auditor | | ResourceExemption, revision in `ETag` |
| `POST /api/v1/admin/resource-exemptions/{id}/revoke` | admin | `{ "reason": "required", "expectedRevision": long? }`; the expected revision may also come in `If-Match` | the revoked ResourceExemption with its rules revoked; 428 `REVISION_REQUIRED` without a revision, 412 `REVISION_MISMATCH` when stale; idempotent once revoked; audited as `RESOURCE_EXEMPTION_REVOKED` |

How an exemption acts on a request: while the manifest is admitted, a denial that an active rule names is not refused
but deferred to the plan stage (`disposition: DEFERRED`), because only the plan says whether the resource exists. At
the plan stage the rule lifts the finding only for an update of the same incarnation whose effective value keeps
(`PRESERVE_EXACT`) or improves (`MAXIMUM_BOUND`, `MINIMUM_BOUND`, `PERMISSION_SUBSET`) the tolerated condition. A plan
that creates the resource gets no legacy grant and is rejected.

## Administration: team configuration and usage

Governance is the system of record. A row with `source: external` is read-only until an admin takes ownership back by writing `source: governance`.

| Method and path | Role | Returns |
|---|---|---|
| `GET /api/v1/admin/teams` | auditor | array of [TeamConfiguration](#teamconfiguration) |
| `GET /api/v1/admin/teams/{teamId}` | auditor | TeamConfiguration. Never 404: a team without a row gets `source: default` and `version: 0` |
| `PUT /api/v1/admin/teams/{teamId}` | admin | TeamConfiguration with the version bumped; writes history and audit; 409 `TEAM_CONFIGURATION_EXTERNAL` |
| `DELETE /api/v1/admin/teams/{teamId}` | admin | the default TeamConfiguration the team now falls back to |
| `GET /api/v1/admin/teams/{teamId}/history` | auditor | array of [TeamConfigurationChange](#teamconfigurationchange), newest first |
| `GET /api/v1/admin/teams/{teamId}/usage` | auditor | [TeamUsage](#teamusage) |

PUT body:

```json
{
  "authorizedPrefixes": ["orders.", "payments."],
  "quotas": { "topics": 50, "topicPartitions": 600, "schemas": 100, "identityPools": 5,
              "serviceAccounts": 10, "connectors": 5, "rbacBindings": 100, "flinkStatements": 10 },
  "allowedRoles": ["DeveloperRead", "DeveloperWrite"],
  "environments": { "prod": {} },
  "source": "governance",
  "sourceVersion": "optional",
  "comment": "optional"
}
```

`source` is `governance` or `external`. `environments` is free-form per environment.

These endpoints are the earlier shape of the configuration and replace the whole of it in one call, without a version
check. They read and write the same data as the endpoints below (prefixes for every resource type, quota overrides for
`EACH_ENVIRONMENT`). New clients use the endpoints below.

### Team governance (profile, prefixes, quotas)

The team revision is returned as `ETag` (`"7"`) and moves with every change to the profile, its prefixes or its quota
overrides. Changes send it back in `If-Match`: 412 `REVISION_MISMATCH` when the team changed in between, 428
`REVISION_REQUIRED` when a replacing change comes without it. Every change is audited (`team_governance_config`).

| Method and path | Role | Body | Returns |
|---|---|---|---|
| `POST /api/v1/admin/teams` | admin | `{ teamId, displayName, metadata, prefixes: [{resourceType, scopeKey, prefix}], quotas: {METRIC: limit}, policyParameters, reason }`, optional `Idempotency-Key` | 202 `{ requestId, replayed, team }` and `Location: /api/v2/requests/{id}`. The profile is `PENDING_REGISTRATION` until the Orchestrator confirms, then `ACTIVE`. The same body again: 200 with the same request (and the command is sent again while unconfirmed). Another body for the team: 409. |
| `GET /api/v1/admin/teams/{teamId}/governance` | auditor | | `{ teamId, status, revision, policyParameters, prefixes, quotaOverrides, effectiveLimits, registrationRequestId, ... }`; 404 when the team has no profile |
| `PATCH /api/v1/admin/teams/{teamId}/governance` | admin | `{ status?, policyParameters?, reason }`, `If-Match` required | the updated view. `status`: `ACTIVE`, `SUSPENDED`, `DISABLED`. `policyParameters` keys: `allowedRoles`, `environments`; any other key is refused. |
| `POST /api/v1/admin/teams/{teamId}/prefixes` | admin | `{ prefix, resourceType?, scopeKey?, reason }`, `If-Match` optional | 201 `{ prefix, revision, overlapsWithOtherTeams }`. The prefix is a literal string; pattern characters are refused. `scopeKey` can only be `GLOBAL` (the default): a prefix applies in every environment, and another scope is refused with 400. Overlaps with other teams are reported, not refused. |
| `DELETE /api/v1/admin/teams/{teamId}/prefixes/{prefixId}` | admin | `?reason=`, `If-Match` optional | the revoked prefix. Existing resources are not touched; later evaluations stop accepting the prefix. |
| `GET /api/v1/admin/quotas` | auditor | | quota definitions: `metric`, `scopeKey`, `unit`, `defaultLimit`, `enabled`, `revision` |
| `PUT /api/v1/admin/quotas/{metric}` | admin | `{ scopeKey?, defaultLimit, enabled, unit?, reason }`, `If-Match` with the definition revision when it exists | the definition |
| `PUT /api/v1/admin/teams/{teamId}/quotas/{metric}` | admin | `{ scopeKey?, limit, expiresAt?, reason }`, `If-Match` required | `{ override, revision }`. Replaces the team's allocation; it is not added to the default. |
| `DELETE /api/v1/admin/teams/{teamId}/quotas/{metric}` | admin | `?scopeKey=&reason=`, `If-Match` required | 204 |

Metrics: `TOPICS`, `TOPIC_PARTITIONS`, `SCHEMAS`, `IDENTITY_POOLS`, `SERVICE_ACCOUNTS`, `CONNECTORS`, `RBAC_BINDINGS`,
`FLINK_STATEMENTS`. Scopes: `EACH_ENVIRONMENT` (the limit applies to each environment separately, the default) or
`ENV:<environment>`. The limit that applies to a team in an environment is, in this order: its unexpired override for
that environment, its override for every environment, the enabled definition for that environment, the enabled
definition for every environment; otherwise the metric has no limit. Definitions start disabled.

## Administration: audit, dead letters and shadow findings

| Method and path | Role | Query | Returns |
|---|---|---|---|
| `GET /api/v1/admin/audit` | auditor | `targetType`, `targetId`, `requestId`, `actor`, `since` (ISO instant), all optional; `limit` default 200, clamped to 1..1000 | array of [AuditEntry](#auditentry) |
| `GET /api/v1/admin/dead-letters` | auditor | `limit` default 100, clamped to 1..1000 | array of [DeadLetter](#deadletter) |
| `POST /api/v1/admin/dead-letters/{id}/resolve` | admin | | `{ "id": 42, "resolved": true }`; `resolved` is false when the row was already resolved or unknown |
| `GET /api/v1/admin/shadow-findings` | auditor | `policyId`, `teamId`, `environment`, `since`, all optional; `limit` default 200, clamped to 1..1000 | array of [ShadowFinding](#shadowfinding), newest first |

## Internal: OPA bundle service

Hidden from the OpenAPI document. Guarded by a static bearer token checked by `BundleTokenFilter`, not by JWT. Meant for the OPA sidecar on the internal network only.

### `GET /internal/opa/bundles/{name}`

- Header `If-None-Match` with the previous ETag.
- 200: `application/octet-stream` tar.gz with headers `ETag: "<sha256>"` and `X-Bundle-Revision`.
- 304: ETag matches.
- 404: unknown bundle name, no active version, or the service runs in release mode.

## Schemas

Field types follow the Java records. Instants serialise as ISO 8601 strings. A trailing `?` marks a nullable field.

### ManifestRequestBody

```
{
  "teamId": string,            // required
  "repositoryId": string,      // required
  "environment": string,       // required
  "resources": {               // required
    "topics":        [ { "name": string, "partitions": int?, "retentionMs": long?, "config": { k: v }? } ],
    "rbac":          [ { "principal": string, "role": string, "resource": string? } ],
    "identityPools": [ { "name": string, "principals": [string]?, "rbac": [ RbacBody ]? } ]
  }
}
```

Omitted lists are treated as empty. A missing `resource` on an RBAC entry becomes `""`.

### AcceptedResponse

```
{ "requestId": string, "status": "ACCEPTED" | "PENDING_APPROVAL" | RequestStatus, "statusUrl": "/api/v1/requests/{id}", "decisionId": string? }
```

### RejectedResponse

```
{ "requestId": string, "status": "REJECTED", "decisionId": string?, "policyRevision": string?,
  "violations": [ PolicyViolation ], "approvalRequirements": [ ApprovalRequirement ] }
```

### RequestResponse

```
{
  "requestId": string, "status": RequestStatus, "teamId": string, "repositoryId": string, "environment": string,
  "principalId": string, "manifestDigest": string, "planId": string?, "planDigest": string?, "stateVersion": long?,
  "failureReason": string?, "createdAt": instant, "updatedAt": instant, "completedAt": instant?,
  "manifest": Manifest,          // same shape as ManifestRequestBody
  "history": [ { "fromStatus": string?, "toStatus": string, "reason": string?, "eventId": string?, "occurredAt": instant } ]
}
```

### GovernanceDecision

```
{
  "id": string, "requestId": string, "planId": string?,
  "stage": "REQUEST" | "ACTION_PLAN", "type": "ALLOW" | "DENY" | "REQUIRE_APPROVAL" | "ERROR",
  "policyRevision": string,              // release id, "" when none was active
  "policyRevisions": { "<bundle>": rev }, // revision per bundle as reported by OPA
  "configurationVersion": long, "digest": string,
  "matchedPolicies": [string],
  "violations": [ PolicyViolation ], "approvalRequirements": [ ApprovalRequirement ],
  "appliedExceptions": [exceptionId],
  "errorMessage": string?, "opaLatencyMs": long?, "evaluatedAt": instant
}
```

### PolicyViolation and ApprovalRequirement

```
PolicyViolation {
  "policyId": string, "severity": "HARD_DENY" | "DENY", "message": string,
  "resourceType": string, "resourceName": string,
  "bypassable": bool, "exempted": bool, "exceptionId": string?,
  "enforcement": "enforce" | "shadow",
  "disposition": "BLOCKING" | "EXEMPTED" | "WARNING" | "SHADOW" | "DEFERRED" | null,
  "findingKey": string?
}
ApprovalRequirement {
  "policyId": string, "message": string, "resourceType": string, "resourceName": string,
  "enforcement": "enforce" | "shadow"
}
```

`disposition` says what the evaluation did with the violation: `BLOCKING` denies the request, `EXEMPTED` was lifted by
the grant in `exceptionId` (an exception id or a resource exemption rule id), `SHADOW` belongs to a policy in shadow
mode, `DEFERRED` was left to the plan stage at admission because an active resource exemption names it. `severity` is
`HARD_DENY` when the policy accepts no grant. `disposition` and `findingKey` are null on decisions recorded before
contract 3.0. In a `TEAM_QUOTA_EXCEEDED` violation `resourceName` is the quota key (`topics`, `topicPartitions`, ...)
and the message names the metric (`TOPICS`, `TOPIC_PARTITIONS`, ...).

### ProposedPlan

```
{
  "planId": string, "requestId": string, "planDigest": string, "manifestDigest": string, "stateVersion": long,
  "actions": [ { "actionId": string, "resourceType": string, "resourceName": string, "actionType": string, "payload": { k: v } } ],
  "eventId": string, "receivedAt": instant
}
```

### ApprovalCase

```
{
  "id": string, "requestId": string, "stage": "MANIFEST" | "ACTION_PLAN", "roundNumber": int,
  "status": ApprovalStatus, "planId": string?, "targetDigest": string, "manifestDigest": string, "planDigest": string?,
  "requirements": [ {
    "requirementId": string, "requirementVersion": int, "eligibleGroups": [string], "quorum": int,
    "requesterMayApprove": bool, "expiresAfterSeconds": int, "message": string?, "findingKeys": [string],
    "approvals": int, "satisfied": bool
  } ],
  "requirementsDigest": string, "openingEvaluationId": string, "policyReleaseId": string, "requesterId": string,
  "deadlineAt": instant, "createdAt": instant, "completedAt": instant?, "resolutionReason": string?,
  "evidenceExpiresAt": instant?, "revision": long, "processInstanceId": string?
}
```

`approvals` counts distinct principals. `evidenceExpiresAt` is set once the case is approved: past it, the policies no longer accept the approval and ask for a new one.

### ApprovalDetail

```
{
  "approval": ApprovalCase,
  "decisions": [ { "id": string, "requirementId": string, "approverId": string, "verdict": "APPROVE" | "REJECT", "comment": string?, "decidedAt": instant } ],
  "requestStatus": RequestStatus, "teamId": string, "repositoryId": string, "environment": string
}
```

### PolicyConfiguration

```
{ "id": string, "version": long, "content": { ... }, "status": VersionStatus, "comment": string?,
  "createdBy": string, "createdAt": instant, "activatedAt": instant?, "retiredAt": instant? }
```

### PolicyBundleVersion

```
{ "id": string, "bundleName": string, "revision": string, "sha256": string,
  "manifest": { ... bundle .manifest ... }, "testReport": { ... opa test JSON ... },
  "status": VersionStatus, "comment": string?, "uploadedBy": string, "uploadedAt": instant,
  "activatedAt": instant?, "retiredAt": instant?, "failureReason": string? }
```

### PolicyRelease

```
{ "id": string, "revisions": { "changes": rev, "core": rev, "manifests": rev, "naming": rev, "quotas": rev, "resources": rev } }
```

### RevisionDiagnostics

```
{ "releaseId": string?, "match": bool, "ready": bool,
  "bundles": { "<name>": { "expected": rev?, "loaded": rev?, "match": bool } },
  "mode": "local" | "release", "source": string }
```

### ApprovalConfiguration

```
{ "id": string, "version": long, "approverRoles": [string], "requiredApprovals": int, "separationOfDuties": bool,
  "ttlHours": int, "status": VersionStatus, "createdBy": string, "createdAt": instant, "activatedAt": instant? }
```

### PolicyException

```
{ "id": string, "policyId": string, "policySemanticsVersion": string, "constraintKey": string,
  "teamId": string, "subjectType": "PRINCIPAL" | "TEAM", "subject": { "teamId": string } | { "subject": string },
  "scope": { "schemaVersion": 1,
             "environments": { "mode": "ANY" } | { "mode": "EXACT", "ids": [string] },
             "repositories": { "mode": "ANY" } | { "mode": "EXACT", "ids": [string] },
             "resourceType": string?, "resourceSelector": { "type": "ANY" | "EXACT" | "PREFIX", "value": string? },
             "stages": [string]?, "operations": [string]? },
  "validFrom": instant, "expiresAt": instant, "status": "PENDING" | "ACTIVE" | "REVOKED", "revision": long,
  "reviewNote": string?, "reason": string, "createdBy": string, "createdAt": instant,
  "revokedBy": string?, "revokedAt": instant?, "revokeReason": string?,
  "principalId": string?, "environment": string, "resourcePattern": string?, "actionTypes": [string] }
```

The last four fields are the ones the earlier contract had; `subject` and `scope` are what the policies evaluate.

### ResourceExemption

```
{ "id": string, "teamId": string, "resourceType": string, "resourceKey": string, "incarnationId": string,
  "originalRepositoryId": string?, "status": "ACTIVE" | "RETIRED" | "REVOKED", "revision": long,
  "evidenceReference": string, "createdAt": instant, "retiredAt": instant?, "revokedAt": instant?, "revokeReason": string?,
  "rules": [ { "id": string, "resourceExemptionId": string, "policyId": string, "policySemanticsVersion": string,
               "constraintKey": string, "propertyPath": string,
               "comparisonStrategy": "PRESERVE_EXACT" | "MAXIMUM_BOUND" | "MINIMUM_BOUND" | "PERMISSION_SUBSET",
               "toleratedCondition": any, "status": "ACTIVE" | "REMEDIATED" | "RETIRED" | "REVOKED",
               "validFrom": instant, "expiresAt": instant?, "revision": long, "updatedAt": instant } ] }
```

`resourceKey` is the canonical key of the resource (`<environment>/<name>` for a topic). `originalRepositoryId` is
provenance only: the exemption follows the resource inside the team, not the repository.

### TeamConfiguration

```
{ "teamId": string, "version": long, "authorizedPrefixes": [string], "quotas": { "topics": long, ... },
  "allowedRoles": [string], "environments": { ... }, "source": "governance" | "external" | "default",
  "sourceVersion": string?, "syncedAt": instant?, "comment": string?, "updatedBy": string?,
  "createdAt": instant?, "updatedAt": instant? }
```

### TeamConfigurationChange

```
{ "id": long, "teamId": string, "version": long, "content": { ... }, "action": string,
  "changedBy": string, "changedAt": instant, "comment": string? }
```

### TeamUsage

```
{
  "teamId": string,
  "currentByEnvironment":  { "<env>": { "topics": long, ... } },
  "asOfByEnvironment":     { "<env>": instant },
  "reservedByEnvironment": { },
  "repositories": [ ],
  "reservations": [ ]
}
```

### AuditEntry

```
{ "id": long, "occurredAt": instant, "actorId": string, "action": string, "targetType": string,
  "targetId": string, "requestId": string?, "details": { ... } }
```

### DeadLetter

```
{ "id": long, "topic": string, "partition": int, "offset": long, "key": string?, "eventId": string?,
  "requestId": string?, "reason": string, "error": string?, "recordedAt": instant, "resolvedAt": instant? }
```

### ShadowFinding

```
{ "id": long, "decisionId": string, "requestId": string, "planId": string?, "stage": string, "kind": string,
  "policyId": string, "severity": string?, "message": string, "resourceType": string, "resourceName": string,
  "recordedAt": instant, "teamId": string, "repositoryId": string, "environment": string, "principalId": string }
```

## Enumerations

| Type | Values |
|---|---|
| RequestStatus | `RECEIVED`, `STAGE1_DENIED`, `PENDING_APPROVAL_STAGE1`, `SUBMITTED`, `PLAN_PROPOSED`, `PENDING_APPROVAL_STAGE2`, `PLAN_AUTHORIZED`, `EXECUTING`, `RECOVERY_REQUIRED`, `PLAN_REJECTED`, `EVALUATION_ERROR`, `APPROVAL_EXPIRED`, `STALE_PLAN`, `REJECTED_BY_ORCHESTRATOR`, `COMPLETED`, `FAILED`. Terminal: STAGE1_DENIED, PLAN_REJECTED, APPROVAL_EXPIRED, STALE_PLAN, REJECTED_BY_ORCHESTRATOR, COMPLETED, FAILED. |
| ApprovalStatus | `PENDING`, `APPROVED`, `REJECTED`, `EXPIRED`, `CANCELLED`, `SUPERSEDED` (the plan it was opened for was replaced) |
| ApprovalVerdict | `APPROVE`, `REJECT` |
| ApprovalEngine | `LEGACY`, `FLOWABLE` |
| GovernanceStage | `REQUEST` (stage 1, manifest), `ACTION_PLAN` (stage 2, plan) |
| DecisionType | `ALLOW`, `DENY`, `REQUIRE_APPROVAL`, `ERROR` |
| VersionStatus | `DRAFT`, `UPLOADED`, `ACTIVE`, `RETIRED`, `FAILED` |
| Violation severity | `HARD_DENY` (never exemptable or approvable), `DENY` |
| Enforcement | `enforce`, `shadow` |
| Quota keys | `topics`, `topicPartitions`, `schemas`, `identityPools`, `serviceAccounts`, `connectors`, `rbacBindings`, `flinkStatements` |

## Caveats observed while deriving this contract

- **Admin body constraints are annotated but not enforced.** The bodies for exceptions, policy bundles, policy configurations, policy releases and approval configurations carry `@NotBlank`, `@NotNull`, `@NotEmpty`, `@Min` and `@Max`, but their handlers take `@RequestBody` without `@Valid`. Only the manifest and approval decision bodies are validated by Spring. A missing field on an admin body reaches the service, which may answer 400, 409 or 500 depending on what it hits.
- **No pagination.** List endpoints take a `limit` only where noted and return plain arrays. There is no cursor or offset.
- **Two routes for the same diagnostics.** `/admin/policy-bundles/diagnostics` and `/admin/policy-releases/current` return the same RevisionDiagnostics object.
