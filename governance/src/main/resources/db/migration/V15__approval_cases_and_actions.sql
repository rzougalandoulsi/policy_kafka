-- Approvals driven by the requirements OPA returns (data model 10.3, 10.4). A case is one approval round on one exact
-- target (manifest digest, or plan digest) and one exact set of requirements; an action is one authenticated vote on
-- one requirement. The workflow engine owns tasks, the deadline timer and cancellation; these tables keep the public
-- correlation and the evidence. approval_request and approval_decision are no longer read (dropped with the other
-- superseded tables at the end of the alignment); approval_configuration stays as the source of the default approver
-- groups, quorum and deadline handed to the policies.

CREATE TABLE approval_case (
  id                            TEXT PRIMARY KEY,
  request_id                    TEXT        NOT NULL REFERENCES governance_request (id),
  stage                         TEXT        NOT NULL CHECK (stage IN ('MANIFEST', 'ACTION_PLAN')),
  plan_id                       TEXT,
  opening_evaluation_id         TEXT        NOT NULL,
  round_number                  INT         NOT NULL CHECK (round_number >= 1),
  target_digest                 TEXT        NOT NULL,
  manifest_digest               TEXT        NOT NULL,
  plan_digest                   TEXT,
  requirements                  JSONB       NOT NULL,
  requirements_digest           TEXT        NOT NULL,
  policy_release_id             TEXT        NOT NULL DEFAULT '',
  configuration_digest          TEXT,
  flowable_definition_id        TEXT,
  flowable_definition_version   INT,
  flowable_process_instance_id  TEXT,
  business_key                  TEXT        NOT NULL,
  status_projection             TEXT        NOT NULL
                                CHECK (status_projection IN ('PENDING', 'APPROVED', 'REJECTED', 'EXPIRED', 'CANCELLED', 'SUPERSEDED')),
  requester_id                  TEXT        NOT NULL,
  deadline_at                   TIMESTAMPTZ NOT NULL,
  created_at                    TIMESTAMPTZ NOT NULL,
  completed_at                  TIMESTAMPTZ,
  resolution_reason             TEXT,
  approval_evidence_artifact_id TEXT REFERENCES request_artifact (id),
  evidence_expires_at           TIMESTAMPTZ,
  revision                      BIGINT      NOT NULL DEFAULT 0,
  CONSTRAINT ck_approval_case_plan CHECK (stage = 'MANIFEST' OR (plan_id IS NOT NULL AND plan_digest IS NOT NULL))
);

CREATE UNIQUE INDEX uq_approval_round ON approval_case (request_id, stage, round_number);
-- One open case per request and stage, hence never two open cases for one target and requirement set: a replayed
-- trigger cannot start a second workflow.
CREATE UNIQUE INDEX uq_approval_case_open ON approval_case (request_id, stage) WHERE status_projection = 'PENDING';
CREATE UNIQUE INDEX uq_approval_case_process ON approval_case (flowable_process_instance_id) WHERE flowable_process_instance_id IS NOT NULL;
CREATE INDEX ix_approval_case_status ON approval_case (status_projection, deadline_at);
CREATE INDEX ix_approval_case_request ON approval_case (request_id, created_at);

COMMENT ON COLUMN approval_case.status_projection IS 'Written by the workflow transition handlers only; never set through the API';
COMMENT ON COLUMN approval_case.requirements IS 'Immutable: the requirements exactly as the opening evaluation returned them';

CREATE TABLE approval_action (
  id                     TEXT PRIMARY KEY,
  approval_case_id       TEXT        NOT NULL REFERENCES approval_case (id),
  requirement_id         TEXT        NOT NULL,
  flowable_task_id       TEXT,
  actor_ref              JSONB       NOT NULL,
  actor_key              TEXT        NOT NULL,
  action                 TEXT        NOT NULL CHECK (action IN ('APPROVE', 'REJECT')),
  comment                TEXT CHECK (comment IS NULL OR length(comment) <= 2000),
  idempotency_key        TEXT        NOT NULL,
  payload_digest         TEXT        NOT NULL,
  authorization_evidence JSONB       NOT NULL DEFAULT '{}'::jsonb,
  created_at             TIMESTAMPTZ NOT NULL
);

