package governance.core

import data.governance.core.authz

# Composition of the six independently versioned bundles (contract 3.0). The evaluation documents Governance queries
# live in governance.core.evaluation; this package only says which bundles are loaded and whether the set is usable.
# Core references the five domain bundles dynamically (never imports them), so a missing or incompatible bundle shows
# up as `ready == false` instead of a compile error.
#
# Core must not define rules named violations, approval_requirements, deferred_checks, missing_context or catalog in
# this package: data.governance[ns].<name> would then refer back to core and OPA rejects the composition as recursive.

contract_version := "3.0"

required := ["manifests", "naming", "quotas", "resources", "changes"]

bundle_contract(ns) := data.governance[ns].contract_version

loaded(ns) if bundle_contract(ns)

major(v) := split(v, ".")[0]

compatible(ns) if major(bundle_contract(ns)) == major(contract_version)

missing contains ns if {
	some ns in required
	not loaded(ns)
}

incompatible contains ns if {
	some ns in required
	loaded(ns)
	not compatible(ns)
}

default ready := false

ready if {
	count(missing) == 0
	count(incompatible) == 0
}

bundles[ns] := bundle_contract(ns) if {
	some ns in required
	loaded(ns)
}

# Revisions of every bundle OPA has loaded (empty under `opa test`).
revisions[name] := b.manifest.revision if some name, b in data.system.bundles

bundle_catalog(ns) := c if {
	c := data.governance[ns].catalog
} else := []

# Merged policy catalogue served through GET /api/v1/admin/policies (data.governance.core.policy_catalog).
policy_catalog := array.concat(authz.catalog, [c | some ns in required; some c in bundle_catalog(ns)])

catalog_ids contains p.policyId if some p in policy_catalog
