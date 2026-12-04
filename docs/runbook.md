# Runbook

The single operational entry point. Deeper material it points to: `policies/docs/operations.md` (Workflows A to E
step by step, Artifactory layout, re-runs), `deploy/helm/governance/README.md` (chart values, Secret contract),
`docs/adr/0007` to `0010` (why things are the way they are), `docs/admin-ui.md` (console troubleshooting).

## Health
- `GET /actuator/health/readiness` (components `db`, `opa`, `policyRelease`, `workflowEngine`); `GET /actuator/health/liveness`.
- `workflowEngine` is UP when the embedded Flowable engine answers and the three approval process definitions are
  deployed (details: version per definition, `deadLetterJobs`). Dead-letter jobs do not take the replica out of
  rotation; they are alerted on (`governance_workflow_jobs_deadletter`) and recovered as described below.
- `policyRelease` is UP only when OPA runs exactly the expected release (`releaseId`, `match`, `ready`, per-bundle
  expected versus loaded revision in the details). In release mode the expected release is the mounted
  `/etc/governance/release.json`; in local mode it is the ACTIVE set in the database.
- OPA sidecar (release mode): `GET :8282/health` (liveness), `GET :8282/health?bundles&plugins` (readiness: every
  configured bundle downloaded, verified and activated), `GET :8282/metrics`.

## Key metrics (Prometheus, `/actuator/prometheus`)
| Metric | Meaning / alert |
|---|---|
| `governance_opa_evaluation_seconds{stage,outcome}` | duration of one whole evaluation attempt (both passes and the grant lookup); `outcome=ERROR` rising ⇒ OPA or bundle problem |
| `governance_opa_pass_seconds{stage,pass,outcome}` | duration of one OPA query; `pass` is `detection` or `final`, `outcome` is `ok` or `error` |
| `governance_opa_errors_total{stage,code}` | attempts that ended as a technical error, by code (`OPA_UNAVAILABLE`, `POLICY_RELEASE_MISMATCH`, `EVALUATION_INCOMPLETE`, `EVALUATION_INPUT_TOO_LARGE`, ...) |
| `governance_opa_input_size_bytes{stage}`, `governance_opa_findings{stage}`, `governance_opa_grants_selected{stage}` | size of the final input, findings detected and grants supplied per evaluation; watch them against `governance.limits.*` |
| `governance_limits_exceeded_total{limit}` | a size limit refused a manifest (`manifest`) or failed an evaluation attempt (`evaluation-input`, `findings`); see "Size limits" |
| `governance_policy_release_info{releaseId}`, `governance_policy_release_age_seconds` | the release this installation is expected to run and the time since it was selected (-1 when none is recorded) |
| `governance_work_pending`, `governance_work_oldest_age_seconds`, `governance_work_blocked` | durable work waiting, how long the oldest due item has waited (alert when it keeps growing), items that used up their attempts (alert on > 0) |
| `governance_outbox_oldest_age_seconds` | age of the oldest command not yet published; alert when it keeps growing (Kafka unreachable or the relay stopped) |
| `governance_artifacts_purged_total` | evidence contents removed by the retention sweep |
| `governance_messaging_purged_total{table}` | handled inbox rows, published commands and finished work items removed by the messaging retention sweep |
| `governance_decisions_total{stage,type}` | decision mix |
| `governance_policy_revision_match` | 1 OK, 0 OPA runs a different revision than ACTIVE, -1 unknown |
| `governance_outbox_pending` / `governance_outbox_failed` | Kafka publishing backlog / commands whose publication attempts are used up (`kafka_outbox.status = 'BLOCKED'`, alert on > 0) |
| `governance_inbox_retry` / `governance_kafka_deadletters_open` | events stored and not processed yet (`kafka_inbox.status = 'RECEIVED'`; their retries are carried by `governance_work_item`) / dead letters (alert on open > 0) |
| `governance_approvals_pending` | human backlog |
| `governance_approvals_resolved_total{stage,status}` | approval case outcomes |
| `governance_team_slots_held` / `governance_team_slots_waiters` | teams with an apply in flight / requests queued behind them (a waiter count that keeps growing for one team means its slot owner is stuck) |
| `governance_team_slots_recovery`, `governance_execution_outcome_unknown` | executions whose outcome is unknown and the team slots kept for them: alert on > 0, see "Execution recovery" |
| `governance_workflow_instances_active`, `governance_workflow_timers_pending` | running approval processes and their deadline timers |
| `governance_workflow_jobs_deadletter` | engine jobs that exhausted their retries (a deadline whose effects failed): alert on > 0, see "Approval workflow operations" |
| `governance_shadow_findings_total{policyId,kind}` | what a shadow-mode policy would have denied / sent to approval; the soak evidence before flipping it to enforce |
| `kafka_consumer_fetch_manager_records_lag_max` | consumer lag on `response.manifest` |

## Diagnosing a request
1. `GET /api/v1/requests/{id}` → status, `failureReason`, history with event ids.
2. `GET /api/v1/requests/{id}/decisions` → every OPA decision with `policyRevision`, `configurationVersion`, violations, applied exceptions.
3. `GET /api/v1/admin/audit?requestId={id}`.
4. Logs carry `requestId`/`planId` (MDC) and `X-Correlation-Id` for HTTP calls.

