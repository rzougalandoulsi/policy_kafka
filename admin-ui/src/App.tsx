import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { BrowserRouter, Outlet, Route, Routes } from 'react-router-dom';
import { Toaster } from 'sonner';
import { AuthProvider } from '@/auth/AuthProvider';
import { RequireAuth, RequireConsole, RequireReader } from '@/auth/guards';
import { AppShell } from '@/components/layout/AppShell';
import { ApiError } from '@/api/client';
import { LoginPage } from '@/pages/LoginPage';
import { CallbackPage } from '@/pages/CallbackPage';
import { ForbiddenPage, NotFoundPage } from '@/pages/StatusPages';
import { OverviewPage } from '@/pages/overview/OverviewPage';
import { ExceptionsPage } from '@/pages/exceptions/ExceptionsPage';
import { ExceptionDetailPage } from '@/pages/exceptions/ExceptionDetailPage';
import { PolicyConfigPage } from '@/pages/policy-config/PolicyConfigPage';
import { PolicyConfigDetailPage } from '@/pages/policy-config/PolicyConfigDetailPage';
import { NewPolicyConfigPage } from '@/pages/policy-config/NewPolicyConfigPage';
import { BundlesPage } from '@/pages/bundles/BundlesPage';
import { ApprovalRulesPage } from '@/pages/approval-rules/ApprovalRulesPage';
import { AuditPage } from '@/pages/audit/AuditPage';
import { TeamsPage } from '@/pages/teams/TeamsPage';
import { TeamDetailPage } from '@/pages/teams/TeamDetailPage';
import { ShadowFindingsPage } from '@/pages/shadow/ShadowFindingsPage';
import { ApprovalsPage } from '@/pages/approvals/ApprovalsPage';
import { ApprovalDetailPage } from '@/pages/approvals/ApprovalDetailPage';
import { RequestLookupPage } from '@/pages/requests/RequestLookupPage';
import { RequestDetailPage } from '@/pages/requests/RequestDetailPage';
import { ResourceExemptionsPage } from '@/pages/resource-exemptions/ResourceExemptionsPage';
import { ResourceExemptionDetailPage } from '@/pages/resource-exemptions/ResourceExemptionDetailPage';
import { ReleasesPage } from '@/pages/releases/ReleasesPage';

export function createQueryClient() {
  return new QueryClient({
    defaultOptions: {
      queries: {
        retry: (count, error) => !(error instanceof ApiError && error.status < 500) && count < 2,
        refetchOnWindowFocus: false,
        staleTime: 10_000,
      },
    },
  });
}

export function AppRoutes() {
  return (
    <Routes>
      <Route path="/login" element={<LoginPage />} />
      <Route path="/callback" element={<CallbackPage />} />
      <Route
        path="/forbidden"
        element={
          <RequireAuth>
            <ForbiddenPage />
          </RequireAuth>
        }
      />
      <Route
        element={
          <RequireAuth>
            <RequireConsole>
              <AppShell />
            </RequireConsole>
          </RequireAuth>
        }
      >
        {/* Approvers, auditors and admins: approval cases and the requests behind them. */}
        <Route path="approvals" element={<ApprovalsPage />} />
        <Route path="approvals/:approvalId" element={<ApprovalDetailPage />} />
        <Route path="requests" element={<RequestLookupPage />} />
        <Route path="requests/:requestId" element={<RequestDetailPage />} />
        {/* Auditors and admins only. */}
        <Route
          element={
            <RequireReader>
              <Outlet />
            </RequireReader>
          }
        >
          <Route index element={<OverviewPage />} />
          <Route path="teams" element={<TeamsPage />} />
          <Route path="teams/:teamId" element={<TeamDetailPage />} />
          <Route path="shadow-findings" element={<ShadowFindingsPage />} />
          <Route path="exceptions" element={<ExceptionsPage />} />
          <Route path="exceptions/:id" element={<ExceptionDetailPage />} />
          <Route path="resource-exemptions" element={<ResourceExemptionsPage />} />
          <Route path="resource-exemptions/:id" element={<ResourceExemptionDetailPage />} />
          <Route path="policy-configurations" element={<PolicyConfigPage />} />
          <Route path="policy-configurations/new" element={<NewPolicyConfigPage />} />
          <Route path="policy-configurations/:id" element={<PolicyConfigDetailPage />} />
          <Route path="policy-bundles" element={<BundlesPage />} />
          <Route path="releases" element={<ReleasesPage />} />
          <Route path="approval-rules" element={<ApprovalRulesPage />} />
          <Route path="audit" element={<AuditPage />} />
        </Route>
        <Route path="*" element={<NotFoundPage />} />
      </Route>
    </Routes>
  );
}

export default function App() {
  return (
    <QueryClientProvider client={createQueryClient()}>
      <AuthProvider>
        <BrowserRouter future={{ v7_startTransition: true, v7_relativeSplatPath: true }}>
          <AppRoutes />
        </BrowserRouter>
        <Toaster richColors position="bottom-right" closeButton />
      </AuthProvider>
    </QueryClientProvider>
  );
}
