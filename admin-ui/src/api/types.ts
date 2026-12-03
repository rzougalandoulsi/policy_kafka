/**
 * Hand-maintained mirror of the Governance API records (governance/src/main/java/.../api and domain).
 * Instants are ISO-8601 strings. Run scripts/gen-api.sh to compare against the live OpenAPI document.
 */

export type VersionStatus = 'DRAFT' | 'UPLOADED' | 'ACTIVE' | 'RETIRED' | 'FAILED';

/** api/ApiError.java */
export interface ApiErrorBody {
  code: string;
  message: string;
  timestamp: string;
  errors: string[];
  details: Record<string, unknown>;
}

/** domain/exception/PolicyException.java */
export interface PolicyException {
  id: string;
  policyId: string;
  principalId: string | null;
  teamId: string;
  environment: string;
  resourcePattern: string;
  actionTypes: string[];
  reason: string;
  expiresAt: string;
  createdBy: string;
  createdAt: string;
  revokedBy: string | null;
  revokedAt: string | null;
  revokeReason: string | null;
  /** Explicit grant model; `subject` and `scope` are what the policies evaluate. */
  policySemanticsVersion: string;
  /** Constraint of the policy the grant covers; `*` covers every constraint of the policy. */
  constraintKey: string;
  subjectType: 'PRINCIPAL' | 'TEAM';
  subject: Record<string, unknown>;
  scope: ExceptionScope;
  validFrom: string;
  /** PENDING: not activated (see reviewNote). An expired grant stays ACTIVE and applies to nothing. */
  status: 'PENDING' | 'ACTIVE' | 'REVOKED';
  /** Also returned as ETag by GET /{id}. */
  revision: number;
  reviewNote: string | null;
}

/** domain/exception/ExceptionScope.java (schema version 1). An absent restriction is written out as ANY. */
export interface ExceptionScope {
  schemaVersion?: number;
  environments?: { mode: 'ANY' | 'EXACT'; ids?: string[] };
  repositories?: { mode: 'ANY' | 'EXACT'; ids?: string[] };
  resourceType?: string;
  resourceSelector?: { type: string; value?: string };
  stages?: string[];
  operations?: string[];
  [k: string]: unknown;
}

export const EXCEPTION_STAGES = ['MANIFEST', 'ACTION_PLAN'] as const;
export const EXCEPTION_OPERATIONS = ['CREATE', 'UPDATE', 'DELETE'] as const;

/** ExceptionAdminController.CreateBody. resourcePattern is *, a literal name or a prefix ending with *. */
export interface CreateExceptionBody {
  policyId: string;
  principalId?: string | null;
  teamId: string;
  environment?: string | null;
  resourcePattern?: string | null;
  actionTypes?: string[];
  expiresAt: string;
  reason: string;
  constraintKey?: string | null;
  resourceType?: string | null;
  repositories?: string[];
  stages?: Array<'MANIFEST' | 'ACTION_PLAN'>;
  operations?: Array<'CREATE' | 'UPDATE' | 'DELETE'>;
  validFrom?: string | null;
}

/** domain/policy/PolicyConfiguration.java */
export interface PolicyConfiguration {
  id: string;
  version: number;
  content: PolicyConfigurationContent;
  status: VersionStatus;
  comment: string | null;
  createdBy: string;
  createdAt: string;
  activatedAt: string | null;
  retiredAt: string | null;
}

/** Shape seeded by V2__policy_management.sql; validated by PolicyConfigurationService.validate. */
export type EnforcementMode = 'enforce' | 'shadow';

