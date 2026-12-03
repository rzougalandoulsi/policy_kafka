-- Evaluation evidence of the target data model (ADR 0012, plan Phase 4): one row per evaluation attempt with both OPA
-- passes, and one searchable row per finding. governance_decision keeps its rows and stays the record the workflow
-- reads; a policy_evaluation shares the id of its decision. The plan keeps the facts the Orchestrator sent with it.

ALTER TABLE proposed_plan
  ADD COLUMN facts JSONB,
  ADD COLUMN state_token TEXT;

COMMENT ON COLUMN proposed_plan.facts IS 'PlanFacts of the PLAN_PROPOSED event (before and after per action, ownership, usage); null for plans received before contract 3.0';

CREATE TABLE policy_evaluation (
  id                          TEXT PRIMARY KEY,
  request_id                  TEXT NOT NULL REFERENCES governance_request (id),
  plan_id                     TEXT,
  stage                       TEXT NOT NULL CHECK (stage IN ('MANIFEST', 'ACTION_PLAN', 'TEAM_REGISTRATION')),
  attempt_number              INTEGER NOT NULL CHECK (attempt_number > 0),
  state                       TEXT NOT NULL CHECK (state IN ('PENDING', 'DETECTING', 'RESOLVING', 'FINALIZING', 'COMPLETED', 'FAILED', 'SUPERSEDED')),
  outcome                     TEXT CHECK (outcome IN ('ALLOW', 'DENY', 'REQUIRE_APPROVAL', 'ERROR')),
  policy_release_id           TEXT NOT NULL,
  release_selection_revision  BIGINT,
  context_artifact_id         TEXT REFERENCES request_artifact (id),
  base_context_digest         TEXT,
  final_input_artifact_id     TEXT REFERENCES request_artifact (id),
  configuration_revisions     JSONB NOT NULL DEFAULT '{}'::jsonb,
  exception_versions          JSONB NOT NULL DEFAULT '[]'::jsonb,
  approval_evidence_refs      JSONB NOT NULL DEFAULT '[]'::jsonb,
  detector_result_artifact_id TEXT REFERENCES request_artifact (id),
  final_result_artifact_id    TEXT REFERENCES request_artifact (id),
  detector_bundle_revisions   JSONB NOT NULL DEFAULT '{}'::jsonb,
  final_bundle_revisions      JSONB NOT NULL DEFAULT '{}'::jsonb,
  detector_opa_decision_id    TEXT,
  final_opa_decision_id       TEXT,
  approval_requirements       JSONB NOT NULL DEFAULT '[]'::jsonb,
  requirements_digest         TEXT,
  evaluation_time             TIMESTAMPTZ NOT NULL,
  completed_at                TIMESTAMPTZ,
  error_code                  TEXT,
  error_detail                TEXT,
  CONSTRAINT uq_policy_evaluation_attempt UNIQUE (request_id, stage, attempt_number),
  -- A completed attempt has a business outcome; a failed one is a technical error.
  CONSTRAINT ck_policy_evaluation_outcome CHECK (
    (state = 'COMPLETED' AND outcome IN ('ALLOW', 'DENY', 'REQUIRE_APPROVAL'))
    OR (state = 'FAILED' AND outcome = 'ERROR')
    OR (state NOT IN ('COMPLETED', 'FAILED')))
);
CREATE INDEX ix_policy_evaluation_request ON policy_evaluation (request_id, evaluation_time);

CREATE TABLE policy_finding (
  id                         BIGSERIAL PRIMARY KEY,
  evaluation_id              TEXT NOT NULL REFERENCES policy_evaluation (id),
  finding_key                TEXT NOT NULL,
  policy_id                  TEXT NOT NULL,
  policy_semantics_version   TEXT NOT NULL,
  constraint_key             TEXT NOT NULL,
  subject_kind               TEXT NOT NULL,
  subject_key                TEXT NOT NULL,
  resource_type              TEXT,
  resource_key               TEXT,
  incarnation_id             TEXT,
  property_path              TEXT,
  operation                  TEXT CHECK (operation IN ('CREATE', 'UPDATE', 'DELETE', 'UNCHANGED')),
  action_id                  TEXT,
  effect                     TEXT NOT NULL CHECK (effect IN ('DENY', 'REQUIRE_APPROVAL', 'WARN')),
  -- SHADOW: the policy runs in shadow mode. DEFERRED: admission left the check to the plan stage (legacy exemption).
  disposition                TEXT NOT NULL CHECK (disposition IN
                               ('BLOCKING', 'EXEMPTED', 'APPROVAL_PENDING', 'APPROVAL_SATISFIED', 'WARNING', 'SHADOW', 'DEFERRED')),
  policy_exception_id        TEXT,
  resource_exemption_rule_id TEXT,
  applied_grant_revision     BIGINT,
  approval_case_id           TEXT,
  message_code               TEXT NOT NULL,
  message                    TEXT NOT NULL,
  details                    JSONB NOT NULL DEFAULT '{}'::jsonb,
  CONSTRAINT uq_policy_finding_key UNIQUE (evaluation_id, finding_key),
  -- An exempted finding names exactly one grant and its revision; nothing else names a grant.
  CONSTRAINT ck_policy_finding_grant CHECK (
    (disposition = 'EXEMPTED' AND applied_grant_revision IS NOT NULL
       AND ((policy_exception_id IS NOT NULL)::int + (resource_exemption_rule_id IS NOT NULL)::int) = 1)
    OR (disposition <> 'EXEMPTED' AND policy_exception_id IS NULL AND resource_exemption_rule_id IS NULL AND applied_grant_revision IS NULL))
);
CREATE INDEX ix_policy_finding_policy ON policy_finding (policy_id, disposition);
CREATE INDEX ix_policy_finding_resource ON policy_finding (resource_type, resource_key) WHERE resource_key IS NOT NULL;
