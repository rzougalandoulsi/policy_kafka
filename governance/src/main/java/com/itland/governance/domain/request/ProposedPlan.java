package com.itland.governance.domain.request;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The immutable plan proposed by the Orchestrator for one request (stored verbatim), with the facts it was sent with:
 * confirmed state before and effective state after each action, ownership, usage. The facts are evidence for policy
 * evaluation only; Governance never derives actions from them.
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

  /**
   * One executable action. {@code operation}, {@code resourceKey}, {@code incarnationId} and {@code dependsOn} exist
   * since contract version 2; on older records the operation is derived from the action type and the key from the name.
   */
  public record PlannedActionView(String actionId, String resourceType, String resourceName, String actionType, Map<String, String> payload,
                                  String operation, String resourceKey, String incarnationId, List<String> dependsOn) {

    public PlannedActionView(String actionId, String resourceType, String resourceName, String actionType, Map<String, String> payload) {
      this(actionId, resourceType, resourceName, actionType, payload, null, null, null, List.of());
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
