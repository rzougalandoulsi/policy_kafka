import { useState } from 'react';
import { useNavigate, useSearchParams } from 'react-router-dom';
import { useRequestList } from '@/api/hooks';
import { REQUEST_STATUSES, type RequestStatus } from '@/api/types';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Card } from '@/components/ui/card';
import { Field, Input, Select } from '@/components/ui/form';
import { PageHeader } from '@/components/ui/page';
import { RequestLink } from '@/components/ui/request-link';
import { Spinner } from '@/components/ui/spinner';
import { EmptyState, ErrorState } from '@/components/ui/states';
import { Table, TBody, TD, TH, THead, TR } from '@/components/ui/table';
import { formatInstant, relative } from '@/lib/time';
import { withParams } from '@/pages/shadow/ShadowFindingsPage';
import { requestStatusTone } from './RequestDetailPage';

const OPEN = 'open';
const ENDED = 'ended';
const ALL = 'all';

/** Requests newest first, filtered through the API, with a shortcut to open one by its id. */
export function RequestLookupPage() {
  const navigate = useNavigate();
  const [sp, setSp] = useSearchParams();
  const [id, setId] = useState('');
  // `state` is open, ended, all or one status; open requests are the default view.
  const state = sp.get('state') ?? OPEN;
  const status = (REQUEST_STATUSES as readonly string[]).includes(state)
    ? (state as RequestStatus)
    : undefined;
  const teamId = sp.get('teamId') ?? '';
  const environment = sp.get('environment') ?? '';
  const repositoryId = sp.get('repositoryId') ?? '';
  const query = useRequestList({
    status,
    open: status ? undefined : state === OPEN ? true : state === ENDED ? false : undefined,
    teamId: teamId || undefined,
    environment: environment || undefined,
    repositoryId: repositoryId || undefined,
    limit: 50,
  });
  const apply = (patch: Record<string, string>) =>
    setSp((prev) => withParams(prev, patch), { replace: true });
  const rows = query.data?.pages.flatMap((p) => p.requests) ?? [];

  return (
    <>
      <PageHeader
        title="Requests"
        description="Manifest submissions and team registrations, newest first. Open one to see its status, plans, findings and decisions."
      />

      <Card className="mb-5">
        <div className="grid grid-cols-1 gap-3 p-4 sm:grid-cols-2 lg:grid-cols-4">
          <Field id="f-state" label="Status">
            <Select
              id="f-state"
              value={state}
              onChange={(e) => apply({ state: e.target.value === OPEN ? '' : e.target.value })}
            >
              <option value={OPEN}>Open (not ended)</option>
              <option value={ENDED}>Ended</option>
              <option value={ALL}>All</option>
              {REQUEST_STATUSES.map((s) => (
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
          <Field id="f-env" label="Environment">
            <Input
              id="f-env"
              defaultValue={environment}
              onBlur={(e) => apply({ environment: e.target.value.trim() })}
              placeholder="production"
            />
          </Field>
          <Field id="f-repo" label="Repository">
            <Input
              id="f-repo"
              defaultValue={repositoryId}
              onBlur={(e) => apply({ repositoryId: e.target.value.trim() })}
              placeholder="repo-1"
            />
          </Field>
        </div>
        <form
          className="flex flex-wrap items-end gap-3 border-t border-border p-4"
          onSubmit={(e) => {
            e.preventDefault();
            const v = id.trim();
            if (v) navigate(`/requests/${encodeURIComponent(v)}`);
          }}
        >
          <div className="min-w-64 flex-1">
            <Field id="request-id" label="Request id">
              <Input
                id="request-id"
                value={id}
                onChange={(e) => setId(e.target.value)}
                placeholder="req-…"
                className="mono"
                spellCheck={false}
              />
            </Field>
          </div>
          <Button type="submit" variant="secondary" disabled={!id.trim()}>
            Open request
          </Button>
        </form>
      </Card>

      <Card>
        {query.isPending ? (
          <Spinner label="Loading requests" className="px-5 py-8" />
        ) : query.isError ? (
          <ErrorState error={query.error} onRetry={() => void query.refetch()} />
        ) : rows.length === 0 ? (
          <EmptyState
            title={state === OPEN ? 'No open requests' : 'No requests match'}
            description={
              state === OPEN
                ? 'Nothing is in progress. Choose another status to see ended requests.'
                : 'Adjust the filters.'
            }
          />
        ) : (
          <>
            <Table aria-label="Requests">
              <THead>
                <TR>
                  <TH>Request</TH>
                  <TH>Status</TH>
                  <TH>Team</TH>
                  <TH>Repository</TH>
                  <TH>Environment</TH>
                  <TH>Submitted by</TH>
                  <TH>Created</TH>
                </TR>
              </THead>
              <TBody>
                {rows.map((r) => (
                  <TR key={r.requestId}>
                    <TD>
                      <RequestLink id={r.requestId} short />
                      {r.kind === 'TEAM_REGISTRATION' ? (
                        <div className="text-xs text-muted">team registration</div>
                      ) : null}
                      {r.mode === 'DRY_RUN' ? <div className="text-xs text-muted">dry run</div> : null}
                    </TD>
                    <TD>
                      <Badge tone={requestStatusTone(r.status)}>{r.status}</Badge>
                      {r.statusReasonCode ? (
                        <div className="mono mt-1 text-xs text-muted">{r.statusReasonCode}</div>
                      ) : null}
                    </TD>
                    <TD className="text-xs">{r.teamId}</TD>
                    <TD className="text-xs">{r.repositoryId || '—'}</TD>
                    <TD className="text-xs">{r.environment || '—'}</TD>
                    <TD className="text-xs">{r.submittedBy}</TD>
                    <TD>
                      <div className="whitespace-nowrap text-sm">{formatInstant(r.createdAt)}</div>
                      <div className="text-xs text-muted">{relative(r.createdAt)}</div>
                    </TD>
                  </TR>
                ))}
              </TBody>
            </Table>
            {query.hasNextPage ? (
              <div className="border-t border-border p-3 text-center">
                <Button
                  variant="secondary"
                  onClick={() => void query.fetchNextPage()}
                  disabled={query.isFetchingNextPage}
                >
                  {query.isFetchingNextPage ? 'Loading…' : 'Load older requests'}
                </Button>
              </div>
            ) : null}
          </>
        )}
      </Card>
    </>
  );
}
