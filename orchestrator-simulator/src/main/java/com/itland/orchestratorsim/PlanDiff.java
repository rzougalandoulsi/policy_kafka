package com.itland.orchestratorsim;

import com.itland.orchestrator.avro.PoolSpec;
import com.itland.orchestrator.avro.RbacSpec;
import com.itland.orchestrator.avro.RepoConfirmed;
import com.itland.orchestrator.avro.RepoDesired;
import com.itland.orchestrator.avro.TopicSpec;
import com.itland.platform.avro.PlannedAction;
import com.itland.platform.contracts.Digests;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Simplified desired-vs-confirmed diff used by the stand-in to produce realistic plans. The real Orchestrator owns
 * the authoritative diff; this only needs to speak the same action vocabulary
 * (TOPIC_CREATE/TOPIC_UPDATE/TOPIC_DELETE, IDENTITY_POOL_CREATE/DELETE, RBAC_ASSIGN/REVOKE; resource types TOPIC,
 * IDENTITY_POOL, RBAC). Every action also carries the generic operation, the canonical resource key, the incarnation
 * of an existing resource and its dependencies (contract version 2).
 */
final class PlanDiff {

  static final String TOPIC = "TOPIC";
  static final String IDENTITY_POOL = "IDENTITY_POOL";
  static final String RBAC = "RBAC";

  static final String CREATE = "CREATE";
  static final String UPDATE = "UPDATE";
  static final String REMOVE = "DELETE";

  /** What the stand-in remembers about one confirmed resource: its lifetime and the properties last applied. */
  record Known(String type, String name, String incarnationId, Map<String, String> properties) {}

  private PlanDiff() {}

  static String resourceId(String type, String name) {
    return type + "|" + name;
  }

  static String resourceKey(String environment, String name) {
    return environment + "/" + name;
  }

  static String operationOf(String actionType) {
    if (actionType.endsWith("_CREATE") || actionType.endsWith("_ASSIGN")) return CREATE;
    if (actionType.endsWith("_UPDATE")) return UPDATE;
    return REMOVE;
  }

  /** Version 1 behaviour: no update actions, as the callers on the first contract expect. */
  static List<PlannedAction> diff(RepoDesired desired, RepoConfirmed confirmed) {
    return diff(desired, confirmed, Map.of(), false);
  }

  /**
   * @param known   confirmed resources of this repository by {@link #resourceId}; supplies incarnations and, when
   *                {@code updates} is set, the properties an update is computed against
   * @param updates emit TOPIC_UPDATE for a topic whose known properties differ from the desired ones
   */
  static List<PlannedAction> diff(RepoDesired desired, RepoConfirmed confirmed, Map<String, Known> known, boolean updates) {
    String env = desired.getEnvironment();
    List<PlannedAction> actions = new ArrayList<>();

    Map<String, TopicSpec> desiredTopics = new LinkedHashMap<>();
    desired.getTopics().forEach(t -> desiredTopics.put(t.getName(), t));
    Set<String> confirmedTopics = confirmed == null ? Set.of() : new LinkedHashSet<>(confirmed.getTopics());
    desiredTopics.forEach((name, spec) -> {
      if (!confirmedTopics.contains(name)) {
        actions.add(action(env, TOPIC, name, "TOPIC_CREATE", topicProperties(spec), null, List.of()));
      } else if (updates) {
        Known k = known.get(resourceId(TOPIC, name));
        if (k != null && !k.properties().isEmpty()) {
          Map<String, String> patch = patch(k.properties(), topicProperties(spec));
          if (!patch.isEmpty()) {
            patch.put("name", name);
            actions.add(action(env, TOPIC, name, "TOPIC_UPDATE", patch, k.incarnationId(), List.of()));
          }
        }
      }
    });
    confirmedTopics.stream().filter(t -> !desiredTopics.containsKey(t))
        .forEach(t -> actions.add(action(env, TOPIC, t, "TOPIC_DELETE", Map.of("name", t), incarnation(known, TOPIC, t), List.of())));

    Map<String, PoolSpec> desiredPools = new LinkedHashMap<>();
    desired.getIdentityPools().forEach(p -> desiredPools.put(p.getName(), p));
    Set<String> confirmedPools = confirmed == null ? Set.of() : new LinkedHashSet<>(confirmed.getPools());
    Map<String, String> poolCreateIds = new LinkedHashMap<>();
    desiredPools.forEach((name, spec) -> {
      if (!confirmedPools.contains(name)) {
        PlannedAction a = action(env, IDENTITY_POOL, name, "IDENTITY_POOL_CREATE", Map.of("name", name, "principals", String.join(",", spec.getPrincipals())), null, List.of());
        poolCreateIds.put(name, a.getActionId());
        actions.add(a);
      }
    });
    confirmedPools.stream().filter(p -> !desiredPools.containsKey(p))
        .forEach(p -> actions.add(action(env, IDENTITY_POOL, p, "IDENTITY_POOL_DELETE", Map.of("name", p), incarnation(known, IDENTITY_POOL, p), List.of())));

    Map<String, RbacSpec> desiredRbacs = new LinkedHashMap<>();
    Map<String, String> rbacPool = new LinkedHashMap<>();
    desired.getIdentityPools().forEach(p -> p.getRbacs().forEach(r -> {
      desiredRbacs.put(Digests.rbacKey(r), r);
      rbacPool.put(Digests.rbacKey(r), p.getName());
    }));
    desired.getRbacs().forEach(r -> desiredRbacs.put(Digests.rbacKey(r), r));
    Set<String> confirmedRbacs = confirmed == null ? Set.of() : new LinkedHashSet<>(confirmed.getRbacsKey());
    desiredRbacs.forEach((key, r) -> {
      if (!confirmedRbacs.contains(key)) {
        // A binding declared under a pool, or granted to a pool created by this plan, waits for that pool.
        String pool = rbacPool.getOrDefault(key, r.getPrincipal());
        List<String> dependsOn = poolCreateIds.containsKey(pool) ? List.of(poolCreateIds.get(pool)) : List.of();
        actions.add(action(env, RBAC, key, "RBAC_ASSIGN", Map.of("rbacKey", key, "principal", r.getPrincipal(), "resource", r.getResource(), "role", r.getRole()), null, dependsOn));
      }
    });
    confirmedRbacs.stream().filter(k -> !desiredRbacs.containsKey(k))
        .forEach(k -> actions.add(action(env, RBAC, k, "RBAC_REVOKE", Map.of("rbacKey", k), incarnation(known, RBAC, k), List.of())));
    return List.copyOf(actions);
  }

