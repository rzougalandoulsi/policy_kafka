package com.itland.governance.infrastructure.persistence;

import com.itland.governance.configuration.Json;
import com.itland.governance.domain.execution.ExecutionAuthorization;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class ExecutionAuthorizationRepository {

  private static final String LIVE = "('ISSUED', 'PUBLISHED', 'ACKNOWLEDGED', 'OUTCOME_UNKNOWN')";

  private final JdbcClient jdbc;
  private final Json json;

  public ExecutionAuthorizationRepository(JdbcClient jdbc, Json json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  private final RowMapper<ExecutionAuthorization> mapper = (rs, i) -> new ExecutionAuthorization(rs.getString("id"), rs.getString("request_id"),
      rs.getString("plan_id"), rs.getString("evaluation_id"), rs.getString("plan_digest"), read(rs.getString("state_token")),
      strings(rs.getString("approval_case_ids")), rs.getString("team_id"), rs.getLong("team_fencing_token"), Jdbc.instant(rs, "issued_at"),
      Jdbc.instant(rs, "expires_at"), ExecutionAuthorization.Status.valueOf(rs.getString("status")), rs.getString("command_id"),
      rs.getString("outbox_id"), Jdbc.instant(rs, "last_status_query_at"), Jdbc.instant(rs, "updated_at"), rs.getLong("revision"));

  private java.util.Map<String, Object> read(String text) {
    return json.readMap(text);
  }

  private List<String> strings(String text) {
    return json.readStrings(text);
  }

  public void insert(ExecutionAuthorization a) {
    jdbc.sql("""
        INSERT INTO execution_authorization (id, request_id, plan_id, evaluation_id, plan_digest, state_token, approval_case_ids, team_id,
          team_fencing_token, issued_at, expires_at, status, command_id, outbox_id, updated_at)
        VALUES (:id, :request, :plan, :evaluation, :digest, cast(:token as jsonb), cast(:cases as jsonb), :team, :fence, :issued, :expires, :status,
          :command, :outbox, :issued)
        """)
        .param("id", a.id()).param("request", a.requestId()).param("plan", a.planId()).param("evaluation", a.evaluationId())
        .param("digest", a.planDigest()).param("token", json.write(a.stateToken())).param("cases", json.write(a.approvalCaseIds()))
        .param("team", a.teamId()).param("fence", a.teamFencingToken()).param("issued", Jdbc.ts(a.issuedAt())).param("expires", Jdbc.ts(a.expiresAt()))
        .param("status", a.status().name()).param("command", a.commandId()).param("outbox", a.outboxId()).update();
  }

  public Optional<ExecutionAuthorization> findById(String id) {
    return jdbc.sql("SELECT * FROM execution_authorization WHERE id = :id").param("id", id).query(mapper).optional();
  }

  public List<ExecutionAuthorization> findByRequest(String requestId) {
    return jdbc.sql("SELECT * FROM execution_authorization WHERE request_id = :r ORDER BY issued_at, id").param("r", requestId).query(mapper).list();
  }

  /** The authorization the backend may still act on for this plan, locked for the rest of the transaction. */
  public Optional<ExecutionAuthorization> lockLiveByPlan(String planId) {
    return jdbc.sql("SELECT * FROM execution_authorization WHERE plan_id = :p AND status IN " + LIVE + " FOR UPDATE").param("p", planId)
        .query(mapper).optional();
  }

  /** The authorization under which a plan was dispatched, whatever became of it. */
  public Optional<ExecutionAuthorization> findLatestByPlan(String planId) {
    return jdbc.sql("SELECT * FROM execution_authorization WHERE plan_id = :p ORDER BY issued_at DESC, id DESC LIMIT 1").param("p", planId)
        .query(mapper).optional();
  }

  public List<ExecutionAuthorization> findLiveByRequest(String requestId) {
    return jdbc.sql("SELECT * FROM execution_authorization WHERE request_id = :r AND status IN " + LIVE).param("r", requestId).query(mapper).list();
  }

  /** Authorizations whose command was not acknowledged within its acceptance window, or whose execution runs past the timeout. */
  public List<ExecutionAuthorization> findOverdue(Instant acceptanceDeadline, Instant acknowledgedBefore, int limit) {
    return jdbc.sql("""
        SELECT * FROM execution_authorization
        WHERE (status IN ('ISSUED', 'PUBLISHED') AND expires_at < :deadline) OR (status = 'ACKNOWLEDGED' AND updated_at < :ack)
        ORDER BY expires_at LIMIT :l
        """).param("deadline", Jdbc.ts(acceptanceDeadline)).param("ack", Jdbc.ts(acknowledgedBefore)).param("l", limit).query(mapper).list();
  }

  public List<ExecutionAuthorization> findUnknownToQuery(Instant queriedBefore, int limit) {
    return jdbc.sql("""
        SELECT * FROM execution_authorization
        WHERE status = 'OUTCOME_UNKNOWN' AND (last_status_query_at IS NULL OR last_status_query_at < :before)
        ORDER BY issued_at LIMIT :l
        """).param("before", Jdbc.ts(queriedBefore)).param("l", limit).query(mapper).list();
  }

  /** Moves the authorization on when it is still in one of the expected states. */
  public boolean transition(String id, List<ExecutionAuthorization.Status> from, ExecutionAuthorization.Status to, Instant now) {
    return jdbc.sql("""
        UPDATE execution_authorization SET status = :to, updated_at = :now, revision = revision + 1
        WHERE id = :id AND status IN (:from)
        """).param("to", to.name()).param("now", Jdbc.ts(now)).param("id", id).param("from", from.stream().map(Enum::name).toList()).update() == 1;
  }

  /** The outbox row left: the command is on its way. */
  public void markPublished(String outboxId, Instant now) {
    jdbc.sql("UPDATE execution_authorization SET status = 'PUBLISHED', updated_at = :now, revision = revision + 1 WHERE outbox_id = :o AND status = 'ISSUED'")
        .param("now", Jdbc.ts(now)).param("o", outboxId).update();
  }

  public void statusQueried(String id, Instant now) {
    jdbc.sql("UPDATE execution_authorization SET last_status_query_at = :now WHERE id = :id").param("now", Jdbc.ts(now)).param("id", id).update();
  }

  public long countByStatus(ExecutionAuthorization.Status status) {
    return jdbc.sql("SELECT count(*) FROM execution_authorization WHERE status = :s").param("s", status.name()).query(Long.class).single();
  }
}
