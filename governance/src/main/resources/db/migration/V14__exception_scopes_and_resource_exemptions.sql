-- Grants of the target data model (ADR 0012, plan Phase 4).
-- 1. policy_exception becomes an ordinary exception with an explicit subject, a versioned scope with selectors, a
--    validity window, a status and a revision. The earlier columns stay as they were (the API still shows them).
-- 2. resource_exemption and resource_exemption_rule hold the accepted condition of an existing resource lifetime,
--    one row per exempted violation. Enrolling existing resources is a separate procedure; nothing is inserted here.

ALTER TABLE policy_exception
  ADD COLUMN policy_semantics_version TEXT NOT NULL DEFAULT '1',
  ADD COLUMN constraint_key           TEXT NOT NULL DEFAULT '*',
  ADD COLUMN subject_type             TEXT,
  ADD COLUMN subject_ref              JSONB,
  ADD COLUMN scope                    JSONB,
  ADD COLUMN effect                   TEXT NOT NULL DEFAULT 'WAIVE_VIOLATION' CHECK (effect = 'WAIVE_VIOLATION'),
  ADD COLUMN conditions               JSONB NOT NULL DEFAULT '{}'::jsonb,
  ADD COLUMN valid_from               TIMESTAMPTZ,
  ADD COLUMN status                   TEXT,
  ADD COLUMN revision                 BIGINT NOT NULL DEFAULT 1 CHECK (revision > 0),
  ADD COLUMN approved_by              TEXT,
  ADD COLUMN replaces_exception_id    TEXT REFERENCES policy_exception (id),
  ADD COLUMN review_note              TEXT;

COMMENT ON COLUMN policy_exception.constraint_key IS 'Constraint of the policy the grant covers; * covers every constraint of the policy';
COMMENT ON COLUMN policy_exception.scope IS 'schemaVersion 1: environments and repositories {mode ANY|EXACT, ids}, resourceType, resourceSelector {type ANY|EXACT|PREFIX, value}, stages, operations';
COMMENT ON COLUMN policy_exception.review_note IS 'Why a migrated exception was not activated';

-- A literal pattern becomes EXACT, a trailing * becomes PREFIX, a lone * becomes ANY. Any other glob has no equivalent
-- selector: the row keeps its pattern, is set PENDING (never handed to OPA) and carries a note for manual review.
UPDATE policy_exception e SET
  subject_type = CASE WHEN principal_id IS NULL THEN 'TEAM' ELSE 'PRINCIPAL' END,
  subject_ref  = CASE WHEN principal_id IS NULL THEN jsonb_build_object('teamId', team_id) ELSE jsonb_build_object('subject', principal_id) END,
  valid_from   = created_at,
  approved_by  = created_by,
  scope = jsonb_strip_nulls(jsonb_build_object(
    'schemaVersion', 1,
    'environments', CASE WHEN environment = '*' THEN jsonb_build_object('mode', 'ANY')
                         ELSE jsonb_build_object('mode', 'EXACT', 'ids', jsonb_build_array(environment)) END,
    'resourceSelector', CASE
        WHEN resource_pattern = '*' THEN jsonb_build_object('type', 'ANY')
        WHEN resource_pattern !~ '[*?{}]|\[|\]' THEN jsonb_build_object('type', 'EXACT', 'value', resource_pattern)
        WHEN right(resource_pattern, 1) = '*' AND left(resource_pattern, length(resource_pattern) - 1) !~ '[*?{}]|\[|\]'
          THEN jsonb_build_object('type', 'PREFIX', 'value', left(resource_pattern, length(resource_pattern) - 1))
        ELSE jsonb_build_object('type', 'UNSUPPORTED_GLOB', 'value', resource_pattern) END,
    'operations', (SELECT jsonb_agg(DISTINCT CASE WHEN t ~ '_(CREATE|ASSIGN)$' THEN 'CREATE' WHEN t ~ '_UPDATE$' THEN 'UPDATE'
                                                  WHEN t ~ '_(DELETE|REVOKE)$' THEN 'DELETE' ELSE t END)
                   FROM jsonb_array_elements_text(e.action_types) AS t)));

UPDATE policy_exception SET
  status = CASE WHEN revoked_at IS NOT NULL THEN 'REVOKED'
                WHEN scope -> 'resourceSelector' ->> 'type' = 'UNSUPPORTED_GLOB' THEN 'PENDING' ELSE 'ACTIVE' END,
  review_note = CASE WHEN scope -> 'resourceSelector' ->> 'type' = 'UNSUPPORTED_GLOB'
                     THEN 'Resource pattern ' || resource_pattern || ' is a glob without an equivalent EXACT or PREFIX selector; replace it with explicit exceptions'
                     END;