## Failure modes
| Symptom | Cause | Action |
|---|---|---|
| 503 `POLICY_EVALUATION_UNAVAILABLE` | OPA down, no active release (local: nothing ACTIVE; release mode: release file missing or its id does not match its revisions), revision mismatch, incomplete evaluation (a bundle, a policy parameter or a fact of the plan is missing: the decision's error message lists it, `policy_evaluation.error_code` is `EVALUATION_INCOMPLETE`), result contract not accepted, incoherent result | `GET /api/v1/admin/policy-releases/current` (`mode`, `source`, per-bundle match), OPA logs; clients retry with the same `Idempotency-Key`; release mode: see "Release mode operations" |
| Request stuck in `SUBMITTED` | Orchestrator (or stand-in) down / outbox not relayed | `governance_outbox_pending`, Orchestrator logs |
| Request `EVALUATION_ERROR` after PLAN_PROPOSED | stage 2 OPA failure; the `PROCESS_PLAN` work item retries with backoff (`governance.work.max-attempts`, v2 shows `VALIDATING_PLAN` with `POLICY_EVALUATION_RETRY`), then the event is quarantined and REJECT_PLAN is sent | fix OPA; resubmit |
| `STALE_PLAN` | confirmed state moved while an approval was pending, or the Orchestrator refused the authorized plan as stale `governance.workflow.max-plan-attempts` times (before that limit a new plan is requested automatically: `REQUEST_REPLANNED` in the audit, reason code `PLAN_STALE_REPLANNING`) | resubmit the manifest (replan) |
| Commands of one team stop leaving | an earlier command of the team is still `PENDING` (being retried); commands leave in `aggregate_sequence` order per team. A `BLOCKED` command holds back the later commands of its own request only | `SELECT id, request_id, status, attempts, last_error FROM kafka_outbox WHERE aggregate_key = '<team>' AND status IN ('PENDING','BLOCKED') ORDER BY aggregate_sequence`; fix Kafka, then set the row back to `PENDING` (or `CANCELLED` when it must not be sent) |
| Dead letter `MESSAGE_ID_REUSED` | an event id arrived again with another content (contract violation by the producer); the first copy stays authoritative | compare the dead letter (`error` holds the second copy) with `kafka_inbox.payload`; report to the Orchestrator team; resolve the dead letter |
| Inbox row `QUARANTINED` | the work item of the event used up its attempts (dead letter `HANDLER_EXHAUSTED`) | `last_error` on `kafka_inbox` and `governance_work_item`; a pending plan was refused at the Orchestrator (`REJECT_PLAN`), resubmit |
| `TEAM_QUOTA_EXCEEDED` although the team "has room" | the figures are the Orchestrator's, team-wide in the environment, and a removal is not credited before it is confirmed (`executionPeak`) | the finding's details carry `before`, `after`, `executionPeak` and the limit; `GET /api/v1/admin/teams/{id}/usage` shows what was last reported |
| Request `PLAN_REJECTED` with `TEAM_QUOTA_EXCEEDED` or an ownership finding right after a 202/200 submission | these are decided at the plan stage since Governance keeps no usage of its own | expected; a dry run shows them before applying |
| Stage 2 `ERROR` "missing usage:<METRIC>" | the plan's facts carry no usage for a metric that has a limit | the Orchestrator must report every limited metric; the evaluation is retried, never treated as unlimited |
| 409 `TEAM_CONFIGURATION_EXTERNAL` on a team edit | the team is owned by an external registry | edit the registry, or save with `source=governance` to take ownership (audited) |
| Request `SUBMITTED` or `PENDING_APPROVAL_STAGE2` with reason code `WAITING_FOR_TEAM_SLOT` | another apply request of the team holds the execution slot | nothing to do: it resumes when the owner reaches a confirmed outcome. Owner in `team_execution_slot`; if the owner is in `RECOVERY_REQUIRED`, see "Execution recovery" |
| Request `RECOVERY_REQUIRED` | the execution command got no acknowledgement in time, or the execution no outcome | "Execution recovery" |
| Dead letters | poison record or handler bug | `GET /api/v1/admin/dead-letters`, fix, `POST /api/v1/admin/dead-letters/{id}/resolve` |
| Case `APPROVED`, request still `PENDING_APPROVAL_*` with reason code `POLICY_EVALUATION_RETRY` | the evaluation that follows the approval failed (OPA, bundle revisions); the vote is kept | fix OPA; the `REVALIDATE_APPROVAL` work item retries by itself. After `governance.work.max-attempts` the request is `FAILED` (`POLICY_EVALUATION_UNAVAILABLE`) and must be resubmitted |
| Request back in `PENDING_APPROVAL_*` after an approval, reason code `APPROVAL_REQUIRED_AGAIN` | the policies still ask for an approval with the evidence in hand: a new requirement, changed approver groups or quorum, or evidence past `governance.workflow.approval-evidence-ttl` | a new case (next round) is open for what is outstanding; it needs its own votes |
| 409 `STATE_CONFLICT` "has no open verdict task" | the approval's process is not waiting for a verdict (dead-lettered deadline, process ended) | `governance_workflow_jobs_deadletter`, "Approval workflow operations" |
| Request stuck in `PENDING_APPROVAL_*` past the TTL | the deadline job dead-lettered (OPA or database failure during expiry) | move the dead-letter job back, see "Approval workflow operations" |
| Bundle `FAILED` (local mode) | OPA could not load it; previous version restored automatically by `verifyActivation` | fix the bundle, upload a new revision. Release mode has no automatic rollback: see "A promotion that never becomes ready" |

## Policy rollout
Two modes (ADR 0008). **Deployed environments run in `release` mode**: the policy set is pinned by
`deploy/helm/governance/releases/<env>.json`, OPA pulls the signed revisions from Artifactory, upload/activate/rollback
answer 409 `POLICY_SOURCE_IS_GIT`, and the console shows the release read-only. Promote with Workflow C (`promote.yml`: verifies the artifacts again, writes the
immutable record `releases/<env>/<releaseId>.json` in Artifactory, opens the release PR), verify with Workflow D
(`verify.yml`: artifacts, every pod's readiness release, sidecar health, fixtures on each sidecar; writes
`releases/<env>/verified/<releaseId>.json`), roll back with Workflow E (`rollback.yml`: only a previously verified
release, rollback event, release PR with the reason); `helm upgrade` rolls the pods and each pod is ready only when its sidecar runs the whole set
(`GET /api/v1/admin/policy-releases/current` shows `mode`, `source`, expected versus loaded per bundle).
`deploy/scripts/post-deploy-check.sh` runs the per-pod check after a deploy. A pod that never becomes ready: `oc logs
<pod> -c opa` (download, signature or activation error), then the readiness details. **Local mode** (Compose, IT):
`policies/build.sh <revision>` builds six bundles and `dist/release.json` → upload each (`POST /api/v1/admin/policy-bundles`, bundle + shared test report) → `POST /api/v1/admin/policy-releases {versionIds}` activates the set atomically (`deploy/scripts/upload-release.sh` does all of it) → watch `GET /api/v1/admin/policy-releases/current` until `match` and `ready` → `POST /api/v1/admin/policy-bundles/rollback?bundle=<name>` restores one bundle if needed. Readiness (`/actuator/health/readiness`, component `policyRelease`) is DOWN while OPA runs anything but the active release, so a replica with a stale bundle receives no traffic. Configuration changes: create a draft, activate, rollback.
The same steps are available in the admin console (`/policy-bundles` upload + activate with a live adoption watcher, `/policy-configurations` with a diff before activation). See `docs/admin-ui.md`.

## Team configuration and shadow mode
`PUT /api/v1/admin/teams/{teamId}` (or the console's Teams page) sets authorised prefixes, quotas and role overrides; it applies to the next evaluation. For single changes use the version-checked endpoints instead (`/api/v1/admin/teams/{teamId}/governance`, `/prefixes`, `/quotas/{metric}`): read the team, send its `ETag` back as `If-Match`, and on 412 read again. A new team is onboarded with `POST /api/v1/admin/teams`; its profile stays `PENDING_REGISTRATION` until the Orchestrator answers `TEAM_REGISTERED` (repeat the same call to send the registration again if the answer was lost). A team whose profile is not `ACTIVE` gets 409 `TEAM_NOT_ACTIVE` on submission; `PATCH .../governance` with `status` suspends or reactivates it. `GET /api/v1/admin/policy-releases/active` shows the release this installation is expected to run (set `GOVERNANCE_POLICY_DEPLOYMENT_REALM` per installation). To soak a policy: create a policy configuration version with `enforcement: {"POLICY_ID": "shadow"}`, activate it, watch `GET /api/v1/admin/shadow-findings?policyId=POLICY_ID` and the metric, then create a version without the entry to enforce.

## Admin console
| Symptom | Cause | Action |
|---|---|---|
| Sign-in fails / loops | `OIDC_ISSUER` differs from the `iss` the provider mints, or the `/oidc/` proxy does not force the issuer Host | `docs/admin-ui.md` → Troubleshooting |
| Signed in, every call 401 | Governance validates another issuer than the token | compare `OAUTH2_ISSUER_URI` with the token in the account menu |
| "No governance role" | token lacks `governance-admin` / `governance-auditor` | identity provider role mapping, `ROLES_CLAIM` |
| Exception form falls back to free text | catalogue 503: OPA down or no active release | diagnostics banner on `/policy-bundles` |
| Every submission answers 503, readiness DOWN, `policy-releases/current` shows one bundle `match: false` | OPA refused that bundle revision (compile error, wrong root) or has not polled yet | local mode: wait one poll interval, then `rollback?bundle=<name>` (`verifyActivation` does it automatically after 90 s); release mode: the pod never became ready, see "Release mode operations" |

## Release mode operations (OpenShift, ADR 0008)

Vocabulary. The **release file** is `deploy/helm/governance/releases/<env>.json` in policy_kafka: the promoted set
(`releaseId`, six revisions with checksums and, since Phase 8, the `keyId` each bundle was signed under). The chart
renders it into the sidecar's `opa.yaml` (one pinned `resource` path and one `signing.keyid` per bundle) and mounts it
for Governance at `/etc/governance/release.json`. A pod is ready only when the sidecar reports every bundle active
**and** Governance's `policyRelease` indicator sees exactly those revisions with `data.governance.core.ready == true`.
The commands used below:

```
oc get pods -l app.kubernetes.io/name=governance -n <ns>                       # READY 2/2 is a serving pod
oc logs <pod> -c opa -n <ns> [--previous]                                       # download, signature, activation errors
oc exec <pod> -c governance -n <ns> -- curl -s localhost:8080/actuator/health/readiness   # policyRelease details
oc exec <pod> -c opa -n <ns> -- wget -qO- 'http://127.0.0.1:8282/health?bundles&plugins'  # sidecar readiness
deploy/scripts/post-deploy-check.sh --base-url <route> --environment <env> --namespace <ns>   # the whole check
```

### Bundle outage: Artifactory unreachable
| Situation | What happens | What to do |
|---|---|---|
| A **new pod starts** (rollout, scale-up, node drain) while Artifactory is unreachable | `/var/opa` is an `emptyDir`, so a new pod has nothing persisted. The sidecar retries the download with its polling backoff (60 to 120 s), its readiness keeps failing, `policyRelease` stays DOWN, the pod receives no traffic. A rollout holds (`maxUnavailable 0`, the old pods keep serving); a deploy through `deploy.yml` is rolled back by `helm --atomic` after its timeout. | Nothing to change on the policy side. `oc logs <pod> -c opa`: 401/403 is the `artifactory-opa-reader` token (expired, rotated, wrong scope), 404 is a revision that no longer exists (see the last row), connection refused or timeout is the egress NetworkPolicy, DNS, proxy or Artifactory itself. Fix the cause; the sidecar recovers on its next poll without a restart. Do not restart the ready pods meanwhile. |
| The **OPA container restarts inside a running pod** (liveness, OOM) | The `emptyDir` survives a container restart: OPA activates the persisted bundles from `/var/opa` (`persist: true`) and becomes ready before Artifactory answers. Governance still compares the loaded revisions with the mounted release file, so a persisted bundle that no longer matches the release keeps the pod not ready. There is no age limit on a persisted bundle (ADR 0008). | `oc logs <pod> -c opa --previous` for the reason (memory limit), then the readiness details. |
| Artifactory becomes unreachable **while pods run** | A failed poll keeps the active bundles; OPA logs the error (bundle plugin status) and keeps retrying; Governance stays ready and decisions continue with the active release. | Nothing degrades until a pod is re-created. Fix Artifactory before any rollout; postpone deploys (they would hold and be rolled back). Alert on the OPA log errors or the sidecar metrics on `:8282/metrics`. |
| A **pinned revision disappears** from Artifactory (retention rule, manual removal: HEAD 404) | Running pods keep serving; every new pod stays not ready. Workflow D's artifact check fails for the environment. | Revisions referenced by any promotion record are never to be removed (ADR 0008). Restore from the Artifactory backup, or roll back to a release whose six artifacts exist (Workflow E re-verifies them first). |

### Signature verification failure
Symptom: the sidecar log shows the download succeeding and the activation failing with a verification error for a
bundle; `/health?bundles` stays failing for that bundle; the pod never becomes ready. Causes, most likely first:
1. The key id the bundle was signed under is not in the chart's `keys` (`signing.keyId`/`signing.publicKey` plus
   `signing.additionalKeys`). Since Phase 8 the release file carries the `keyId` per bundle and `helm template` fails
   with "signed with key id ... neither signing.keyId nor listed under signing.additionalKeys", so this is caught in
   the render check and in `deploy.yml` before any pod rolls.
2. The public key under that id is not the key that signed the bundle: a wrong PEM pasted into the values file, or
   Workflow B switched to a new key without the chart change (see "Signing key rotation").
3. A tampered or truncated artifact. Workflow C and D compare the checksum before the signature, so this would have
   failed there first; treat a signature failure on an artifact whose checksum matches as case 1 or 2.

Checks: the key id is in the `keyid` claim of `<revision>.signatures.json` (attached to the GitHub Release draft of the
candidate, or `tar -xzf <bundle>.tar.gz -O .signatures.json`) and in the release file entry. Compare fingerprints:
Workflow B prints `signing key id ..., fingerprint ...` in its summary; on the chart value run
`openssl pkey -pubin -in key.pub -outform DER | sha256sum | cut -c1-16`. Reproduce locally with
`policies/scripts/verify-artifacts.sh --manifest <record> --verification-keys <dir with <keyId>.pem>`. Never work
around it: no `allow_insecure_tls`, no bundle without `signing`, no unsigned bundle in release mode.

### A promotion that never becomes ready
1. `oc rollout status` holds and `oc get pods` shows the new pods `1/2` or `0/2` while the old ones still serve. A deploy
   run through `deploy.yml` fails after `helm --atomic` rolled it back (10 minutes); Workflow D is then not reached.
2. Find the failing container. `oc describe pod` lists the failing probe. `oc logs <pod> -c opa` tells download,
   signature or activation (compile) errors. The Governance readiness details tell the rest: `releaseId: none` means the
   release file is unreadable or declares an id that does not match its revisions; `match: false` names the bundle whose
   loaded revision differs from the expected one; `ready: false` with `match: true` means core refuses the set (a
   bundle's `contract_version` major differs from core's).
3. Causes, in the order they are normally caught: the release file is malformed or names an untrusted key id (the
   render check and `helm template` fail, nothing rolls); a revision was never published or was removed (404 in the
   sidecar log); a signature failure (above); an incompatible contract major (Workflow A's composition tests prevent it
   for candidates built from one commit, so this points at a hand-edited release file).
4. Recovery. There is no fix-forward inside the cluster. Either repair the input (token, egress, key) and let the sidecar
   recover by itself, or revert the release: `helm rollback` restores the previous release file and OPA configuration
   immediately (next section), then Workflow E records the rollback and points the release file in Git back, otherwise
   the next `deploy.yml` run re-applies the broken file. Finish with Workflow D or `post-deploy-check.sh`.

### Rollback procedure
Policy rollback (release file) and application rollback (image) are independent; roll back only what broke.
1. Pick the target: a release that was promoted to this environment **and** verified by Workflow D, that is both
   `releases/<env>/<id>.json` and `releases/<env>/verified/<id>.json` exist in Artifactory. List candidates with the
   storage API (`GET <ARTIFACTORY_URL>/api/storage/<repo>/releases/<env>/verified?list&deep=0`) or read the events under
   `releases/<env>/events/`. Workflow E refuses anything else.
2. Run Workflow E (`rollback.yml` in the policy repository) with `environment`, `targetReleaseId` and a `reason`. It
   re-verifies the six artifacts (existence, checksum, signature, fixtures), writes
   `releases/<env>/events/<ts>-rollback-<id>.json` and opens a pull request on
   `deploy/helm/governance/releases/<env>.json` in policy_kafka. Rollback PRs are never auto-merged.
3. Review and merge the PR. `deploy.yml` rolls the pods (readiness-gated, `maxUnavailable 0`) and hands over to
   Workflow D, which verifies the environment and re-marks the release.
4. Incident shortcut when the PR path is too slow: `helm history governance -n <ns>` then
   `helm rollback governance <revision> -n <ns> --wait`. Helm restores the previous rendered ConfigMaps (release file
   and OPA configuration) at once; the pods roll back under the same readiness gate. Still run Workflow E afterwards:
   until its PR merges, Git says one release and the cluster runs another, and any `deploy.yml` run re-applies Git.
5. Application rollback: `helm rollback` to the previous Helm revision, or run `deploy.yml` with `image_tag` set to the
   previous sha. The release file is untouched by either.

### Signing key rotation
Where the keys live. Workflow B signs with the private key in the `artifactory-publish` environment secret
`OPA_BUNDLE_SIGNING_KEY` under the id `OPA_BUNDLE_SIGNING_KEY_ID` (default `governance-policies`); the id is written
into the signature claims and copied into every release manifest entry (`keyId`). Workflows C, D and E verify with
the public keys in the repository variables `OPA_BUNDLE_SIGNING_PUBLIC_KEY` (`OPA_BUNDLE_SIGNING_KEY_ID`) and, during a
rotation, `OPA_BUNDLE_SIGNING_PUBLIC_KEY_PREVIOUS` (`OPA_BUNDLE_SIGNING_KEY_ID_PREVIOUS`). The chart trusts
`signing.keyId`/`signing.publicKey` plus every entry of `signing.additionalKeys`, and the sidecar verifies each bundle
with the key id its release entry names. Only public keys are ever in Git. A rotation is therefore "two keys trusted,
then one":
1. **Generate** the new pair where the private key is to be kept (plan assumption 6):
   `openssl genrsa -out new.pem 3072 && openssl rsa -in new.pem -pubout -out new.pub`. Choose the new id, for example
   `governance-policies-2027`, and record the fingerprint (`openssl pkey -pubin -in new.pub -outform DER | sha256sum`).
2. **Trust the new key everywhere before anything is signed with it.** Chart: add
   `signing.additionalKeys.<new id>: <new.pub>` to `values-dev.yaml`, `values-staging.yaml` and
   `values-production.yaml`, run `deploy/helm/scripts/render-check.sh`, merge, deploy each environment (the pods roll,
   behaviour is unchanged because every release still names the old id). Policy repository variables: copy the current
   public key and id into `OPA_BUNDLE_SIGNING_PUBLIC_KEY_PREVIOUS` / `OPA_BUNDLE_SIGNING_KEY_ID_PREVIOUS`, then set
   `OPA_BUNDLE_SIGNING_PUBLIC_KEY` to `new.pub` and `OPA_BUNDLE_SIGNING_KEY_ID` to the new id. Workflows C, D and E now
   accept both.
3. **Switch Workflow B.** Replace the environment secret `OPA_BUNDLE_SIGNING_KEY` with `new.pem` (the id variable
   already changed in step 2). Run `publish.yml` manually with `bundles: all` and a reason: the candidate has all six
   revisions signed under the new id. An incremental run before that full one fails on purpose: the smoke refuses a
   candidate that mixes key ids, because `opa run` verifies with one key. From now on every candidate carries the new id.
4. **Promote** that candidate through dev, staging and production with Workflows C and D as usual. Each environment's
   release file now names the new id per bundle, and `helm template` checks the id against the chart's keys.
5. **Retire the old key.** When no release file references the old id (`grep -l keyId deploy/helm/governance/releases/*.json`
   and look at the ids) and no rollback target signed with it is still wanted: move the chart to
   `signing.keyId: <new id>` / `signing.publicKey: new.pub`, remove the old entry from `additionalKeys`, clear the
   `_PREVIOUS` variables, destroy the old private key. Keep the old public key under `additionalKeys` (and in
   `_PREVIOUS`) for as long as a rollback to an old-key release must remain possible: Workflow E re-verifies with the
   trusted-keys directory. Record date, ids and fingerprints in the policy repository's `contracts/CHANGELOG.md` or
   release notes.
Proof of the mechanics without an Artifactory: `policies/tests/integration/publish-local.sh` step 5 and the rotation case
of `deploy/helm/scripts/render-check.sh`.

### Exceptions after the upgrade to explicit scopes
Migration V14 turns every stored exception into a grant with a selector: a literal resource pattern becomes `EXACT`, a
trailing `*` becomes `PREFIX`, a lone `*` becomes `ANY`. An exception whose pattern is any other glob has no equivalent
selector: it is kept with status `PENDING` and a review note, and applies to nothing. After the upgrade:

```sql
SELECT id, team_id, policy_id, resource_pattern, expires_at, review_note FROM policy_exception WHERE status = 'PENDING';
```

For each row still needed, create the exact or prefix exceptions that cover the intended resources
(`POST /api/v1/admin/exceptions`) and revoke the pending one (`POST /api/v1/admin/exceptions/{id}/revoke`). Until then
the requests it used to let through are denied by the policy it covered.

### Contract major bump (input/output contract N to N+1)
Core requires every bundle's `contract_version` major to equal its own, and a release is promoted as one set, so the
six bundles move together; "domain bundles first" is not an option here.

**When the queried documents keep their path** (a renamed or removed field), order:
1. **Governance first.** `OpaInputAssembler` emits N+1, `OpaInputContractTest` validates against the N+1 schema in
   `contracts/opa/`, `governance.opa.supported-contract-majors` lists N and N+1. Deploy to every environment; the running
   bundles still declare N and stay accepted.
2. **Policies second, in one release.** One pull request in the policy repository bumps `contract_version` in all six
   bundles, updates the schemas and `contracts/CHANGELOG.md`, adapts rules, tests and fixtures
   (`scripts/eval-fixtures.sh --update`, review the diff). Workflow A proves the composed set is `ready` and every
   fixture still evaluates; Workflow B publishes a candidate with six new revisions; Workflows C and D promote it
   environment by environment. Until the promotion reaches an environment, that environment keeps evaluating N.
3. **Governance last.** Once every environment runs an N+1 release, drop N from `supported-contract-majors` in a later
   Governance release.

**The 2.0 to 3.0 move is different**: Governance 3.0 queries `governance.core.evaluation.violations` and `.decision`,
which a 2.0 release does not have, and a 3.0 release no longer has `governance.core.decision`. There is no window in
which both sides accept both. Per environment: promote the 3.0 policy release and deploy the Governance build that
speaks 3.0 in the same change window (in release mode both arrive with one chart upgrade: the release ConfigMap and the
image). Between the two, every evaluation is `ERROR` (503 on the synchronous API, retried by the work queue for
requests in flight); nothing is authorized on a mixed pair. Plans proposed before the upgrade carry no stored facts
and cannot be decided afterwards (`EVALUATION_INCOMPLETE`, missing `facts`): cancel and resubmit those requests.

**The 3.0 to 4.0 move** (ADR 0013: an action is a verb and a payload, no before/after facts) is of the same kind. The
paths are unchanged, but a 3.0 bundle needs `facts.actionFacts`, which a 4.0 input no longer carries, and Governance
4.0 refuses a result that declares major 3. Per environment, promote the 4.0 policy release and deploy the Governance
build in the same change window; between the two every evaluation is `ERROR` and nothing is authorized. Plans proposed
before the upgrade are still evaluated: the resource type is taken from the old field and the stored per-action facts
are ignored. The backend must send `payload.resourceType` in every action and `usage.TOPIC_PARTITIONS` in every plan:
a plan with an untyped action is refused (`PLAN_REJECTED`, reason code `PLAN_CONTRACT_VIOLATION`), and a plan without
that usage fact cannot be decided (missing context `usage:TOPIC_PARTITIONS`).

While the two code bases share one repository, `policies/scripts/check-contract-sync.sh` keeps the two schema copies
identical; after the extraction Governance pins a published contracts version (`policies/docs/contract.md`).

## Approval workflow operations (ADR 0011, ADR 0012)
Approvals run on the embedded Flowable engine: definitions under `governance/src/main/resources/processes/`, state
in the `ACT_*` tables of the governance database, deadlines as engine timer jobs, `approval_case` and
`approval_action` as the public record and the evidence. The process ends with the human outcome; what follows an
approved case is the `REVALIDATE_APPROVAL` work item (`governance_work_item`).

- **Upgrade to this version.** V15 converts `approval_request` / `approval_decision` into cases and votes; the old
  tables stay, unread. `governance.workflow.engine` / `GOVERNANCE_WORKFLOW_ENGINE` no longer exists: remove it from
  values files (an unknown property is ignored). Open approvals keep working: instances started on the earlier
  definitions finish through the same handlers (`ApprovalWorkflowIT.instancesStartedOnTheFirstDefinitionsFinishUnderThisBuild`),
  and pending approvals that had no process instance (legacy mode) get one at startup (audit `APPROVAL_ADOPTED`).
  Check after the first start: `SELECT count(*) FROM approval_case WHERE status_projection = 'PENDING' AND flowable_process_instance_id IS NULL` is 0.
  A converted approval that recorded no approval policy carries one generic requirement (`APPROVAL`); once approved,
  the evaluation that follows does not recognise it and opens a normal round for the real requirements.
- **Approver settings.** Defaults come from the active approval configuration; `approvals.requirements.<policyId>`
  (and `approvals.defaults`) in the policy configuration override them per approval policy. A change applies to
  cases opened afterwards, and to the evaluation that follows an approval: raising a quorum while a case is open
  makes that evaluation ask for another round.
- **Stuck after approval.** `SELECT id, status, attempt_count, last_error_code FROM governance_work_item WHERE work_type = 'REVALIDATE_APPROVAL' AND status <> 'DONE'`.
  `READY` with a rising attempt count is retrying; `BLOCKED` means the budget was spent and the request was failed.
- **Dead-letter job** (`governance_workflow_jobs_deadletter > 0`): a deadline whose effects (request transition,
  REJECT_PLAN outbox row) failed three times. The Orchestrator still holds the plan. Fix the
  cause (OPA is not involved in expiry; look for database errors in the `gov-workflow-*` thread logs), then move the
  job back: from a JVM with the engine, `managementService.createDeadLetterJobQuery().list()` and
  `managementService.moveDeadLetterJobToExecutableJob(jobId, 3)`; or, as a last resort, cancel the approval through
  the normal path by letting the Orchestrator finish the request. Never edit `ACT_*` rows by hand.
- **Approval without an open task** (409 on a verdict): the process is not at the verdict task. List
  `runtimeService.createProcessInstanceQuery().processInstanceBusinessKey(approvalId)` and its jobs; a dead-lettered
  job is the usual cause (above).
- **Changing a BPMN file**: keep process ids and variable names stable (variables are append-only), reference only
  delegate beans that exist in both the old and the new image (ship new beans one release before the BPMN that uses
  them, remove beans one release after their last reference), never edit the shared sub-process contract (in/out
  variables) incompatibly: a call activity binds to the latest sub-process version when it is reached. Startup
  deploys a new version only when the XML changed; running instances finish on their version
  (`ApprovalWorkflowIT.inFlightInstancesStayOnTheirDefinitionVersionAfterAnUpgrade`). Instances are never migrated
  automatically; an explicit, reviewed `ProcessInstanceMigrationBuilder` script with a dry run is the only way.
- **Rollback of the application image** redeploys the previous XML as a *new* version; instances started on the
  newer version keep running on it, which is why delegate beans may only be removed one release after their last
  BPMN reference. Historical definitions and deployments are never deleted.
- **Schema**: the engine creates/upgrades `ACT_*` at startup (locked on every start after the first); Flyway owns
  the rest. `\dt act_*` and `SELECT * FROM act_ge_property` show the engine schema version. Never add `ACT_*` to
  Flyway, never create Governance tables through Flowable. History is cleaned nightly after 365 days
  (`flowable.history-cleaning-after`); `audit_event` is the audit trail and is never cleaned by the engine.
- **Shutdown**: the executor stops accepting jobs and waits up to 20 s for running ones; in the `openshift` profile
  acquired jobs are handed back (`unlock-owned-jobs`) and replicas take turns acquiring (`global-acquire-lock-enabled`).

## Resource exemption lifecycle
Exemption rules change only from confirmed execution results. To see why a rule did or did not change after a
request: `SELECT action, change_summary FROM audit_event WHERE request_id = '<id>' AND action LIKE 'RESOURCE_EXEMPTION%'`.
`RESOURCE_EXEMPTION_UPDATE_NOT_CONFIRMED` carries the reason: the action failed or has no result, the backend reported
another incarnation or another value, or the rule changed after the evaluation (`RULE_CHANGED_SINCE_EVALUATION`; the
next plan on that resource proposes again). A `RECONCILE_EXEMPTIONS` work item that is `BLOCKED` did not run: the rules
are unchanged, which is the safe side (a bound that was not tightened still refuses anything worse than before).

## Execution recovery
A request in `RECOVERY_REQUIRED` (reason code `EXECUTION_OUTCOME_UNKNOWN`) had its execution command dispatched and
Governance does not know what became of it. Its team's slot is kept on purpose: every other apply request of the team
waits (`WAITING_FOR_TEAM_SLOT`) until the outcome is known. Nothing is redispatched automatically.

- **See it.** `SELECT r.id, r.team_id, a.id, a.status, a.command_id, a.plan_id, a.expires_at, a.last_status_query_at FROM execution_authorization a JOIN governance_request r ON r.id = a.request_id WHERE a.status = 'OUTCOME_UNKNOWN'`;
  `SELECT * FROM team_execution_slot WHERE state <> 'IDLE'`; `SELECT * FROM team_slot_waiter ORDER BY team_id, enqueued_at`.
- **What resolves it by itself.** The backend's outcome event arriving late, or its answer to `GET_PLAN_STATUS`
  (sent every `governance.execution.status-query-interval`): `COMPLETED` or `FAILED` ends the request, `EXECUTING`
  puts it back in `EXECUTING`, a plan never executed ends it as `REJECTED_BY_ORCHESTRATOR` with reason code
  `EXECUTION_NOT_STARTED`. Audit actions `EXECUTION_OUTCOME_UNKNOWN`, `EXECUTION_STATUS_REPORTED`.
- **When it does not.** The backend is down, or answers `UNKNOWN_PLAN` (it lost the plan). Restore the backend first.
  If the plan is really gone, establish what was executed from the backend's own records before anything else; only
  then close the request by hand, in one transaction: set the authorization to `COMPLETED` (or `INVALIDATED` when
  nothing ran), the request to `COMPLETED` / `FAILED`, and the slot to `IDLE` with its owner columns null. The
  recovery sweep then hands the idle slot to the oldest waiting request at its next run.
- **A team that seems blocked without recovery.** The slot owner is `SUBMITTED` and the Orchestrator has not answered:
  the planning command is sent again every `governance.execution.planning-timeout` (audit `PLAN_REQUEST_RESENT`).
  The owner can be cancelled through the API as long as no execution command was issued, which frees the slot.
- **Upgrade to this version.** V16 gives the slot of each team to its oldest request already past admission; the
  other in-flight requests of that team finish under the earlier rules. Governance and the Orchestrator must both
  speak contract version 2 before this version is deployed.

## Size limits
Going past a limit is always an explicit answer with the measured size and the limit. Nothing is shortened to fit: a
manifest, an OPA input or a finding list cut short would be decided on as if it were complete.

| Limit (setting, default) | What happens past it |
|---|---|
| Request body (`spring.codec.max-in-memory-size`, 8MB) | 413 `PAYLOAD_TOO_LARGE`; nothing is stored |
| Manifest (`governance.limits.max-manifest-size`, 1MB of JSON) | 413 `MANIFEST_TOO_LARGE` with `details.size` and `details.limit`; nothing is stored |
| OPA input of one pass (`governance.limits.max-evaluation-input-size`, 4MB) | the attempt fails with `EVALUATION_INPUT_TOO_LARGE` |
| Findings of the detection pass (`governance.limits.max-findings`, 5000) | the attempt fails with `FINDINGS_LIMIT_EXCEEDED` |
| OPA answer (`spring.codec.max-in-memory-size`) | the attempt fails with `OPA_RESULT_TOO_LARGE` |

The same manifest or plan gives the same sizes on every attempt, so a size error is not retried: the attempt is
recorded (`policy_evaluation.error_code`), the request ends at once as `FAILED` with the error code as its reason code
(`EVALUATION_INPUT_TOO_LARGE`, `FINDINGS_LIMIT_EXCEEDED` or `OPA_RESULT_TOO_LARGE`), a plan under evaluation is refused
at the Orchestrator and the team slot is freed. On `/api/v1` the submission is answered 422 with that code. It never
becomes an authorization. Any other technical error (OPA unreachable, bundles not ready) is still retried up to
`governance.work.max-attempts` and then ends as `FAILED` / `POLICY_EVALUATION_UNAVAILABLE`.

When `governance_limits_exceeded_total` moves, either the manifest is abnormal (ask the team to split the repository)
or the limit is too low for a legitimate plan: raise it together with OPA's memory and
`governance.opa.response-timeout`, after checking `governance_opa_input_size_bytes`. The request must be submitted
again afterwards. A plan event that ended this way is also listed in the dead letters with the error code as reason.

## Evidence retention
Request evidence lives in `request_artifact` (submitted manifest, plans, OPA inputs and results, approval evidence,
execution results). By default nothing is ever removed. Setting `governance.retention.evidence`
(`GOVERNANCE_EVIDENCE_RETENTION`, an ISO-8601 duration such as `P400D`) turns the sweep on
(`governance.retention.sweep-interval`, hourly):

- the evidence of a request that ended gets `retain_until` = end of the request + the duration;
- past that date the content is removed and the row stays with its digest, type, size and `purged_at`; one audit event
  `EVIDENCE_PURGED` is written per batch.

Never touched: requests that are not finished, and finished requests that still have a work item not `DONE` (for
example a blocked `RECONCILE_EXEMPTIONS`; resolve it first). A date once given is kept, so changing the duration applies
to requests that end afterwards; to shorten it for existing rows, update `retain_until` by hand. Decisions, findings,
approval cases and votes, the authorization ledger and the audit trail are separate tables and are not purged. The
engine's own approval history is cleaned by `flowable.history-cleaning-after` (365 days) and nothing in Governance reads
it after a case is closed.

### Messaging rows
The inbox, the outbox and the work queue keep every row by default. Setting `governance.retention.messaging`
(`GOVERNANCE_MESSAGING_RETENTION`, for example `P90D`) removes, for requests that ended that long ago and have no work
left: inbox rows already handled (`PROCESSED`, `IGNORED`), commands already `PUBLISHED` or `CANCELLED`, and work items
`DONE`. Rows still open (an event not handled, a quarantined event, a pending or blocked command, work not done) are
never removed, whatever their age. One audit event `MESSAGING_PURGED` is written per sweep that removed something.

The inbox is what recognises a redelivered event, so the duration must be longer than the retention of
`response.manifest`: past it Kafka cannot redeliver the event. An event replayed by hand after its row was removed
is handled as new and ignored, because its request has ended.

The duration is the organization's decision; there is no default on purpose.

## Security notes
- Local stack: OPA has no published port; its bundle endpoint on Governance is guarded by `OPA_BUNDLE_TOKEN` and must stay off the public network.
- Release mode: the OPA Data API binds `127.0.0.1:8181` inside the pod, the diagnostic listener on 8282 serves health and metrics only and is reachable from the monitoring namespace alone (NetworkPolicy); the sidecar reads Artifactory with a read-only token from a Secret; bundle signatures are verified against public keys that live in the chart values (private keys never reach Git: `gitleaks git` over the whole history is part of Phase 8's checks and of `ci.yml`).
- Kafka credentials per service (`deploy/kafka/acls.sh`): only `governance` can write `requests.manifest`.
- Secrets via environment (`deploy/.env.example`); use TLS listeners (`SASL_SSL`) and a real issuer in production.
