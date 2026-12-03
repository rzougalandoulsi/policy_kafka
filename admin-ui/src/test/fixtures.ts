import type {
  ActiveRelease,
  ApprovalCaseView,
  ApprovalDetail,
  ApprovalRequirementView,
  CurrentPlan,
  GovernanceDecision,
  PlanAttempt,
  QuotaDefinition,
  ReleaseRecord,
  RequestFinding,
  RequestPage,
  RequestView,
  ResourceExemption,
  TeamGovernanceView,
  ApprovalConfiguration,
  AuditEntry,
  CatalogPolicy,
  DeadLetter,
  PolicyBundleVersion,
  PolicyConfiguration,
  PolicyConfigurationContent,
  PolicyException,
  RevisionDiagnostics,
  ShadowFinding,
  TeamConfiguration,
  TeamConfigurationChange,
  TeamUsage,
} from '@/api/types';

export const NOW = new Date('2026-11-01T12:00:00Z');

export const seedConfigContent: PolicyConfigurationContent = {
  naming: {
    topicPattern: '^[a-z][a-z0-9]*([.-][a-z0-9]+)*$',
    requireTeamPrefix: true,
    teamPrefixSeparator: '.',
    environmentRestrictions: {
      production: { forbiddenPatterns: ['^[a-z0-9-]+\\.(tmp|test|scratch)(\\.|$)'] },
    },
  },
  rbac: {
    allowedRoles: ['DeveloperRead', 'DeveloperWrite', 'DeveloperManage', 'ResourceOwner'],
    forbiddenRoles: ['CloudClusterAdmin', 'EnvironmentAdmin', 'OrganizationAdmin', 'SystemAdmin'],
    environmentRoles: { production: ['DeveloperRead', 'DeveloperWrite', 'DeveloperManage'] },
    teamRoles: {},
    sensitiveRoles: ['DeveloperManage', 'ResourceOwner'],
  },
  limits: {
    maxTopicsPerManifest: 50,
    maxPartitionsPerTopic: 64,
    maxPartitionsPerPlan: 512,
    maxRetentionMs: 2592000000,
    environmentOverrides: { development: { maxPartitionsPerTopic: 12, maxRetentionMs: 604800000 } },
  },
  destructive: {
    topicDeleteAllowedEnvironments: ['development', 'staging', 'production'],
    rbacRevokeAllowedEnvironments: ['development', 'staging', 'production'],
    identityPoolDeleteAllowedEnvironments: ['development', 'staging'],
  },
  approvals: {
    productionTopicDeletion: true,
    highImpactPartitionThreshold: 128,
    sensitiveRoleAssignment: true,
    sensitiveEnvironments: ['production'],
  },
};

export const policyConfigs: PolicyConfiguration[] = [
  {
    id: 'cfg-initial',
    version: 1,
    content: seedConfigContent,
    status: 'RETIRED',
    comment: 'Initial configuration',
    createdBy: 'system',
    createdAt: '2026-10-01T00:00:00Z',
    activatedAt: '2026-10-01T00:00:00Z',
    retiredAt: '2026-10-20T00:00:00Z',
  },
  {
    id: 'cfg-2',
    version: 2,
    content: { ...seedConfigContent, limits: { ...seedConfigContent.limits, maxPartitionsPerTopic: 96 } },
    status: 'ACTIVE',
    comment: 'Raise partitions per topic',
    createdBy: 'admin-1',
    createdAt: '2026-10-20T00:00:00Z',
    activatedAt: '2026-10-20T00:00:00Z',
    retiredAt: null,
  },
  {
    id: 'cfg-3',
    version: 3,
    content: { ...seedConfigContent, limits: { ...seedConfigContent.limits, maxTopicsPerManifest: 80 } },
    status: 'DRAFT',
    comment: 'Draft: more topics',
    createdBy: 'admin-1',
    createdAt: '2026-10-30T00:00:00Z',
    activatedAt: null,
    retiredAt: null,
  },
];

/** Expiry relative to the real clock: the pages compare with `new Date()`, so fixed dates would age. */
const inDays = (d: number) => new Date(Date.now() + d * 24 * 3_600_000).toISOString();

