-- Reliability and audit tables move to the target data model (sections 11.2, 11.3 and 11.5), additively (ADR 0012).

-- Inbox: logical identity is (producer, message id); the digest detects an id reused with another content.
-- Retries are carried by the work item of the event, so the inbox only says whether the event is still to be processed.
ALTER TABLE kafka_inbox
  ADD COLUMN producer_id    TEXT NOT NULL DEFAULT 'orchestrator',
  ADD COLUMN payload_digest TEXT;
UPDATE kafka_inbox SET status = 'QUARANTINED' WHERE status = 'DEAD';
UPDATE kafka_inbox SET status = 'RECEIVED' WHERE status = 'RETRY';
ALTER TABLE kafka_inbox ADD CONSTRAINT ck_kafka_inbox_status CHECK (status IN ('RECEIVED', 'PROCESSED', 'IGNORED', 'QUARANTINED'));
CREATE UNIQUE INDEX uq_kafka_inbox_message ON kafka_inbox (producer_id, event_id);
DROP INDEX ix_kafka_inbox_retry;
CREATE INDEX ix_kafka_inbox_open ON kafka_inbox (received_at) WHERE status = 'RECEIVED';

-- Outbox: a stable message id (the command id the Orchestrator deduplicates on), the content digest, and the intended
-- publication order per team.
CREATE SEQUENCE kafka_outbox_sequence;
ALTER TABLE kafka_outbox
  ADD COLUMN message_id         TEXT,
  ADD COLUMN aggregate_key      TEXT,
  ADD COLUMN aggregate_sequence BIGINT,
  ADD COLUMN payload_digest     TEXT;
UPDATE kafka_outbox SET
  message_id = COALESCE(payload ->> 'commandId', id),
  aggregate_key = message_key,
  status = CASE status WHEN 'SENT' THEN 'PUBLISHED' WHEN 'FAILED' THEN 'BLOCKED' ELSE status END;
UPDATE kafka_outbox o SET aggregate_sequence = s.n
  FROM (SELECT id, row_number() OVER (ORDER BY created_at, id) AS n FROM kafka_outbox) s WHERE s.id = o.id;
SELECT setval('kafka_outbox_sequence', COALESCE((SELECT max(aggregate_sequence) FROM kafka_outbox), 0) + 1, false);
ALTER TABLE kafka_outbox
  ALTER COLUMN message_id SET NOT NULL,
  ALTER COLUMN aggregate_key SET NOT NULL,
  ALTER COLUMN aggregate_sequence SET NOT NULL,
  ALTER COLUMN aggregate_sequence SET DEFAULT nextval('kafka_outbox_sequence'),
  ADD CONSTRAINT ck_kafka_outbox_status CHECK (status IN ('PENDING', 'PUBLISHED', 'CANCELLED', 'BLOCKED'));
ALTER TABLE kafka_outbox RENAME COLUMN sent_at TO published_at;
CREATE UNIQUE INDEX uq_kafka_outbox_message ON kafka_outbox (message_id);
CREATE UNIQUE INDEX uq_kafka_outbox_order ON kafka_outbox (aggregate_key, aggregate_sequence);
CREATE INDEX ix_kafka_outbox_unresolved ON kafka_outbox (aggregate_key, aggregate_sequence) WHERE status IN ('PENDING', 'BLOCKED');

-- Audit: one append-only table with the actor as a structured reference, the scope (team, request) and the causality.
ALTER TABLE audit_record RENAME TO audit_event;
ALTER TABLE audit_event RENAME COLUMN details TO change_summary;
ALTER INDEX ix_audit_record_target RENAME TO ix_audit_event_target;
ALTER INDEX ix_audit_record_request RENAME TO ix_audit_event_request;
ALTER INDEX ix_audit_record_time RENAME TO ix_audit_event_time;
ALTER TABLE audit_event
  ADD COLUMN actor_ref       JSONB,
  ADD COLUMN target_revision BIGINT,
  ADD COLUMN team_id         TEXT,
  ADD COLUMN causation_id    TEXT,
  ADD COLUMN correlation_id  TEXT,
  ADD COLUMN reason          TEXT;
UPDATE audit_event a SET
  actor_ref = jsonb_build_object('type', CASE WHEN a.actor_id = 'system' THEN 'SYSTEM' ELSE 'USER' END, 'id', a.actor_id),
  correlation_id = a.request_id,
  causation_id = a.change_summary ->> 'eventId',
  reason = left(a.change_summary ->> 'reason', 500),
  team_id = (SELECT r.team_id FROM manifest_request r WHERE r.id = a.request_id);
ALTER TABLE audit_event ALTER COLUMN actor_ref SET NOT NULL;
CREATE INDEX ix_audit_event_team ON audit_event (team_id, occurred_at DESC) WHERE team_id IS NOT NULL;
