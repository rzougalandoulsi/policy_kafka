import { Link, useSearchParams } from 'react-router-dom';
import { useResourceExemptions } from '@/api/hooks';
import type { ResourceExemption } from '@/api/types';
import { Badge, type BadgeTone } from '@/components/ui/badge';
import { Card } from '@/components/ui/card';
import { Field, Input, Select } from '@/components/ui/form';
import { PageHeader } from '@/components/ui/page';
import { Spinner } from '@/components/ui/spinner';
import { EmptyState, ErrorState } from '@/components/ui/states';
import { Table, TBody, TD, TH, THead, TR } from '@/components/ui/table';
import { formatInstant } from '@/lib/time';
import { withParams } from '@/pages/shadow/ShadowFindingsPage';

export const EXEMPTION_STATUSES = ['ACTIVE', 'RETIRED', 'REVOKED'] as const;

export function exemptionTone(status: string): BadgeTone {
  switch (status) {
    case 'ACTIVE':
      return 'ok';
    case 'REVOKED':
      return 'danger';
    case 'REMEDIATED':
      return 'info';
    default:
      return 'neutral';
  }
}

export function activeRules(e: ResourceExemption): number {
  return e.rules.filter((r) => r.status === 'ACTIVE').length;
}

export function ResourceExemptionsPage() {
  const [sp, setSp] = useSearchParams();
  const teamId = sp.get('teamId') ?? '';
  const status = sp.get('status') ?? '';
  const query = useResourceExemptions({ teamId: teamId || undefined, status: status || undefined });
  const apply = (patch: Record<string, string>) =>
    setSp((prev) => withParams(prev, patch), { replace: true });

  return (
    <>
      <PageHeader
        title="Resource exemptions"
        description="Existing resources whose non-compliance was accepted: one exemption per resource, with a rule for each exempted violation. An exemption preserves or improves what exists; it never permits a new resource or a worse value. Exemptions are inspected and revoked here, not created."
      />

      <Card className="mb-5">
        <div className="grid grid-cols-1 gap-3 p-4 sm:grid-cols-3">
          <Field id="f-team" label="Team">
            <Input
              id="f-team"
              defaultValue={teamId}
              onBlur={(e) => apply({ teamId: e.target.value.trim() })}
              placeholder="team-a"
            />
          </Field>
          <Field id="f-status" label="Status">
            <Select id="f-status" value={status} onChange={(e) => apply({ status: e.target.value })}>
              <option value="">All</option>
              {EXEMPTION_STATUSES.map((s) => (
                <option key={s} value={s}>
                  {s}
                </option>
              ))}
            </Select>
          </Field>
        </div>
      </Card>

      <Card>
        {query.isPending ? (
          <Spinner label="Loading resource exemptions" className="px-5 py-8" />
        ) : query.isError ? (
          <ErrorState error={query.error} onRetry={() => void query.refetch()} />
        ) : query.data.length === 0 ? (
          <EmptyState title="No resource exemptions match" description="Adjust the filters." />
        ) : (
          <Table aria-label="Resource exemptions">
            <THead>
              <TR>
                <TH>Resource</TH>
                <TH>Team</TH>
                <TH>Incarnation</TH>
                <TH>Rules</TH>
                <TH>Status</TH>
                <TH>Created</TH>
              </TR>
            </THead>
            <TBody>
              {query.data.map((e) => (
                <TR key={e.id}>
                  <TD>
                    <div className="text-xs text-muted">{e.resourceType}</div>
                    <Link
                      to={`/resource-exemptions/${encodeURIComponent(e.id)}`}
                      className="mono text-xs font-medium text-primary hover:underline"
                    >
                      {e.resourceKey}
                    </Link>
                  </TD>
                  <TD>
                    <Link
                      to={`/teams/${encodeURIComponent(e.teamId)}`}
                      className="text-primary hover:underline"
                    >
                      {e.teamId}
                    </Link>
                  </TD>
                  <TD className="mono text-xs">{e.incarnationId}</TD>
                  <TD className="text-xs">
                    <div>
                      {activeRules(e)} active of {e.rules.length}
                    </div>
                    <div className="mono text-muted">
                      {[...new Set(e.rules.map((r) => r.policyId))].join(', ')}
                    </div>
                  </TD>
                  <TD>
                    <Badge tone={exemptionTone(e.status)}>{e.status}</Badge>
                  </TD>
                  <TD className="whitespace-nowrap text-xs">{formatInstant(e.createdAt)}</TD>
                </TR>
              ))}
            </TBody>
          </Table>
        )}
      </Card>
    </>
  );
}
