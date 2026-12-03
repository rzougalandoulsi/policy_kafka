import { useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import { toast } from 'sonner';
import { ApiError, codedMessage } from '@/api/client';
import {
  useCancelRequest,
  useRequest,
  useRequestDecisions,
  useRequestFindings,
  useRequestPlan,
  useRequestPlans,
} from '@/api/hooks';
import { FINDING_DISPOSITIONS, type RequestStatus } from '@/api/types';
import { useAuth } from '@/auth/AuthProvider';
import { Badge, type BadgeTone } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Card, CardBody, CardHeader } from '@/components/ui/card';
import { ConfirmDialog } from '@/components/ui/confirm-dialog';
import { Field, Select, Textarea } from '@/components/ui/form';
import { KV } from '@/components/ui/kv';
import { PageHeader } from '@/components/ui/page';
import { Spinner } from '@/components/ui/spinner';
import { EmptyState, ErrorState } from '@/components/ui/states';
import { Table, TBody, TD, TH, THead, TR } from '@/components/ui/table';
import { formatInstant, relative } from '@/lib/time';
import { shortId, shortSha } from '@/lib/utils';

const PAGE_SIZE = 50;

export function requestStatusTone(status: RequestStatus | string): BadgeTone {
  switch (status) {
    case 'COMPLETED':
    case 'DRY_RUN_COMPLETED':
      return 'ok';
    case 'REJECTED':
    case 'FAILED':
    case 'EXPIRED':
    case 'RECOVERY_REQUIRED':
      return 'danger';
    case 'PENDING_APPROVAL':
      return 'warn';
    case 'CANCELLED':
      return 'neutral';
    default:
      return 'info';
  }
}

function dispositionTone(disposition: string): BadgeTone {
  if (disposition === 'BLOCKING') return 'danger';
  if (disposition === 'EXEMPTED') return 'ok';
  if (disposition === 'WARNING') return 'warn';
  return 'neutral';
}

function decisionTone(type: string): BadgeTone {
  if (type === 'ALLOW') return 'ok';
  if (type === 'REQUIRE_APPROVAL') return 'warn';
  return 'danger';
}

const isNotFound = (e: unknown) => e instanceof ApiError && e.status === 404;

