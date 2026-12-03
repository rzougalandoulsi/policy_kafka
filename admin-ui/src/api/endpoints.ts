import { apiFetch, ifMatch } from './client';
import type {
  ActiveRelease,
  AllocatePrefixBody,
  ApprovalCaseView,
  ApprovalDecisionBody,
  ApprovalDetail,
  ApprovalQuery,
  CurrentPlan,
  FindingsPage,
  FindingsQuery,
  GovernanceDecision,
  OverrideChange,
  PatchTeamGovernanceBody,
  PlanAttempt,
  PrefixChange,
  QuotaDefinition,
  QuotaOverrideBody,
  ReleaseRecord,
  RequestListQuery,
  RequestPage,
  RequestView,
  ResourceExemption,
  TeamGovernanceView,
  ApprovalConfiguration,
  AuditEntry,
  AuditQuery,
  CatalogPolicy,
  CreateApprovalConfigurationBody,
  CreateExceptionBody,
  CreatePolicyConfigurationBody,
  DeadLetter,
  PolicyBundleVersion,
  PolicyConfiguration,
  PolicyException,
  PolicyReleaseActivation,
  RevisionDiagnostics,
  ShadowFinding,
  ShadowFindingQuery,
  TeamConfiguration,
  TeamConfigurationChange,
  TeamUsage,
  UploadBundleBody,
  UpsertTeamBody,
} from './types';

const ADMIN = '/api/v1/admin';

export const exceptionsApi = {
  list: (q: { teamId?: string; includeInactive?: boolean } = {}) =>
    apiFetch<PolicyException[]>(`${ADMIN}/exceptions`, { query: q }),
  get: (id: string) => apiFetch<PolicyException>(`${ADMIN}/exceptions/${encodeURIComponent(id)}`),
  create: (body: CreateExceptionBody) =>
    apiFetch<PolicyException>(`${ADMIN}/exceptions`, { method: 'POST', body }),
  revoke: (id: string, reason?: string) =>
    apiFetch<PolicyException>(`${ADMIN}/exceptions/${encodeURIComponent(id)}`, {
      method: 'DELETE',
      query: { reason },
    }),
};

export const policyConfigApi = {
  list: () => apiFetch<PolicyConfiguration[]>(`${ADMIN}/policy-configurations`),
  get: (id: string) =>
    apiFetch<PolicyConfiguration>(`${ADMIN}/policy-configurations/${encodeURIComponent(id)}`),
  create: (body: CreatePolicyConfigurationBody) =>
    apiFetch<PolicyConfiguration>(`${ADMIN}/policy-configurations`, { method: 'POST', body }),
  activate: (id: string) =>
    apiFetch<PolicyConfiguration>(`${ADMIN}/policy-configurations/${encodeURIComponent(id)}/activate`, {
      method: 'POST',
    }),
  rollback: () =>
    apiFetch<PolicyConfiguration>(`${ADMIN}/policy-configurations/rollback`, { method: 'POST' }),
};

export const bundlesApi = {
  list: () => apiFetch<PolicyBundleVersion[]>(`${ADMIN}/policy-bundles`),
  get: (id: string) => apiFetch<PolicyBundleVersion>(`${ADMIN}/policy-bundles/${encodeURIComponent(id)}`),
  diagnostics: () => apiFetch<RevisionDiagnostics>(`${ADMIN}/policy-bundles/diagnostics`),
  upload: (body: UploadBundleBody) =>
    apiFetch<PolicyBundleVersion>(`${ADMIN}/policy-bundles`, { method: 'POST', body }),
  activate: (id: string) =>
    apiFetch<PolicyBundleVersion>(`${ADMIN}/policy-bundles/${encodeURIComponent(id)}/activate`, {
      method: 'POST',
    }),
  rollback: (bundle: string) =>
    apiFetch<PolicyBundleVersion>(`${ADMIN}/policy-bundles/rollback`, { method: 'POST', query: { bundle } }),
};

export const releasesApi = {
  list: () => apiFetch<ReleaseRecord[]>(`${ADMIN}/policy-releases`),
  active: () => apiFetch<ActiveRelease>(`${ADMIN}/policy-releases/active`),
  current: () => apiFetch<RevisionDiagnostics>(`${ADMIN}/policy-releases/current`),
  activate: (versionIds: string[]) =>
    apiFetch<PolicyReleaseActivation>(`${ADMIN}/policy-releases`, { method: 'POST', body: { versionIds } }),
};

export const approvalConfigApi = {
  list: () => apiFetch<ApprovalConfiguration[]>(`${ADMIN}/approval-configurations`),
  create: (body: CreateApprovalConfigurationBody) =>
    apiFetch<ApprovalConfiguration>(`${ADMIN}/approval-configurations`, { method: 'POST', body }),
  activate: (id: string) =>
    apiFetch<ApprovalConfiguration>(`${ADMIN}/approval-configurations/${encodeURIComponent(id)}/activate`, {
      method: 'POST',
    }),
};

export const auditApi = {
  query: (q: AuditQuery = {}) => apiFetch<AuditEntry[]>(`${ADMIN}/audit`, { query: { ...q } }),
  deadLetters: (limit = 100) => apiFetch<DeadLetter[]>(`${ADMIN}/dead-letters`, { query: { limit } }),
  resolveDeadLetter: (id: number) =>
    apiFetch<{ id: number; resolved: boolean }>(`${ADMIN}/dead-letters/${id}/resolve`, { method: 'POST' }),
};

export const catalogApi = {
  list: () => apiFetch<CatalogPolicy[]>(`${ADMIN}/policies`),
};

