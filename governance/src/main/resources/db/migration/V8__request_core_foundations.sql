-- Request core foundations of the target data model (ADR 0012, plan Phase 2): request mode and provenance, immutable
-- request artifacts, plan attempts and the durable work queue. Additive: the existing request, plan and decision tables
-- keep their rows and their names; the status model and the table rename follow in a later migration.
-- Identifiers stay TEXT with the prefixes this schema already uses (req-, art-, plan-, work-).

ALTER TABLE manifest_request
  ADD COLUMN mode TEXT NOT NULL DEFAULT 'APPLY' CHECK (mode IN ('APPLY', 'DRY_RUN')),
  ADD COLUMN request_kind TEXT NOT NULL DEFAULT 'MANIFEST_SUBMISSION' CHECK (request_kind IN ('MANIFEST_SUBMISSION', 'TEAM_REGISTRATION')),
  ADD COLUMN request_digest TEXT,
  ADD COLUMN idempotency_scope TEXT,
  ADD COLUMN actor_ref JSONB,
  ADD COLUMN source_commit TEXT,
  ADD COLUMN status_reason_code TEXT,
  ADD COLUMN submitted_artifact_id TEXT,
  ADD COLUMN current_plan_id TEXT;

COMMENT ON COLUMN manifest_request.request_digest IS 'SHA-256 over kind, mode, team, repository, environment and manifest digest; decides idempotent replay versus conflict';
COMMENT ON COLUMN manifest_request.current_plan_id IS 'Convenience pointer to request_plan.id of the attempt being evaluated or executed';

-- Immutable evidence of one request. Never updated when backend state changes, never presented as current state.
CREATE TABLE request_artifact (
  id                       TEXT PRIMARY KEY,
  request_id               TEXT NOT NULL REFERENCES manifest_request (id),
  artifact_type            TEXT NOT NULL CHECK (artifact_type IN
                             ('SUBMISSION', 'PLAN', 'EVALUATION_CONTEXT', 'DETECTION_RESULT', 'FINAL_RESULT', 'APPROVAL_EVIDENCE', 'EXECUTION_RESULT')),
  schema_name              TEXT NOT NULL,
  schema_version           INTEGER NOT NULL CHECK (schema_version > 0),
  canonicalization_version INTEGER NOT NULL CHECK (canonicalization_version > 0),
  content_digest           TEXT NOT NULL,
  byte_size                BIGINT NOT NULL CHECK (byte_size >= 0),
  storage_kind             TEXT NOT NULL CHECK (storage_kind IN ('INLINE_JSON', 'DURABLE_REFERENCE')),
  payload                  JSONB,
  storage_ref              TEXT,
  storage_version          TEXT,
  created_at               TIMESTAMPTZ NOT NULL,
  retain_until             TIMESTAMPTZ,
  purged_at                TIMESTAMPTZ,
  -- Exactly one content location while the content is retained; none once purged.
  CONSTRAINT ck_request_artifact_location CHECK (
    (purged_at IS NOT NULL AND payload IS NULL AND storage_ref IS NULL)
    OR (purged_at IS NULL AND storage_kind = 'INLINE_JSON' AND payload IS NOT NULL AND storage_ref IS NULL)
    OR (purged_at IS NULL AND storage_kind = 'DURABLE_REFERENCE' AND payload IS NULL AND storage_ref IS NOT NULL))
);
CREATE INDEX ix_request_artifact_request ON request_artifact (request_id, artifact_type, created_at);

ALTER TABLE manifest_request
  ADD CONSTRAINT fk_manifest_request_submission FOREIGN KEY (submitted_artifact_id) REFERENCES request_artifact (id) DEFERRABLE INITIALLY DEFERRED;

-- One row per plan the Orchestrator proposed for a request. A new plan is a new row; contents never change.
CREATE TABLE request_plan (
  id                          TEXT PRIMARY KEY,
  request_id                  TEXT NOT NULL REFERENCES manifest_request (id),
  attempt_number              INTEGER NOT NULL CHECK (attempt_number > 0),
  orchestrator_instance_scope TEXT NOT NULL,
  external_plan_id            TEXT NOT NULL,
  plan_digest                 TEXT NOT NULL,
  manifest_digest             TEXT NOT NULL,
  state_token                 JSONB NOT NULL,
  plan_artifact_id            TEXT NOT NULL REFERENCES request_artifact (id),
  context_contract_version    INTEGER NOT NULL CHECK (context_contract_version > 0),
  status                      TEXT NOT NULL CHECK (status IN
                                ('PROPOSED', 'STALE', 'EXPIRED', 'SUPERSEDED', 'DISCARDED', 'DISPATCHED', 'EXECUTING', 'SUCCEEDED', 'PARTIALLY_FAILED', 'FAILED')),
  valid_until                 TIMESTAMPTZ,
  created_at                  TIMESTAMPTZ NOT NULL,
  updated_at                  TIMESTAMPTZ NOT NULL,
  revision                    BIGINT NOT NULL DEFAULT 1 CHECK (revision > 0),
  CONSTRAINT uq_request_plan_attempt UNIQUE (request_id, attempt_number),
  CONSTRAINT uq_request_plan_external UNIQUE (orchestrator_instance_scope, external_plan_id)
);

