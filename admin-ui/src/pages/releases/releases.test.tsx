import { screen, within } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { renderApp } from '@/test/render';
import { server } from '@/test/server';
import { RELEASE_ID, activeRelease, diagnostics, releaseRecords } from '@/test/fixtures';
import { apiError } from '@/test/handlers';
import { ReleasesPage, bundleColumns, revisionOf } from './ReleasesPage';

const ADMIN = '/api/v1/admin';
const opts = { route: '/releases', path: '/releases' };

describe('ReleasesPage', () => {
  it('orders bundle columns: the six known bundles, then any other', () => {
    expect(bundleColumns({ zeta: {}, core: {} })).toEqual([
      'core',
      'manifests',
      'naming',
      'quotas',
      'resources',
      'changes',
      'zeta',
    ]);
    expect(revisionOf(releaseRecords[0], 'naming')).toBe('naming-v2');
    expect(revisionOf(releaseRecords[0], 'unknown')).toBeUndefined();
  });

  it('shows the expected release, what OPA runs, that they match, and the recorded releases', async () => {
    renderApp(<ReleasesPage />, opts);
    expect(await screen.findByText(/OPA runs the expected release/)).toBeInTheDocument();
    const running = screen.getByRole('table', { name: 'Expected and running revisions' });
    const rows = within(running).getAllByRole('row').slice(1);
    expect(rows).toHaveLength(6);
    expect(
      within(rows[0])
        .getAllByRole('cell')
        .map((c) => c.textContent),
    ).toEqual(['core', 'core-v2', 'core-v2', 'match']);
    expect(screen.getByText('database (ACTIVE bundle versions)')).toBeInTheDocument();

    const recorded = await screen.findByRole('table', { name: 'Recorded releases' });
    expect(
      within(recorded)
        .getAllByRole('columnheader')
        .map((c) => c.textContent),
    ).toEqual([
      'Release',
      'core',
      'manifests',
      'naming',
      'quotas',
      'resources',
      'changes',
      'Source',
      'Recorded',
    ]);
    const records = within(recorded).getAllByRole('row').slice(1);
    expect(records).toHaveLength(2);
    expect(within(records[0]).getByText(RELEASE_ID)).toBeInTheDocument();
    expect(within(records[0]).getByText('expected')).toBeInTheDocument();
    expect(
      within(records[1])
        .getAllByRole('cell')
        .slice(1, 7)
        .map((c) => c.textContent),
    ).toEqual(['core-v1', 'manifests-v1', 'naming-v1', 'quotas-v1', 'resources-v1', 'changes-v1']);
    expect(within(records[1]).queryByText('expected')).not.toBeInTheDocument();
    expect(screen.queryByRole('button')).not.toBeInTheDocument(); // read-only
  });

  it('says which bundle differs when OPA does not run the expected release', async () => {
    server.use(
      http.get(`${ADMIN}/policy-releases/active`, () =>
        HttpResponse.json({
          ...activeRelease,
          runtime: {
            ...diagnostics,
            match: false,
            bundles: {
              ...diagnostics.bundles,
              naming: { expected: 'naming-v2', loaded: null, match: false },
            },
          },
        }),
      ),
    );
    renderApp(<ReleasesPage />, opts);
    expect(await screen.findByRole('alert')).toHaveTextContent('OPA does not run the expected release');
    const naming = within(screen.getByRole('table', { name: 'Expected and running revisions' }))
      .getAllByRole('row')
      .find((r) => within(r).queryByText('naming'))!;
    expect(
      within(naming)
        .getAllByRole('cell')
        .map((c) => c.textContent),
    ).toEqual(['naming', 'naming-v2', 'not loaded', 'mismatch']);
  });

  it('shows empty and error states', async () => {
    server.use(
      http.get(`${ADMIN}/policy-releases`, () => HttpResponse.json([])),
      http.get(`${ADMIN}/policy-releases/active`, () =>
        HttpResponse.json(apiError('POLICY_ENGINE_UNAVAILABLE', 'OPA down'), { status: 503 }),
      ),
    );
    renderApp(<ReleasesPage />, opts);
    expect(await screen.findByText('No release recorded yet')).toBeInTheDocument();
    expect(await screen.findByRole('alert')).toHaveTextContent('OPA down');
  });
});
