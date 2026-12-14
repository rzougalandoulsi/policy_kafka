package com.itland.orchestratorsim;

import java.util.Map;
import java.util.TreeMap;

/** Minimal JSON rendering for the fact documents (flat properties, numeric partitions, a nested configuration object). */
final class FactJson {

  private FactJson() {}

  /** A resource's properties as the fact object policies read: {@code config.<k>} entries fold into {@code configuration}. */
  static String resource(String name, Map<String, String> properties) {
    StringBuilder sb = new StringBuilder("{\"name\":").append(quote(name));
    Map<String, String> config = new TreeMap<>();
    new TreeMap<>(properties).forEach((k, v) -> {
      if (k.equals("name")) return;
      if (k.startsWith("config.")) {
        config.put(k.substring("config.".length()), v);
      } else if (k.equals("partitions") && v.matches("-?\\d+")) {
        sb.append(",\"partitions\":").append(v);
      } else {
        sb.append(',').append(quote(k)).append(':').append(quote(v));
      }
    });
    if (!config.isEmpty()) {
      sb.append(",\"configuration\":{");
      boolean first = true;
      for (var e : config.entrySet()) {
        if (!first) sb.append(',');
        first = false;
        sb.append(quote(e.getKey())).append(':').append(quote(e.getValue()));
      }
      sb.append('}');
    }
    return sb.append('}').toString();
  }

  static String quote(String s) {
    StringBuilder sb = new StringBuilder("\"");
    for (char c : s.toCharArray()) {
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        default -> {
          if (c < 0x20) sb.append(String.format("\\u%04x", (int) c)); else sb.append(c);
        }
      }
    }
    return sb.append('"').toString();
  }
}
