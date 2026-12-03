-- Tables no code reads any more. Their rows were converted when their replacement arrived:
--   approval_request, approval_decision  -> approval_case, approval_action (V15)
--   team_configuration                   -> team_governance_config, team_authorized_prefix, team_quota_override (V12)
--   quota_reservation, repository_usage, repository_state -> nothing: usage is a fact of each plan (ADR 0012)
-- team_configuration_history stays: it is the change history the team administration API still serves.
DROP TABLE approval_decision;
DROP TABLE approval_request;
DROP TABLE quota_reservation;
DROP TABLE repository_usage;
DROP TABLE repository_state;
DROP TABLE team_configuration;

-- Retention sweep: evidence of finished requests whose retention date is not set yet, and evidence past its date.
CREATE INDEX ix_request_artifact_unstamped ON request_artifact (request_id) WHERE retain_until IS NULL AND purged_at IS NULL;
CREATE INDEX ix_request_artifact_retain_until ON request_artifact (retain_until) WHERE purged_at IS NULL AND retain_until IS NOT NULL;
