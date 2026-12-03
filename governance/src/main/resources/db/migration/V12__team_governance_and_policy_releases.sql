-- Team governance configuration in the target model (data model sections 5 and 6): profile, normalized prefixes,
-- quota definitions with per-team overrides, and immutable policy release records with the selection per deployment
-- realm. team_configuration stays in place, unread, until the clean-up phase; its history table keeps being written.

CREATE TABLE team_governance_config (
  team_id                   TEXT PRIMARY KEY,
  status                    TEXT NOT NULL CHECK (status IN ('PENDING_REGISTRATION', 'ACTIVE', 'SUSPENDED', 'DISABLED')),
  policy_parameters         JSONB NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(policy_parameters) = 'object'),
  parameters_schema_version INTEGER NOT NULL DEFAULT 1 CHECK (parameters_schema_version > 0),
  revision                  BIGINT NOT NULL DEFAULT 1 CHECK (revision > 0),
  registration_request_id   TEXT REFERENCES governance_request (id),
  -- Ownership of the row (an enterprise registry may own it); carried over from team_configuration.
  source                    TEXT NOT NULL DEFAULT 'governance',
  source_version            TEXT,
  synced_at                 TIMESTAMPTZ,
  comment                   TEXT,
  created_at                TIMESTAMPTZ NOT NULL,
  updated_at                TIMESTAMPTZ NOT NULL,
  created_by                JSONB NOT NULL,
  updated_by                JSONB NOT NULL
);

CREATE TABLE team_authorized_prefix (
  id            TEXT PRIMARY KEY,
  team_id       TEXT NOT NULL REFERENCES team_governance_config (team_id) ON DELETE CASCADE,
  resource_type TEXT NOT NULL,
  scope_key     TEXT NOT NULL,
  prefix        TEXT NOT NULL CHECK (prefix <> ''),
  status        TEXT NOT NULL CHECK (status IN ('ACTIVE', 'REVOKED')),
  created_at    TIMESTAMPTZ NOT NULL,
  created_by    JSONB NOT NULL,
  revoked_at    TIMESTAMPTZ,
  revoked_by    JSONB
);
CREATE UNIQUE INDEX uq_team_prefix_active ON team_authorized_prefix (team_id, resource_type, scope_key, prefix) WHERE status = 'ACTIVE';
CREATE INDEX ix_team_prefix_team ON team_authorized_prefix (team_id, status);

-- scope_key: EACH_ENVIRONMENT (the limit applies to each environment separately) or ENV:<environment> (ADR 0012, Q4).
CREATE TABLE quota_definition (
  metric        TEXT NOT NULL,
  scope_key     TEXT NOT NULL,
  unit          TEXT NOT NULL,
  default_limit BIGINT NOT NULL CHECK (default_limit >= 0),
  enabled       BOOLEAN NOT NULL,
  revision      BIGINT NOT NULL DEFAULT 1 CHECK (revision > 0),
  updated_at    TIMESTAMPTZ NOT NULL,
  updated_by    JSONB NOT NULL,
  reason        TEXT,
  PRIMARY KEY (metric, scope_key)
);

CREATE TABLE team_quota_override (
  id          TEXT PRIMARY KEY,
  team_id     TEXT NOT NULL REFERENCES team_governance_config (team_id) ON DELETE CASCADE,
  metric      TEXT NOT NULL,
  scope_key   TEXT NOT NULL,
  limit_value BIGINT NOT NULL CHECK (limit_value >= 0),
  status      TEXT NOT NULL CHECK (status IN ('ACTIVE', 'REVOKED')),
  valid_from  TIMESTAMPTZ NOT NULL,
  expires_at  TIMESTAMPTZ,
  revision    BIGINT NOT NULL DEFAULT 1 CHECK (revision > 0),
  reason      TEXT,
  created_at  TIMESTAMPTZ NOT NULL,
  created_by  JSONB NOT NULL,
  revoked_at  TIMESTAMPTZ,
  revoked_by  JSONB,
  FOREIGN KEY (metric, scope_key) REFERENCES quota_definition (metric, scope_key)
);
CREATE UNIQUE INDEX uq_team_quota_override_active ON team_quota_override (team_id, metric, scope_key) WHERE status = 'ACTIVE';

-- No global allocation existed before: the definitions start disabled, so only team overrides are enforced.
INSERT INTO quota_definition (metric, scope_key, unit, default_limit, enabled, updated_at, updated_by, reason)
SELECT m.metric, 'EACH_ENVIRONMENT', m.unit, 0, false, now(), '{"type":"SYSTEM","id":"migration"}'::jsonb, 'Created by migration V12; not enforced until enabled'
FROM (VALUES ('TOPICS', 'TOPIC'), ('TOPIC_PARTITIONS', 'PARTITION'), ('SCHEMAS', 'SCHEMA'), ('IDENTITY_POOLS', 'IDENTITY_POOL'),
             ('SERVICE_ACCOUNTS', 'SERVICE_ACCOUNT'), ('CONNECTORS', 'CONNECTOR'), ('RBAC_BINDINGS', 'RBAC_BINDING'),
             ('FLINK_STATEMENTS', 'FLINK_STATEMENT')) AS m(metric, unit);