function exception(
  e: Pick<PolicyException, 'id' | 'policyId' | 'teamId' | 'reason' | 'expiresAt' | 'createdAt'> &
    Partial<PolicyException>,
): PolicyException {
  const environment = e.environment ?? '*';
  const resourcePattern = e.resourcePattern ?? '*';
  const principalId = e.principalId ?? null;
  return {
    principalId,
    environment,
    resourcePattern,
    actionTypes: [],
    createdBy: 'admin-1',
    revokedBy: null,
    revokedAt: null,
    revokeReason: null,
    policySemanticsVersion: '1',
    constraintKey: '*',
    subjectType: principalId ? 'PRINCIPAL' : 'TEAM',
    subject: principalId ? { subject: principalId } : { teamId: e.teamId },
    scope: {
      schemaVersion: 1,
      environments: environment === '*' ? { mode: 'ANY' } : { mode: 'EXACT', ids: [environment] },
      repositories: { mode: 'ANY' },
      resourceSelector:
        resourcePattern === '*'
          ? { type: 'ANY' }
          : { type: 'PREFIX', value: resourcePattern.replace(/\*$/, '') },
    },
    validFrom: e.createdAt,
    status: e.revokedAt ? 'REVOKED' : 'ACTIVE',
    revision: e.revokedAt ? 2 : 1,
    reviewNote: null,
    ...e,
  };
}

export const exceptions: PolicyException[] = [
  exception({
    id: 'exc-11111111-1111-1111-1111-111111111111',
    policyId: 'MAX_PARTITIONS_PER_TOPIC',
    teamId: 'team-a',
    environment: 'development',
    resourcePattern: 'team-a.*',
    reason: 'Load test needs 24 partitions',
    expiresAt: inDays(19),
    createdAt: '2026-10-25T10:00:00Z',
    constraintKey: 'MAX_PARTITIONS',
  }),
  exception({
    id: 'exc-22222222-2222-2222-2222-222222222222',
    policyId: 'TOPIC_DELETE_RESTRICTED',
    principalId: 'dev-1',
    teamId: 'team-a',
    environment: 'production',
    resourcePattern: 'team-a.legacy.*',
    actionTypes: ['TOPIC_DELETE'],
    reason: 'Decommission legacy topics',
    expiresAt: inDays(2),
    createdAt: '2026-10-28T10:00:00Z',
    scope: {
      schemaVersion: 1,
      environments: { mode: 'EXACT', ids: ['production'] },
      repositories: { mode: 'EXACT', ids: ['repo-1'] },
      resourceType: 'TOPIC',
      resourceSelector: { type: 'PREFIX', value: 'team-a.legacy.' },
      stages: ['ACTION_PLAN'],
      operations: ['DELETE'],
    },
  }),
  exception({
    id: 'exc-33333333-3333-3333-3333-333333333333',
    policyId: 'AUTHORIZED_PREFIX_REQUIRED',
    teamId: 'team-b',
    resourcePattern: 'shared.*',
    reason: 'Shared topics owned jointly',
    expiresAt: inDays(60),
    createdAt: '2026-10-01T10:00:00Z',
    revokedBy: 'admin-1',
    revokedAt: '2026-10-15T10:00:00Z',
    revokeReason: 'No longer needed',
  }),
];

function version(
  n: number,
  bundleName: string,
  revision: string,
  status: PolicyBundleVersion['status'],
  extra: Partial<PolicyBundleVersion> = {},
): PolicyBundleVersion {
  return {
    id: `bundle-${n}`,
    bundleName,
    revision,
    sha256: String.fromCharCode(96 + n).repeat(64),
    manifest: { revision, roots: [`governance/${bundleName}`], rego_version: 1 },
    testReport: { passed: 53, names: [] },
    status,
    comment: null,
    uploadedBy: 'admin-1',
    uploadedAt: '2026-10-20T00:00:00Z',
    activatedAt: status === 'UPLOADED' ? null : '2026-10-20T00:00:00Z',
    retiredAt: null,
    failureReason: null,
    ...extra,
  };
}

/** Core has a history (retired, active, failed); naming has a newer upload waiting; the rest are simply active. */
export const bundles: PolicyBundleVersion[] = [
  version(1, 'core', 'core-v1', 'RETIRED', {
    comment: 'first',
    testReport: { passed: 40, names: [] },
    uploadedAt: '2026-10-01T00:00:00Z',
    activatedAt: '2026-10-01T00:00:00Z',
    retiredAt: '2026-10-20T00:00:00Z',
  }),
  version(2, 'core', 'core-v2', 'ACTIVE', { comment: 'catalogue added' }),
  version(3, 'core', 'core-v3', 'FAILED', {
    comment: 'broken',
    uploadedAt: '2026-10-25T00:00:00Z',
    activatedAt: '2026-10-25T00:00:00Z',
    failureReason: 'OPA did not load revision; OPA reports core-v2',
  }),
  version(4, 'manifests', 'manifests-v2', 'ACTIVE'),
  version(5, 'naming', 'naming-v2', 'ACTIVE'),
  version(6, 'quotas', 'quotas-v2', 'ACTIVE'),
  version(7, 'resources', 'resources-v2', 'ACTIVE'),
  version(8, 'changes', 'changes-v2', 'ACTIVE'),
  version(9, 'naming', 'naming-v3', 'UPLOADED', {
    comment: 'multi-prefix',
    uploadedAt: '2026-10-26T00:00:00Z',
  }),
];

