import { Link, useSearchParams } from 'react-router-dom';
import { useApprovals } from '@/api/hooks';
import { APPROVAL_STATUSES, type ApprovalStatus } from '@/api/types';
import { StatusBadge } from '@/components/ui/badge';
import { Card } from '@/components/ui/card';
import { Field, Input, Select } from '@/components/ui/form';
import { PageHeader } from '@/components/ui/page';
import { RequestLink } from '@/components/ui/request-link';
import { Spinner } from '@/components/ui/spinner';
import { EmptyState, ErrorState } from '@/components/ui/states';
import { Table, TBody, TD, TH, THead, TR } from '@/components/ui/table';
import { formatInstant, relative } from '@/lib/time';
import { shortId } from '@/lib/utils';
import { withParams } from '@/pages/shadow/ShadowFindingsPage';
import { quorumText } from './votes';

const ALL = 'all';

export function ApprovalsPage() {
  const [sp, setSp] = useSearchParams();
  // Pending is the inbox; `?status=all` lifts the filter.
  const statusParam = sp.get('status') ?? 'PENDING';
  const status = (APPROVAL_STATUSES as readonly string[]).includes(statusParam)
    ? (statusParam as ApprovalStatus)
    : undefined;
  const teamId = sp.get('teamId') ?? '';
  const query = useApprovals({ status, teamId: teamId || undefined, limit: 200 });
  const apply = (patch: Record<string, string>) =>
    setSp((prev) => withParams(prev, patch), { replace: true });

  return (
    <>
      <PageHeader
        title="Approvals"
        description="Approval cases opened by the policies for a manifest or a plan. Each case lists its requirements; a requirement is satisfied once enough members of its eligible groups approved."
      />

      <Card className="mb-5">
        <div className="grid grid-cols-1 gap-3 p-4 sm:grid-cols-3">
          <Field id="f-status" label="Status">
            <Select
              id="f-status"
              value={status ?? ALL}
              onChange={(e) => apply({ status: e.target.value === 'PENDING' ? '' : e.target.value })}
            >
              <option value={ALL}>All</option>
              {APPROVAL_STATUSES.map((s) => (
                <option key={s} value={s}>
                  {s}
                </option>
              ))}
            </Select>
          </Field>
          <Field id="f-team" label="Team">
            <Input
              id="f-team"
              defaultValue={teamId}
              onBlur={(e) => apply({ teamId: e.target.value.trim() })}
              placeholder="team-a"
            />
          </Field>
        </div>
      </Card>

      <Card>
        {query.isPending ? (
          <Spinner label="Loading approvals" className="px-5 py-8" />
        ) : query.isError ? (
          <ErrorState error={query.error} onRetry={() => void query.refetch()} />
        ) : query.data.length === 0 ? (
          <EmptyState
            title={status === 'PENDING' ? 'No pending approvals' : 'No approvals match'}
            description={
              status === 'PENDING'
                ? 'Nothing is waiting for a decision. Choose another status to see resolved cases.'
                : 'Adjust the filters.'
            }
          />
        ) : (
          <Table aria-label="Approval cases">
            <THead>
              <TR>
                <TH>Approval</TH>
                <TH>Request</TH>
                <TH>Stage</TH>
                <TH>Requirements</TH>
                <TH>Requester</TH>
                <TH>Status</TH>
                <TH>Deadline</TH>
                <TH>Opened</TH>
              </TR>
            </THead>
            <TBody>
              {query.data.map((a) => (
                <TR key={a.id}>
                  <TD>
                    <Link
                      to={`/approvals/${encodeURIComponent(a.id)}`}
                      title={a.id}
                      className="mono text-xs font-medium text-primary hover:underline"
                    >
                      {shortId(a.id)}
                    </Link>
                  </TD>
                  <TD>
                    <RequestLink id={a.requestId} short />
                  </TD>
                  <TD className="text-xs">
                    {a.stage}
                    {a.roundNumber > 1 ? ` · round ${a.roundNumber}` : ''}
                  </TD>
                  <TD className="max-w-md text-xs">
                    {a.requirements.length === 0 ? (
                      '—'
                    ) : (
                      <ul className="flex flex-col gap-1">
                        {a.requirements.map((r) => (
                          <li key={r.requirementId}>
                            <span className="mono">{r.requirementId}</span>
                            <span className={r.satisfied ? 'text-ok' : 'text-muted'}>
                              {' · '}
                              {quorumText(r)}
                              {r.satisfied ? ' (satisfied)' : ''}
                            </span>
                          </li>
                        ))}
                      </ul>
                    )}
                  </TD>
                  <TD className="text-xs">{a.requesterId}</TD>
                  <TD>
                    <StatusBadge status={a.status} />
                  </TD>
                  <TD>
                    <div className="whitespace-nowrap text-sm">{formatInstant(a.deadlineAt)}</div>
                    <div className="text-xs text-muted">{relative(a.deadlineAt)}</div>
                  </TD>
                  <TD className="whitespace-nowrap text-xs">{formatInstant(a.createdAt)}</TD>
                </TR>
              ))}
            </TBody>
          </Table>
        )}
      </Card>
    </>
  );
}
