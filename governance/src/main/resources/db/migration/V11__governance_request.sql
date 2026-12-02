-- The request table takes its target name (data model section 7.1). Foreign keys follow the table; the audit target
-- type keeps the value 'manifest_request', which is part of the audit API.
ALTER TABLE manifest_request RENAME TO governance_request;
ALTER TABLE governance_request RENAME CONSTRAINT uq_manifest_request_idempotency TO uq_governance_request_idempotency;
ALTER INDEX ix_manifest_request_team RENAME TO ix_governance_request_team;
ALTER INDEX ix_manifest_request_status RENAME TO ix_governance_request_status;
ALTER INDEX ix_manifest_request_plan RENAME TO ix_governance_request_plan;