export const teamsApi = {
  list: () => apiFetch<TeamConfiguration[]>(`${ADMIN}/teams`),
  get: (teamId: string) => apiFetch<TeamConfiguration>(`${ADMIN}/teams/${encodeURIComponent(teamId)}`),
  upsert: (teamId: string, body: UpsertTeamBody) =>
    apiFetch<TeamConfiguration>(`${ADMIN}/teams/${encodeURIComponent(teamId)}`, { method: 'PUT', body }),
  remove: (teamId: string) =>
    apiFetch<TeamConfiguration>(`${ADMIN}/teams/${encodeURIComponent(teamId)}`, { method: 'DELETE' }),
  history: (teamId: string) =>
    apiFetch<TeamConfigurationChange[]>(`${ADMIN}/teams/${encodeURIComponent(teamId)}/history`),
  usage: (teamId: string) => apiFetch<TeamUsage>(`${ADMIN}/teams/${encodeURIComponent(teamId)}/usage`),
};

export const shadowApi = {
  list: (q: ShadowFindingQuery = {}) =>
    apiFetch<ShadowFinding[]>(`${ADMIN}/shadow-findings`, { query: { ...q } }),
};

/**
 * Version-checked team governance (TeamGovernanceAdminController). Every change carries the team revision the page
 * read in If-Match; the API answers 412 REVISION_MISMATCH when the team changed in between.
 */
export const teamGovernanceApi = {
  get: (teamId: string) =>
    apiFetch<TeamGovernanceView>(`${ADMIN}/teams/${encodeURIComponent(teamId)}/governance`),
  patch: (teamId: string, revision: number, body: PatchTeamGovernanceBody) =>
    apiFetch<TeamGovernanceView>(`${ADMIN}/teams/${encodeURIComponent(teamId)}/governance`, {
      method: 'PATCH',
      body,
      headers: ifMatch(revision),
    }),
  allocatePrefix: (teamId: string, revision: number, body: AllocatePrefixBody) =>
    apiFetch<PrefixChange>(`${ADMIN}/teams/${encodeURIComponent(teamId)}/prefixes`, {
      method: 'POST',
      body,
      headers: ifMatch(revision),
    }),
  revokePrefix: (teamId: string, revision: number, prefixId: string, reason?: string) =>
    apiFetch<PrefixChange>(
      `${ADMIN}/teams/${encodeURIComponent(teamId)}/prefixes/${encodeURIComponent(prefixId)}`,
      { method: 'DELETE', query: { reason }, headers: ifMatch(revision) },
    ),
  quotaDefinitions: () => apiFetch<QuotaDefinition[]>(`${ADMIN}/quotas`),
  putOverride: (teamId: string, revision: number, metric: string, body: QuotaOverrideBody) =>
    apiFetch<OverrideChange>(
      `${ADMIN}/teams/${encodeURIComponent(teamId)}/quotas/${encodeURIComponent(metric)}`,
      {
        method: 'PUT',
        body,
        headers: ifMatch(revision),
      },
    ),
  revokeOverride: (teamId: string, revision: number, metric: string, scopeKey: string, reason?: string) =>
    apiFetch<void>(`${ADMIN}/teams/${encodeURIComponent(teamId)}/quotas/${encodeURIComponent(metric)}`, {
      method: 'DELETE',
      query: { scopeKey, reason },
      headers: ifMatch(revision),
    }),
};

export const resourceExemptionsApi = {
  list: (q: { teamId?: string; status?: string } = {}) =>
    apiFetch<ResourceExemption[]>(`${ADMIN}/resource-exemptions`, { query: q }),
  get: (id: string) => apiFetch<ResourceExemption>(`${ADMIN}/resource-exemptions/${encodeURIComponent(id)}`),
  revoke: (id: string, revision: number, reason: string) =>
    apiFetch<ResourceExemption>(`${ADMIN}/resource-exemptions/${encodeURIComponent(id)}/revoke`, {
      method: 'POST',
      body: { reason },
      headers: ifMatch(revision),
    }),
};

const APPROVALS = '/api/v1/approvals';

export const approvalsApi = {
  list: (q: ApprovalQuery = {}) => apiFetch<ApprovalCaseView[]>(APPROVALS, { query: { ...q } }),
  get: (id: string) => apiFetch<ApprovalDetail>(`${APPROVALS}/${encodeURIComponent(id)}`),
  /** The same key with the same body returns the recorded result; with another body it is a 409. */
  decide: (id: string, body: ApprovalDecisionBody, idempotencyKey: string) =>
    apiFetch<ApprovalDetail>(`${APPROVALS}/${encodeURIComponent(id)}/decisions`, {
      method: 'POST',
      body,
      headers: { 'Idempotency-Key': idempotencyKey },
    }),
};

const REQUESTS = '/api/v2/requests';

export const requestsApi = {
  list: (q: RequestListQuery = {}, cursor?: string) =>
    apiFetch<RequestPage>(REQUESTS, { query: { ...q, cursor } }),
  get: (id: string) => apiFetch<RequestView>(`${REQUESTS}/${encodeURIComponent(id)}`),
  plans: (id: string) => apiFetch<PlanAttempt[]>(`${REQUESTS}/${encodeURIComponent(id)}/plans`),
  plan: (id: string) => apiFetch<CurrentPlan>(`${REQUESTS}/${encodeURIComponent(id)}/plan`),
  decisions: (id: string) =>
    apiFetch<GovernanceDecision[]>(`${REQUESTS}/${encodeURIComponent(id)}/decisions`),
  findings: (id: string, q: FindingsQuery = {}) =>
    apiFetch<FindingsPage>(`${REQUESTS}/${encodeURIComponent(id)}/findings`, { query: { ...q } }),
  cancel: (id: string, reason?: string) =>
    apiFetch<RequestView>(`${REQUESTS}/${encodeURIComponent(id)}/cancel`, {
      method: 'POST',
      body: { reason },
    }),
};