export interface PolicyConfigurationContent {
  /** Per policy id: enforce (default) or shadow (recorded as a finding, never blocking). */
  enforcement?: Record<string, EnforcementMode>;
  naming: {
    topicPattern: string;
    requireTeamPrefix: boolean;
    teamPrefixSeparator: string;
    environmentRestrictions: Record<string, { forbiddenPatterns: string[] }>;
    [k: string]: unknown;
  };
  rbac: {
    allowedRoles: string[];
    forbiddenRoles: string[];
    environmentRoles: Record<string, string[]>;
    teamRoles: Record<string, string[]>;
    sensitiveRoles: string[];
    [k: string]: unknown;
  };
  limits: {
    maxTopicsPerManifest: number;
    maxPartitionsPerTopic: number;
    maxPartitionsPerPlan: number;
    maxRetentionMs: number;
    environmentOverrides: Record<
      string,
      Partial<
        Record<
          'maxTopicsPerManifest' | 'maxPartitionsPerTopic' | 'maxPartitionsPerPlan' | 'maxRetentionMs',
          number
        >
      >
    >;
    [k: string]: unknown;
  };
  destructive: {
    topicDeleteAllowedEnvironments: string[];
    rbacRevokeAllowedEnvironments: string[];
    identityPoolDeleteAllowedEnvironments: string[];
    [k: string]: unknown;
  };
  approvals: {
    productionTopicDeletion: boolean;
    highImpactPartitionThreshold: number;
    sensitiveRoleAssignment: boolean;
    sensitiveEnvironments: string[];
    [k: string]: unknown;
  };
  [k: string]: unknown;
}

/** PolicyConfigurationAdminController.CreateBody */
export interface CreatePolicyConfigurationBody {
  content: PolicyConfigurationContent | Record<string, unknown>;
  comment?: string | null;
}

/** The six bundle roots (governance/<name>); GovernanceProperties.Opa.bundles, in display order. */
export const BUNDLE_NAMES = ['core', 'manifests', 'naming', 'quotas', 'resources', 'changes'] as const;
export type BundleName = (typeof BUNDLE_NAMES)[number];

/** domain/policy/PolicyBundleVersion.java: one version of one bundle; exactly one ACTIVE per bundle name. */
export interface PolicyBundleVersion {
  id: string;
  bundleName: string;
  revision: string;
  sha256: string;
  manifest: Record<string, unknown>;
  testReport: { passed?: number; names?: string[] } | null;
  status: VersionStatus;
  comment: string | null;
  uploadedBy: string;
  uploadedAt: string;
  activatedAt: string | null;
  retiredAt: string | null;
  failureReason: string | null;
}

/** PolicyBundleAdminController.UploadBody */
export interface UploadBundleBody {
  bundleBase64: string;
  testReportJson: string;
  comment?: string | null;
}

/** PolicyBundleService.BundleDiagnostics: expected (ACTIVE) versus the revision OPA reports for one bundle. */
export interface BundleDiagnostics {
  expected: string | null;
  loaded: string | null;
  match: boolean;
}

/** PolicyBundleService.RevisionDiagnostics: the policy release versus OPA, per bundle. */
export interface RevisionDiagnostics {
  releaseId: string | null;
  /** true only when every required bundle runs exactly its ACTIVE revision */
  match: boolean;
  /** data.governance.core.ready: every bundle loaded with a compatible contract version */
  ready: boolean;
  bundles: Record<string, BundleDiagnostics>;
  /** local (ACTIVE versions in the database) or release (mounted release manifest, OPA pulls from Artifactory) */
  mode?: 'local' | 'release' | string;
  /** where the expected release comes from, e.g. "database (ACTIVE bundle versions)" or "file:/etc/governance/release.json" */
  source?: string;
}

/** PolicyReleaseController.ActivateReleaseBody */
export interface ActivateReleaseBody {
  versionIds: string[];
}

/** domain/policy/PolicyRelease.java */
export interface PolicyReleaseActivation {
  id: string;
  revisions: Record<string, string>;
}

/** domain/policy/ApprovalConfiguration.java */
export interface ApprovalConfiguration {
  id: string;
  version: number;
  approverRoles: string[];
  requiredApprovals: number;
  separationOfDuties: boolean;
  ttlHours: number;
  status: VersionStatus;
  createdBy: string;
  createdAt: string;
  activatedAt: string | null;
}

/** ApprovalConfigurationAdminController.CreateBody */
export interface CreateApprovalConfigurationBody {
  approverRoles: string[];
  requiredApprovals: number;
  separationOfDuties: boolean;
  ttlHours: number;
}

/** AuditRepository.AuditEntry */
export interface AuditEntry {
  id: number;
  occurredAt: string;
  actorId: string;
  action: string;
  targetType: string;
  targetId: string;
  requestId: string | null;
  details: Record<string, unknown>;
}

