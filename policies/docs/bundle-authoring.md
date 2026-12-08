# Bundle authoring guide

How to change or add a policy in `governance-policies` so that Workflow A accepts it, Workflow B can build it, and
Governance keeps verifying the result. Read `README.md` first for the layout; this guide is the "how" behind the rules
the checks enforce.

## 1. Where a rule lives

| Concern | Bundle | Package(s) | Typical rules |
|---|---|---|---|
| composition, global prohibitions, exception matching | `core` | `governance.core`, `.authz`, `.exceptions`, `.lib` | `RBAC_ADMIN_ROLE_FORBIDDEN` (HARD_DENY) |
| repository ownership, cross-repository conflicts | `manifests` | `governance.manifests` | `RESOURCE_OWNED_BY_OTHER_REPOSITORY`, `REPOSITORY_OWNED_BY_OTHER_TEAM` |
| names and prefixes | `naming` | `governance.naming` | `TOPIC_NAME_PATTERN`, `AUTHORIZED_PREFIX_REQUIRED`, `ENV_NAME_RESTRICTION` |
| team quotas and plan-level limits | `quotas` | `governance.quotas` | `TEAM_QUOTA_EXCEEDED`, `MAX_PARTITIONS_PER_PLAN` |
| per-resource restrictions and roles | `resources` | `governance.resources`, `.rbac`, `.limits` | `RBAC_*_ALLOWED`, `MAX_*`, `TOPIC_RETENTION_LIMIT` |
| destructive changes and approvals | `changes` | `governance.changes`, `.destructive`, `.approval` | the `*_RESTRICTED` plan rules, the `*_REQUIRES_APPROVAL` rules |

A rule goes into the bundle whose owners (`.github/CODEOWNERS`) should review it and whose release cadence it should
share. Moving a rule between bundles is a behaviour-neutral change only if its policy id, severity and `bypassable`
flag stay the same (the catalogue test checks the whole set).

## 2. Roots and packages

- One bundle is one directory `bundles/<name>/` with `.manifest` `{"roots": ["governance/<name>"], "rego_version": 1}`.
  Every package in it is `governance.<name>` or `governance.<name>.<sub>`. `scripts/check-roots.sh` fails on any other
  package, on a root that is a prefix of another, and on a bundle set that is not exactly the six names.
- **No cross-bundle `import`.** Rego functions do not resolve across bundles when each bundle is compiled on its own
  (`opa build -b bundles/<name>`), so a bundle may only import its own packages. `core` reaches the domain bundles by
  dynamic reference (`data.governance[ns].violations`), never by import.
- **`lib.rego` is copied.** Every bundle carries the same helpers under its own package
  (`governance.<name>.lib`). Edit `bundles/core/lib.rego`, then copy it to the other five and fix the first line
  (`package governance.<name>.lib`); `scripts/check-lib-sync.sh` compares everything after the package line.
- `core` must not define rules named `violations`, `approval_requirements`, `deferred_checks`, `missing_context` or
  `catalog` in package `governance.core` itself: `data.governance[ns].<name>` would then refer back to core and OPA
  rejects the composition as recursive. Package `governance.core` exposes `ready` and `policy_catalog`; the two documents
  Governance queries live one level down, in `governance.core.evaluation` (`violations` and `decision`).

## 3. The bundle contract (what core reads)

Every domain bundle exposes, at `governance.<name>`:

| Rule | Type | Meaning |
|---|---|---|
| `violations` | set of findings | every raw finding of the bundle, whatever its effect (`DENY`, `REQUIRE_APPROVAL`, `WARN`), built with `h.finding(spec)` |
| `approval_requirements` | set of requirement objects (`set()` when the bundle has none) | one per approval policy, listing the keys of its enforced findings and bound to the manifest or plan digest |
| `deferred_checks` | set of `{policyId, reason}` | policies that cannot run yet at this stage; `h.deferred(catalog)` derives the plan-only ones |
| `missing_context` | set of strings | what the bundle needs and did not get; `h.missing_parameters([...])` for policy parameters |
| `catalog` | array of catalogue entries | one per policy id the bundle can emit |
| `contract_version` | string `"MAJOR.MINOR"` | the input/output contract the bundle is written against (`docs/contract.md`) |

`governance.core.evaluation` merges the findings of core and of the five bundles, collects everything that is missing
(a bundle, a parameter, a fact of the plan) and returns two documents. `violations` is detection: findings, requirements,
coverage. `decision` runs the same rules and then resolves grants (`core.exceptions`) and approval evidence
(`core.approvals`): a denial no grant lifts blocks, otherwise an unsatisfied requirement asks for approval, otherwise
the outcome is `ALLOW`. An incomplete evaluation is never `ALLOW`. A finding in shadow mode is reported and never
counts. A new document core should read is a contract change and needs an entrypoint in `scripts/build-release.sh`
(`-e`), because `opa build -O1` prunes rules unreachable from the entrypoints.

## 4. Writing a rule

