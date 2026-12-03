package com.itland.governance.infrastructure.persistence;

import com.itland.governance.configuration.Json;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Immutable policy release records and the release expected per deployment realm. */
@Repository
public class PolicyReleaseRecordRepository {

  public record ReleaseRecord(String id, String manifestDigest, Map<String, Object> bundleManifest, int inputContractVersion,
                              int outputContractVersion, String policyCatalogRef, String source, String sourceCommit, Instant createdAt) {}

  public record Selection(String deploymentRealm, String releaseId, long revision, Instant selectedAt, Map<String, Object> selectedBy) {}

  private final JdbcClient jdbc;
  private final Json json;

  public PolicyReleaseRecordRepository(JdbcClient jdbc, Json json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  /** Inserts the release when it is not known yet; an existing row is never changed. Returns true when it was new. */
  public boolean recordIfAbsent(String id, String manifestDigest, Map<String, Object> bundleManifest, int inputContract, int outputContract,
                                String source, Instant now) {
    return jdbc.sql("""
        INSERT INTO policy_release (id, manifest_digest, bundle_manifest, input_contract_version, output_contract_version, source, created_at)
        VALUES (:id, :digest, cast(:manifest as jsonb), :input, :output, :source, :now)
        ON CONFLICT DO NOTHING
        """)
        .param("id", id).param("digest", manifestDigest).param("manifest", json.write(bundleManifest)).param("input", inputContract)
        .param("output", outputContract).param("source", source).param("now", Jdbc.ts(now)).update() == 1;
  }

  /** Points the realm at the release; returns true when the selection changed. */
  public boolean select(String realm, String releaseId, Map<String, Object> actor, Instant now) {
    return jdbc.sql("""
        INSERT INTO policy_release_selection (deployment_realm, release_id, selected_at, selected_by)
        VALUES (:realm, :release, :now, cast(:actor as jsonb))
        ON CONFLICT (deployment_realm) DO UPDATE SET release_id = EXCLUDED.release_id, revision = policy_release_selection.revision + 1,
          selected_at = EXCLUDED.selected_at, selected_by = EXCLUDED.selected_by
        WHERE policy_release_selection.release_id <> EXCLUDED.release_id
        """)
        .param("realm", realm).param("release", releaseId).param("now", Jdbc.ts(now)).param("actor", json.write(actor)).update() == 1;
  }

  public List<ReleaseRecord> list(int limit) {
    return jdbc.sql("SELECT * FROM policy_release ORDER BY created_at DESC, id LIMIT :l").param("l", limit)
        .query((rs, i) -> new ReleaseRecord(rs.getString("id"), rs.getString("manifest_digest"), json.readMap(rs.getString("bundle_manifest")),
            rs.getInt("input_contract_version"), rs.getInt("output_contract_version"), rs.getString("policy_catalog_ref"), rs.getString("source"),
            rs.getString("source_commit"), Jdbc.instant(rs, "created_at"))).list();
  }

  public Optional<Selection> selection(String realm) {
    return jdbc.sql("SELECT * FROM policy_release_selection WHERE deployment_realm = :r").param("r", realm)
        .query((rs, i) -> new Selection(rs.getString("deployment_realm"), rs.getString("release_id"), rs.getLong("revision"),
            Jdbc.instant(rs, "selected_at"), json.readMap(rs.getString("selected_by")))).optional();
  }
}