export interface AuditQuery {
  targetType?: string;
  targetId?: string;
  requestId?: string;
  actor?: string;
  since?: string;
  limit?: number;
}

/** DeadLetterRepository.DeadLetter */
export interface DeadLetter {
  id: number;
  topic: string;
  partition: number;
  offset: number;
  key: string | null;
  eventId: string | null;
  requestId: string | null;
  reason: string;
  error: string | null;
  recordedAt: string;
  resolvedAt: string | null;
}

/** data.governance.core.policy_catalog via GET /api/v1/admin/policies */
export interface CatalogPolicy {
  policyId: string;
  /** bundle that declares the policy (core, naming, ...) */
  bundle?: string;
  kind: 'VIOLATION' | 'APPROVAL';
  section: 'naming' | 'rbac' | 'limits' | 'destructive' | 'approvals' | 'manifests' | 'teams';
  severity: 'HARD_DENY' | 'DENY' | 'REQUIRE_APPROVAL';
  /** true when the policy accepts at least one grant kind */
  bypassable: boolean;
  /** MANIFEST since policy contract 3.0 (REQUEST before) */
  stages: Array<'MANIFEST' | 'REQUEST' | 'ACTION_PLAN'>;
  resourceType: string;
  description: string;
  /** policy contract 3.0 */
  semanticsVersion?: string;
  constraintKey?: string;
  acceptedGrantKinds?: Array<'PRINCIPAL_EXCEPTION' | 'RESOURCE_LEGACY'>;
  legacyComparisonStrategy?: 'PRESERVE_EXACT' | 'MAXIMUM_BOUND' | 'MINIMUM_BOUND' | 'PERMISSION_SUBSET' | 'NOT_EXEMPTABLE';
  evaluationScope?: string;
}

/** Action types the Orchestrator emits (contracts + simulator); exceptions may be scoped to them. */
export const KNOWN_ACTION_TYPES = [
  'TOPIC_CREATE',
  'TOPIC_UPDATE',
  'TOPIC_DELETE',
  'RBAC_ASSIGN',
  'RBAC_REVOKE',
  'IDENTITY_POOL_CREATE',
  'IDENTITY_POOL_DELETE',
] as const;

export const AUDIT_TARGET_TYPES = [
  'policy_exception',
  'policy_configuration',
  'policy_bundle',
  'policy_release',
  'approval_configuration',
  'approval_case',
  'manifest_request',
  'team_configuration',
  'team_governance_config',
  'quota_definition',
  'resource_exemption',
  'kafka_dead_letter',
] as const;

// ---------------------------------------------------------------- team configuration, usage, shadow findings (input contract 2.0)

/** TeamConfiguration.QUOTA_KEYS: the usage counters and quota keys of input contract 2.0, in display order. */
export const QUOTA_KEYS = [
  'topics',
  'topicPartitions',
  'identityPools',
  'rbacBindings',
  'schemas',
  'serviceAccounts',
  'connectors',
  'flinkStatements',
] as const;
export type QuotaKey = (typeof QUOTA_KEYS)[number];

/** Quota keys the current contracts actually count; the others stay 0 until the resource types exist (plan phase 6). */
export const COUNTED_QUOTA_KEYS: readonly QuotaKey[] = ['topics', 'topicPartitions', 'identityPools', 'rbacBindings'];

export type TeamSource = 'governance' | 'external' | 'default';

/** domain/team/TeamConfiguration.java; source=default (version 0) is what a team without a stored row evaluates against. */
export interface TeamConfiguration {
  teamId: string;
  version: number;
  authorizedPrefixes: string[];
  quotas: Partial<Record<QuotaKey, number>>;
  allowedRoles: string[];
  environments: Record<string, Record<string, unknown>>;
  source: TeamSource;
  sourceVersion: string | null;
  syncedAt: string | null;
  comment: string | null;
  updatedBy: string;
  createdAt: string | null;
  updatedAt: string | null;
}

/** TeamConfigurationAdminController.UpsertBody */
export interface UpsertTeamBody {
  authorizedPrefixes: string[];
  quotas: Partial<Record<QuotaKey, number>>;
  allowedRoles: string[];
  environments: Record<string, Record<string, unknown>>;
  source: 'governance' | 'external';
  sourceVersion?: string | null;
  comment?: string | null;
}

