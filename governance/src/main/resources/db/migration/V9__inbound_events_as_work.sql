-- Inbound Orchestrator events are handed to the durable work queue in the transaction that stores them in the inbox
-- (ADR 0012, plan Phase 2b). Results of an execution are their own kind of work, and an event may refer to a request
-- this service does not know (it is then refused, not dropped), so the request reference becomes optional.
ALTER TABLE governance_work_item ALTER COLUMN request_id DROP NOT NULL;
ALTER TABLE governance_work_item DROP CONSTRAINT governance_work_item_work_type_check;
ALTER TABLE governance_work_item ADD CONSTRAINT ck_work_item_type CHECK (work_type IN
  ('EVALUATE_MANIFEST', 'PROCESS_PLAN', 'APPLY_RESULT', 'REVALIDATE_APPROVAL', 'RECOVER_EXECUTION', 'RECONCILE_EXEMPTIONS'));
-- Work of one request runs in the order it was scheduled: the claim query looks for an earlier unfinished item.
CREATE INDEX ix_work_item_request_order ON governance_work_item (request_id, created_at, id) WHERE status IN ('READY', 'RETRY', 'RUNNING');
