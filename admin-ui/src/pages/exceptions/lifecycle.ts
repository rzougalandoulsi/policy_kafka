import type { PolicyException } from '@/api/types';
import type { BadgeTone } from '@/components/ui/badge';

export type ExceptionLifecycle = 'pending' | 'scheduled' | 'active' | 'expiring' | 'expired' | 'revoked';

export const EXPIRING_SOON_MS = 7 * 24 * 3_600_000;

export function lifecycleOf(
  e: Pick<PolicyException, 'revokedAt' | 'expiresAt'> &
    Partial<Pick<PolicyException, 'status' | 'validFrom'>>,
  now: Date = new Date(),
): ExceptionLifecycle {
  if (e.revokedAt || e.status === 'REVOKED') return 'revoked';
  const expires = new Date(e.expiresAt).getTime();
  // An expired grant keeps the stored status ACTIVE (or PENDING) and applies to nothing.
  if (expires <= now.getTime()) return 'expired';
  if (e.status === 'PENDING') return 'pending';
  if (e.validFrom && new Date(e.validFrom).getTime() > now.getTime()) return 'scheduled';
  if (expires - now.getTime() <= EXPIRING_SOON_MS) return 'expiring';
  return 'active';
}

export const LIFECYCLE_LABEL: Record<ExceptionLifecycle, string> = {
  pending: 'Not activated',
  scheduled: 'Not yet valid',
  active: 'Active',
  expiring: 'Expiring soon',
  expired: 'Expired',
  revoked: 'Revoked',
};

export const LIFECYCLE_TONE: Record<ExceptionLifecycle, BadgeTone> = {
  pending: 'warn',
  scheduled: 'info',
  active: 'ok',
  expiring: 'warn',
  expired: 'neutral',
  revoked: 'danger',
};

/** The parts of the scope the list and detail pages spell out; an absent restriction means "any". */
export function scopeParts(e: Pick<PolicyException, 'scope'>): {
  resourceType: string | null;
  repositories: string[];
  stages: string[];
  operations: string[];
} {
  const s = e.scope ?? {};
  return {
    resourceType: s.resourceType ?? null,
    repositories: s.repositories?.mode === 'EXACT' ? (s.repositories.ids ?? []) : [],
    stages: s.stages ?? [],
    operations: s.operations ?? [],
  };
}