/** domain/team/TeamConfigurationChange.java */
export interface TeamConfigurationChange {
  id: number;
  teamId: string;
  version: number;
  content: Record<string, unknown>;
  action: 'CREATED' | 'UPDATED' | 'DELETED';
  changedBy: string;
  changedAt: string;
  comment: string | null;
}

/** TeamConfigurationService.TeamUsage: usage the Orchestrator reported with the team's latest plan per environment. */
export interface TeamUsage {
  teamId: string;
  currentByEnvironment: Record<string, Partial<Record<QuotaKey, number>>>;
  /** When the Orchestrator reported the figures of each environment (with the team's latest plan there). */
  asOfByEnvironment: Record<string, string>;
  /** Always empty: Governance holds no reservations and no per-repository state any more. */
  reservedByEnvironment: Record<string, Partial<Record<QuotaKey, number>>>;
  repositories: unknown[];
  reservations: unknown[];
}

/** ShadowFindingRepository.ShadowFinding */
export interface ShadowFinding {
  id: number;
  decisionId: string;
  requestId: string;
  planId: string | null;
  stage: 'REQUEST' | 'ACTION_PLAN';
  kind: 'VIOLATION' | 'APPROVAL';
  policyId: string;
  severity: string;
  message: string | null;
  resourceType: string | null;
  resourceName: string | null;
  recordedAt: string;
  teamId: string;
  repositoryId: string;
  environment: string;
  principalId: string;
}

export interface ShadowFindingQuery {
  policyId?: string;
  teamId?: string;
  environment?: string;
  since?: string;
  limit?: number;
}

// ---------------------------------------------------------------- team governance (version-checked: ETag / If-Match)

export type TeamGovernanceStatus = 'PENDING_REGISTRATION' | 'ACTIVE' | 'SUSPENDED' | 'DISABLED';

/** TeamGovernance.METRIC_KEYS: quota metric -> usage counter key. */
export const QUOTA_METRICS: Record<string, QuotaKey> = {
  TOPICS: 'topics',
  TOPIC_PARTITIONS: 'topicPartitions',
  SCHEMAS: 'schemas',
  IDENTITY_POOLS: 'identityPools',
  SERVICE_ACCOUNTS: 'serviceAccounts',
  CONNECTORS: 'connectors',
  RBAC_BINDINGS: 'rbacBindings',
  FLINK_STATEMENTS: 'flinkStatements',
};

/** Quota scope keys: one limit applied to each environment separately, or `ENV:<environment>`. */
export const SCOPE_EACH_ENVIRONMENT = 'EACH_ENVIRONMENT';
export const SCOPE_ENVIRONMENT_PREFIX = 'ENV:';

/** TeamGovernanceService.RESOURCE_TYPES (prefix allocation). */
export const PREFIX_RESOURCE_TYPES = [
  'ALL',
  'TOPIC',
  'SCHEMA',
  'IDENTITY_POOL',
  'SERVICE_ACCOUNT',
  'CONNECTOR',
  'FLINK_STATEMENT',
] as const;

/** `{type: USER | SYSTEM, id}` (TeamGovernance.actor). */
export type Actor = Record<string, unknown>;

/** TeamGovernance.Prefix */
export interface TeamPrefix {
  id: string;
  teamId: string;
  resourceType: string;
  /** GLOBAL unless the prefix was allocated for one scope. */
  scopeKey: string;
  prefix: string;
  status: string;
  createdAt: string;
  createdBy: Actor | null;
  revokedAt: string | null;
  revokedBy: Actor | null;
}

/** TeamGovernance.QuotaDefinition */
export interface QuotaDefinition {
  metric: string;
  scopeKey: string;
  unit: string;
  defaultLimit: number;
  enabled: boolean;
  revision: number;
  updatedAt: string;
  updatedBy: Actor | null;
  reason: string | null;
}

/** TeamGovernance.QuotaOverride */
export interface QuotaOverride {
  id: string;
  teamId: string;
  metric: string;
  scopeKey: string;
  limitValue: number;
  status: string;
  validFrom: string;
  expiresAt: string | null;
  revision: number;
  reason: string | null;
  createdAt: string;
  createdBy: Actor | null;
}

