import { useState } from 'react';
import { toast } from 'sonner';
import { ApiError, codedMessage, isRevisionMismatch } from '@/api/client';
import {
  useAllocatePrefix,
  usePatchTeamGovernance,
  usePutQuotaOverride,
  useQuotaDefinitions,
  useRevokePrefix,
  useRevokeQuotaOverride,
  useTeamGovernance,
} from '@/api/hooks';
import {
  PREFIX_RESOURCE_TYPES,
  QUOTA_METRICS,
  SCOPE_EACH_ENVIRONMENT,
  SCOPE_ENVIRONMENT_PREFIX,
  type QuotaOverride,
  type TeamGovernanceStatus,
  type TeamPrefix,
} from '@/api/types';
import { AdminOnly } from '@/auth/guards';
import { Badge, type BadgeTone } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Card, CardBody, CardHeader } from '@/components/ui/card';
import { ConfirmDialog } from '@/components/ui/confirm-dialog';
import { Field, Input, Select, Textarea } from '@/components/ui/form';
import { RequestLink } from '@/components/ui/request-link';
import { Spinner } from '@/components/ui/spinner';
import { EmptyState, ErrorState, InlineAlert } from '@/components/ui/states';
import { Table, TBody, TD, TH, THead, TR } from '@/components/ui/table';
import { formatInstant, fromDateTimeLocal } from '@/lib/time';
import { quotaRows, scopeLabel } from './teamLimits';

/** Statuses an edit may set; PENDING_REGISTRATION is entered and left by the registration request only. */
const SETTABLE_STATUSES: TeamGovernanceStatus[] = ['ACTIVE', 'SUSPENDED', 'DISABLED'];

export const CHANGED_ELSEWHERE =
  'The configuration of this team changed since this page read it. The current values are now shown: check them and repeat the change.';

function statusTone(status: TeamGovernanceStatus): BadgeTone {
  if (status === 'ACTIVE') return 'ok';
  if (status === 'PENDING_REGISTRATION') return 'info';
  return status === 'SUSPENDED' ? 'warn' : 'danger';
}

type Open =
  | { kind: 'status' }
  | { kind: 'addPrefix' }
  | { kind: 'removePrefix'; prefix: TeamPrefix }
  | { kind: 'setOverride' }
  | { kind: 'removeOverride'; override: QuotaOverride };

const EMPTY = {
  reason: '',
  status: 'ACTIVE' as TeamGovernanceStatus,
  prefix: '',
  resourceType: 'ALL',
  metric: 'TOPICS',
  scope: 'each' as 'each' | 'one',
  environment: '',
  limit: '',
  expiresAt: '',
};

/**
 * The version-checked governance configuration of a team: profile status, authorized prefixes and quota overrides,
 * next to the global quota definitions. Every change sends the revision this section read as If-Match.
 */
