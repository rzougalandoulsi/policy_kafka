import {
  COUNTED_QUOTA_KEYS,
  QUOTA_METRICS,
  SCOPE_EACH_ENVIRONMENT,
  SCOPE_ENVIRONMENT_PREFIX,
  type QuotaDefinition,
  type QuotaKey,
  type QuotaOverride,
  type TeamGovernanceView,
  type TeamUsage,
} from '@/api/types';

export interface ScopedLimit {
  metric: string;
  scopeKey: string;
  limit: number;
  /** TEAM_OVERRIDE or DEFINITION */
  source: string;
}

/**
 * The limits a team is evaluated against, per metric and scope: its effective limits when it has a governance
 * profile, otherwise the enabled global definitions (TeamGovernanceService.effectiveLimits works the same way for a
 * team without a profile).
 */
export function scopedLimits(
  view: TeamGovernanceView | undefined,
  definitions: QuotaDefinition[],
): ScopedLimit[] {
  if (view)
    return view.effectiveLimits.map(({ metric, scopeKey, limit, source }) => ({
      metric,
      scopeKey,
      limit,
      source,
    }));
  return definitions
    .filter((d) => d.enabled)
    .map((d) => ({ metric: d.metric, scopeKey: d.scopeKey, limit: d.defaultLimit, source: 'DEFINITION' }));
}

/** The limit of each counter in one environment: the limit for that environment, else the one for each environment. */
export function limitsForEnvironment(
  limits: ScopedLimit[],
  environment: string,
): Partial<Record<QuotaKey, number>> {
  const out: Partial<Record<QuotaKey, number>> = {};
  for (const scope of [SCOPE_EACH_ENVIRONMENT, SCOPE_ENVIRONMENT_PREFIX + environment]) {
    for (const l of limits) {
      const key = QUOTA_METRICS[l.metric];
      if (key && l.scopeKey === scope) out[key] = l.limit;
    }
  }
  return out;
}

/** Rows of (counter) -> reported usage / effective limit / headroom for one environment. */
export function capacityRows(
  usage: TeamUsage,
  limits: Partial<Record<QuotaKey, number>>,
  environment: string,
): Array<{ key: QuotaKey; current: number; limit: number | undefined; headroom: number | undefined }> {
  const current = usage.currentByEnvironment[environment] ?? {};
  const keys = new Set<QuotaKey>([
    ...COUNTED_QUOTA_KEYS,
    ...(Object.keys(current) as QuotaKey[]),
    ...(Object.keys(limits) as QuotaKey[]),
  ]);
  return [...keys].map((key) => {
    const c = current[key] ?? 0;
    const limit = limits[key];
    return { key, current: c, limit, headroom: limit === undefined ? undefined : limit - c };
  });
}

export function scopeLabel(scopeKey: string): string {
  if (scopeKey === SCOPE_EACH_ENVIRONMENT) return 'each environment';
  if (scopeKey.startsWith(SCOPE_ENVIRONMENT_PREFIX)) return scopeKey.slice(SCOPE_ENVIRONMENT_PREFIX.length);
  return scopeKey === 'GLOBAL' ? 'global' : scopeKey;
}

export interface QuotaRow {
  metric: string;
  scopeKey: string;
  definition?: QuotaDefinition;
  override?: QuotaOverride;
  effective?: ScopedLimit;
}

/** One row per metric and scope that has a definition, a team override or an effective limit. */
export function quotaRows(view: TeamGovernanceView | undefined, definitions: QuotaDefinition[]): QuotaRow[] {
  const rows = new Map<string, QuotaRow>();
  const row = (metric: string, scopeKey: string) => {
    const k = `${metric}|${scopeKey}`;
    if (!rows.has(k)) rows.set(k, { metric, scopeKey });
    return rows.get(k)!;
  };
  for (const d of definitions) row(d.metric, d.scopeKey).definition = d;
  for (const o of view?.quotaOverrides ?? []) row(o.metric, o.scopeKey).override = o;
  for (const l of scopedLimits(view, definitions)) row(l.metric, l.scopeKey).effective = l;
  return [...rows.values()].sort(
    (a, b) => a.metric.localeCompare(b.metric) || a.scopeKey.localeCompare(b.scopeKey),
  );
}
