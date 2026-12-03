import { useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import { useApproval } from '@/api/hooks';
import type { ApprovalVerdict } from '@/api/types';
import { useAuth } from '@/auth/AuthProvider';
import { Badge, StatusBadge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Card, CardBody, CardHeader } from '@/components/ui/card';
import { KV } from '@/components/ui/kv';
import { PageHeader } from '@/components/ui/page';
import { RequestLink } from '@/components/ui/request-link';
import { Spinner } from '@/components/ui/spinner';
import { EmptyState, ErrorState, InlineAlert } from '@/components/ui/states';
import { Table, TBody, TD, TH, THead, TR } from '@/components/ui/table';
import { formatInstant, relative } from '@/lib/time';
import { DecisionDialog } from './DecisionDialog';
import { decidableRequirements, quorumText, votesFor } from './votes';

function VerdictBadge({ verdict }: { verdict: ApprovalVerdict }) {
  return <Badge tone={verdict === 'APPROVE' ? 'ok' : 'danger'}>{verdict}</Badge>;
}

export function ApprovalDetailPage() {
  const { approvalId = '' } = useParams();
  const { session } = useAuth();
  const query = useApproval(approvalId, { enabled: !!approvalId });
  const [action, setAction] = useState<ApprovalVerdict | null>(null);

  if (query.isPending) return <Spinner label="Loading approval" full />;
  if (query.isError)
    return (
      <ErrorState error={query.error} onRetry={() => void query.refetch()} title="Approval not available" />
    );

  const { approval: a, decisions } = query.data;
  const pending = a.status === 'PENDING';
  const decidable = decidableRequirements(a.requirements, session?.roles ?? []);

  return (
    <>
      <PageHeader
        title={
          <span className="flex flex-wrap items-center gap-2">
            Approval <StatusBadge status={a.status} />
          </span>
        }
        description={
          <>
            <Link to="/approvals" className="text-primary hover:underline">
              Approvals
            </Link>{' '}
            / <span className="mono text-xs">{a.id}</span>
          </>
        }
        actions={
          pending &&
          decidable.length > 0 && (
            <>
              <Button onClick={() => setAction('APPROVE')}>Approve</Button>
              <Button variant="danger" onClick={() => setAction('REJECT')}>
                Reject
              </Button>
            </>
          )
        }
      />

      {pending && decidable.length === 0 && (
        <div className="mb-4">
          <InlineAlert tone="info">
            You hold none of the eligible groups of this approval, so you cannot vote on it.
          </InlineAlert>
        </div>
      )}

      <div className="grid grid-cols-1 gap-4 lg:grid-cols-2">
        <Card>
          <CardHeader title="Case" description="What is waiting for approval, and for whom." />
          <CardBody>
            <KV
              items={[
                { k: 'Request', v: <RequestLink id={a.requestId} /> },
                { k: 'Request status', v: query.data.requestStatus },
                { k: 'Team', v: query.data.teamId },
                { k: 'Repository', v: query.data.repositoryId },
                { k: 'Environment', v: query.data.environment },
                { k: 'Requester', v: a.requesterId },
                { k: 'Stage', v: a.roundNumber > 1 ? `${a.stage} (round ${a.roundNumber})` : a.stage },
                { k: 'Plan', v: a.planId ?? '—', mono: true },
                { k: 'Target digest', v: a.targetDigest, mono: true },
                { k: 'Policy release', v: a.policyReleaseId ?? '—', mono: true },
              ]}
            />
          </CardBody>
        </Card>
        <Card>
          <CardHeader title="Deadline and outcome" />
          <CardBody>
            <KV
              items={[
                { k: 'Deadline', v: `${formatInstant(a.deadlineAt)} (${relative(a.deadlineAt)})` },
                { k: 'Opened', v: formatInstant(a.createdAt) },
                { k: 'Completed', v: a.completedAt ? formatInstant(a.completedAt) : '—' },
                { k: 'Reason', v: a.resolutionReason ?? '—' },
                {
                  k: 'Approval evidence valid until',
                  v: a.evidenceExpiresAt ? formatInstant(a.evidenceExpiresAt) : '—',
                },
              ]}
            />
          </CardBody>
        </Card>
      </div>

      <Card className="mt-4">
        <CardHeader
          title="Requirements"
          description="Each requirement needs its quorum of approvals from distinct members of its eligible groups."
        />
        {a.requirements.length === 0 ? (
          <EmptyState title="No requirements" />
        ) : (
          <ul className="divide-y divide-border">
            {a.requirements.map((r) => {
              const votes = votesFor(decisions, r.requirementId);
              return (
                <li key={r.requirementId} className="px-5 py-4" aria-label={`Requirement ${r.requirementId}`}>
                  <div className="flex flex-wrap items-center gap-2">
                    <h3 className="mono text-sm font-medium">{r.requirementId}</h3>
                    <Badge tone={r.satisfied ? 'ok' : 'info'}>{quorumText(r)}</Badge>
                    {r.satisfied && <Badge tone="ok">Satisfied</Badge>}
                  </div>
                  {r.message && <p className="mt-1 text-sm">{r.message}</p>}
                  <KV
                    className="mt-3"
                    items={[
                      {
                        k: 'Eligible groups',
                        v: (
                          <span className="flex flex-wrap gap-1">
                            {r.eligibleGroups.map((g) => (
                              <Badge key={g}>{g}</Badge>
                            ))}
                          </span>
                        ),
                      },
                      { k: 'Quorum', v: r.quorum },
                      { k: 'Requester may approve', v: r.requesterMayApprove ? 'yes' : 'no' },
                      { k: 'Findings', v: r.findingKeys.length ? r.findingKeys.join(', ') : '—', mono: true },
                      {
                        k: 'Votes',
                        v:
                          votes.length === 0 ? (
                            'none yet'
                          ) : (
                            <ul className="flex flex-col gap-1">
                              {votes.map((v) => (
                                <li key={v.id} className="flex flex-wrap items-center gap-2">
                                  <span>{v.approverId}</span>
                                  <VerdictBadge verdict={v.verdict} />
                                  <span className="text-xs text-muted">{formatInstant(v.decidedAt)}</span>
                                </li>
                              ))}
                            </ul>
                          ),
                      },
                    ]}
                  />
                </li>
              );
            })}
          </ul>
        )}
      </Card>

      <Card className="mt-4">
        <CardHeader title="Recorded actions" description="Every vote recorded on this case." />
        {decisions.length === 0 ? (
          <EmptyState title="No votes recorded" />
        ) : (
          <Table aria-label="Recorded actions">
            <THead>
              <TR>
                <TH>Time</TH>
                <TH>Approver</TH>
                <TH>Vote</TH>
                <TH>Requirement</TH>
                <TH>Comment</TH>
              </TR>
            </THead>
            <TBody>
              {decisions.map((d) => (
                <TR key={d.id}>
                  <TD className="whitespace-nowrap text-xs">{formatInstant(d.decidedAt)}</TD>
                  <TD className="text-xs">{d.approverId}</TD>
                  <TD>
                    <VerdictBadge verdict={d.verdict} />
                  </TD>
                  <TD className="mono text-xs">{d.requirementId}</TD>
                  <TD className="max-w-md text-xs">{d.comment ?? '—'}</TD>
                </TR>
              ))}
            </TBody>
          </Table>
        )}
      </Card>

      {action && (
        <DecisionDialog approval={a} action={action} decidable={decidable} onClose={() => setAction(null)} />
      )}
    </>
  );
}