  /** The properties a topic action carries: partitions when declared, and each config entry as {@code config.<key>}. */
  static Map<String, String> topicProperties(TopicSpec spec) {
    Map<String, String> p = new LinkedHashMap<>();
    p.put("name", spec.getName());
    if (spec.getPartitions() != null) p.put("partitions", String.valueOf(spec.getPartitions()));
    new TreeMap<>(spec.getConfig()).forEach((k, v) -> p.put("config." + k, v));
    return p;
  }

  /** Desired entries that differ from the confirmed ones. A key absent from the manifest is left as it is. */
  private static Map<String, String> patch(Map<String, String> confirmed, Map<String, String> desired) {
    Map<String, String> patch = new LinkedHashMap<>();
    desired.forEach((k, v) -> {
      if (!"name".equals(k) && !v.equals(confirmed.get(k))) patch.put(k, v);
    });
    return patch;
  }

  private static String incarnation(Map<String, Known> known, String type, String name) {
    Known k = known.get(resourceId(type, name));
    return k == null ? null : k.incarnationId();
  }

  static final String RESOURCE_TYPE = "resourceType";

  /** The resource type of an action: the payload names it. */
  static String type(PlannedAction a) {
    String named = a.getPayload().get(RESOURCE_TYPE);
    return named != null ? named : a.getResourceType();
  }

  /** What an action sets on its resource: the payload without the entry that names the resource type. */
  static Map<String, String> properties(PlannedAction a) {
    Map<String, String> p = new LinkedHashMap<>(a.getPayload());
    p.remove(RESOURCE_TYPE);
    return p;
  }

  /** An action is a verb and a payload; the payload names the resource type and carries what the action sets. */
  private static PlannedAction action(String env, String resourceType, String resourceName, String actionType, Map<String, String> properties,
                                      String incarnationId, List<String> dependsOn) {
    Map<String, String> payload = new LinkedHashMap<>();
    payload.put(RESOURCE_TYPE, resourceType);
    payload.putAll(properties);
    return PlannedAction.newBuilder().setActionId(Digests.actionId(resourceType, resourceName, actionType))
        .setResourceName(resourceName).setActionType(actionType).setPayload(payload)
        .setOperation(operationOf(actionType)).setResourceKey(resourceKey(env, resourceName)).setIncarnationId(incarnationId).setDependsOn(dependsOn)
        .build();
  }
}