ALTER TABLE policy_exception
  ALTER COLUMN subject_type SET NOT NULL,
  ALTER COLUMN subject_ref SET NOT NULL,
  ALTER COLUMN scope SET NOT NULL,
  ALTER COLUMN valid_from SET NOT NULL,
  ALTER COLUMN status SET NOT NULL,
  ADD CONSTRAINT ck_policy_exception_subject CHECK (subject_type IN ('PRINCIPAL', 'TEAM')),
  ADD CONSTRAINT ck_policy_exception_status CHECK (status IN ('PENDING', 'ACTIVE', 'REVOKED')),
  ADD CONSTRAINT ck_policy_exception_window CHECK (expires_at > valid_from),
  -- An exception whose selector is not one OPA understands can never be active.
  ADD CONSTRAINT ck_policy_exception_selector CHECK (status <> 'ACTIVE' OR scope -> 'resourceSelector' ->> 'type' IN ('ANY', 'EXACT', 'PREFIX'));

DROP INDEX ix_policy_exception_scope;
CREATE INDEX ix_policy_exception_lookup ON policy_exception (team_id, policy_id, expires_at) WHERE status = 'ACTIVE';

CREATE TABLE resource_exemption (
  id                      TEXT PRIMARY KEY,
  team_id                 TEXT NOT NULL,
  resource_type           TEXT NOT NULL,
  resource_key            TEXT NOT NULL,
  incarnation_id          TEXT NOT NULL CHECK (incarnation_id <> ''),
  identity_schema_version INTEGER NOT NULL DEFAULT 1 CHECK (identity_schema_version > 0),
  original_repository_id  TEXT,
  status                  TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'RETIRED', 'REVOKED')),
  revision                BIGINT NOT NULL DEFAULT 1 CHECK (revision > 0),
  evidence_reference      TEXT NOT NULL,
  created_at              TIMESTAMPTZ NOT NULL,
  created_by              JSONB NOT NULL DEFAULT '{}'::jsonb,
  retired_at              TIMESTAMPTZ,
  revoked_at              TIMESTAMPTZ,
  revoked_by              JSONB,
  revoke_reason           TEXT,
  -- One row per resource lifetime: a recreated resource has another incarnation and inherits nothing.
  CONSTRAINT uq_resource_exemption_lifetime UNIQUE (team_id, resource_type, resource_key, incarnation_id)
);
COMMENT ON COLUMN resource_exemption.original_repository_id IS 'Provenance only: the exemption follows the resource inside the team, not the repository';

CREATE TABLE resource_exemption_rule (
  id                             TEXT PRIMARY KEY,
  resource_exemption_id          TEXT NOT NULL REFERENCES resource_exemption (id),
  policy_id                      TEXT NOT NULL,
  policy_semantics_version       TEXT NOT NULL,
  constraint_key                 TEXT NOT NULL,
  -- JSON Pointer of the property, or @constraint when the constraint has no single property.
  property_path                  TEXT NOT NULL,
  comparison_strategy            TEXT NOT NULL CHECK (comparison_strategy IN ('PRESERVE_EXACT', 'MAXIMUM_BOUND', 'MINIMUM_BOUND', 'PERMISSION_SUBSET')),
  -- {"schemaVersion": 1, "value": ...}: the exact preserved value, or the bound that may only tighten.
  tolerated_condition            JSONB NOT NULL,
  original_evidence              JSONB NOT NULL DEFAULT '{}'::jsonb,
  status                         TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'REMEDIATED', 'RETIRED', 'REVOKED')),
  valid_from                     TIMESTAMPTZ NOT NULL,
  expires_at                     TIMESTAMPTZ,
  revision                       BIGINT NOT NULL DEFAULT 1 CHECK (revision > 0),
  last_confirmed_evidence_ref    TEXT,
  last_confirmed_state_token     JSONB,
  last_confirmed_source_revision JSONB,
  updated_at                     TIMESTAMPTZ NOT NULL,
  CONSTRAINT uq_resource_exemption_rule UNIQUE (resource_exemption_id, policy_id, policy_semantics_version, constraint_key, property_path),
  CONSTRAINT ck_resource_exemption_rule_window CHECK (expires_at IS NULL OR expires_at > valid_from)
);
CREATE INDEX ix_resource_exemption_rule_policy ON resource_exemption_rule (policy_id, constraint_key) WHERE status = 'ACTIVE';
