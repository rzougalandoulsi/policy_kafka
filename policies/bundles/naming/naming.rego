package governance.naming

import data.governance.naming.lib as h

# Topic names (input contract 3.0). Every declared topic is checked while the manifest is admitted, so a new
# non-compliant name is refused early. At the plan stage the effective name of every created or updated topic is
# checked again against the facts the Orchestrator supplied; only there can an existing topic keep an exempted name.

named contains object.union(h.declared("TOPIC", t.name), {"name": t.name, "confirmed": null, "grantKinds": h.both_grant_kinds}) if {
	h.stage_manifest
	some t in input.manifest.topics
}

named contains object.union(h.acted(a), {"name": name, "confirmed": h.fact(a, "before", "name"), "grantKinds": h.grant_kinds(a.operation)}) if {
	some a in h.actions
	a.resource.type == "TOPIC"
	a.operation in {"CREATE", "UPDATE"}
	name := h.fact(a, "after", "name")
	name != null
}

spec(s, policy_id, constraint, msg) := object.union(s, {
	"policyId": policy_id,
	"constraintKey": constraint,
	"propertyPath": "/name",
	"message": msg,
	"details": {"resourceName": s.name, "proposed": s.name, "confirmed": s.confirmed, "legacyStrategy": "PRESERVE_EXACT"},
})

# TOPIC_NAME_PATTERN: every topic name must match the configured pattern.
violations contains h.finding(spec(s, "TOPIC_NAME_PATTERN", "TOPIC_PATTERN", msg)) if {
	some s in named
	not regex.match(h.config.naming.topicPattern, s.name)
	msg := sprintf("topic '%s' does not match pattern %s", [s.name, h.config.naming.topicPattern])
}

# AUTHORIZED_PREFIX_REQUIRED: topics must start with one of the team's authorised prefixes (case-insensitive).
violations contains h.finding(spec(s, "AUTHORIZED_PREFIX_REQUIRED", "AUTHORIZED_PREFIX", msg)) if {
	h.config.naming.requireTeamPrefix == true
	some s in named
	not h.has_authorized_prefix("TOPIC", s.name)
	msg := sprintf("topic '%s' must start with an authorised prefix of team '%s' (%s)", [s.name, h.team_id, prefix_list])
}

# ENV_NAME_RESTRICTION: environment-specific forbidden name patterns.
violations contains h.finding(spec(s, "ENV_NAME_RESTRICTION", "ENV_FORBIDDEN_PATTERN", msg)) if {
	some s in named
	matched := sort({p |
		some p in object.get(h.config.naming, ["environmentRestrictions", h.env, "forbiddenPatterns"], [])
		regex.match(p, s.name)
	})
	count(matched) > 0
	msg := sprintf("topic '%s' is not allowed in environment '%s' (matches %s)", [s.name, h.env, concat(", ", matched)])
}

prefix_list := "none configured" if count(h.team_prefixes("TOPIC")) == 0

prefix_list := concat(", ", h.team_prefixes("TOPIC")) if count(h.team_prefixes("TOPIC")) > 0

# ---- bundle contract

contract_version := "3.0"

approval_requirements := set()

deferred_checks := h.deferred(catalog)

missing_context := h.missing_parameters([["naming", "topicPattern"], ["naming", "requireTeamPrefix"]])

catalog := [
	{"policyId": "TOPIC_NAME_PATTERN", "bundle": "naming", "kind": "VIOLATION", "section": "naming", "severity": "DENY", "bypassable": true, "stages": ["MANIFEST", "ACTION_PLAN"], "resourceType": "TOPIC", "semanticsVersion": "1", "constraintKey": "TOPIC_PATTERN", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY"], "legacyComparisonStrategy": "PRESERVE_EXACT", "evaluationScope": "RESOURCE", "description": "Topic names must match configuration naming.topicPattern."},
	{"policyId": "AUTHORIZED_PREFIX_REQUIRED", "bundle": "naming", "kind": "VIOLATION", "section": "naming", "severity": "DENY", "bypassable": true, "stages": ["MANIFEST", "ACTION_PLAN"], "resourceType": "TOPIC", "semanticsVersion": "1", "constraintKey": "AUTHORIZED_PREFIX", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY"], "legacyComparisonStrategy": "PRESERVE_EXACT", "evaluationScope": "RESOURCE", "description": "Topics must start with one of the team's authorised prefixes when naming.requireTeamPrefix is true."},
	{"policyId": "ENV_NAME_RESTRICTION", "bundle": "naming", "kind": "VIOLATION", "section": "naming", "severity": "DENY", "bypassable": true, "stages": ["MANIFEST", "ACTION_PLAN"], "resourceType": "TOPIC", "semanticsVersion": "1", "constraintKey": "ENV_FORBIDDEN_PATTERN", "acceptedGrantKinds": ["PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY"], "legacyComparisonStrategy": "PRESERVE_EXACT", "evaluationScope": "RESOURCE", "description": "Topic names must not match naming.environmentRestrictions[env].forbiddenPatterns."},
]