-- Existing team configurations.
INSERT INTO team_governance_config (team_id, status, policy_parameters, revision, source, source_version, synced_at, comment, created_at, updated_at, created_by, updated_by)
SELECT t.team_id, 'ACTIVE', jsonb_build_object('allowedRoles', t.allowed_roles, 'environments', t.environments), t.version, t.source, t.source_version,
       t.synced_at, t.comment, t.created_at, t.updated_at,
       jsonb_build_object('type', 'USER', 'id', t.updated_by), jsonb_build_object('type', 'USER', 'id', t.updated_by)
FROM team_configuration t;

INSERT INTO team_authorized_prefix (id, team_id, resource_type, scope_key, prefix, status, created_at, created_by)
SELECT 'pfx-' || gen_random_uuid(), t.team_id, 'ALL', 'GLOBAL', p.prefix, 'ACTIVE', t.updated_at, jsonb_build_object('type', 'USER', 'id', t.updated_by)
FROM team_configuration t, LATERAL (SELECT DISTINCT value AS prefix FROM jsonb_array_elements_text(t.authorized_prefixes) WHERE value <> '') p;

INSERT INTO team_quota_override (id, team_id, metric, scope_key, limit_value, status, valid_from, reason, created_at, created_by)
SELECT 'qov-' || gen_random_uuid(), t.team_id, k.metric, 'EACH_ENVIRONMENT', (q.value)::bigint, 'ACTIVE', t.updated_at,
       'Migrated from team_configuration', t.updated_at, jsonb_build_object('type', 'USER', 'id', t.updated_by)
FROM team_configuration t, LATERAL jsonb_each_text(t.quotas) q
JOIN (VALUES ('topics', 'TOPICS'), ('topicPartitions', 'TOPIC_PARTITIONS'), ('schemas', 'SCHEMAS'), ('identityPools', 'IDENTITY_POOLS'),
             ('serviceAccounts', 'SERVICE_ACCOUNTS'), ('connectors', 'CONNECTORS'), ('rbacBindings', 'RBAC_BINDINGS'),
             ('flinkStatements', 'FLINK_STATEMENTS')) AS k(key, metric) ON k.key = q.key;

-- Teams that only ever used the implicit default (one prefix "<team><separator>", no quota) get it as an explicit
-- profile, so the default stops being invented at evaluation time for teams that already have requests.
INSERT INTO team_governance_config (team_id, status, comment, created_at, updated_at, created_by, updated_by)
SELECT DISTINCT r.team_id, 'ACTIVE', 'Backfilled by migration V12 from the implicit default', now(), now(),
       '{"type":"SYSTEM","id":"migration"}'::jsonb, '{"type":"SYSTEM","id":"migration"}'::jsonb
FROM governance_request r WHERE NOT EXISTS (SELECT 1 FROM team_governance_config c WHERE c.team_id = r.team_id);

INSERT INTO team_authorized_prefix (id, team_id, resource_type, scope_key, prefix, status, created_at, created_by)
SELECT 'pfx-' || gen_random_uuid(), c.team_id, 'ALL', 'GLOBAL',
       lower(c.team_id) || COALESCE((SELECT content -> 'naming' ->> 'teamPrefixSeparator' FROM policy_configuration WHERE status = 'ACTIVE'), '.'),
       'ACTIVE', now(), '{"type":"SYSTEM","id":"migration"}'::jsonb
FROM team_governance_config c WHERE c.comment = 'Backfilled by migration V12 from the implicit default';

-- Policy releases: one immutable row per bundle combination this installation was told to run, and the release
-- currently expected per deployment realm (the expectation, not proof of what each OPA sidecar loaded).
CREATE TABLE policy_release (
  id                      TEXT PRIMARY KEY,
  manifest_digest         TEXT NOT NULL UNIQUE,
  bundle_manifest         JSONB NOT NULL CHECK (jsonb_typeof(bundle_manifest) = 'object'),
  input_contract_version  INTEGER NOT NULL,
  output_contract_version INTEGER NOT NULL,
  policy_catalog_ref      TEXT,
  source                  TEXT NOT NULL,
  source_commit           TEXT,
  created_at              TIMESTAMPTZ NOT NULL
);

CREATE TABLE policy_release_selection (
  deployment_realm TEXT PRIMARY KEY,
  release_id       TEXT NOT NULL REFERENCES policy_release (id),
  revision         BIGINT NOT NULL DEFAULT 1 CHECK (revision > 0),
  selected_at      TIMESTAMPTZ NOT NULL,
  selected_by      JSONB NOT NULL
);

-- Team registration is a request of its own kind; it carries no manifest content.
ALTER TABLE governance_request ADD COLUMN registration JSONB;
