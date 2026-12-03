import { useActiveRelease, useReleases } from '@/api/hooks';
import { BUNDLE_NAMES, type ReleaseRecord } from '@/api/types';
import { Badge } from '@/components/ui/badge';
import { Card, CardBody, CardHeader } from '@/components/ui/card';
import { KV } from '@/components/ui/kv';
import { PageHeader } from '@/components/ui/page';
import { Spinner } from '@/components/ui/spinner';
import { EmptyState, ErrorState, InlineAlert } from '@/components/ui/states';
import { Table, TBody, TD, TH, THead, TR } from '@/components/ui/table';
import { formatInstant } from '@/lib/time';
import { shortSha } from '@/lib/utils';

/** Bundle names to show: the six known ones first, then any other the record or OPA mentions. */
export function bundleColumns(...sources: Array<Record<string, unknown> | undefined | null>): string[] {
  const extra = new Set<string>();
  for (const s of sources)
    for (const k of Object.keys(s ?? {})) if (!(BUNDLE_NAMES as readonly string[]).includes(k)) extra.add(k);
  return [...BUNDLE_NAMES, ...[...extra].sort()];
}

export function revisionOf(record: ReleaseRecord, bundle: string): string | undefined {
  return record.bundleManifest?.[bundle]?.revision;
}

export function ReleasesPage() {
  const active = useActiveRelease({ refetchInterval: 30_000 });
  const releases = useReleases();

  return (
    <>
      <PageHeader
        title="Policy releases"
        description="A policy release is the tested set of one revision per bundle. This page shows the release this installation is expected to run, what OPA currently runs, and every release recorded so far. Read-only."
      />

      <Card>
        <CardHeader
          title="Expected and running"
          description="The expected release comes from the release source of this installation; the running revisions are what OPA reports."
        />
        {active.isPending ? (
          <Spinner label="Loading the active release" className="px-5 py-6" />
        ) : active.isError ? (
          <ErrorState error={active.error} onRetry={() => void active.refetch()} />
        ) : (
          <CardBody className="flex flex-col gap-4">
            <InlineAlert tone={active.data.runtime.match ? 'ok' : 'danger'}>
              {active.data.runtime.match
                ? 'OPA runs the expected release: every bundle is at its expected revision.'
                : 'OPA does not run the expected release: at least one bundle is at another revision or not loaded.'}
              {!active.data.runtime.ready && ' The policies report that they are not ready.'}
            </InlineAlert>
            <KV
              items={[
                {
                  k: 'Expected release',
                  v:
                    active.data.release?.id ??
                    active.data.selection?.releaseId ??
                    active.data.runtime.releaseId ??
                    'none defined',
                  mono: true,
                },
                { k: 'Deployment realm', v: active.data.deploymentRealm },
                { k: 'Release source', v: active.data.runtime.source ?? active.data.release?.source ?? '—' },
                {
                  k: 'Selected',
                  v: active.data.selection ? formatInstant(active.data.selection.selectedAt) : '—',
                },
              ]}
            />
            <Table aria-label="Expected and running revisions">
              <THead>
                <TR>
                  <TH>Bundle</TH>
                  <TH>Expected revision</TH>
                  <TH>Running in OPA</TH>
                  <TH>Match</TH>
                </TR>
              </THead>
              <TBody>
                {bundleColumns(active.data.runtime.bundles).map((name) => {
                  const b = active.data.runtime.bundles[name];
                  return (
                    <TR key={name}>
                      <TD className="mono text-xs">{name}</TD>
                      <TD className="mono text-xs">{b?.expected ?? '—'}</TD>
                      <TD className="mono text-xs">{b?.loaded ?? 'not loaded'}</TD>
                      <TD>
                        <Badge tone={b?.match ? 'ok' : 'danger'}>{b?.match ? 'match' : 'mismatch'}</Badge>
                      </TD>
                    </TR>
                  );
                })}
              </TBody>
            </Table>
          </CardBody>
        )}
      </Card>

      <Card className="mt-4">
        <CardHeader
          title="Recorded releases"
          description="Newest first. A record never changes once written."
        />
        {releases.isPending ? (
          <Spinner label="Loading releases" className="px-5 py-6" />
        ) : releases.isError ? (
          <ErrorState error={releases.error} onRetry={() => void releases.refetch()} />
        ) : releases.data.length === 0 ? (
          <EmptyState title="No release recorded yet" />
        ) : (
          <Table aria-label="Recorded releases">
            <THead>
              <TR>
                <TH>Release</TH>
                {bundleColumns(...releases.data.map((r) => r.bundleManifest)).map((name) => (
                  <TH key={name}>{name}</TH>
                ))}
                <TH>Source</TH>
                <TH>Recorded</TH>
              </TR>
            </THead>
            <TBody>
              {releases.data.map((r) => (
                <TR key={r.id}>
                  <TD>
                    <div className="mono text-xs font-medium">{r.id}</div>
                    <div className="mono text-xs text-muted" title={r.manifestDigest}>
                      {shortSha(r.manifestDigest)}
                    </div>
                    {active.data?.selection?.releaseId === r.id && (
                      <Badge tone="ok" className="mt-1">
                        expected
                      </Badge>
                    )}
                  </TD>
                  {bundleColumns(...releases.data.map((x) => x.bundleManifest)).map((name) => (
                    <TD key={name} className="mono text-xs">
                      {revisionOf(r, name) ?? '—'}
                    </TD>
                  ))}
                  <TD className="text-xs">
                    <div>{r.source}</div>
                    {r.sourceCommit && <div className="mono text-muted">{shortSha(r.sourceCommit)}</div>}
                  </TD>
                  <TD className="whitespace-nowrap text-xs">{formatInstant(r.createdAt)}</TD>
                </TR>
              ))}
            </TBody>
          </Table>
        )}
      </Card>
    </>
  );
}
