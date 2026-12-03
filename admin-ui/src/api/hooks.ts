import {
  useInfiniteQuery,
  useMutation,
  useQuery,
  useQueryClient,
  type UseQueryOptions,
} from '@tanstack/react-query';
import {
  approvalsApi,
  requestsApi,
  resourceExemptionsApi,
  teamGovernanceApi,
  approvalConfigApi,
  auditApi,
  bundlesApi,
  catalogApi,
  exceptionsApi,
  policyConfigApi,
  releasesApi,
  shadowApi,
  teamsApi,
} from './endpoints';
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
  PatchTeamGovernanceBody,
  PlanAttempt,
  QuotaDefinition,
  QuotaOverrideBody,
  ReleaseRecord,
  RequestListQuery,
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

export const queryKeys = {
  exceptions: (q: { teamId?: string; includeInactive?: boolean } = {}) => ['exceptions', q] as const,
  exception: (id: string) => ['exceptions', 'one', id] as const,
  policyConfigs: ['policy-configurations'] as const,
  policyConfig: (id: string) => ['policy-configurations', id] as const,
  bundles: ['policy-bundles'] as const,
  bundle: (id: string) => ['policy-bundles', id] as const,
  diagnostics: ['policy-bundles', 'diagnostics'] as const,
  release: ['policy-releases', 'current'] as const,
  approvalConfigs: ['approval-configurations'] as const,
  audit: (q: AuditQuery) => ['audit', q] as const,
  deadLetters: ['dead-letters'] as const,
  catalog: ['policy-catalog'] as const,
  teams: ['teams'] as const,
  team: (teamId: string) => ['teams', teamId] as const,
  teamHistory: (teamId: string) => ['teams', teamId, 'history'] as const,
  teamUsage: (teamId: string) => ['teams', teamId, 'usage'] as const,
  shadowFindings: (q: ShadowFindingQuery) => ['shadow-findings', q] as const,
  releases: ['policy-releases', 'records'] as const,
  activeRelease: ['policy-releases', 'active'] as const,
  teamGovernance: (teamId: string) => ['teams', teamId, 'governance'] as const,
  quotaDefinitions: ['quota-definitions'] as const,
  resourceExemptions: (q: { teamId?: string; status?: string } = {}) => ['resource-exemptions', q] as const,
  resourceExemption: (id: string) => ['resource-exemptions', 'one', id] as const,
  approvals: (q: ApprovalQuery) => ['approvals', q] as const,
  approval: (id: string) => ['approvals', 'one', id] as const,
  requestList: (q: RequestListQuery) => ['request-list', q] as const,
  request: (id: string) => ['requests', id] as const,
  requestPlans: (id: string) => ['requests', id, 'plans'] as const,
  requestPlan: (id: string) => ['requests', id, 'plan'] as const,
  requestDecisions: (id: string) => ['requests', id, 'decisions'] as const,
  requestFindings: (id: string, q: FindingsQuery) => ['requests', id, 'findings', q] as const,
};

type Opts<T> = Omit<UseQueryOptions<T, Error>, 'queryKey' | 'queryFn'>;

// ---- exceptions
export function useExceptions(
  q: { teamId?: string; includeInactive?: boolean } = {},
  opts?: Opts<PolicyException[]>,
) {
  return useQuery({ queryKey: queryKeys.exceptions(q), queryFn: () => exceptionsApi.list(q), ...opts });
}
export function useException(id: string, opts?: Opts<PolicyException>) {
  return useQuery({ queryKey: queryKeys.exception(id), queryFn: () => exceptionsApi.get(id), ...opts });
}
export function useCreateException() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (body: CreateExceptionBody) => exceptionsApi.create(body),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['exceptions'] }),
  });
}
export function useRevokeException() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ id, reason }: { id: string; reason?: string }) => exceptionsApi.revoke(id, reason),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['exceptions'] }),
  });
}