/** TeamGovernance.EffectiveLimit */
export interface EffectiveLimit {
  metric: string;
  scopeKey: string;
  limit: number;
  source: 'TEAM_OVERRIDE' | 'DEFINITION' | string;
  sourceId: string;
  sourceRevision: number;
  validUntil: string | null;
}

/** TeamGovernanceService.View; `revision` is also the ETag and guards every change to the team. */
export interface TeamGovernanceView {
  teamId: string;
  status: TeamGovernanceStatus;
  revision: number;
  policyParameters: Record<string, unknown>;
  parametersSchemaVersion: number;
  registrationRequestId: string | null;
  prefixes: TeamPrefix[];
  quotaOverrides: QuotaOverride[];
  effectiveLimits: EffectiveLimit[];
  createdAt: string;
  updatedAt: string;
  updatedBy: Actor | null;
}

/** TeamGovernanceAdminController.PatchBody */
export interface PatchTeamGovernanceBody {
  status?: TeamGovernanceStatus;
  policyParameters?: Record<string, unknown>;
  reason?: string | null;
}

/** TeamGovernanceAdminController.PrefixBody; resourceType defaults to ALL and scopeKey to GLOBAL. */
export interface AllocatePrefixBody {
  resourceType?: string | null;
  scopeKey?: string | null;
  prefix: string;
  reason?: string | null;
}

/** TeamGovernanceService.PrefixChange */
export interface PrefixChange {
  prefix: TeamPrefix;
  revision: number;
  overlapsWithOtherTeams: TeamPrefix[];
}

/** TeamGovernanceAdminController.QuotaOverrideBody; reason is required by the service. */
export interface QuotaOverrideBody {
  scopeKey?: string | null;
  limit: number;
  expiresAt?: string | null;
  reason: string;
}

/** TeamGovernanceService.OverrideChange */
export interface OverrideChange {
  override: QuotaOverride;
  revision: number;
}

// ---------------------------------------------------------------- approval cases (api/approvals/ApprovalController.java)

export type ApprovalStatus = 'PENDING' | 'APPROVED' | 'REJECTED' | 'EXPIRED' | 'CANCELLED' | 'SUPERSEDED';
export const APPROVAL_STATUSES: readonly ApprovalStatus[] = [
  'PENDING',
  'APPROVED',
  'REJECTED',
  'EXPIRED',
  'CANCELLED',
  'SUPERSEDED',
];
export type ApprovalVerdict = 'APPROVE' | 'REJECT';

/** ApprovalController.RequirementView. In the list answer the tally is not computed (approvals 0, satisfied false). */
export interface ApprovalRequirementView {
  requirementId: string;
  requirementVersion: number;
  eligibleGroups: string[];
  quorum: number;
  requesterMayApprove: boolean;
  expiresAfterSeconds: number;
  message: string | null;
  findingKeys: string[];
  /** Distinct principals that approved the requirement. */
  approvals: number;
  satisfied: boolean;
}

/** ApprovalController.CaseView */
export interface ApprovalCaseView {
  id: string;
  requestId: string;
  stage: string;
  roundNumber: number;
  status: ApprovalStatus;
  planId: string | null;
  targetDigest: string;
  manifestDigest: string | null;
  planDigest: string | null;
  requirements: ApprovalRequirementView[];
  requirementsDigest: string | null;
  openingEvaluationId: string | null;
  policyReleaseId: string | null;
  requesterId: string;
  deadlineAt: string;
  createdAt: string;
  completedAt: string | null;
  resolutionReason: string | null;
  evidenceExpiresAt: string | null;
  revision: number;
  processInstanceId: string | null;
}

/** ApprovalController.DecisionView: one recorded vote. */
export interface ApprovalDecisionView {
  id: string;
  requirementId: string;
  approverId: string;
  verdict: ApprovalVerdict;
  comment: string | null;
  decidedAt: string;
}

/** ApprovalController.ApprovalDetail; requestStatus is the internal status name of the request. */
export interface ApprovalDetail {
  approval: ApprovalCaseView;
  decisions: ApprovalDecisionView[];
  requestStatus: string;
  teamId: string;
  repositoryId: string;
  environment: string;
}

