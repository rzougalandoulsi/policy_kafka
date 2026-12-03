import type { UiConfig } from '@/config';
import { decodeJwtPayload, stringSet, type Claims } from './claims';

export type SessionSource = 'oidc' | 'token';

/** What the UI knows about the caller; the API re-derives all of this from the JWT itself. */
export interface Session {
  accessToken: string;
  source: SessionSource;
  principalId: string;
  roles: string[];
  teams: string[];
  environments: string[];
  expiresAt: Date | null;
  claims: Claims;
}

export function sessionFromToken(accessToken: string, source: SessionSource, cfg: UiConfig): Session | null {
  const claims = decodeJwtPayload(accessToken);
  if (!claims) return null;
  return {
    accessToken,
    source,
    principalId: typeof claims.sub === 'string' ? claims.sub : 'unknown',
    roles: stringSet(claims[cfg.rolesClaim]),
    teams: stringSet(claims['teams']),
    environments: stringSet(claims['environments']),
    expiresAt: claims.exp ? new Date(claims.exp * 1000) : null,
    claims,
  };
}

export interface Entitlements {
  isAdmin: boolean;
  /** Admins are auditors too (TeamAuthorization.isAuditor). */
  isAuditor: boolean;
  canRead: boolean;
  canWrite: boolean;
  /** Holds the approver role (TeamAuthorization.isApprover). */
  isApprover: boolean;
  /** Approval cases and the requests behind them: approvers, auditors and admins (ApprovalWorkflowService.list). */
  canSeeApprovals: boolean;
}

export function entitlements(session: Session | null, cfg: UiConfig): Entitlements {
  const isAdmin = !!session?.roles.includes(cfg.adminRole);
  const isAuditor = isAdmin || !!session?.roles.includes(cfg.auditorRole);
  const isApprover = !!session?.roles.includes(cfg.approverRole);
  return {
    isAdmin,
    isAuditor,
    canRead: isAuditor,
    canWrite: isAdmin,
    isApprover,
    canSeeApprovals: isApprover || isAuditor,
  };
}