-- One effective vote per requirement and principal: a repeated delivery never adds to the quorum.
CREATE UNIQUE INDEX uq_approval_vote ON approval_action (approval_case_id, requirement_id, actor_key);
-- One call may vote on several requirements of the case, so the retry protection is per requirement as well.
CREATE UNIQUE INDEX uq_approval_action_idempotency ON approval_action (approval_case_id, actor_key, idempotency_key, requirement_id);
CREATE INDEX ix_approval_action_case ON approval_action (approval_case_id, created_at);

-- Existing approvals. Each one becomes a case with one requirement per approval policy that raised it (one generic
-- requirement when none was recorded), carrying the approver roles, quorum and separation of duties it was opened with.
INSERT INTO approval_case (id, request_id, stage, plan_id, opening_evaluation_id, round_number, target_digest, manifest_digest, plan_digest,
                           requirements, requirements_digest, policy_release_id, flowable_process_instance_id, business_key, status_projection,
                           requester_id, deadline_at, created_at, completed_at, resolution_reason, revision)
SELECT a.id, a.request_id, CASE a.stage WHEN 'REQUEST' THEN 'MANIFEST' ELSE 'ACTION_PLAN' END,
       CASE WHEN a.stage = 'REQUEST' THEN NULL ELSE coalesce(a.plan_id, '') END,
       a.decision_id,
       row_number() OVER (PARTITION BY a.request_id, a.stage ORDER BY a.created_at, a.id),
       a.digest, r.manifest_digest,
       CASE WHEN a.stage = 'REQUEST' THEN NULL ELSE coalesce(a.plan_digest, a.digest) END,
       req.requirements, encode(sha256(convert_to(req.requirements::text, 'UTF8')), 'hex'),
       coalesce(d.policy_revision, ''), a.process_instance_id, a.id, a.status, a.requester_id, a.expires_at, a.created_at, a.resolved_at,
       a.resolution_reason, a.version
FROM approval_request a
JOIN governance_request r ON r.id = a.request_id
LEFT JOIN governance_decision d ON d.id = a.decision_id
CROSS JOIN LATERAL (
  SELECT jsonb_agg(jsonb_build_object(
           'requirementId', p.policy_id,
           'requirementVersion', 1,
           'eligibleGroups', a.approver_roles,
           'quorum', a.required_approvals,
           'requesterMayApprove', NOT a.separation_of_duties,
           'expiresAfterSeconds', greatest(1, extract(epoch FROM (a.expires_at - a.created_at))::int),
           'target', jsonb_build_object(
             'kind', CASE WHEN a.stage = 'REQUEST' THEN 'MANIFEST' ELSE 'PLAN' END,
             'manifestDigest', r.manifest_digest,
             'planDigest', CASE WHEN a.stage = 'REQUEST' THEN NULL ELSE coalesce(a.plan_digest, a.digest) END),
           'findingKeys', '[]'::jsonb,
           'message', p.message) ORDER BY p.policy_id) AS requirements
  FROM (
    SELECT e ->> 'policyId' AS policy_id, string_agg(DISTINCT e ->> 'message', '; ') AS message
    FROM jsonb_array_elements(a.requirements) e
    WHERE e ->> 'policyId' IS NOT NULL AND coalesce(e ->> 'enforcement', 'enforce') <> 'shadow'
    GROUP BY e ->> 'policyId'
    UNION ALL
    SELECT 'APPROVAL', 'approval required'
    WHERE NOT EXISTS (SELECT 1 FROM jsonb_array_elements(a.requirements) e
                      WHERE e ->> 'policyId' IS NOT NULL AND coalesce(e ->> 'enforcement', 'enforce') <> 'shadow')
  ) p
) req;

-- One vote per approver and requirement of the case.
INSERT INTO approval_action (id, approval_case_id, requirement_id, actor_ref, actor_key, action, comment, idempotency_key, payload_digest,
                             authorization_evidence, created_at)
SELECT d.id || ':' || (q.requirement ->> 'requirementId'), d.approval_id, q.requirement ->> 'requirementId',
       jsonb_build_object('subject', d.approver_id), d.approver_id, d.verdict, left(d.comment, 2000), 'migrated:' || d.id, '',
       jsonb_build_object('migrated', true, 'groups', q.requirement -> 'eligibleGroups'), d.decided_at
FROM approval_decision d
JOIN approval_case c ON c.id = d.approval_id
CROSS JOIN LATERAL jsonb_array_elements(c.requirements) AS q (requirement);