export function RequestDetailPage() {
  const { requestId = '' } = useParams();
  const { entitlements, session } = useAuth();
  const enabled = !!requestId;
  const query = useRequest(requestId, { enabled });
  const plans = useRequestPlans(requestId, { enabled });
  const plan = useRequestPlan(requestId, { enabled });
  const decisions = useRequestDecisions(requestId, { enabled });
  const [disposition, setDisposition] = useState('');
  const [page, setPage] = useState(0);
  const findings = useRequestFindings(
    requestId,
    { page, size: PAGE_SIZE, disposition: disposition || undefined },
    { enabled },
  );
  const cancel = useCancelRequest(requestId);
  const [cancelling, setCancelling] = useState(false);
  const [reason, setReason] = useState('');

  if (query.isPending) return <Spinner label="Loading request" full />;
  if (query.isError)
    return (
      <ErrorState error={query.error} onRetry={() => void query.refetch()} title="Request not available" />
    );

  const r = query.data;
  // RequestCancellationService: administrators, and whoever may submit for the team. The API decides the rest.
  const mayCancel = !r.terminal && (entitlements.isAdmin || !!session?.teams.includes(r.teamId));
  const pages = findings.data ? Math.max(1, Math.ceil(findings.data.total / findings.data.size)) : 1;

  return (
    <>
      <PageHeader
        title={
          <span className="flex flex-wrap items-center gap-2">
            Request <Badge tone={requestStatusTone(r.status)}>{r.status}</Badge>
            <Badge tone={r.mode === 'DRY_RUN' ? 'info' : 'neutral'}>
              {r.mode === 'DRY_RUN' ? 'Dry run' : 'Apply'}
            </Badge>
          </span>
        }
        description={
          <>
            <Link to="/requests" className="text-primary hover:underline">
              Requests
            </Link>{' '}
            / <span className="mono text-xs">{r.requestId}</span>
          </>
        }
        actions={
          mayCancel && (
            <Button variant="danger" onClick={() => setCancelling(true)}>
              Cancel request
            </Button>
          )
        }
      />

      <div className="grid grid-cols-1 gap-4 lg:grid-cols-2">
        <Card>
          <CardHeader title="Status" />
          <CardBody>
            <KV
              items={[
                { k: 'Status', v: r.status },
                { k: 'Reason code', v: r.statusReasonCode ?? '—', mono: true },
                { k: 'Detail', v: r.statusDetail ?? '—' },
                { k: 'Mode', v: r.mode === 'DRY_RUN' ? 'Dry run (nothing is executed)' : 'Apply' },
                { k: 'Created', v: formatInstant(r.createdAt) },
                { k: 'Updated', v: `${formatInstant(r.updatedAt)} (${relative(r.updatedAt)})` },
                { k: 'Completed', v: r.completedAt ? formatInstant(r.completedAt) : '—' },
              ]}
            />
          </CardBody>
        </Card>
        <Card>
          <CardHeader title="Origin" />
          <CardBody>
            <KV
              items={[
                {
                  k: 'Team',
                  v: entitlements.canRead ? (
                    <Link
                      to={`/teams/${encodeURIComponent(r.teamId)}`}
                      className="text-primary hover:underline"
                    >
                      {r.teamId}
                    </Link>
                  ) : (
                    r.teamId
                  ),
                },
                { k: 'Repository', v: r.repositoryId },
                { k: 'Environment', v: r.environment },
                { k: 'Source commit', v: r.sourceCommit ?? '—', mono: true },
                { k: 'Manifest digest', v: r.manifestDigest ?? '—', mono: true },
              ]}
            />
          </CardBody>
        </Card>
      </div>

      <Card className="mt-4">
        <CardHeader
          title="Plan attempts"
          description="Every plan the Orchestrator proposed for the request, oldest first."
        />
        {plans.isPending ? (
          <Spinner label="Loading plan attempts" className="px-5 py-6" />
        ) : plans.isError ? (
          <ErrorState error={plans.error} onRetry={() => void plans.refetch()} />
        ) : plans.data.length === 0 ? (
          <EmptyState title="No plan proposed yet" />
        ) : (
          <Table aria-label="Plan attempts">
            <THead>
              <TR>
                <TH>Attempt</TH>
                <TH>Plan</TH>
                <TH>Status</TH>
                <TH>Digest</TH>
                <TH>Valid until</TH>
                <TH>Proposed</TH>
              </TR>
            </THead>
            <TBody>
              {plans.data.map((p) => (
                <TR key={p.id}>
                  <TD>
                    {p.attempt}
                    {r.currentPlan?.id === p.id && (
                      <Badge tone="info" className="ml-2">
                        current
                      </Badge>
                    )}
                  </TD>
                  <TD className="mono text-xs" title={p.externalPlanId ?? p.id}>
                    {shortId(p.externalPlanId ?? p.id)}
                  </TD>
                  <TD>
                    <Badge>{p.status}</Badge>
                  </TD>
                  <TD className="mono text-xs" title={p.digest ?? undefined}>
                    {p.digest ? shortSha(p.digest) : '—'}
                  </TD>
                  <TD className="whitespace-nowrap text-xs">{formatInstant(p.validUntil)}</TD>
                  <TD className="whitespace-nowrap text-xs">{formatInstant(p.createdAt)}</TD>
                </TR>
              ))}
            </TBody>
          </Table>
        )}
      </Card>

      <Card className="mt-4">
        <CardHeader
          title="Current plan"
          description={
            plan.data
              ? `Attempt ${plan.data.plan.attempt} (${plan.data.plan.status}), state version ${plan.data.stateVersion}.`
              : 'The actions of the plan the request currently stands on.'
          }
        />
        {plan.isPending ? (
          <Spinner label="Loading plan" className="px-5 py-6" />
        ) : plan.isError ? (
          isNotFound(plan.error) ? (
            <EmptyState title="No plan proposed yet" />
          ) : (
            <ErrorState error={plan.error} onRetry={() => void plan.refetch()} />
          )
        ) : plan.data.actions.length === 0 ? (
          <EmptyState title="The plan has no actions" />
        ) : (
          <Table aria-label="Plan actions">
            <THead>
              <TR>
                <TH>Action</TH>
                <TH>Operation</TH>
                <TH>Resource</TH>
                <TH>Incarnation</TH>
                <TH>Depends on</TH>
              </TR>
            </THead>
            <TBody>
              {plan.data.actions.map((a) => (
                <TR key={a.actionId}>
                  <TD className="mono text-xs">{a.actionType}</TD>
                  <TD className="text-xs">{a.operation ?? '—'}</TD>
                  <TD className="mono text-xs">
                    {a.resourceType} {a.resourceName}
                  </TD>
                  <TD className="mono text-xs">{a.incarnationId ?? '—'}</TD>
                  <TD className="mono text-xs">{a.dependsOn?.length ? a.dependsOn.join(', ') : '—'}</TD>
                </TR>
              ))}
            </TBody>
          </Table>
        )}
      </Card>

      <Card className="mt-4">
        <CardHeader
          title="Findings"
          description={
            findings.data
              ? `${findings.data.total} from the most recent evaluation (${findings.data.stage}, ${findings.data.outcome}).`
              : 'Findings of the most recent evaluation.'
          }
          actions={
            <Field id="f-disposition" label="Disposition" className="flex-row items-center gap-2">
              <Select
                id="f-disposition"
                value={disposition}
                onChange={(e) => {
                  setDisposition(e.target.value);
                  setPage(0);
                }}
                className="w-40"
              >
                <option value="">Any</option>
                {FINDING_DISPOSITIONS.map((d) => (
                  <option key={d} value={d}>
                    {d}
                  </option>
                ))}
              </Select>
            </Field>
          }
        />
        {findings.isPending ? (
          <Spinner label="Loading findings" className="px-5 py-6" />
        ) : findings.isError ? (
          isNotFound(findings.error) ? (
            <EmptyState
              title="Not evaluated yet"
              description="Findings appear once the policies evaluated the request."
            />
          ) : (
            <ErrorState error={findings.error} onRetry={() => void findings.refetch()} />
          )
        ) : findings.data.findings.length === 0 ? (
          <EmptyState title="No findings" />
        ) : (
          <>
            <Table aria-label="Findings">
              <THead>
                <TR>
                  <TH>Policy</TH>
                  <TH>Resource</TH>
                  <TH>Disposition</TH>
                  <TH>Grant</TH>
                  <TH>Message</TH>
                </TR>
              </THead>
              <TBody>
                {findings.data.findings.map((f, i) => (
                  <TR key={`${f.policyId}/${f.resourceType}/${f.resourceName}/${i}`}>
                    <TD className="mono text-xs">{f.policyId}</TD>
                    <TD className="mono text-xs">
                      {f.resourceType ? `${f.resourceType} ` : ''}
                      {f.resourceName ?? '—'}
                    </TD>
                    <TD>
                      <Badge tone={dispositionTone(f.disposition)}>{f.disposition}</Badge>
                    </TD>
                    <TD className="mono text-xs" title={f.exceptionId ?? undefined}>
                      {f.exceptionId ? shortId(f.exceptionId) : '—'}
                    </TD>
                    <TD className="max-w-md text-xs text-muted">{f.message}</TD>
                  </TR>
                ))}
              </TBody>
            </Table>
            {pages > 1 && (
              <div className="flex items-center justify-end gap-2 border-t border-border px-5 py-2 text-xs">
                <Button variant="secondary" size="sm" disabled={page === 0} onClick={() => setPage(page - 1)}>
                  Previous
                </Button>
                <span>
                  Page {page + 1} of {pages}
                </span>
                <Button
                  variant="secondary"
                  size="sm"
                  disabled={page + 1 >= pages}
                  onClick={() => setPage(page + 1)}
                >
                  Next
                </Button>
              </div>
            )}
          </>
        )}
      </Card>

      <Card className="mt-4">
        <CardHeader
          title="Decisions"
          description="Evaluation attempts of the request, with the policy release each one ran."
        />
        {decisions.isPending ? (
          <Spinner label="Loading decisions" className="px-5 py-6" />
        ) : decisions.isError ? (
          <ErrorState error={decisions.error} onRetry={() => void decisions.refetch()} />
        ) : decisions.data.length === 0 ? (
          <EmptyState title="Not evaluated yet" />
        ) : (
          <Table aria-label="Decisions">
            <THead>
              <TR>
                <TH>Evaluated</TH>
                <TH>Stage</TH>
                <TH>Outcome</TH>
                <TH>Policy release</TH>
                <TH>Findings</TH>
                <TH>Applied exceptions</TH>
                <TH>Error</TH>
              </TR>
            </THead>
            <TBody>
              {decisions.data.map((d) => (
                <TR key={d.id}>
                  <TD className="whitespace-nowrap text-xs">{formatInstant(d.evaluatedAt)}</TD>
                  <TD className="text-xs">{d.stage}</TD>
                  <TD>
                    <Badge tone={decisionTone(d.type)}>{d.type}</Badge>
                  </TD>
                  <TD className="mono text-xs">{d.policyRevision || '—'}</TD>
                  <TD className="text-xs">
                    {d.violations.length} finding{d.violations.length === 1 ? '' : 's'}
                    {d.approvalRequirements.length > 0 &&
                      `, ${d.approvalRequirements.length} approval requirement${d.approvalRequirements.length === 1 ? '' : 's'}`}
                  </TD>
                  <TD className="mono text-xs">
                    {d.appliedExceptions.length ? d.appliedExceptions.map((x) => shortId(x)).join(', ') : '—'}
                  </TD>
                  <TD className="max-w-xs text-xs text-muted">{d.errorMessage ?? '—'}</TD>
                </TR>
              ))}
            </TBody>
          </Table>
        )}
      </Card>

      <ConfirmDialog
        open={cancelling}
        onOpenChange={(o) => {
          setCancelling(o);
          if (!o) setReason('');
        }}
        title="Cancel this request?"
        description="A request can be cancelled until an execution command was issued for it. A pending plan is dropped and an open approval is closed. This cannot be undone."
        confirmLabel="Cancel request"
        cancelLabel="Keep request"
        tone="danger"
        onConfirm={async () => {
          try {
            await cancel.mutateAsync(reason.trim() || undefined);
            toast.success('Request cancelled');
          } catch (e) {
            // 409 EXECUTION_ISSUED / REQUEST_CLOSED / CONCURRENT_CHANGE: shown in the dialog with its code.
            void query.refetch();
            throw new Error(codedMessage(e));
          }
        }}
      >
        <Field
          id="cancel-reason"
          label="Reason"
          hint="Optional, recorded with the request and in the audit trail."
        >
          <Textarea id="cancel-reason" value={reason} onChange={(e) => setReason(e.target.value)} rows={3} />
        </Field>
      </ConfirmDialog>
    </>
  );
}