```rego
package governance.naming

import data.governance.naming.lib as h

# POLICY_ID: one line that says what is checked.
violations contains h.finding(object.union(h.acted(a), {
	"policyId": "POLICY_ID",
	"constraintKey": "WHAT_IS_CONSTRAINED",
	"propertyPath": "/name",
	"grantKinds": h.grant_kinds(a.operation),
	"message": sprintf("topic '%s' ...", [name]),
	"details": {"resourceName": name, "proposed": name, "legacyStrategy": "PRESERVE_EXACT"},
})) if {
	some a in h.actions
	h.rtype(a) == "TOPIC"
	a.operation in {"CREATE", "UPDATE"}
	name := h.action_name(a)
	not allowed(name)
}
```

- **Subject**: `h.acted(a)` for an executable action (type, key, incarnation, operation, action id), `h.declared(type,
  name)` for a resource the manifest declares, or `subjectKind` and `subjectKey` written out for a quota, a manifest or
  a repository. The finding key is derived from the policy, the constraint, the stage and the subject: two findings of
  one rule on one subject must differ in `constraintKey` or `propertyPath`.
- **Stage**: `h.actions` is empty outside `ACTION_PLAN`; guard manifest rules with `h.stage_manifest`. List the stages
  in the catalogue entry; a plan-only policy is then declared deferred at admission automatically.
- **The payload is all an action says**: `h.rtype(a)` is the resource type it names, `h.prop(a, "partitions")` a
  property it sets (a string; `h.number` converts; topic configuration keys are `config.<key>`). No confirmed or
  resulting state of the resource exists in the input. An update carries a patch, so a property it does not set
  yields `null` and is not judged: compare only after `!= null`, and never read `null` as a value. What needs the
  state of the team (quotas, partitions a plan adds) reads `input.facts.usage`.
- **Grants**: `grantKinds` lists what may lift the finding. Omit it for a prohibition nothing can lift;
  `h.ordinary_grant_kind` when only an explicit exception may; `h.grant_kinds(a.operation)` when an existing resource
  may also keep an exempted condition (a `CREATE` never gets the legacy kind). For a legacy-capable rule put the
  normalised `confirmed` and `proposed` values and the `legacyStrategy` in `details`: core compares them with the
  exemption's tolerated bound and owns no policy-specific logic. Normalise sentinels first (retention `-1` is
  unlimited, not a small number).
