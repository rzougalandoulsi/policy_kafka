package com.itland.governance.application.lifecycle;

import com.itland.governance.configuration.Json;
import com.itland.platform.avro.PlanFacts;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The facts of a PLAN_PROPOSED event as the JSON object stored with the plan and handed to OPA under {@code facts}.
 * The before and after documents arrive as JSON text and are parsed here; nothing is added, derived or dropped.
 */
final class PlanFactsMapper {

  private PlanFactsMapper() {}

  static Map<String, Object> toMap(PlanFacts facts, Json json) {
    if (facts == null) return null;
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("complete", facts.getComplete());
    out.put("missing", List.copyOf(facts.getMissing()));
    if (facts.getOwnership() != null) {
      Map<String, Object> ownership = new LinkedHashMap<>();
      ownership.put("teamId", facts.getOwnership().getTeamId());
      ownership.put("repositoryId", facts.getOwnership().getRepositoryId());
      ownership.put("ownerTeamId", facts.getOwnership().getOwnerTeamId());
      out.put("ownership", ownership);
    }
    out.put("principals", facts.getPrincipals().stream().map(p -> {
      Map<String, Object> principal = new LinkedHashMap<>();
      principal.put("principalId", p.getPrincipalId());
      principal.put("type", p.getType());
      principal.put("ownerTeamId", p.getOwnerTeamId());
      return principal;
    }).toList());
    Map<String, Object> actionFacts = new TreeMap<>();
    facts.getActionFacts().forEach((actionId, f) -> {
      Map<String, Object> entry = new LinkedHashMap<>();
      entry.put("before", f.getBefore() == null ? null : json.readMap(f.getBefore()));
      entry.put("after", f.getAfter() == null ? null : json.readMap(f.getAfter()));
      actionFacts.put(actionId, entry);
    });
    out.put("actionFacts", actionFacts);
    Map<String, Object> unchanged = new TreeMap<>();
    facts.getUnchangedResources().forEach((key, document) -> unchanged.put(key, json.readMap(document)));
    out.put("unchangedResources", unchanged);
    Map<String, Object> usage = new TreeMap<>();
    facts.getUsage().forEach((metric, u) -> {
      Map<String, Object> entry = new LinkedHashMap<>();
      entry.put("scope", u.getScope());
      entry.put("before", u.getBefore());
      entry.put("after", u.getAfter());
      entry.put("executionPeak", u.getExecutionPeak());
      usage.put(metric, entry);
    });
    out.put("usage", usage);
    out.put("resourceOwners", new TreeMap<>(facts.getResourceOwners()));
    return out;
  }
}