export const RELEASE_ID = 'rel-2f9c0a1b3d4e';

export const diagnostics: RevisionDiagnostics = {
  releaseId: RELEASE_ID,
  match: true,
  ready: true,
  mode: 'local',
  source: 'database (ACTIVE bundle versions)',
  bundles: Object.fromEntries(
    ['core', 'manifests', 'naming', 'quotas', 'resources', 'changes'].map((n) => [
      n,
      { expected: `${n}-v2`, loaded: `${n}-v2`, match: true },
    ]),
  ),
};

export const approvalConfigs: ApprovalConfiguration[] = [
  {
    id: 'apr-initial',
    version: 1,
    approverRoles: ['governance-approver'],
    requiredApprovals: 1,
    separationOfDuties: true,
    ttlHours: 72,
    status: 'ACTIVE',
    createdBy: 'system',
    createdAt: '2026-10-01T00:00:00Z',
    activatedAt: '2026-10-01T00:00:00Z',
  },
];

export const auditEntries: AuditEntry[] = [
  {
    id: 3,
    occurredAt: '2026-10-28T10:00:00Z',
    actorId: 'admin-1',
    action: 'EXCEPTION_CREATED',
    targetType: 'policy_exception',
    targetId: exceptions[1].id,
    requestId: null,
    details: { policyId: 'TOPIC_DELETE_RESTRICTED', teamId: 'team-a' },
  },
  {
    id: 2,
    occurredAt: '2026-10-25T10:00:00Z',
    actorId: 'admin-1',
    action: 'EXCEPTION_CREATED',
    targetType: 'policy_exception',
    targetId: exceptions[0].id,
    requestId: null,
    details: { policyId: 'MAX_PARTITIONS_PER_TOPIC', teamId: 'team-a' },
  },
  {
    id: 1,
    occurredAt: '2026-10-20T00:00:00Z',
    actorId: 'admin-1',
    action: 'POLICY_CONFIGURATION_ACTIVATED',
    targetType: 'policy_configuration',
    targetId: 'cfg-2',
    requestId: null,
    details: { version: 2 },
  },
];

export const deadLetters: DeadLetter[] = [];

export const catalog: CatalogPolicy[] = [
  {
    policyId: 'TOPIC_NAME_PATTERN',
    bundle: 'naming',
    kind: 'VIOLATION',
    section: 'naming',
    severity: 'DENY',
    bypassable: true,
    stages: ['REQUEST'],
    resourceType: 'TOPIC',
    description: 'Topic names must match naming.topicPattern.',
  },
  {
    policyId: 'AUTHORIZED_PREFIX_REQUIRED',
    bundle: 'naming',
    kind: 'VIOLATION',
    section: 'naming',
    severity: 'DENY',
    bypassable: true,
    stages: ['REQUEST'],
    resourceType: 'TOPIC',
    description: "Topics must start with one of the team's authorised prefixes.",
  },
  {
    policyId: 'TEAM_QUOTA_EXCEEDED',
    bundle: 'quotas',
    kind: 'VIOLATION',
    section: 'limits',
    severity: 'DENY',
    bypassable: true,
    stages: ['REQUEST', 'ACTION_PLAN'],
    resourceType: 'QUOTA',
    description: 'Projected team usage must stay within the team quotas.',
  },
  {
    policyId: 'RBAC_ADMIN_ROLE_FORBIDDEN',
    kind: 'VIOLATION',
    section: 'rbac',
    severity: 'HARD_DENY',
    bypassable: false,
    stages: ['REQUEST', 'ACTION_PLAN'],
    resourceType: 'RBAC',
    description: 'Administrative roles can never be granted.',
  },
  {
    policyId: 'MAX_PARTITIONS_PER_TOPIC',
    kind: 'VIOLATION',
    section: 'limits',
    severity: 'DENY',
    bypassable: true,
    stages: ['REQUEST'],
    resourceType: 'TOPIC',
    description: 'Partition cap per topic.',
  },
  {
    policyId: 'TOPIC_DELETE_RESTRICTED',
    kind: 'VIOLATION',
    section: 'destructive',
    severity: 'DENY',
    bypassable: true,
    stages: ['ACTION_PLAN'],
    resourceType: 'TOPIC',
    description: 'Topic deletion per environment.',
  },
  {
    policyId: 'PROD_TOPIC_DELETE_REQUIRES_APPROVAL',
    kind: 'APPROVAL',
    section: 'approvals',
    severity: 'REQUIRE_APPROVAL',
    bypassable: false,
    stages: ['ACTION_PLAN'],
    resourceType: 'TOPIC',
    description: 'Prod deletions need approval.',
  },
];