// ---- policy configuration
export function usePolicyConfigs(opts?: Opts<PolicyConfiguration[]>) {
  return useQuery({ queryKey: queryKeys.policyConfigs, queryFn: policyConfigApi.list, ...opts });
}
export function usePolicyConfig(id: string, opts?: Opts<PolicyConfiguration>) {
  return useQuery({ queryKey: queryKeys.policyConfig(id), queryFn: () => policyConfigApi.get(id), ...opts });
}
export function useCreatePolicyConfig() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (body: CreatePolicyConfigurationBody) => policyConfigApi.create(body),
    onSuccess: () => qc.invalidateQueries({ queryKey: queryKeys.policyConfigs }),
  });
}
export function useActivatePolicyConfig() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (id: string) => policyConfigApi.activate(id),
    onSuccess: () => qc.invalidateQueries({ queryKey: queryKeys.policyConfigs }),
  });
}
export function useRollbackPolicyConfig() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: () => policyConfigApi.rollback(),
    onSuccess: () => qc.invalidateQueries({ queryKey: queryKeys.policyConfigs }),
  });
}

// ---- bundles
export function useBundles(opts?: Opts<PolicyBundleVersion[]>) {
  return useQuery({ queryKey: queryKeys.bundles, queryFn: bundlesApi.list, ...opts });
}
export function useDiagnostics(opts?: Opts<RevisionDiagnostics>) {
  return useQuery({ queryKey: queryKeys.diagnostics, queryFn: bundlesApi.diagnostics, ...opts });
}
export function useUploadBundle() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (body: UploadBundleBody) => bundlesApi.upload(body),
    onSuccess: () => qc.invalidateQueries({ queryKey: queryKeys.bundles }),
  });
}
export function useActivateBundle() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (id: string) => bundlesApi.activate(id),
    onSuccess: () => invalidatePolicySet(qc),
  });
}
export function useRollbackBundle() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (bundle: string) => bundlesApi.rollback(bundle),
    onSuccess: () => invalidatePolicySet(qc),
  });
}

// ---- policy release (the set of ACTIVE bundle versions)
export function useReleaseStatus(opts?: Opts<RevisionDiagnostics>) {
  return useQuery({ queryKey: queryKeys.release, queryFn: releasesApi.current, ...opts });
}
export function useActivateRelease() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (versionIds: string[]): Promise<PolicyReleaseActivation> => releasesApi.activate(versionIds),
    onSuccess: () => invalidatePolicySet(qc),
  });
}
function invalidatePolicySet(qc: ReturnType<typeof useQueryClient>) {
  void qc.invalidateQueries({ queryKey: ['policy-bundles'] });
  void qc.invalidateQueries({ queryKey: ['policy-releases'] });
  void qc.invalidateQueries({ queryKey: queryKeys.catalog });
}

// ---- approval configuration
export function useApprovalConfigs(opts?: Opts<ApprovalConfiguration[]>) {
  return useQuery({ queryKey: queryKeys.approvalConfigs, queryFn: approvalConfigApi.list, ...opts });
}
export function useCreateApprovalConfig() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (body: CreateApprovalConfigurationBody) => approvalConfigApi.create(body),
    onSuccess: () => qc.invalidateQueries({ queryKey: queryKeys.approvalConfigs }),
  });
}
export function useActivateApprovalConfig() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (id: string) => approvalConfigApi.activate(id),
    onSuccess: () => qc.invalidateQueries({ queryKey: queryKeys.approvalConfigs }),
  });
}

// ---- audit / operations / catalogue
export function useAudit(q: AuditQuery, opts?: Opts<AuditEntry[]>) {
  return useQuery({ queryKey: queryKeys.audit(q), queryFn: () => auditApi.query(q), ...opts });
}
export function useDeadLetters(opts?: Opts<DeadLetter[]>) {
  return useQuery({ queryKey: queryKeys.deadLetters, queryFn: () => auditApi.deadLetters(100), ...opts });
}
export function useResolveDeadLetter() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (id: number) => auditApi.resolveDeadLetter(id),
    onSuccess: () => qc.invalidateQueries({ queryKey: queryKeys.deadLetters }),
  });
}
export function useCatalog(opts?: Opts<CatalogPolicy[]>) {
  return useQuery({ queryKey: queryKeys.catalog, queryFn: catalogApi.list, staleTime: 5 * 60_000, ...opts });
}

