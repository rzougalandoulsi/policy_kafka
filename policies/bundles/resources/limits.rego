package governance.resources.limits

import data.governance.resources.lib as h

# Per-resource limits. Declared topics are checked while the manifest is admitted; at the plan stage the effective
# state of every created or updated topic is checked (an update may carry only a patch, the Orchestrator supplies the
# resulting values). Retention is normalised first: -1 means unlimited and is larger than any limit.

unlimited := 9223372036854775807

retention(x) := unlimited if h.number(x) == -1

retention(x) := h.number(x) if h.number(x) != -1

manifest_retention(t) := retention(t.retentionMs) if {
	object.get(t, "retentionMs", null) != null
} else := retention(t.config["retention.ms"]) if {
	is_object(t.config)
} else := null

topics contains object.union(h.declared("TOPIC", t.name), {
	"name": t.name,
	"partitions": t.partitions,
	"retention": manifest_retention(t),
	"confirmed": {"partitions": null, "retention": null},
	"grantKinds": h.both_grant_kinds,
}) if {
	h.stage_manifest
	some t in input.manifest.topics
}

topics contains object.union(h.acted(a), {
	"name": h.action_name(a),
	"partitions": h.number(h.fact(a, "after", "partitions")),
	"retention": retention(h.fact(a, "after", ["configuration", "retention.ms"])),
	"confirmed": {
		"partitions": h.number(h.fact(a, "before", "partitions")),
		"retention": retention(h.fact(a, "before", ["configuration", "retention.ms"])),
	},
	"grantKinds": h.grant_kinds(a.operation),
}) if {
	some a in h.actions
	a.resource.type == "TOPIC"
	a.operation in {"CREATE", "UPDATE"}
}

# MAX_TOPICS_PER_MANIFEST
violations contains h.finding({
	"policyId": "MAX_TOPICS_PER_MANIFEST",
	"constraintKey": "MAX_TOPICS",
	"subjectKind": "MANIFEST",
	"subjectKey": input.request.repositoryId,
	"resourceType": "MANIFEST",
	"grantKinds": h.ordinary_grant_kind,
	"message": sprintf("manifest declares %d topics, maximum is %d", [declared, h.limit("maxTopicsPerManifest")]),
	"details": {"resourceName": input.request.repositoryId, "proposed": declared, "limit": h.limit("maxTopicsPerManifest")},
}) if {
	h.stage_manifest
	declared := count(input.manifest.topics)
	declared > h.limit("maxTopicsPerManifest")
}

# MAX_PARTITIONS_PER_TOPIC
violations contains h.finding(object.union(s, {
	"policyId": "MAX_PARTITIONS_PER_TOPIC",
	"constraintKey": "MAX_PARTITIONS",
	"propertyPath": "/partitions",
	"message": sprintf("topic '%s' requests %d partitions, maximum is %d", [s.name, s.partitions, h.limit("maxPartitionsPerTopic")]),
	"details": {
		"resourceName": s.name, "proposed": s.partitions, "confirmed": s.confirmed.partitions,
		"limit": h.limit("maxPartitionsPerTopic"), "legacyStrategy": "MAXIMUM_BOUND",
	},
})) if {
	some s in topics
	s.partitions != null
	s.partitions > h.limit("maxPartitionsPerTopic")
}

# TOPIC_RETENTION_LIMIT: retention must not exceed the limit; unlimited retention never passes.
violations contains h.finding(object.union(s, {
	"policyId": "TOPIC_RETENTION_LIMIT",
	"constraintKey": "MAX_RETENTION",
	"propertyPath": "/configuration/retention.ms",
	"message": sprintf("topic '%s' retention %s exceeds limit %d ms", [s.name, shown(s.retention), h.limit("maxRetentionMs")]),
	"details": {
		"resourceName": s.name, "proposed": s.retention, "confirmed": s.confirmed.retention,
		"limit": h.limit("maxRetentionMs"), "legacyStrategy": "MAXIMUM_BOUND",
	},
})) if {
	some s in topics
	s.retention != null
	s.retention > h.limit("maxRetentionMs")
}

shown(r) := "unlimited" if r == unlimited

shown(r) := sprintf("%d ms", [r]) if r != unlimited