/** Unsigned JWT good enough for the UI (the API is mocked). */
export function fakeJwt(claims: Record<string, unknown>): string {
  const b64 = (o: unknown) =>
    btoa(JSON.stringify(o)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  return `${b64({ alg: 'none', typ: 'JWT' })}.${b64({ exp: Math.floor(Date.now() / 1000) + 3600, iss: 'https://test', ...claims })}.sig`;
}

export const ADMIN_TOKEN = fakeJwt({ sub: 'admin-1', roles: ['governance-admin', 'governance-auditor'] });
export const AUDITOR_TOKEN = fakeJwt({ sub: 'auditor-1', roles: ['governance-auditor'] });
export const DEV_TOKEN = fakeJwt({ sub: 'dev-1', roles: [], teams: ['team-a'] });
/** Holds the approver role and one eligible group of the fixture approval; no read access to administration. */
export const APPROVER_TOKEN = fakeJwt({
  sub: 'approver-1',
  roles: ['governance-approver', 'platform-security'],
});

export const teams: TeamConfiguration[] = [
  {
    teamId: 'team-a',
    version: 3,
    authorizedPrefixes: ['team-a.', 'orders.'],
    quotas: { topics: 25, topicPartitions: 200 },
    allowedRoles: [],
    environments: { production: { changeWindow: 'weekdays' } },
    source: 'governance',
    sourceVersion: null,
    syncedAt: null,
    comment: 'orders domain moved in',
    updatedBy: 'admin-1',
    createdAt: '2026-10-10T00:00:00Z',
    updatedAt: '2026-10-28T09:00:00Z',
  },
  {
    teamId: 'team-ext',
    version: 1,
    authorizedPrefixes: ['ext.'],
    quotas: { topics: 5 },
    allowedRoles: ['DeveloperRead'],
    environments: {},
    source: 'external',
    sourceVersion: 'registry-42',
    syncedAt: '2026-10-30T00:00:00Z',
    comment: null,
    updatedBy: 'sync',
    createdAt: '2026-10-30T00:00:00Z',
    updatedAt: '2026-10-30T00:00:00Z',
  },
];

export const teamDefaults = (teamId: string): TeamConfiguration => ({
  teamId,
  version: 0,
  authorizedPrefixes: [`${teamId}.`],
  quotas: {},
  allowedRoles: [],
  environments: {},
  source: 'default',
  sourceVersion: null,
  syncedAt: null,
  comment: null,
  updatedBy: 'system',
  createdAt: null,
  updatedAt: null,
});

export const teamHistory: TeamConfigurationChange[] = [
  {
    id: 3,
    teamId: 'team-a',
    version: 3,
    content: { authorizedPrefixes: ['team-a.', 'orders.'], quotas: { topics: 25, topicPartitions: 200 } },
    action: 'UPDATED',
    changedBy: 'admin-1',
    changedAt: '2026-10-28T09:00:00Z',
    comment: 'orders domain moved in',
  },
  {
    id: 1,
    teamId: 'team-a',
    version: 1,
    content: { authorizedPrefixes: ['team-a.'], quotas: {} },
    action: 'CREATED',
    changedBy: 'admin-1',
    changedAt: '2026-10-10T00:00:00Z',
    comment: null,
  },
];

/** Usage the Orchestrator reported with the latest plan per environment; the other parts are always empty. */
export const teamUsage: TeamUsage = {
  teamId: 'team-a',
  currentByEnvironment: {
    development: { topics: 4, topicPartitions: 10, identityPools: 0, rbacBindings: 1 },
    production: { topics: 1, topicPartitions: 6, identityPools: 0, rbacBindings: 0 },
  },
  asOfByEnvironment: { development: '2026-11-01T11:59:00Z', production: '2026-11-01T10:00:00Z' },
  reservedByEnvironment: {},
  repositories: [],
  reservations: [],
};

const SYSTEM = { type: 'SYSTEM', id: 'system' };
const ADMIN_ACTOR = { type: 'USER', id: 'admin-1' };

export const quotaDefinitions: QuotaDefinition[] = [
  {
    metric: 'TOPICS',
    scopeKey: 'EACH_ENVIRONMENT',
    unit: 'TOPICS',
    defaultLimit: 20,
    enabled: true,
    revision: 2,
    updatedAt: '2026-10-05T00:00:00Z',
    updatedBy: ADMIN_ACTOR,
    reason: 'baseline',
  },
  {
    metric: 'TOPIC_PARTITIONS',
    scopeKey: 'EACH_ENVIRONMENT',
    unit: 'TOPIC_PARTITIONS',
    defaultLimit: 100,
    enabled: true,
    revision: 1,
    updatedAt: '2026-10-05T00:00:00Z',
    updatedBy: ADMIN_ACTOR,
    reason: null,
  },
  {
    metric: 'CONNECTORS',
    scopeKey: 'EACH_ENVIRONMENT',
    unit: 'CONNECTORS',
    defaultLimit: 5,
    enabled: false,
    revision: 1,
    updatedAt: '2026-10-05T00:00:00Z',
    updatedBy: SYSTEM,
    reason: null,
  },
];

/** team-a: one override for production partitions on top of the global definitions; revision 7. */
export const teamGovernance: TeamGovernanceView = {
  teamId: 'team-a',
  status: 'ACTIVE',
  revision: 7,
  policyParameters: { allowedRoles: [], environments: {} },
  parametersSchemaVersion: 1,
  registrationRequestId: 'req-reg-0001',
  prefixes: [
    {
      id: 'pfx-1',
      teamId: 'team-a',
      resourceType: 'ALL',
      scopeKey: 'GLOBAL',
      prefix: 'team-a.',
      status: 'ACTIVE',
      createdAt: '2026-10-10T00:00:00Z',
      createdBy: ADMIN_ACTOR,
      revokedAt: null,
      revokedBy: null,
    },
    {
      id: 'pfx-2',
      teamId: 'team-a',
      resourceType: 'TOPIC',
      scopeKey: 'GLOBAL',
      prefix: 'orders.',
      status: 'ACTIVE',
      createdAt: '2026-10-28T09:00:00Z',
      createdBy: ADMIN_ACTOR,
      revokedAt: null,
      revokedBy: null,
    },
  ],
  quotaOverrides: [
    {
      id: 'qo-1',
      teamId: 'team-a',
      metric: 'TOPIC_PARTITIONS',
      scopeKey: 'ENV:production',
      limitValue: 200,
      status: 'ACTIVE',
      validFrom: '2026-10-28T09:00:00Z',
      expiresAt: null,
      revision: 1,
      reason: 'orders domain',
      createdAt: '2026-10-28T09:00:00Z',
      createdBy: ADMIN_ACTOR,
    },
  ],
  effectiveLimits: [
    {
      metric: 'TOPICS',
      scopeKey: 'EACH_ENVIRONMENT',
      limit: 20,
      source: 'DEFINITION',
      sourceId: 'TOPICS|EACH_ENVIRONMENT',
      sourceRevision: 2,
      validUntil: null,
    },
    {
      metric: 'TOPIC_PARTITIONS',
      scopeKey: 'EACH_ENVIRONMENT',
      limit: 100,
      source: 'DEFINITION',
      sourceId: 'TOPIC_PARTITIONS|EACH_ENVIRONMENT',
      sourceRevision: 1,
      validUntil: null,
    },
    {
      metric: 'TOPIC_PARTITIONS',
      scopeKey: 'ENV:production',
      limit: 200,
      source: 'TEAM_OVERRIDE',
      sourceId: 'qo-1',
      sourceRevision: 1,
      validUntil: null,
    },
  ],
  createdAt: '2026-10-10T00:00:00Z',
  updatedAt: '2026-10-28T09:00:00Z',
  updatedBy: ADMIN_ACTOR,
};

export const resourceExemptions: ResourceExemption[] = [
  {
    id: 'rex-1',
    teamId: 'team-a',
    resourceType: 'TOPIC',
    resourceKey: 'topic:lkc-1:team-a.legacy.events',
    incarnationId: 'inc-7f3a',
    originalRepositoryId: 'repo-1',
    status: 'ACTIVE',
    revision: 4,
    evidenceReference: 'plan-artifact-12',
    createdAt: '2026-10-12T00:00:00Z',
    retiredAt: null,
    revokedAt: null,
    revokeReason: null,
    rules: [
      {
        id: 'rule-1',
        resourceExemptionId: 'rex-1',
        policyId: 'MAX_PARTITIONS_PER_TOPIC',
        policySemanticsVersion: '1',
        constraintKey: 'MAX_PARTITIONS',
        propertyPath: 'partitions',
        comparisonStrategy: 'MAXIMUM_BOUND',
        toleratedCondition: 96,
        status: 'ACTIVE',
        validFrom: '2026-10-12T00:00:00Z',
        expiresAt: null,
        revision: 2,
        updatedAt: '2026-10-20T00:00:00Z',
      },
      {
        id: 'rule-2',
        resourceExemptionId: 'rex-1',
        policyId: 'TOPIC_NAME_PATTERN',
        policySemanticsVersion: '1',
        constraintKey: 'NAME_PATTERN',
        propertyPath: 'name',
        comparisonStrategy: 'PRESERVE_EXACT',
        toleratedCondition: { name: 'team-a.legacy.events' },
        status: 'REMEDIATED',
        validFrom: '2026-10-12T00:00:00Z',
        expiresAt: null,
        revision: 3,
        updatedAt: '2026-10-22T00:00:00Z',
      },
    ],
  },
  {
    id: 'rex-2',
    teamId: 'team-b',
    resourceType: 'TOPIC',
    resourceKey: 'topic:lkc-1:shared.audit',
    incarnationId: 'inc-01bc',
    originalRepositoryId: null,
    status: 'REVOKED',
    revision: 2,
    evidenceReference: null,
    createdAt: '2026-10-02T00:00:00Z',
    retiredAt: null,
    revokedAt: '2026-10-18T00:00:00Z',
    revokeReason: 'Topic renamed',
    rules: [],
  },
];

export const APPROVAL_ID = 'apc-11111111-aaaa';
export const REQUEST_ID = 'req-55555555-eeee';

const requirements: ApprovalRequirementView[] = [
  {
    requirementId: 'PROD_TOPIC_DELETE',
    requirementVersion: 1,
    eligibleGroups: ['platform-security', 'governance-approver'],
    quorum: 2,
    requesterMayApprove: false,
    expiresAfterSeconds: 259200,
    message: "Deleting topic 'team-a.old' in production requires approval",
    findingKeys: ['PROD_TOPIC_DELETE_REQUIRES_APPROVAL|TOPIC|team-a.old'],
    approvals: 1,
    satisfied: false,
  },
  {
    requirementId: 'SENSITIVE_ROLE',
    requirementVersion: 1,
    eligibleGroups: ['platform-security'],
    quorum: 1,
    requesterMayApprove: false,
    expiresAfterSeconds: 259200,
    message: 'Assigning ResourceOwner requires approval',
    findingKeys: [],
    approvals: 0,
    satisfied: false,
  },
];

export const approvalCase: ApprovalCaseView = {
  id: APPROVAL_ID,
  requestId: REQUEST_ID,
  stage: 'ACTION_PLAN',
  roundNumber: 1,
  status: 'PENDING',
  planId: 'plan-9',
  targetDigest: 'sha256:plan-digest-9',
  manifestDigest: 'sha256:manifest-digest-5',
  planDigest: 'sha256:plan-digest-9',
  requirements,
  requirementsDigest: 'sha256:req',
  openingEvaluationId: 'dec-9',
  policyReleaseId: 'rel-2f9c0a1b3d4e',
  requesterId: 'dev-1',
  deadlineAt: inDays(3),
  createdAt: '2026-11-01T09:00:00Z',
  completedAt: null,
  resolutionReason: null,
  evidenceExpiresAt: null,
  revision: 2,
  processInstanceId: 'proc-1',
};

export const approvalDetail: ApprovalDetail = {
  approval: approvalCase,
  decisions: [
    {
      id: 'act-1',
      requirementId: 'PROD_TOPIC_DELETE',
      approverId: 'approver-2',
      verdict: 'APPROVE',
      comment: 'Checked with the owning team',
      decidedAt: '2026-11-01T10:00:00Z',
    },
  ],
  requestStatus: 'PENDING_APPROVAL_STAGE2',
  teamId: 'team-a',
  repositoryId: 'repo-1',
  environment: 'production',
};

/** The list answer carries the tally of each requirement, like the detail. */
export const approvals: ApprovalCaseView[] = [
  approvalCase,
  {
    ...approvalCase,
    id: 'apc-22222222-bbbb',
    requestId: 'req-66666666-ffff',
    status: 'APPROVED',
    completedAt: '2026-10-30T10:00:00Z',
    resolutionReason: 'Every requirement has its quorum',
    requirements: [],
  },
];

export const requestView: RequestView = {
  requestId: REQUEST_ID,
  status: 'PENDING_APPROVAL',
  statusReasonCode: 'PLAN_APPROVAL_REQUIRED',
  statusDetail: null,
  terminal: false,
  mode: 'APPLY',
  teamId: 'team-a',
  repositoryId: 'repo-1',
  environment: 'production',
  manifestDigest: 'sha256:manifest-digest-5',
  sourceCommit: '9f8e7d6c',
  currentPlan: {
    id: 'rp-2',
    attempt: 2,
    externalPlanId: 'plan-9',
    digest: 'sha256:plan-digest-9',
    status: 'PROPOSED',
    validUntil: inDays(1),
  },
  createdAt: '2026-11-01T08:00:00Z',
  updatedAt: '2026-11-01T09:00:00Z',
  completedAt: null,
  statusUrl: `/api/v2/requests/${REQUEST_ID}`,
};

export const planAttempts: PlanAttempt[] = [
  {
    id: 'rp-1',
    attempt: 1,
    externalPlanId: 'plan-8',
    digest: 'sha256:plan-digest-8',
    manifestDigest: 'sha256:manifest-digest-5',
    status: 'STALE',
    validUntil: '2026-11-01T08:30:00Z',
    createdAt: '2026-11-01T08:05:00Z',
    updatedAt: '2026-11-01T08:40:00Z',
  },
  {
    id: 'rp-2',
    attempt: 2,
    externalPlanId: 'plan-9',
    digest: 'sha256:plan-digest-9',
    manifestDigest: 'sha256:manifest-digest-5',
    status: 'PROPOSED',
    validUntil: inDays(1),
    createdAt: '2026-11-01T08:45:00Z',
    updatedAt: '2026-11-01T08:45:00Z',
  },
];

export const currentPlan: CurrentPlan = {
  plan: requestView.currentPlan!,
  stateVersion: 12,
  actions: [
    {
      actionId: 'a-1',
      resourceType: 'TOPIC',
      resourceName: 'team-a.old',
      actionType: 'TOPIC_DELETE',
      payload: {},
      operation: 'DELETE',
      resourceKey: 'topic:lkc-1:team-a.old',
      incarnationId: 'inc-77',
      dependsOn: [],
    },
    {
      actionId: 'a-2',
      resourceType: 'TOPIC',
      resourceName: 'team-a.orders.v2',
      actionType: 'TOPIC_CREATE',
      payload: { partitions: '12' },
      operation: 'CREATE',
      resourceKey: 'topic:lkc-1:team-a.orders.v2',
      incarnationId: null,
      dependsOn: ['a-1'],
    },
  ],
};

export const requestFindings: RequestFinding[] = [
  {
    policyId: 'MAX_PARTITIONS_PER_TOPIC',
    effect: 'DENY',
    disposition: 'EXEMPTED',
    message: 'topic team-a.orders.v2 has 12 partitions, the limit is 6',
    resourceType: 'TOPIC',
    resourceName: 'team-a.orders.v2',
    exceptionId: 'exc-11111111-1111-1111-1111-111111111111',
  },
  {
    policyId: 'TOPIC_NAME_PATTERN',
    effect: 'WARN',
    disposition: 'WARNING',
    message: 'topic name should not end with a version',
    resourceType: 'TOPIC',
    resourceName: 'team-a.orders.v2',
    exceptionId: null,
  },
];

export const requestDecisions: GovernanceDecision[] = [
  {
    id: 'dec-8',
    requestId: REQUEST_ID,
    planId: null,
    stage: 'REQUEST',
    type: 'ALLOW',
    policyRevision: 'rel-2f9c0a1b3d4e',
    policyRevisions: { core: 'core-v2' },
    configurationVersion: 2,
    digest: 'sha256:manifest-digest-5',
    matchedPolicies: [],
    violations: [],
    approvalRequirements: [],
    appliedExceptions: [],
    errorMessage: null,
    opaLatencyMs: 12,
    evaluatedAt: '2026-11-01T08:01:00Z',
  },
  {
    id: 'dec-9',
    requestId: REQUEST_ID,
    planId: 'plan-9',
    stage: 'ACTION_PLAN',
    type: 'REQUIRE_APPROVAL',
    policyRevision: 'rel-2f9c0a1b3d4e',
    policyRevisions: { core: 'core-v2' },
    configurationVersion: 2,
    digest: 'sha256:plan-digest-9',
    matchedPolicies: ['MAX_PARTITIONS_PER_TOPIC'],
    violations: [{ policyId: 'MAX_PARTITIONS_PER_TOPIC' }, { policyId: 'TOPIC_NAME_PATTERN' }],
    approvalRequirements: [{ policyId: 'PROD_TOPIC_DELETE_REQUIRES_APPROVAL' }],
    appliedExceptions: ['exc-11111111-1111-1111-1111-111111111111'],
    errorMessage: null,
    opaLatencyMs: 20,
    evaluatedAt: '2026-11-01T08:50:00Z',
  },
];

const BUNDLE_NAMES_IN_ORDER = ['core', 'manifests', 'naming', 'quotas', 'resources', 'changes'];
const releaseRecord = (id: string, v: string, createdAt: string): ReleaseRecord => ({
  id,
  manifestDigest: `sha256:${id}`,
  bundleManifest: Object.fromEntries(
    BUNDLE_NAMES_IN_ORDER.map((n) => [n, { revision: `${n}-${v}`, root: `governance/${n}` }]),
  ),
  inputContractVersion: 2,
  outputContractVersion: 2,
  policyCatalogRef: null,
  source: 'local',
  sourceCommit: null,
  createdAt,
});

/** Newest first. */
export const releaseRecords: ReleaseRecord[] = [
  releaseRecord('rel-2f9c0a1b3d4e', 'v2', '2026-10-20T00:00:00Z'),
  releaseRecord('rel-000000000001', 'v1', '2026-10-01T00:00:00Z'),
];

export const shadowFindings: ShadowFinding[] = [
  {
    id: 2,
    decisionId: 'dec-2',
    requestId: 'req-22222222-bbbb',
    planId: null,
    stage: 'REQUEST',
    kind: 'VIOLATION',
    policyId: 'AUTHORIZED_PREFIX_REQUIRED',
    severity: 'DENY',
    message: "topic 'other.thing' must start with an authorised prefix of team 'team-a' (team-a.)",
    resourceType: 'TOPIC',
    resourceName: 'other.thing',
    recordedAt: '2026-11-01T11:30:00Z',
    teamId: 'team-a',
    repositoryId: 'repo-3',
    environment: 'development',
    principalId: 'dev-1',
  },
  {
    id: 1,
    decisionId: 'dec-1',
    requestId: 'req-33333333-cccc',
    planId: 'plan-9',
    stage: 'ACTION_PLAN',
    kind: 'APPROVAL',
    policyId: 'PROD_TOPIC_DELETE_REQUIRES_APPROVAL',
    severity: 'REQUIRE_APPROVAL',
    message: "deleting topic 'team-a.old' in production requires approval",
    resourceType: 'TOPIC',
    resourceName: 'team-a.old',
    recordedAt: '2026-11-01T10:30:00Z',
    teamId: 'team-a',
    repositoryId: 'repo-1',
    environment: 'production',
    principalId: 'dev-1',
  },
];

export const activeRelease: ActiveRelease = {
  deploymentRealm: 'local',
  selection: {
    deploymentRealm: 'local',
    releaseId: RELEASE_ID,
    revision: 2,
    selectedAt: '2026-10-20T00:00:05Z',
    selectedBy: { type: 'SYSTEM', id: 'release-source:local' },
  },
  release: releaseRecords[0],
  runtime: diagnostics,
};

export const requestPage: RequestPage = {
  requests: [
    {
      requestId: REQUEST_ID,
      kind: 'MANIFEST_SUBMISSION',
      status: 'PENDING_APPROVAL',
      statusReasonCode: 'PLAN_APPROVAL_REQUIRED',
      terminal: false,
      mode: 'APPLY',
      teamId: 'team-a',
      repositoryId: 'repo-1',
      environment: 'production',
      submittedBy: 'dev-1',
      createdAt: '2026-11-01T08:00:00Z',
      updatedAt: '2026-11-01T08:05:00Z',
      completedAt: null,
      statusUrl: `/api/v2/requests/${REQUEST_ID}`,
    },
    {
      requestId: 'req-reg-0001',
      kind: 'TEAM_REGISTRATION',
      status: 'VALIDATING_PLAN',
      statusReasonCode: null,
      terminal: false,
      mode: 'APPLY',
      teamId: 'team-b',
      repositoryId: null,
      environment: null,
      submittedBy: 'admin-1',
      createdAt: '2026-10-30T08:00:00Z',
      updatedAt: '2026-10-30T08:00:00Z',
      completedAt: null,
      statusUrl: '/api/v2/requests/req-reg-0001',
    },
  ],
  nextCursor: null,
};
