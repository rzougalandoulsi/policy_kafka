# ADR 0012: Alignment with the Libre Service target specifications (v1.1)

Date: 2026-12-02. Status: accepted. Supersedes ADR 0010; amends ADR 0005, 0009 and 0011.

## Context
Three target specifications dated 2026-12-01 describe where the platform is going:
`docs/libre-service-governance-data-model.md`, `docs/libre-service-governance-architecture-diagrams-corrected.md` and
`docs/libre-service-opa-architecture-fr.md`. They were written without access to this repository. Most of what they ask
for either exists under another name or is missing; a few points reverse decisions recorded in earlier ADRs. The gap
analysis and the phase plan are in `.claude/plans/libre-service-target-alignment.plan.md`.

## Decision
The specifications are adopted as the target, with the following choices where they left a question open or where this
repository already had an answer.

1. **Existing data is preserved.** New Flyway migrations (V8 and later) add the target tables and migrate rows; the old
   tables go in the last phase. V1 to V7 are not rewritten.
2. **Orchestrator and Processor stay simulated.** The simulators are the executable contract for the capabilities the
   specifications require from the backend (resource incarnation ids, state token, per-action facts (withdrawn by
   ADR 0013: an action is a verb and a payload), fencing, plan
   status and context queries, team registration). The requirements for the real owners live in
   `docs/orchestrator-integration.md`.
3. **Global policy parameters move into bundle data.** Thresholds, naming patterns and role lists become static data
   of the bundle that uses them; per-team values go to `team_governance_config.policy_parameters`. The per-policy
   shadow switch stays in Governance as its own small table. `policy_configuration` is retired.
4. **Quotas stay scoped per team and environment**, expressed as `scope_key = ENV:<environmentId>` in
   `quota_definition`. The specification's default (one allocation across every environment) would let development
   topics consume a production allocation.
5. **Flowable keeps the application schema** (ADR 0011). The specification's requirement is one datasource and one
   transaction manager, which holds; moving `ACT_*` to another schema would need a data move for no functional gain.
6. **Bundle promotion keeps immutable references plus a rollout** (ADR 0008). The French document lists this as the
   simpler alternative to mutable Artifactory channels with a `PROMOTING` gate; that gate is not built.
7. **The new REST contract is published as `/api/v2`** while `/api/v1` keeps its present statuses for one release,
   because the status model and the synchronous 422 on denial both change.
8. **Approval release becomes asynchronous.** Completing an approval commits the task, the vote and a work item; the
   OPA revalidation and the authorization run afterwards in their own short transactions. This reverses the
   synchronous release of ADR 0011.

Vocabulary: where the documents disagreed, the data-model names win (`PRESERVE_EXACT`, `MAXIMUM_BOUND`,
`MINIMUM_BOUND`, `PERMISSION_SUBSET`, `NOT_EXEMPTABLE`; `requirementVersion`, `eligibleGroups`, `requesterMayApprove`,
`expiresAfterSeconds`, `target`; `toleratedCondition`; `acceptedGrantKinds`, `legacyComparisonStrategy`). Release
manifest keys are the short bundle names (`core`, `naming`, ...), as in `provenance.bundles`. The documents were
edited accordingly.

## Consequences
- **ADR 0010 is superseded.** Governance stops consuming `teams.repo.manifest`; `repository_usage`,
  `quota_reservation` and the usage classes are removed once the plan response carries usage facts and the team
  execution slot exists (Phase 6). Until then they stay in place. Done on 2026-12-03, with the consequence chosen by
  the user that the quota, repository ownership and resource conflict checks are decided at the plan stage (no
  context query at admission): a submission is no longer refused synchronously for them. The tables themselves were
  dropped in Phase 7 (V17) with `approval_request`, `approval_decision` and `team_configuration`.
- **Status names.** The internal status names stay until `/api/v1` is retired (user decision of 2026-12-03); `/api/v2`
  already answers with the target names through the projection. Two statuses were added, `EXECUTING` and
  `RECOVERY_REQUIRED`.
- **ADR 0005** (environment-scoped confirmed state): `repository_state` goes with the usage snapshot; freshness is the
  Orchestrator's state token.
- **ADR 0009**: team configuration becomes normalised tables with a revision; `team_configuration_history` is replaced
  by `audit_event` and the evaluation artifacts.
- **ADR 0011**: the legacy and shadow engine modes and the synchronous release are removed in Phase 5; approval
  requirements come from OPA. `approval_configuration` was kept after all, as the source of the default approver
  settings handed to the policies (`approvals.defaults`): the admin console edits it, and it goes with
  `policy_configuration` when the console is reworked (Phase 7). Phase 7 kept both tables and their console pages:
  replacing them by static bundle data would make every parameter change a policy release, which is a product
  decision still open. They are versioned, audited and part of the configuration recheck before authorization.
- **Phase 7 hardening.** Size limits are explicit refusals or explicit technical errors, never truncation
  (`governance.limits.*`). Evidence retention is off unless a duration is configured (`governance.retention.evidence`);
  the purge keeps digests and never touches unfinished requests. Handled inbox rows, published commands and finished
  work items have their own optional retention (`governance.retention.messaging`); decisions, findings, approval
  cases, votes, status history and the audit trail are the record of what was decided and have none. A size error
  ends the request at once with its own reason code instead of using the retry budget. `team_configuration_history` is kept (the team
  history endpoint serves it).
- The OPA contract moves to major 3 (two documents, `evaluation/violations` and `evaluation/decision`); all six
  bundles move in one release (ADR 0007). Major 4 (ADR 0013) removes the per-action before/after facts.
- Production use of resource exemptions waits for the real backend to prove incarnation continuity; without an
  incarnation id an exemption never applies.

## Phase 0 changes made with this ADR
The Helm ConfigMap is rendered as one merged document (a `governance:` key in `governance.config` used to appear
twice and stop Spring at startup); the root workflows trigger on `master` as well as `main`; the admin UI accepts only
same-origin paths as a post-login target; the scheduled jobs share a pool of four threads.