// ---- team configuration (input contract 2.0)
export function useTeams(opts?: Opts<TeamConfiguration[]>) {
  return useQuery({ queryKey: queryKeys.teams, queryFn: teamsApi.list, ...opts });
}
export function useTeam(teamId: string, opts?: Opts<TeamConfiguration>) {
  return useQuery({ queryKey: queryKeys.team(teamId), queryFn: () => teamsApi.get(teamId), ...opts });
}
export function useTeamHistory(teamId: string, opts?: Opts<TeamConfigurationChange[]>) {
  return useQuery({
    queryKey: queryKeys.teamHistory(teamId),
    queryFn: () => teamsApi.history(teamId),
    ...opts,
  });
}
export function useTeamUsage(teamId: string, opts?: Opts<TeamUsage>) {
  return useQuery({ queryKey: queryKeys.teamUsage(teamId), queryFn: () => teamsApi.usage(teamId), ...opts });
}
export function useUpsertTeam() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ teamId, body }: { teamId: string; body: UpsertTeamBody }) => teamsApi.upsert(teamId, body),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['teams'] }),
  });
}
export function useDeleteTeam() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (teamId: string) => teamsApi.remove(teamId),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['teams'] }),
  });
}

// ---- shadow findings
export function useShadowFindings(q: ShadowFindingQuery, opts?: Opts<ShadowFinding[]>) {
  return useQuery({ queryKey: queryKeys.shadowFindings(q), queryFn: () => shadowApi.list(q), ...opts });
}

// ---- policy release records
export function useReleases(opts?: Opts<ReleaseRecord[]>) {
  return useQuery({ queryKey: queryKeys.releases, queryFn: releasesApi.list, ...opts });
}
export function useActiveRelease(opts?: Opts<ActiveRelease>) {
  return useQuery({ queryKey: queryKeys.activeRelease, queryFn: releasesApi.active, ...opts });
}

// ---- team governance (version-checked). Mutations take the revision the page read and send it as If-Match.
export function useTeamGovernance(teamId: string, opts?: Opts<TeamGovernanceView>) {
  return useQuery({
    queryKey: queryKeys.teamGovernance(teamId),
    queryFn: () => teamGovernanceApi.get(teamId),
    ...opts,
  });
}
export function useQuotaDefinitions(opts?: Opts<QuotaDefinition[]>) {
  return useQuery({
    queryKey: queryKeys.quotaDefinitions,
    queryFn: teamGovernanceApi.quotaDefinitions,
    ...opts,
  });
}
function useTeamGovernanceMutation<V extends { revision: number }>(
  teamId: string,
  mutationFn: (vars: V) => Promise<unknown>,
) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn,
    onSuccess: () => qc.invalidateQueries({ queryKey: queryKeys.team(teamId) }),
  });
}
export function usePatchTeamGovernance(teamId: string) {
  return useTeamGovernanceMutation(teamId, (v: { revision: number; body: PatchTeamGovernanceBody }) =>
    teamGovernanceApi.patch(teamId, v.revision, v.body),
  );
}
export function useAllocatePrefix(teamId: string) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (v: { revision: number; body: AllocatePrefixBody }) =>
      teamGovernanceApi.allocatePrefix(teamId, v.revision, v.body),
    onSuccess: () => qc.invalidateQueries({ queryKey: queryKeys.team(teamId) }),
  });
}
export function useRevokePrefix(teamId: string) {
  return useTeamGovernanceMutation(teamId, (v: { revision: number; prefixId: string; reason?: string }) =>
    teamGovernanceApi.revokePrefix(teamId, v.revision, v.prefixId, v.reason),
  );
}
export function usePutQuotaOverride(teamId: string) {
  return useTeamGovernanceMutation(
    teamId,
    (v: { revision: number; metric: string; body: QuotaOverrideBody }) =>
      teamGovernanceApi.putOverride(teamId, v.revision, v.metric, v.body),
  );
}
export function useRevokeQuotaOverride(teamId: string) {
  return useTeamGovernanceMutation(
    teamId,
    (v: { revision: number; metric: string; scopeKey: string; reason?: string }) =>
      teamGovernanceApi.revokeOverride(teamId, v.revision, v.metric, v.scopeKey, v.reason),
  );
}

