package com.itland.governance.infrastructure.persistence;

import com.itland.governance.configuration.Json;
import com.itland.governance.domain.execution.TeamExecutionSlot;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Repository
public class TeamExecutionSlotRepository {

  private final JdbcClient jdbc;
  private final Json json;

  public TeamExecutionSlotRepository(JdbcClient jdbc, Json json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  private final RowMapper<TeamExecutionSlot> mapper = (rs, i) -> new TeamExecutionSlot(rs.getString("team_id"), rs.getString("owner_request_id"),
      rs.getString("owner_plan_id"), rs.getLong("fencing_token"), TeamExecutionSlot.State.valueOf(rs.getString("state")), Jdbc.instant(rs, "acquired_at"),
      Jdbc.instant(rs, "updated_at"), rs.getLong("revision"));

  /** The team's slot row, created when missing, locked for the rest of the transaction. */
  public TeamExecutionSlot lock(String teamId, Instant now) {
    jdbc.sql("INSERT INTO team_execution_slot (team_id, updated_at) VALUES (:t, :now) ON CONFLICT (team_id) DO NOTHING")
        .param("t", teamId).param("now", Jdbc.ts(now)).update();
    return jdbc.sql("SELECT * FROM team_execution_slot WHERE team_id = :t FOR UPDATE").param("t", teamId).query(mapper).single();
  }

  public Optional<TeamExecutionSlot> find(String teamId) {
    return jdbc.sql("SELECT * FROM team_execution_slot WHERE team_id = :t").param("t", teamId).query(mapper).optional();
  }

  public List<TeamExecutionSlot> findHeld() {
    return jdbc.sql("SELECT * FROM team_execution_slot WHERE state <> 'IDLE' ORDER BY team_id").query(mapper).list();
  }

  /** A new owner: the generation moves on. */
  public long acquire(String teamId, String requestId, String planId, Instant now) {
    return jdbc.sql("""
        UPDATE team_execution_slot SET owner_request_id = :r, owner_plan_id = :p, fencing_token = fencing_token + 1, state = 'HELD',
          acquired_at = :now, updated_at = :now, revision = revision + 1
        WHERE team_id = :t RETURNING fencing_token
        """).param("r", requestId).param("p", planId).param("now", Jdbc.ts(now)).param("t", teamId).query(Long.class).single();
  }

  public void bindPlan(String teamId, String planId, Instant now) {
    jdbc.sql("UPDATE team_execution_slot SET owner_plan_id = :p, updated_at = :now, revision = revision + 1 WHERE team_id = :t")
        .param("p", planId).param("now", Jdbc.ts(now)).param("t", teamId).update();
  }

  public void state(String teamId, TeamExecutionSlot.State state, Instant now) {
    jdbc.sql("UPDATE team_execution_slot SET state = :s, updated_at = :now, revision = revision + 1 WHERE team_id = :t")
        .param("s", state.name()).param("now", Jdbc.ts(now)).param("t", teamId).update();
  }

  public void release(String teamId, Instant now) {
    jdbc.sql("""
        UPDATE team_execution_slot SET owner_request_id = NULL, owner_plan_id = NULL, state = 'IDLE', acquired_at = NULL, updated_at = :now,
          revision = revision + 1
        WHERE team_id = :t
        """).param("now", Jdbc.ts(now)).param("t", teamId).update();
  }

  public long countByState(TeamExecutionSlot.State state) {
    return jdbc.sql("SELECT count(*) FROM team_execution_slot WHERE state = :s").param("s", state.name()).query(Long.class).single();
  }

  // ---- waiters ----

  private final RowMapper<TeamExecutionSlot.Waiter> waiterMapper = (rs, i) -> new TeamExecutionSlot.Waiter(rs.getString("request_id"),
      rs.getString("team_id"), TeamExecutionSlot.Purpose.valueOf(rs.getString("purpose")), jsonMap(rs.getString("subject_ref")), Jdbc.instant(rs, "enqueued_at"));

  private Map<String, Object> jsonMap(String text) {
    return json.readMap(text);
  }

  /** Queues the request once; asking again keeps its place. */
  public void enqueueWaiter(String requestId, String teamId, TeamExecutionSlot.Purpose purpose, Map<String, Object> subject, Instant now) {
    jdbc.sql("""
        INSERT INTO team_slot_waiter (request_id, team_id, purpose, subject_ref, enqueued_at) VALUES (:r, :t, :p, cast(:s as jsonb), :now)
        ON CONFLICT (request_id) DO UPDATE SET purpose = EXCLUDED.purpose, subject_ref = EXCLUDED.subject_ref
        """).param("r", requestId).param("t", teamId).param("p", purpose.name()).param("s", json.write(subject)).param("now", Jdbc.ts(now)).update();
  }

  public Optional<TeamExecutionSlot.Waiter> nextWaiter(String teamId) {
    return jdbc.sql("SELECT * FROM team_slot_waiter WHERE team_id = :t ORDER BY enqueued_at, request_id LIMIT 1").param("t", teamId)
        .query(waiterMapper).optional();
  }

  public void removeWaiter(String requestId) {
    jdbc.sql("DELETE FROM team_slot_waiter WHERE request_id = :r").param("r", requestId).update();
  }

  public List<String> teamsWithWaiters() {
    return jdbc.sql("SELECT DISTINCT team_id FROM team_slot_waiter ORDER BY team_id").query(String.class).list();
  }

  public long countWaiters() {
    return jdbc.sql("SELECT count(*) FROM team_slot_waiter").query(Long.class).single();
  }
}
