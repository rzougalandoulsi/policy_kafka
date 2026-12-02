# OPA input/output contract

`input.schema.json` and `output.schema.json` describe contract **2.0** between Governance (`OpaInputAssembler`) and the
policy bundles (`data.governance.core.decision`). Both files are packaged into the `contracts` jar under `opa/` so the
Governance unit test `OpaInputContractTest` validates the assembled input against the same document the policy
repository will validate its fixtures with (Workflow A).

Rules of the road:
- additive changes (new optional fields, new quota keys) bump the minor; renamed or removed fields bump the major;
- a major bump ships Governance first (it must accept both majors, see `governance.opa.supported-contract-majors`),
  then the domain bundles, then core;
- the Rego side declares the version in every bundle's `contract_version`; core refuses to be `ready` when majors differ.

## Contract 3.0 (published, not yet evaluated)
`v3/input.schema.json`, `v3/detection.schema.json` and `v3/decision.schema.json` describe the two-document contract of
the target architecture (`data.governance.core.evaluation.violations` and `.decision`). They are copies of
`policies/contracts/v3/` (kept equal by `policies/scripts/check-contract-sync.sh`) and are packaged in the contracts jar
under `opa/v3/`. Governance starts using them in Phase 4 of `.claude/plans/libre-service-target-alignment.plan.md`.