ALTER TABLE manifest_request
  ADD CONSTRAINT fk_manifest_request_current_plan FOREIGN KEY (current_plan_id) REFERENCES request_plan (id);

-- Plans received before this migration become attempt 1 of their request, with the stored actions as the artifact.
INSERT INTO request_artifact (id, request_id, artifact_type, schema_name, schema_version, canonicalization_version, content_digest, byte_size,
                              storage_kind, payload, created_at)
SELECT 'art-' || p.plan_id, p.request_id, 'PLAN', 'governance.proposed-plan', 1, 1, p.plan_digest, octet_length(p.actions::text),
       'INLINE_JSON', jsonb_build_object('planId', p.plan_id, 'stateVersion', p.state_version, 'actions', p.actions), p.received_at
FROM proposed_plan p;

INSERT INTO request_plan (id, request_id, attempt_number, orchestrator_instance_scope, external_plan_id, plan_digest, manifest_digest, state_token,
                          plan_artifact_id, context_contract_version, status, created_at, updated_at)
SELECT 'plan-' || p.plan_id, p.request_id,
       row_number() OVER (PARTITION BY p.request_id ORDER BY p.received_at, p.plan_id),
       'default', p.plan_id, p.plan_digest, p.manifest_digest, jsonb_build_object('stateVersion', p.state_version),
       'art-' || p.plan_id, 1,
       CASE r.status WHEN 'COMPLETED' THEN 'SUCCEEDED' WHEN 'FAILED' THEN 'PARTIALLY_FAILED' WHEN 'STALE_PLAN' THEN 'STALE'
                     WHEN 'PLAN_REJECTED' THEN 'DISCARDED' WHEN 'APPROVAL_EXPIRED' THEN 'DISCARDED' WHEN 'REJECTED_BY_ORCHESTRATOR' THEN 'DISCARDED'
                     WHEN 'PLAN_AUTHORIZED' THEN 'DISPATCHED' ELSE 'PROPOSED' END,
       p.received_at, p.received_at
FROM proposed_plan p JOIN manifest_request r ON r.id = p.request_id;

UPDATE manifest_request r SET current_plan_id = 'plan-' || r.plan_id
WHERE r.plan_id IS NOT NULL AND EXISTS (SELECT 1 FROM request_plan rp WHERE rp.id = 'plan-' || r.plan_id);

-- Durable queue for short application work (admission, plan processing, recovery). Not a human workflow: approvals
-- stay in the workflow engine. Work is inserted in the transaction that makes it necessary.
CREATE TABLE governance_work_item (
  id                TEXT PRIMARY KEY,
  deduplication_key TEXT NOT NULL,
  request_id        TEXT NOT NULL REFERENCES manifest_request (id),
  work_type         TEXT NOT NULL CHECK (work_type IN
                      ('EVALUATE_MANIFEST', 'PROCESS_PLAN', 'REVALIDATE_APPROVAL', 'RECOVER_EXECUTION', 'RECONCILE_EXEMPTIONS')),
  subject_ref       JSONB NOT NULL DEFAULT '{}',
  status            TEXT NOT NULL CHECK (status IN ('READY', 'RUNNING', 'RETRY', 'DONE', 'BLOCKED')),
  available_at      TIMESTAMPTZ NOT NULL,
  claim_owner       TEXT,
  claim_expires_at  TIMESTAMPTZ,
  attempt_count     INTEGER NOT NULL DEFAULT 0,
  last_error_code   TEXT,
  last_error        TEXT,
  created_at        TIMESTAMPTZ NOT NULL,
  updated_at        TIMESTAMPTZ NOT NULL,
  CONSTRAINT uq_work_item_deduplication UNIQUE (deduplication_key)
);
CREATE INDEX ix_ready_work ON governance_work_item (available_at, created_at) WHERE status IN ('READY', 'RETRY');
CREATE INDEX ix_running_work ON governance_work_item (claim_expires_at) WHERE status = 'RUNNING';
CREATE INDEX ix_work_item_request ON governance_work_item (request_id);