/** ApprovalController.DecisionBody. Without requirementId the vote covers every requirement the caller may decide. */
export interface ApprovalDecisionBody {
  action: ApprovalVerdict;
  requirementId?: string;
  expectedTargetDigest?: string;
  comment?: string;
}

export interface ApprovalQuery {
  status?: ApprovalStatus;
  teamId?: string;
  limit?: number;
}

// ---------------------------------------------------------------- requests (api/v2/RequestV2Controller.java, RequestV2Dtos.java)

/** RequestProjection.Status */
export type RequestStatus =
  | 'RECEIVED'
  | 'VALIDATING_MANIFEST'
  | 'WAITING_FOR_CONTEXT'
  | 'WAITING_FOR_PLAN'
  | 'VALIDATING_PLAN'
  | 'PENDING_APPROVAL'
  | 'READY_FOR_EXECUTION'
  | 'EXECUTING'
  | 'COMPLETED'
  | 'DRY_RUN_COMPLETED'
  | 'REJECTED'
  | 'FAILED'
  | 'RECOVERY_REQUIRED'
  | 'CANCELLED'
  | 'EXPIRED';

/** RequestV2Dtos.PlanRef */
export interface PlanRef {
  id: string;
  attempt: number;
  externalPlanId: string | null;
  digest: string | null;
  status: string;
  validUntil: string | null;
}

/** RequestV2Dtos.RequestView */
export interface RequestView {
  requestId: string;
  status: RequestStatus;
  statusReasonCode: string | null;
  statusDetail: string | null;
  terminal: boolean;
  mode: 'APPLY' | 'DRY_RUN';
  teamId: string;
  repositoryId: string;
  environment: string;
  manifestDigest: string | null;
  sourceCommit: string | null;
  currentPlan: PlanRef | null;
  createdAt: string;
  updatedAt: string;
  completedAt: string | null;
  statusUrl: string;
}

export const REQUEST_STATUSES: readonly RequestStatus[] = [
  'RECEIVED',
  'VALIDATING_MANIFEST',
  'WAITING_FOR_CONTEXT',
  'WAITING_FOR_PLAN',
  'VALIDATING_PLAN',
  'PENDING_APPROVAL',
  'READY_FOR_EXECUTION',
  'EXECUTING',
  'COMPLETED',
  'DRY_RUN_COMPLETED',
  'REJECTED',
  'FAILED',
  'RECOVERY_REQUIRED',
  'CANCELLED',
  'EXPIRED',
];

/** RequestV2Dtos.RequestSummary: one line of the request list. */
export interface RequestSummary {
  requestId: string;
  kind: 'MANIFEST_SUBMISSION' | 'TEAM_REGISTRATION';
  status: RequestStatus;
  statusReasonCode: string | null;
  terminal: boolean;
  mode: 'APPLY' | 'DRY_RUN';
  teamId: string;
  repositoryId: string | null;
  environment: string | null;
  submittedBy: string;
  createdAt: string;
  updatedAt: string;
  completedAt: string | null;
  statusUrl: string;
}

/** RequestV2Dtos.RequestPage; `nextCursor` is null on the last page. */
export interface RequestPage {
  requests: RequestSummary[];
  nextCursor: string | null;
}

export interface RequestListQuery {
  teamId?: string;
  environment?: string;
  repositoryId?: string;
  status?: RequestStatus;
  /** true: not ended; false: ended. Ignored by the API when `status` is given. */
  open?: boolean;
  limit?: number;
}

/** RequestV2Dtos.PlanAttempt */
export interface PlanAttempt {
  id: string;
  attempt: number;
  externalPlanId: string | null;
  digest: string | null;
  manifestDigest: string | null;
  status: string;
  validUntil: string | null;
  createdAt: string;
  updatedAt: string;
}

/** ProposedPlan.PlannedActionView */
export interface PlannedAction {
  actionId: string;
  resourceType: string;
  resourceName: string;
  actionType: string;
  payload: Record<string, string> | null;
  operation: string | null;
  resourceKey: string | null;
  incarnationId: string | null;
  dependsOn: string[] | null;
}

/** RequestV2Dtos.CurrentPlan */
export interface CurrentPlan {
  plan: PlanRef;
  stateVersion: number;
  actions: PlannedAction[];
}

