package com.itland.governance.domain.exception;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Scope of an ordinary exception (schema version 1): environments and repositories ({@code ANY} or {@code EXACT}
 * ids), an optional resource type, a resource selector ({@code ANY}, {@code EXACT} or {@code PREFIX} on the resource
 * name), optional stages and operations. An absent restriction is written out as {@code ANY}, never left to mean
 * both "unknown" and "unrestricted".
 */
public final class ExceptionScope {

  public static final int SCHEMA_VERSION = 1;
  private static final String GLOB_CHARACTERS = "*?[]{}";

  private ExceptionScope() {}

  /**
   * The selector for the pattern syntax the API has always taken: {@code *} selects anything, {@code orders.*} a
   * prefix, a literal exactly that name. Any other glob has no equivalent selector.
   */
  public static Optional<Map<String, Object>> selector(String pattern) {
    if (pattern == null || pattern.isBlank() || "*".equals(pattern)) return Optional.of(Map.of("type", "ANY"));
    String head = pattern.endsWith("*") ? pattern.substring(0, pattern.length() - 1) : pattern;
    if (head.isEmpty() || head.chars().anyMatch(c -> GLOB_CHARACTERS.indexOf(c) >= 0)) return Optional.empty();
    return Optional.of(Map.of("type", pattern.endsWith("*") ? "PREFIX" : "EXACT", "value", head));
  }

  /** Action types of the earlier model (TOPIC_DELETE, RBAC_ASSIGN, ...) as the operations findings carry. */
  public static List<String> operations(List<String> actionTypes) {
    List<String> out = new ArrayList<>();
    for (String type : actionTypes == null ? List.<String>of() : actionTypes) {
      String operation = type.endsWith("_CREATE") || type.endsWith("_ASSIGN") ? "CREATE"
          : type.endsWith("_UPDATE") ? "UPDATE"
          : type.endsWith("_DELETE") || type.endsWith("_REVOKE") ? "DELETE" : type;
      if (!out.contains(operation)) out.add(operation);
    }
    return out;
  }

  /** @param environment one environment id, or {@code *} for any */
  public static Map<String, Object> of(String environment, Map<String, Object> resourceSelector, String resourceType, List<String> repositories,
                                       List<String> stages, List<String> operations) {
    Map<String, Object> scope = new LinkedHashMap<>();
    scope.put("schemaVersion", SCHEMA_VERSION);
    scope.put("environments", environment == null || "*".equals(environment) ? Map.of("mode", "ANY") : Map.of("mode", "EXACT", "ids", List.of(environment)));
    scope.put("repositories", repositories == null || repositories.isEmpty() ? Map.of("mode", "ANY") : Map.of("mode", "EXACT", "ids", List.copyOf(repositories)));
    if (resourceType != null && !resourceType.isBlank()) scope.put("resourceType", resourceType);
    scope.put("resourceSelector", resourceSelector);
    if (stages != null && !stages.isEmpty()) scope.put("stages", List.copyOf(stages));
    if (operations != null && !operations.isEmpty()) scope.put("operations", List.copyOf(operations));
    return scope;
  }

  /** True when OPA can evaluate the selector of this scope. */
  public static boolean supported(Map<String, Object> scope) {
    return scope != null && scope.get("resourceSelector") instanceof Map<?, ?> s && List.of("ANY", "EXACT", "PREFIX").contains(String.valueOf(s.get("type")));
  }
}
