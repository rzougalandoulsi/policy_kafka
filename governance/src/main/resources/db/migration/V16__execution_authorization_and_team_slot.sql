-- Execution consistency (data model 10.6, 11.1). The authorization ledger records every permission to execute one
-- exact plan; the team slot serialises the apply operations of a team from the moment a plan is requested until the
-- backend confirms a terminal outcome, and its fencing token lets the backend refuse work from a superseded owner.

CREATE TABLE team_execution_slot (
  team_id          TEXT PRIMARY KEY,
  owner_request_id TEXT REFERENCES governance_request (id),
  owner_plan_id    TEXT,
  fencing_token    BIGINT      NOT NULL DEFAULT 0,
  state            TEXT        NOT NULL DEFAULT 'IDLE' CHECK (state IN ('IDLE', 'HELD', 'RECOVERY_REQUIRED')),
  acquired_at      TIMESTAMPTZ,
  updated_at       TIMESTAMPTZ NOT NULL,
  revision         BIGINT      NOT NULL DEFAULT 0,
  CONSTRAINT ck_team_slot_owner CHECK ((state = 'IDLE') = (owner_request_id IS NULL))
);

COMMENT ON TABLE team_execution_slot IS 'A persistent logical slot, not a database lock: it is held across Kafka round trips and released only on a confirmed outcome';
COMMENT ON COLUMN team_execution_slot.fencing_token IS 'Incremented on every acquisition; sent with the execution command';

-- Requests of a team that are ready to go on but found the slot taken, served in arrival order when it is released.
CREATE TABLE team_slot_waiter (
  request_id  TEXT PRIMARY KEY REFERENCES governance_request (id),
  team_id     TEXT        NOT NULL,
  purpose     TEXT        NOT NULL CHECK (purpose IN ('PLAN', 'REVALIDATE')),
  subject_ref JSONB       NOT NULL DEFAULT '{}'::jsonb,
  enqueued_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX ix_team_slot_waiter_team ON team_slot_waiter (team_id, enqueued_at);

CREATE TABLE execution_authorization (
  id                 TEXT PRIMARY KEY,
  request_id         TEXT        NOT NULL REFERENCES governance_request (id),
  plan_id            TEXT        NOT NULL,
  evaluation_id      TEXT        NOT NULL,
  plan_digest        TEXT        NOT NULL,
  state_token        JSONB       NOT NULL,
  approval_case_ids  JSONB       NOT NULL DEFAULT '[]'::jsonb,
  team_id            TEXT        NOT NULL,
  team_fencing_token BIGINT      NOT NULL,
  issued_at          TIMESTAMPTZ NOT NULL,
  expires_at         TIMESTAMPTZ NOT NULL,
  status             TEXT        NOT NULL
                     CHECK (status IN ('ISSUED', 'PUBLISHED', 'ACKNOWLEDGED', 'COMPLETED', 'INVALIDATED', 'EXPIRED', 'OUTCOME_UNKNOWN')),
  command_id         TEXT        NOT NULL UNIQUE,
  outbox_id          TEXT        NOT NULL,
  last_status_query_at TIMESTAMPTZ,
  updated_at         TIMESTAMPTZ NOT NULL,
  revision           BIGINT      NOT NULL DEFAULT 0,
  CONSTRAINT ck_execution_authorization_window CHECK (expires_at > issued_at)
);

-- At most one live authorization for a plan: a Kafka retry republishes the same command, it never issues a second one.
CREATE UNIQUE INDEX uq_execution_authorization_live ON execution_authorization (plan_id)
  WHERE status IN ('ISSUED', 'PUBLISHED', 'ACKNOWLEDGED', 'OUTCOME_UNKNOWN');
CREATE INDEX ix_execution_authorization_request ON execution_authorization (request_id, issued_at);
CREATE INDEX ix_execution_authorization_open ON execution_authorization (status, expires_at)
  WHERE status IN ('ISSUED', 'PUBLISHED', 'ACKNOWLEDGED', 'OUTCOME_UNKNOWN');
CREATE INDEX ix_execution_authorization_outbox ON execution_authorization (outbox_id);

-- Plans authorized before this version are in flight without a ledger row or a slot. Their teams get the slot so that
-- nothing else of the team is planned until those plans report back (the oldest one owns it; the others finish under
-- the earlier rules and are released by the sweep).
INSERT INTO team_execution_slot (team_id, owner_request_id, owner_plan_id, fencing_token, state, acquired_at, updated_at)
SELECT DISTINCT ON (r.team_id) r.team_id, r.id, r.plan_id, 1, 'HELD', now(), now()
FROM governance_request r
WHERE r.status IN ('SUBMITTED', 'PLAN_PROPOSED', 'PLAN_AUTHORIZED') AND r.mode = 'APPLY' AND r.request_kind = 'MANIFEST_SUBMISSION'
ORDER BY r.team_id, r.created_at;
