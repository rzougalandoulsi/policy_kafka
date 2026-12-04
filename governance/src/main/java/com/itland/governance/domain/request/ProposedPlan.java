package com.itland.governance.domain.request;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The immutable plan proposed by the Orchestrator for one request (stored verbatim), with the facts it was sent with:
 * ownership, principals, usage. An action is a verb and a payload; no state of the resource comes with it. The facts
 * are evidence for policy evaluation only; Governance never derives actions from them.
 */
public record ProposedPlan(
    String planId,
    String requestId,
    String planDigest,
    String manifestDigest,
    long stateVersion,
    List<PlannedActionView> actions,
    String eventId,
    Instant receivedAt,
    /** PlanFacts as a JSON object; null when the Orchestrator sent none (the evaluation then fails closed). */
    Map<String, Object> facts,
    /** Opaque state token of the plan; null on contract version 1 plans. */
    String stateToken) {

  public ProposedPlan(String planId, String requestId, String planDigest, String manifestDigest, long stateVersion,
                      List<PlannedActionView> actions, String eventId, Instant receivedAt) {
    this(planId, requestId, planDigest, manifestDigest, stateVersion, actions, eventId, receivedAt, null, null);
  }

  /** Ids of the actions that name no resource type; such a plan cannot be evaluated and is refused. */
  public List<String> untypedActions() {
    return actions.stream().filter(a -> a.effectiveResourceType() == null).map(PlannedActionView::actionId).toList();
  }

  /**
   * One executable action. {@code operation}, {@code resourceKey}, {@code incarnationId} and {@code dependsOn} exist
   * since contract version 2; on older records the operation is derived from the action type and the key from the name.
   * The resource type is the payload entry {@link #RESOURCE_TYPE}; {@code resourceType} is only filled on records
   * written before the type moved into the payload.
   */
  public record PlannedActionView(String actionId, String resourceType, String resourceName, String actionType, Map<String, String> payload,
                                  String operation, String resourceKey, String incarnationId, List<String> dependsOn) {

    public PlannedActionView(String actionId, String resourceType, String resourceName, String actionType, Map<String, String> payload) {
      this(actionId, resourceType, resourceName, actionType, payload, null, null, null, List.of());
    }

    public static final String RESOURCE_TYPE = "resourceType";

    /** The type the payload names, else the one of an older record; null when the action names none. */
    public String effectiveResourceType() {
      String named = payload == null ? null : payload.get(RESOURCE_TYPE);
      if (named != null && !named.isBlank()) return named;
      return resourceType == null || resourceType.isBlank() ? null : resourceType;
    }

    /** CREATE, UPDATE or DELETE. */
    public String effectiveOperation() {
      if (operation != null && !operation.isBlank()) return operation;
      if (actionType == null) return "";
      if (actionType.endsWith("_CREATE") || actionType.endsWith("_ASSIGN")) return "CREATE";
      if (actionType.endsWith("_UPDATE")) return "UPDATE";
      if (actionType.endsWith("_DELETE") || actionType.endsWith("_REVOKE")) return "DELETE";
      return actionType;
    }

    public String effectiveResourceKey(String environment) {
      return resourceKey != null && !resourceKey.isBlank() ? resourceKey : environment + "/" + resourceName;
    }
  }
}