/** RequestV2Dtos.Finding; exceptionId is the grant that exempted the finding, if any. */
export interface RequestFinding {
  policyId: string;
  effect: 'WARN' | 'DENY';
  disposition: string;
  message: string | null;
  resourceType: string | null;
  resourceName: string | null;
  exceptionId: string | null;
}

export const FINDING_DISPOSITIONS = ['BLOCKING', 'EXEMPTED', 'WARNING', 'SHADOW', 'DEFERRED'] as const;

/** RequestV2Dtos.FindingsPage: findings of the most recent evaluation. */
export interface FindingsPage {
  decisionId: string;
  stage: string;
  outcome: string;
  page: number;
  size: number;
  total: number;
  findings: RequestFinding[];
}

export interface FindingsQuery {
  page?: number;
  size?: number;
  policyId?: string;
  disposition?: string;
}

/** domain/decision/GovernanceDecision.java: one evaluation attempt. */
export interface GovernanceDecision {
  id: string;
  requestId: string;
  planId: string | null;
  stage: 'REQUEST' | 'ACTION_PLAN';
  type: 'ALLOW' | 'DENY' | 'REQUIRE_APPROVAL' | 'ERROR';
  /** Policy release id, or "" when none was active. */
  policyRevision: string;
  policyRevisions: Record<string, string> | null;
  configurationVersion: number;
  digest: string | null;
  matchedPolicies: string[];
  violations: Array<Record<string, unknown>>;
  approvalRequirements: Array<Record<string, unknown>>;
  appliedExceptions: string[];
  errorMessage: string | null;
  opaLatencyMs: number | null;
  evaluatedAt: string;
}

// ---------------------------------------------------------------- resource exemptions (domain/exception/ResourceExemption.java)

export type ResourceExemptionStatus = 'ACTIVE' | 'RETIRED' | 'REVOKED';

/** ResourceExemption.Rule: one exempted violation of the resource. */
export interface ResourceExemptionRule {
  id: string;
  resourceExemptionId: string;
  policyId: string;
  policySemanticsVersion: string;
  constraintKey: string;
  propertyPath: string | null;
  /** PRESERVE_EXACT, MAXIMUM_BOUND, MINIMUM_BOUND or PERMISSION_SUBSET */
  comparisonStrategy: string;
  /** The exact preserved value, or the bound that may only tighten. */
  toleratedCondition: unknown;
  /** ACTIVE, REMEDIATED, RETIRED or REVOKED */
  status: string;
  validFrom: string;
  expiresAt: string | null;
  revision: number;
  updatedAt: string;
}

export interface ResourceExemption {
  id: string;
  teamId: string;
  resourceType: string;
  resourceKey: string;
  incarnationId: string;
  originalRepositoryId: string | null;
  status: ResourceExemptionStatus;
  /** Also returned as ETag by GET /{id}; revoke sends it back in If-Match. */
  revision: number;
  evidenceReference: string | null;
  createdAt: string;
  retiredAt: string | null;
  revokedAt: string | null;
  revokeReason: string | null;
  rules: ResourceExemptionRule[];
}

// ---------------------------------------------------------------- policy release records (PolicyReleaseController list / active)

/** PolicyReleaseRecordRepository.ReleaseRecord: immutable; bundleManifest maps a bundle name to its revision and root. */
export interface ReleaseRecord {
  id: string;
  manifestDigest: string;
  bundleManifest: Record<string, { revision?: string; root?: string }>;
  inputContractVersion: number;
  outputContractVersion: number;
  policyCatalogRef: string | null;
  source: string;
  sourceCommit: string | null;
  createdAt: string;
}

/** PolicyReleaseRecordRepository.Selection */
export interface ReleaseSelection {
  deploymentRealm: string;
  releaseId: string;
  revision: number;
  selectedAt: string;
  selectedBy: Actor | null;
}

/** PolicyReleaseRegistry.Active: the release this installation is expected to run, next to what OPA reports. */
export interface ActiveRelease {
  deploymentRealm: string;
  selection: ReleaseSelection | null;
  release: ReleaseRecord | null;
  runtime: RevisionDiagnostics;
}
