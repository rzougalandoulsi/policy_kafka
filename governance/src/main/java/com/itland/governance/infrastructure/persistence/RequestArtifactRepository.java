package com.itland.governance.infrastructure.persistence;

import com.itland.governance.domain.request.RequestArtifact;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Append-only store of request evidence. Rows are inserted once and never updated, except for a controlled purge. */
@Repository
public class RequestArtifactRepository {

  private final JdbcClient jdbc;

  public RequestArtifactRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  private static final RowMapper<RequestArtifact> MAPPER = (rs, i) -> new RequestArtifact(
      rs.getString("id"), rs.getString("request_id"), RequestArtifact.Type.valueOf(rs.getString("artifact_type")), rs.getString("schema_name"),
      rs.getInt("schema_version"), rs.getInt("canonicalization_version"), rs.getString("content_digest"), rs.getLong("byte_size"),
      rs.getString("payload"), Jdbc.instant(rs, "created_at"), Jdbc.instant(rs, "purged_at"));

  /** Stores the JSON inline and returns the new artifact id. */
  public String insert(String requestId, RequestArtifact.Type type, String schemaName, int schemaVersion, int canonicalizationVersion,
                       String contentDigest, String json, Instant now) {
    String id = "art-" + UUID.randomUUID();
    jdbc.sql("""
        INSERT INTO request_artifact (id, request_id, artifact_type, schema_name, schema_version, canonicalization_version, content_digest, byte_size,
          storage_kind, payload, created_at)
        VALUES (:id, :request, :type, :schema, :schemaVersion, :canon, :digest, :size, 'INLINE_JSON', cast(:payload as jsonb), :now)
        """)
        .param("id", id).param("request", requestId).param("type", type.name()).param("schema", schemaName).param("schemaVersion", schemaVersion)
        .param("canon", canonicalizationVersion).param("digest", contentDigest).param("size", (long) json.getBytes(StandardCharsets.UTF_8).length)
        .param("payload", json).param("now", Jdbc.ts(now)).update();
    return id;
  }

  public Optional<RequestArtifact> findById(String id) {
    return jdbc.sql("SELECT * FROM request_artifact WHERE id = :id").param("id", id).query(MAPPER).optional();
  }

  public List<RequestArtifact> findByRequest(String requestId) {
    return jdbc.sql("SELECT * FROM request_artifact WHERE request_id = :r ORDER BY created_at, id").param("r", requestId).query(MAPPER).list();
  }
}
