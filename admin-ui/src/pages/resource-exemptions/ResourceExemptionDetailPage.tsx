import { useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import { toast } from 'sonner';
import { codedMessage, isRevisionMismatch } from '@/api/client';
import { useResourceExemption, useRevokeResourceExemption } from '@/api/hooks';
import { AdminOnly } from '@/auth/guards';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Card, CardBody, CardHeader } from '@/components/ui/card';
import { ConfirmDialog } from '@/components/ui/confirm-dialog';
import { Field, Textarea } from '@/components/ui/form';
import { KV } from '@/components/ui/kv';
import { PageHeader } from '@/components/ui/page';
import { Spinner } from '@/components/ui/spinner';
import { EmptyState, ErrorState } from '@/components/ui/states';
import { Table, TBody, TD, TH, THead, TR } from '@/components/ui/table';
import { formatInstant } from '@/lib/time';
import { exemptionTone } from './ResourceExemptionsPage';

/** The tolerated value or bound as one line: scalars as they are, anything else as JSON. */
export function formatCondition(value: unknown): string {
  if (value === null || value === undefined) return '—';
  return typeof value === 'object' ? JSON.stringify(value) : String(value);
}

export function ResourceExemptionDetailPage() {
  const { id = '' } = useParams();
  const query = useResourceExemption(id, { enabled: !!id });
  const revoke = useRevokeResourceExemption();
  const [revokeOpen, setRevokeOpen] = useState(false);
  const [reason, setReason] = useState('');

  if (query.isPending) return <Spinner label="Loading resource exemption" full />;
  if (query.isError)
    return (
      <ErrorState
        error={query.error}
        onRetry={() => void query.refetch()}
        title="Resource exemption not found"
      />
    );

  const e = query.data;

  return (
    <>
      <PageHeader
        title={
          <span className="flex flex-wrap items-center gap-2">
            <span className="mono">{e.resourceKey}</span>
            <Badge tone={exemptionTone(e.status)}>{e.status}</Badge>
          </span>
        }
        description={
          <>
            <Link to="/resource-exemptions" className="text-primary hover:underline">
              Resource exemptions
            </Link>{' '}
            / <span className="mono text-xs">{e.id}</span>
          </>
        }
        actions={
          e.status === 'ACTIVE' && (
            <AdminOnly>
              <Button variant="danger" onClick={() => setRevokeOpen(true)}>
                Revoke
              </Button>
            </AdminOnly>
          )
        }
      />

      <div className="grid grid-cols-1 gap-4 lg:grid-cols-2">
        <Card>
          <CardHeader title="Resource" description="The one resource lifetime this exemption applies to." />
          <CardBody>
            <KV
              items={[
                {
                  k: 'Team',
                  v: (
                    <Link
                      to={`/teams/${encodeURIComponent(e.teamId)}`}
                      className="text-primary hover:underline"
                    >
                      {e.teamId}
                    </Link>
                  ),
                },
                { k: 'Resource type', v: e.resourceType },
                { k: 'Resource key', v: e.resourceKey, mono: true },
                { k: 'Incarnation', v: e.incarnationId, mono: true },
                { k: 'Original repository', v: e.originalRepositoryId ?? '—' },
                { k: 'Evidence', v: e.evidenceReference ?? '—', mono: true },
              ]}
            />
          </CardBody>
        </Card>
        <Card>
          <CardHeader title="Lifecycle" />
          <CardBody>
            <KV
              items={[
                { k: 'Status', v: e.status },
                { k: 'Revision', v: e.revision },
                { k: 'Created at', v: formatInstant(e.createdAt) },
                { k: 'Retired at', v: e.retiredAt ? formatInstant(e.retiredAt) : '—' },
                { k: 'Revoked at', v: e.revokedAt ? formatInstant(e.revokedAt) : '—' },
                { k: 'Revoke reason', v: e.revokeReason ?? '—' },
              ]}
            />
          </CardBody>
        </Card>
      </div>

      <Card className="mt-4">
        <CardHeader title="Rules" description="One rule per exempted violation of the resource." />
        {e.rules.length === 0 ? (
          <EmptyState title="No rules" />
        ) : (
          <Table aria-label="Rules">
            <THead>
              <TR>
                <TH>Policy</TH>
                <TH>Constraint</TH>
                <TH>Property</TH>
                <TH>Comparison</TH>
                <TH>Tolerated value or bound</TH>
                <TH>Status</TH>
                <TH>Revision</TH>
                <TH>Valid</TH>
              </TR>
            </THead>
            <TBody>
              {e.rules.map((r) => (
                <TR key={r.id}>
                  <TD className="mono text-xs">{r.policyId}</TD>
                  <TD className="mono text-xs">{r.constraintKey}</TD>
                  <TD className="mono text-xs">{r.propertyPath ?? '—'}</TD>
                  <TD className="text-xs">{r.comparisonStrategy}</TD>
                  <TD className="mono text-xs">{formatCondition(r.toleratedCondition)}</TD>
                  <TD>
                    <Badge tone={exemptionTone(r.status)}>{r.status}</Badge>
                  </TD>
                  <TD>{r.revision}</TD>
                  <TD className="text-xs">
                    <div className="whitespace-nowrap">from {formatInstant(r.validFrom)}</div>
                    <div className="whitespace-nowrap text-muted">
                      {r.expiresAt ? `until ${formatInstant(r.expiresAt)}` : 'no expiry'}
                    </div>
                  </TD>
                </TR>
              ))}
            </TBody>
          </Table>
        )}
      </Card>

      <ConfirmDialog
        open={revokeOpen}
        onOpenChange={(o) => {
          setRevokeOpen(o);
          if (!o) setReason('');
        }}
        title="Revoke this resource exemption?"
        description="The exemption and its active rules stop applying: later evaluations report the violations of this resource again. This cannot be undone."
        confirmLabel="Revoke"
        tone="danger"
        disabled={!reason.trim()}
        onConfirm={async () => {
          try {
            await revoke.mutateAsync({ id: e.id, revision: e.revision, reason: reason.trim() });
            toast.success('Resource exemption revoked');
          } catch (err) {
            if (isRevisionMismatch(err)) {
              await query.refetch();
              throw new Error(
                'This exemption changed since the page read it. The current version is now shown: check it and revoke again.',
              );
            }
            throw new Error(codedMessage(err));
          }
        }}
      >
        <Field id="revoke-reason" label="Reason" required hint="Recorded in the audit trail.">
          <Textarea
            id="revoke-reason"
            value={reason}
            onChange={(ev) => setReason(ev.target.value)}
            rows={3}
          />
        </Field>
      </ConfirmDialog>
    </>
  );
}
