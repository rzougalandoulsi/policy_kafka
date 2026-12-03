package governance.resources_test

import data.governance.fixtures as f

test_too_many_topics if {
	topics := [f.topic(sprintf("team-a.t%d", [i]), 1) | some i in [1, 2, 3, 4]]
	"MAX_TOPICS_PER_MANIFEST" in f.blocked(f.request("staging", topics, []))
}

test_partitions_limit_with_environment_override if {
	"MAX_PARTITIONS_PER_TOPIC" in f.blocked(f.request("development", [f.topic("team-a.orders", 13)], []))
	not "MAX_PARTITIONS_PER_TOPIC" in f.blocked(f.request("staging", [f.topic("team-a.orders", 13)], []))
}

test_retention_from_field_or_config if {
	long := object.union(f.topic("team-a.orders", 6), {"retentionMs": 30 * f.day})
	"TOPIC_RETENTION_LIMIT" in f.blocked(f.request("staging", [long], []))
	by_config := object.union(f.topic("team-a.orders", 6), {"config": {"retention.ms": "2592000000"}})
	"TOPIC_RETENTION_LIMIT" in f.blocked(f.request("staging", [by_config], []))
	short := object.union(f.topic("team-a.orders", 6), {"retentionMs": f.day})
	f.decide(f.request("staging", [short], [])).outcome == "ALLOW"
}

test_unlimited_retention_never_passes if {
	unlimited := object.union(f.topic("team-a.orders", 6), {"retentionMs": -1})
	some b in f.decide(f.request("staging", [unlimited], [])).blockingFindings
	b.policyId == "TOPIC_RETENTION_LIMIT"
	contains(b.message, "unlimited")
}

# T27: an update that only patches partitions is still checked on the effective retention.
test_update_is_checked_on_effective_state if {
	step := f.update_topic(
		"team-a.orders", "inc-1",
		{"partitions": 6, "configuration": {"retention.ms": "2592000000"}},
		{"partitions": 8, "configuration": {"retention.ms": "2592000000"}},
	)
	some b in f.decide(f.plan("development", [step])).blockingFindings
	b.policyId == "TOPIC_RETENTION_LIMIT"
	b.operation == "UPDATE"
	b.details.proposed == 30 * f.day
	b.details.confirmed == 30 * f.day
}

test_created_topic_over_partition_limit_at_plan_stage if {
	"MAX_PARTITIONS_PER_TOPIC" in f.blocked(f.plan("development", [f.create_topic("team-a.orders", 24)]))
}

test_role_not_allowed if {
	"RBAC_ROLE_ALLOWED" in f.blocked(f.request("development", [], [f.binding("User:sa", "Topic:team-a.orders", "SuperUser")]))
}

test_role_restricted_in_environment if {
	"RBAC_ENV_RESTRICTED" in f.blocked(f.request("production", [], [f.binding("User:sa", "Topic:team-a.orders", "ResourceOwner")]))
}

test_team_roles_from_team_parameters if {
	inp := f.with_parameters(f.request("development", [], [f.binding("User:sa", "Topic:team-a.orders", "DeveloperWrite")]), {"team": {"allowedRoles": ["DeveloperRead"]}})
	"RBAC_TEAM_ROLE_ALLOWED" in f.blocked(inp)
}

test_team_roles_fall_back_to_global_list if {
	inp := f.request("development", [], [f.binding("User:sa", "Topic:team-a.orders", "DeveloperWrite")])
	locked := object.union(inp, {"request": object.union(inp.request, {"teamId": "team-locked"})})
	"RBAC_TEAM_ROLE_ALLOWED" in f.blocked(locked)
	not "RBAC_TEAM_ROLE_ALLOWED" in f.blocked(inp)
}

test_pool_scoped_bindings_are_checked if {
	inp := f.request("development", [], [])
	pooled := object.union(inp, {"manifest": object.union(inp.manifest, {"identityPools": [{"name": "pool-a", "principals": [], "rbac": [f.binding("pool-a", "Topic:x", "SuperUser")]}]})})
	"RBAC_ROLE_ALLOWED" in f.blocked(pooled)
}
