package governance.manifests_test

import data.governance.fixtures as f

owners(inp, owners) := object.union(inp, {"facts": object.union(inp.facts, {"resourceOwners": owners})})

test_topic_owned_by_another_repository if {
	inp := owners(f.request("development", [f.topic("team-a.orders", 6)], []), {"TOPIC:team-a.orders": "repo-b"})
	some b in f.decide(inp).blockingFindings
	b.policyId == "RESOURCE_OWNED_BY_OTHER_REPOSITORY"
	b.details.ownerRepositoryId == "repo-b"
}

test_own_or_unrelated_resources_are_fine if {
	inp := owners(f.request("development", [f.topic("team-a.orders", 6)], []), {"TOPIC:team-a.orders": "repo-a", "TOPIC:team-a.other": "repo-b"})
	f.decide(inp).outcome == "ALLOW"
}

test_created_resource_owned_elsewhere_at_plan_stage if {
	inp := owners(f.plan("development", [f.create_topic("team-a.orders", 6)]), {"TOPIC:team-a.orders": "repo-b"})
	"RESOURCE_OWNED_BY_OTHER_REPOSITORY" in f.blocked(inp)
}

test_declared_pool_owned_elsewhere if {
	inp := f.request("development", [], [])
	pooled := owners(object.union(inp, {"manifest": object.union(inp.manifest, {"identityPools": [{"name": "pool-a", "principals": [], "rbac": []}]})}), {"IDENTITY_POOL:pool-a": "repo-b"})
	"RESOURCE_OWNED_BY_OTHER_REPOSITORY" in f.blocked(pooled)
}

test_repository_owned_by_another_team if {
	inp := f.request("development", [], [])
	other := object.union(inp, {"facts": {"complete": true, "ownership": {"teamId": "team-a", "repositoryId": "repo-a", "ownerTeamId": "team-b"}}})
	"REPOSITORY_OWNED_BY_OTHER_TEAM" in f.blocked(other)
	mine := object.union(inp, {"facts": {"complete": true, "ownership": {"teamId": "team-a", "repositoryId": "repo-a", "ownerTeamId": null}}})
	f.decide(mine).outcome == "ALLOW"
}

# The ownership fact is the Orchestrator's and arrives with the plan: the refusal is decided there.
test_repository_owned_by_another_team_is_refused_at_the_plan_stage if {
	inp := f.plan("development", [f.create_topic("team-a.orders", 6)])
	other := object.union(inp, {"facts": object.union(inp.facts, {"ownership": {"teamId": "team-a", "repositoryId": "repo-a", "ownerTeamId": "team-b"}})})
	"REPOSITORY_OWNED_BY_OTHER_TEAM" in f.blocked(other)
	f.decide(inp).outcome == "ALLOW"
}