- **Parameters**: read them through `h.config` (global policy parameters, with the team's own under `team`) and list
  the ones the bundle cannot work without in `missing_context := h.missing_parameters([...])`. An absent optional
  parameter is read with `object.get` and a default.
- **Built-ins fail the query**: Governance queries with `strict-builtin-errors`, so a failing built-in (`to_number` on
  text, `object.get` on `null`, an invalid regular expression) is a technical error, not an undefined rule. Guard
  values that can be `null` (`h.fact` and `h.number` do).
- **Approvals**: a finding with `"effect": "REQUIRE_APPROVAL"` in `changes/approval.rego`; `changes.rego` turns the
  enforced ones into one requirement per policy. Quorum, eligible groups and validity come from
  `approvals.requirements[policyId]` with conservative defaults.
- **Order of expressions** does not change semantics in Rego, but Regal asks for expressions that do not depend on the
  loop variable to come before the `some ... in` that iterates (performance). Keep incremental rules of one name
  together (no other rule between two `violations contains` blocks).
- **Format and lint**: `scripts/opa.sh fmt --write bundles tests`, `scripts/lint.sh bundles tests`. The Regal baseline
  (`.regal/config.yaml`) is deliberately short; fix the Rego rather than adding an ignore, and when an ignore is
  unavoidable write the reason next to it.

## 5. Catalogue entry

Every policy id a bundle can emit has exactly one entry in its `catalog`:

```rego
{"policyId": "POLICY_ID", "bundle": "naming", "kind": "VIOLATION", "section": "naming", "severity": "DENY",
 "bypassable": true, "stages": ["MANIFEST", "ACTION_PLAN"], "resourceType": "TOPIC", "semanticsVersion": "1",
 "constraintKey": "WHAT_IS_CONSTRAINED", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY"],
 "legacyComparisonStrategy": "PRESERVE_EXACT", "evaluationScope": "RESOURCE",
 "description": "What the rule checks and which parameter drives it."}
```

- `kind` is `VIOLATION` or `APPROVAL`; `section` is one of `naming`, `rbac`, `limits`, `destructive`, `approvals`,
  `manifests`, `teams`; `stages` lists `MANIFEST` and/or `ACTION_PLAN`.
- `acceptedGrantKinds` is the superset the rule may put on a finding; `bypassable` equals "accepts at least one kind"
  and is `false` for every `HARD_DENY` and every `APPROVAL`. `legacyComparisonStrategy` is `NOT_EXEMPTABLE` unless the
  policy accepts `RESOURCE_LEGACY`. The schema (`contracts/catalog.schema.json`) enforces these relations.
- `semanticsVersion` changes when the meaning of the policy changes incompatibly: grants are bound to it, so existing
  exceptions and exemptions stop applying until they are reviewed. Never reuse a policy id for a different check.
- `tests/core_test.rego` checks that everything a worst-case input emits is catalogued and that the entries are
  consistent. The catalogue holds 21 policies today (16 accept a grant, 2 hard denials, 3 approvals).
- The merged catalogue (`data.governance.core.policy_catalog`) is what `GET /api/v1/admin/policies` relays to the admin
  console: the exception form offers only bypassable ids from it. Nothing in Governance Java needs to change for a new
  policy id; a new parameter needs `PolicyConfigurationService.validate` (policy_kafka) and the console editor.

## 6. Tests

- Unit tests live in `tests/<bundle>_test.rego` (package `governance.<bundle>_test` or `governance.core.<x>_test`)
  and use the shared helpers of `tests/fixtures_test.rego` (`f.request(env, topics, rbac)`, `f.plan(env, steps)` with
  the step builders `f.create_topic`, `f.update_topic`, `f.delete_topic`, `f.grant_role`, `f.remove`, then
  `f.with_parameters`, `f.with_configuration`, `f.exception`, `f.exemption`). Test the rule through the composed
  decision (`f.decide(input)`, `f.blocked(input)`) at least once, and the negative case.
- Coverage threshold 85 % over `bundles/` (`COVERAGE_THRESHOLD`, Workflow A); `opa test` runs with all six bundles
  loaded, so cross-bundle breakage (a bundle that is no longer `ready`) is caught before any build.
- **Behaviour fixtures** (`tests/fixtures/inputs/<name>.json` + `tests/fixtures/expected/<name>.json`) are full
  contract-4.0 inputs with the final decision they must produce. They are evaluated by
  Workflow A against the sources, by Workflow B against the signed artifacts, and by Workflow D against every live
  sidecar, so they are the executable definition of "the release behaves". Add one when a change alters a decision
  outcome: write the input (it must validate against `contracts/v4/input.schema.json`), run
  `scripts/eval-fixtures.sh --update`, **review the diff of `expected/`** and commit both files. Keep fixtures few
  and meaningful (ten today, one per outcome family). Never update expected files to make a failing check pass
  without understanding the change.

## 7. Rolling a new rule out

0. Update `docs/rules-reference.md` (the entry of the policy: what it checks, when, what it reads, an example) and, when
   a helper changes, `docs/lib-reference.md`. They are written by hand and nothing checks them against the code. When
   the rule reads a new input field or returns a new output field, also update policy_kafka's
   `docs/opa-payloads-and-tables.md` (which table feeds or stores each field).
1. Regenerate the rules and bundle inventory page (`scripts/inventory.sh`, output `docs/policy-inventory.html` in
   policy_kafka) and commit it with the change; Workflow A fails when the page is stale.
2. Open the pull request; Workflow A runs `scripts/validate.sh` (fmt, strict check, tests, coverage, roots, lib copies,
   builtins, contract sync, fixtures, schemas, inventory check, Regal, gitleaks, dry-run build per bundle). Run the same
   script locally first; `tests/integration/validate-negative.sh` shows what each check rejects.
3. Merge; Workflow B publishes a candidate with the changed bundle(s) at new revisions and the others unchanged.
4. Soak before enforcing: in Governance, activate a policy configuration version with
   `enforcement: {"POLICY_ID": "shadow"}` in dev and staging; the rule is evaluated and recorded
   (`GET /api/v1/admin/shadow-findings`, metric `governance_shadow_findings_total`) but never blocks. Remove the entry
   to enforce. Shadow mode is a Governance-side switch; the bundle does not change.
5. Promote with Workflow C, verify with Workflow D (`docs/operations.md`).

## 8. Local loop

| Task | Command |
|---|---|
| everything Workflow A runs | `scripts/validate.sh` (`SKIP_LINT=1 SKIP_SECRETS=1` without Docker) |
| only the tests | `test.sh` |
| format / lint | `scripts/opa.sh fmt --write bundles tests`, `scripts/lint.sh bundles tests` |
| unsigned bundles + `dist/release.json` for Compose and the Governance IT | `build.sh [revision]` then `deploy/scripts/upload-release.sh` (policy_kafka) |
| what a fixture decides right now | `scripts/eval-fixtures.sh` (`--update` to rewrite `expected/`) |
| signed build like Workflow B | `scripts/build-release.sh --suffix <yyyyMMdd>.<run>-<sha> --signing-key key.pem [--key-id ID]` |
| the whole publish and promotion flow without an Artifactory | `tests/integration/publish-local.sh`, `tests/integration/promote-local.sh` |

Pitfalls met so far: six optimized bundles need `--partial-namespace governance/<bundle>/partial` and explicit
entrypoints (`build-release.sh` does it); a signed bundle cannot be loaded without a verification key, so the local flow
stays unsigned; `opa test` must ignore `tests/fixtures` and `tests/integration` or the JSON fixtures are merged as data;
`default ready := false` in core is required or the decision object is undefined when a bundle is missing.