export function TeamGovernanceSection({ teamId }: { teamId: string }) {
  const gov = useTeamGovernance(teamId, { enabled: !!teamId });
  const definitions = useQuotaDefinitions();
  const patch = usePatchTeamGovernance(teamId);
  const allocatePrefix = useAllocatePrefix(teamId);
  const revokePrefix = useRevokePrefix(teamId);
  const putOverride = usePutQuotaOverride(teamId);
  const revokeOverride = useRevokeQuotaOverride(teamId);
  const [open, setOpen] = useState<Open | null>(null);
  const [form, setForm] = useState(EMPTY);
  const set = (p: Partial<typeof EMPTY>) => setForm((f) => ({ ...f, ...p }));
  const show = (o: Open, preset: Partial<typeof EMPTY> = {}) => {
    setForm({ ...EMPTY, ...preset });
    setOpen(o);
  };
  const onOpenChange = (o: boolean) => !o && setOpen(null);

  const view = gov.data;
  const noProfile = gov.error instanceof ApiError && gov.error.status === 404;

  /** Runs a change against the revision this section shows; a stale revision reloads the section and says so. */
  const guarded = async <T,>(change: (revision: number) => Promise<T>): Promise<T> => {
    try {
      return await change(view!.revision);
    } catch (e) {
      if (isRevisionMismatch(e)) {
        await gov.refetch();
        throw new Error(CHANGED_ELSEWHERE);
      }
      throw new Error(codedMessage(e));
    }
  };

  const scopeKey =
    form.scope === 'each' ? SCOPE_EACH_ENVIRONMENT : SCOPE_ENVIRONMENT_PREFIX + form.environment.trim();
  const limit = form.limit.trim() === '' ? NaN : Number(form.limit);
  const overrideValid =
    Number.isInteger(limit) &&
    limit >= 0 &&
    !!form.reason.trim() &&
    (form.scope === 'each' || !!form.environment.trim());
  const rows = quotaRows(view, definitions.data ?? []);
  const pendingRegistration = view?.status === 'PENDING_REGISTRATION';

  return (
    <Card className="mt-4">
      <CardHeader
        title="Governance profile"
        description="Status, authorized prefixes and quota overrides of the team. Each change is checked against the revision shown here: if the team was changed in between, the change is refused and this section reloads."
        actions={
          view && (
            <>
              <Badge tone={statusTone(view.status)}>{view.status}</Badge>
              <Badge>revision {view.revision}</Badge>
            </>
          )
        }
      />
      {gov.isPending ? (
        <Spinner label="Loading governance profile" className="px-5 py-6" />
      ) : gov.isError && !noProfile ? (
        <ErrorState error={gov.error} onRetry={() => void gov.refetch()} />
      ) : (
        <CardBody className="flex flex-col gap-6">
          {noProfile && (
            <InlineAlert tone="info">
              This team has no governance profile: it was not registered. Only the global quota definitions
              below apply to it, and its status, prefixes and overrides cannot be edited here.
            </InlineAlert>
          )}

          {view && (
            <section aria-label="Profile" className="flex flex-wrap items-center justify-between gap-3">
              <p className="text-sm text-muted">
                Updated {formatInstant(view.updatedAt)}
                {view.registrationRequestId && (
                  <>
                    {' '}
                    · registered by request <RequestLink id={view.registrationRequestId} short />
                  </>
                )}
              </p>
              <AdminOnly>
                <Button
                  variant="secondary"
                  size="sm"
                  disabled={pendingRegistration}
                  title={
                    pendingRegistration ? 'Registration is completed by the registration request' : undefined
                  }
                  onClick={() => show({ kind: 'status' }, { status: view.status })}
                >
                  Change status
                </Button>
              </AdminOnly>
            </section>
          )}

          {view && (
            <section aria-label="Authorized prefixes">
              <div className="mb-2 flex items-center justify-between gap-3">
                <h3 className="text-sm font-medium">Authorized prefixes</h3>
                <AdminOnly>
                  <Button variant="secondary" size="sm" onClick={() => show({ kind: 'addPrefix' })}>
                    Add prefix
                  </Button>
                </AdminOnly>
              </div>
              {view.prefixes.length === 0 ? (
                <EmptyState title="No authorized prefix" />
              ) : (
                <Table aria-label="Authorized prefixes">
                  <THead>
                    <TR>
                      <TH>Prefix</TH>
                      <TH>Resource type</TH>
                      <TH>Scope</TH>
                      <TH>Allocated</TH>
                      <TH>
                        <span className="sr-only">Actions</span>
                      </TH>
                    </TR>
                  </THead>
                  <TBody>
                    {view.prefixes.map((p) => (
                      <TR key={p.id}>
                        <TD className="mono text-xs">{p.prefix}</TD>
                        <TD className="text-xs">{p.resourceType}</TD>
                        <TD className="text-xs">{scopeLabel(p.scopeKey)}</TD>
                        <TD className="whitespace-nowrap text-xs">{formatInstant(p.createdAt)}</TD>
                        <TD className="text-right">
                          <AdminOnly>
                            <Button
                              variant="link"
                              size="sm"
                              aria-label={`Remove prefix ${p.prefix}`}
                              onClick={() => show({ kind: 'removePrefix', prefix: p })}
                            >
                              Remove
                            </Button>
                          </AdminOnly>
                        </TD>
                      </TR>
                    ))}
                  </TBody>
                </Table>
              )}
            </section>
          )}

          <section aria-label="Quotas">
            <div className="mb-2 flex items-center justify-between gap-3">
              <div>
                <h3 className="text-sm font-medium">Quotas</h3>
                <p className="text-xs text-muted">
                  The global definition of each metric and scope, the override of this team if it has one, and
                  the limit that applies. An override replaces the definition; it is not added to it.
                </p>
              </div>
              {view && (
                <AdminOnly>
                  <Button variant="secondary" size="sm" onClick={() => show({ kind: 'setOverride' })}>
                    Set override
                  </Button>
                </AdminOnly>
              )}
            </div>
            {definitions.isPending ? (
              <Spinner label="Loading quota definitions" className="py-4" />
            ) : definitions.isError ? (
              <ErrorState error={definitions.error} onRetry={() => void definitions.refetch()} />
            ) : rows.length === 0 ? (
              <EmptyState
                title="No quota defined"
                description="Without a definition or an override a metric has no limit."
              />
            ) : (
              <Table aria-label="Quotas">
                <THead>
                  <TR>
                    <TH>Metric</TH>
                    <TH>Scope</TH>
                    <TH className="text-right">Global definition</TH>
                    <TH className="text-right">Team override</TH>
                    <TH className="text-right">Effective limit</TH>
                    <TH>
                      <span className="sr-only">Actions</span>
                    </TH>
                  </TR>
                </THead>
                <TBody>
                  {rows.map((r) => (
                    <TR key={`${r.metric}|${r.scopeKey}`}>
                      <TD className="mono text-xs">{r.metric}</TD>
                      <TD className="text-xs">{scopeLabel(r.scopeKey)}</TD>
                      <TD className="text-right">
                        {r.definition ? (
                          <>
                            {r.definition.defaultLimit}
                            {!r.definition.enabled && <div className="text-xs text-muted">not enforced</div>}
                          </>
                        ) : (
                          '—'
                        )}
                      </TD>
                      <TD className="text-right">
                        {r.override ? (
                          <>
                            {r.override.limitValue}
                            <div className="text-xs text-muted">
                              {r.override.expiresAt
                                ? `until ${formatInstant(r.override.expiresAt)}`
                                : 'no expiry'}
                            </div>
                          </>
                        ) : (
                          '—'
                        )}
                      </TD>
                      <TD className="text-right">
                        {r.effective ? (
                          <>
                            {r.effective.limit}
                            <div className="text-xs text-muted">
                              {r.effective.source === 'TEAM_OVERRIDE' ? 'team override' : 'global definition'}
                            </div>
                          </>
                        ) : (
                          'no limit'
                        )}
                      </TD>
                      <TD className="whitespace-nowrap text-right">
                        {view && (
                          <AdminOnly>
                            <Button
                              variant="link"
                              size="sm"
                              aria-label={`Set override for ${r.metric} in ${scopeLabel(r.scopeKey)}`}
                              onClick={() =>
                                show(
                                  { kind: 'setOverride' },
                                  {
                                    metric: r.metric,
                                    scope: r.scopeKey === SCOPE_EACH_ENVIRONMENT ? 'each' : 'one',
                                    environment:
                                      r.scopeKey === SCOPE_EACH_ENVIRONMENT ? '' : scopeLabel(r.scopeKey),
                                    limit: r.override ? String(r.override.limitValue) : '',
                                  },
                                )
                              }
                            >
                              Set
                            </Button>
                            {r.override && (
                              <Button
                                variant="link"
                                size="sm"
                                className="ml-3"
                                aria-label={`Remove override for ${r.metric} in ${scopeLabel(r.scopeKey)}`}
                                onClick={() => show({ kind: 'removeOverride', override: r.override! })}
                              >
                                Remove
                              </Button>
                            )}
                          </AdminOnly>
                        )}
                      </TD>
                    </TR>
                  ))}
                </TBody>
              </Table>
            )}
          </section>
        </CardBody>
      )}

      <ConfirmDialog
        open={open?.kind === 'status'}
        onOpenChange={onOpenChange}
        title={`Change the status of ${teamId}`}
        description="Only an ACTIVE team may submit requests. Suspending or disabling a team changes no existing resource."
        confirmLabel="Change status"
        disabled={form.status === view?.status}
        onConfirm={async () => {
          await guarded((revision) =>
            patch.mutateAsync({
              revision,
              body: { status: form.status, reason: form.reason.trim() || undefined },
            }),
          );
          toast.success(`Team ${teamId} is now ${form.status}`);
        }}
      >
        <div className="flex flex-col gap-4">
          <Field id="gov-status" label="Status">
            <Select
              id="gov-status"
              value={form.status}
              onChange={(e) => set({ status: e.target.value as TeamGovernanceStatus })}
            >
              {SETTABLE_STATUSES.map((s) => (
                <option key={s} value={s}>
                  {s}
                </option>
              ))}
            </Select>
          </Field>
          <ReasonField value={form.reason} onChange={(reason) => set({ reason })} />
        </div>
      </ConfirmDialog>

      <ConfirmDialog
        open={open?.kind === 'addPrefix'}
        onOpenChange={onOpenChange}
        title={`Add an authorized prefix to ${teamId}`}
        description="A prefix is a literal string, compared exactly as written; pattern characters are refused."
        confirmLabel="Add prefix"
        disabled={!form.prefix.trim()}
        onConfirm={async () => {
          const change = await guarded((revision) =>
            allocatePrefix.mutateAsync({
              revision,
              body: {
                prefix: form.prefix.trim(),
                resourceType: form.resourceType,
                reason: form.reason.trim() || undefined,
              },
            }),
          );
          const others = [...new Set(change.overlapsWithOtherTeams.map((p) => p.teamId))];
          if (others.length)
            toast.warning(`Prefix added. It overlaps with a prefix of: ${others.join(', ')}`);
          else toast.success('Prefix added');
        }}
      >
        <div className="flex flex-col gap-4">
          <Field id="gov-prefix" label="Prefix" required>
            <Input
              id="gov-prefix"
              value={form.prefix}
              onChange={(e) => set({ prefix: e.target.value })}
              placeholder="orders."
              className="mono"
              spellCheck={false}
            />
          </Field>
          <Field id="gov-prefix-type" label="Resource type" hint="ALL covers every resource type.">
            <Select
              id="gov-prefix-type"
              value={form.resourceType}
              onChange={(e) => set({ resourceType: e.target.value })}
            >
              {PREFIX_RESOURCE_TYPES.map((t) => (
                <option key={t} value={t}>
                  {t}
                </option>
              ))}
            </Select>
          </Field>
          <ReasonField value={form.reason} onChange={(reason) => set({ reason })} />
        </div>
      </ConfirmDialog>

      <ConfirmDialog
        open={open?.kind === 'removePrefix'}
        onOpenChange={onOpenChange}
        title={open?.kind === 'removePrefix' ? `Remove prefix ${open.prefix.prefix}?` : ''}
        description="Existing resources are not touched. Later evaluations stop accepting names under this prefix."
        confirmLabel="Remove prefix"
        tone="danger"
        onConfirm={async () => {
          if (open?.kind !== 'removePrefix') return;
          const prefixId = open.prefix.id;
          await guarded((revision) =>
            revokePrefix.mutateAsync({ revision, prefixId, reason: form.reason.trim() || undefined }),
          );
          toast.success('Prefix removed');
        }}
      >
        <ReasonField value={form.reason} onChange={(reason) => set({ reason })} />
      </ConfirmDialog>

      <ConfirmDialog
        open={open?.kind === 'setOverride'}
        onOpenChange={onOpenChange}
        title={`Set a quota override for ${teamId}`}
        description="Replaces the limit of this team for the metric and scope. An earlier override for the same metric and scope is replaced, not added to."
        confirmLabel="Set override"
        disabled={!overrideValid}
        onConfirm={async () => {
          const expires = fromDateTimeLocal(form.expiresAt);
          await guarded((revision) =>
            putOverride.mutateAsync({
              revision,
              metric: form.metric,
              body: {
                scopeKey,
                limit,
                expiresAt: expires ? expires.toISOString() : undefined,
                reason: form.reason.trim(),
              },
            }),
          );
          toast.success(`Override set for ${form.metric}`);
        }}
      >
        <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
          <Field id="gov-metric" label="Metric">
            <Select id="gov-metric" value={form.metric} onChange={(e) => set({ metric: e.target.value })}>
              {Object.keys(QUOTA_METRICS).map((m) => (
                <option key={m} value={m}>
                  {m}
                </option>
              ))}
            </Select>
          </Field>
          <Field id="gov-limit" label="Limit" required>
            <Input
              id="gov-limit"
              type="number"
              min={0}
              step={1}
              value={form.limit}
              onChange={(e) => set({ limit: e.target.value })}
            />
          </Field>
          <Field id="gov-scope" label="Applies to">
            <Select
              id="gov-scope"
              value={form.scope}
              onChange={(e) => set({ scope: e.target.value as 'each' | 'one' })}
            >
              <option value="each">Each environment</option>
              <option value="one">One environment</option>
            </Select>
          </Field>
          {form.scope === 'one' && (
            <Field id="gov-environment" label="Environment" required>
              <Input
                id="gov-environment"
                value={form.environment}
                onChange={(e) => set({ environment: e.target.value })}
                placeholder="production"
              />
            </Field>
          )}
          <Field id="gov-expires" label="Expires at" hint="Optional. Empty = no expiry.">
            <Input
              id="gov-expires"
              type="datetime-local"
              value={form.expiresAt}
              onChange={(e) => set({ expiresAt: e.target.value })}
            />
          </Field>
          <ReasonField
            value={form.reason}
            onChange={(reason) => set({ reason })}
            required
            className="sm:col-span-2"
          />
        </div>
      </ConfirmDialog>

      <ConfirmDialog
        open={open?.kind === 'removeOverride'}
        onOpenChange={onOpenChange}
        title={
          open?.kind === 'removeOverride'
            ? `Remove the ${open.override.metric} override (${scopeLabel(open.override.scopeKey)})?`
            : ''
        }
        description="The global definition applies again to this team."
        confirmLabel="Remove override"
        tone="danger"
        onConfirm={async () => {
          if (open?.kind !== 'removeOverride') return;
          const { metric, scopeKey: scope } = open.override;
          await guarded((revision) =>
            revokeOverride.mutateAsync({
              revision,
              metric,
              scopeKey: scope,
              reason: form.reason.trim() || undefined,
            }),
          );
          toast.success('Override removed');
        }}
      >
        <ReasonField value={form.reason} onChange={(reason) => set({ reason })} />
      </ConfirmDialog>
    </Card>
  );
}

function ReasonField({
  value,
  onChange,
  required,
  className,
}: {
  value: string;
  onChange: (v: string) => void;
  required?: boolean;
  className?: string;
}) {
  return (
    <Field
      id="gov-reason"
      label="Reason"
      required={required}
      hint={required ? 'Recorded in the audit trail.' : 'Optional, recorded in the audit trail.'}
      className={className}
    >
      <Textarea id="gov-reason" value={value} onChange={(e) => onChange(e.target.value)} rows={2} />
    </Field>
  );
}