// ---- resource exemptions
export function useResourceExemptions(
  q: { teamId?: string; status?: string } = {},
  opts?: Opts<ResourceExemption[]>,
) {
  return useQuery({
    queryKey: queryKeys.resourceExemptions(q),
    queryFn: () => resourceExemptionsApi.list(q),
    ...opts,
  });
}
export function useResourceExemption(id: string, opts?: Opts<ResourceExemption>) {
  return useQuery({
    queryKey: queryKeys.resourceExemption(id),
    queryFn: () => resourceExemptionsApi.get(id),
    ...opts,
  });
}
export function useRevokeResourceExemption() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (v: { id: string; revision: number; reason: string }) =>
      resourceExemptionsApi.revoke(v.id, v.revision, v.reason),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['resource-exemptions'] }),
  });
}

// ---- approval cases
export function useApprovals(q: ApprovalQuery, opts?: Opts<ApprovalCaseView[]>) {
  return useQuery({ queryKey: queryKeys.approvals(q), queryFn: () => approvalsApi.list(q), ...opts });
}
export function useApproval(id: string, opts?: Opts<ApprovalDetail>) {
  return useQuery({ queryKey: queryKeys.approval(id), queryFn: () => approvalsApi.get(id), ...opts });
}
export function useDecideApproval(id: string) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (v: { body: ApprovalDecisionBody; idempotencyKey: string }) =>
      approvalsApi.decide(id, v.body, v.idempotencyKey),
    onSuccess: (detail) => {
      qc.setQueryData(queryKeys.approval(id), detail);
      void qc.invalidateQueries({ queryKey: ['approvals'] });
      void qc.invalidateQueries({ queryKey: ['requests', detail.approval.requestId] });
    },
  });
}

// ---- requests (API v2)
/** Requests newest first, one page per cursor; `fetchNextPage` loads the following page. */
export function useRequestList(q: RequestListQuery) {
  return useInfiniteQuery({
    queryKey: queryKeys.requestList(q),
    queryFn: ({ pageParam }) => requestsApi.list(q, pageParam),
    initialPageParam: undefined as string | undefined,
    getNextPageParam: (last) => last.nextCursor ?? undefined,
  });
}
export function useRequest(id: string, opts?: Opts<RequestView>) {
  return useQuery({ queryKey: queryKeys.request(id), queryFn: () => requestsApi.get(id), ...opts });
}
export function useRequestPlans(id: string, opts?: Opts<PlanAttempt[]>) {
  return useQuery({ queryKey: queryKeys.requestPlans(id), queryFn: () => requestsApi.plans(id), ...opts });
}
export function useRequestPlan(id: string, opts?: Opts<CurrentPlan>) {
  return useQuery({ queryKey: queryKeys.requestPlan(id), queryFn: () => requestsApi.plan(id), ...opts });
}
export function useRequestDecisions(id: string, opts?: Opts<GovernanceDecision[]>) {
  return useQuery({
    queryKey: queryKeys.requestDecisions(id),
    queryFn: () => requestsApi.decisions(id),
    ...opts,
  });
}
export function useRequestFindings(id: string, q: FindingsQuery, opts?: Opts<FindingsPage>) {
  return useQuery({
    queryKey: queryKeys.requestFindings(id, q),
    queryFn: () => requestsApi.findings(id, q),
    ...opts,
  });
}
export function useCancelRequest(id: string) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (reason?: string) => requestsApi.cancel(id, reason),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['requests', id] }),
  });
}
