import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { renderApp } from '@/test/render';
import { server } from '@/test/server';
import { AUDITOR_TOKEN, resourceExemptions } from '@/test/fixtures';
import { apiError, revisionMismatch } from '@/test/handlers';
import { ResourceExemptionsPage } from './ResourceExemptionsPage';
import { ResourceExemptionDetailPage, formatCondition } from './ResourceExemptionDetailPage';

const ADMIN = '/api/v1/admin';
const target = resourceExemptions[0];
const list = { route: '/resource-exemptions', path: '/resource-exemptions' };
const detail = { route: `/resource-exemptions/${target.id}`, path: '/resource-exemptions/:id' };

describe('ResourceExemptionsPage', () => {
  it('lists exempted resources with incarnation, rules and status', async () => {
    renderApp(<ResourceExemptionsPage />, list);
    const table = await screen.findByRole('table', { name: 'Resource exemptions' });
    const rows = within(table).getAllByRole('row').slice(1);
    expect(rows).toHaveLength(2);
    expect(within(rows[0]).getByRole('link', { name: target.resourceKey })).toHaveAttribute(
      'href',
      `/resource-exemptions/${target.id}`,
    );
    expect(within(rows[0]).getByText('inc-7f3a')).toBeInTheDocument();
    expect(within(rows[0]).getByText('1 active of 2')).toBeInTheDocument();
    expect(within(rows[0]).getByText('ACTIVE')).toBeInTheDocument();
    expect(within(rows[1]).getByText('REVOKED')).toBeInTheDocument();
  });

  it('filters by status and team through the API', async () => {
    const user = userEvent.setup();
    const queries: string[] = [];
    server.use(
      http.get(`${ADMIN}/resource-exemptions`, ({ request }) => {
        const url = new URL(request.url);
        queries.push(url.search);
        const status = url.searchParams.get('status');
        const teamId = url.searchParams.get('teamId');
        return HttpResponse.json(
          resourceExemptions.filter(
            (e) => (!status || e.status === status) && (!teamId || e.teamId === teamId),
          ),
        );
      }),
    );
    renderApp(<ResourceExemptionsPage />, list);
    await screen.findByRole('table', { name: 'Resource exemptions' });
    await user.selectOptions(screen.getByLabelText('Status'), 'REVOKED');
    await waitFor(() =>
      expect(
        within(screen.getByRole('table', { name: 'Resource exemptions' }))
          .getAllByRole('row')
          .slice(1),
      ).toHaveLength(1),
    );
    expect(queries.at(-1)).toBe('?status=REVOKED');
    await user.type(screen.getByLabelText('Team'), 'team-a');
    await user.tab();
    expect(await screen.findByText('No resource exemptions match')).toBeInTheDocument();
    expect(queries.at(-1)).toBe('?teamId=team-a&status=REVOKED');
  });

  it('shows an error state when the API fails', async () => {
    server.use(
      http.get(`${ADMIN}/resource-exemptions`, () =>
        HttpResponse.json(apiError('INTERNAL_ERROR', 'boom'), { status: 500 }),
      ),
    );
    renderApp(<ResourceExemptionsPage />, list);
    expect(await screen.findByRole('alert')).toHaveTextContent('boom');
  });
});

describe('ResourceExemptionDetailPage', () => {
  it('formats a tolerated value or bound on one line', () => {
    expect(formatCondition(96)).toBe('96');
    expect(formatCondition({ name: 'a' })).toBe('{"name":"a"}');
    expect(formatCondition(null)).toBe('—');
  });

  it('shows the resource identity with its incarnation, and each rule', async () => {
    renderApp(<ResourceExemptionDetailPage />, detail);
    expect(await screen.findByRole('heading', { level: 1 })).toHaveTextContent(target.resourceKey);
    expect(screen.getByText('inc-7f3a')).toBeInTheDocument();
    expect(screen.getByText('plan-artifact-12')).toBeInTheDocument();
    const rows = within(screen.getByRole('table', { name: 'Rules' }))
      .getAllByRole('row')
      .slice(1);
    expect(rows).toHaveLength(2);
    expect(
      within(rows[0])
        .getAllByRole('cell')
        .slice(0, 7)
        .map((c) => c.textContent),
    ).toEqual([
      'MAX_PARTITIONS_PER_TOPIC',
      'MAX_PARTITIONS',
      'partitions',
      'MAXIMUM_BOUND',
      '96',
      'ACTIVE',
      '2',
    ]);
    expect(within(rows[1]).getByText('REMEDIATED')).toBeInTheDocument();
  });

  it('revokes with a required reason, sending the revision it read as If-Match', async () => {
    const user = userEvent.setup();
    let call: { method: string; path: string; ifMatch: string | null; body: unknown } | null = null;
    let revoked = false;
    const after = {
      ...target,
      status: 'REVOKED',
      revision: 5,
      revokedAt: '2026-11-01T12:00:00Z',
      revokeReason: 'topic deleted',
    };
    server.use(
      http.post(`${ADMIN}/resource-exemptions/:id/revoke`, async ({ request }) => {
        call = {
          method: request.method,
          path: new URL(request.url).pathname,
          ifMatch: request.headers.get('If-Match'),
          body: await request.json(),
        };
        revoked = true;
        return HttpResponse.json(after);
      }),
      http.get(`${ADMIN}/resource-exemptions/:id`, () => HttpResponse.json(revoked ? after : target)),
    );
    renderApp(<ResourceExemptionDetailPage />, detail);
    await user.click(await screen.findByRole('button', { name: 'Revoke' }));
    const dialog = await screen.findByRole('dialog');
    const confirm = within(dialog).getByRole('button', { name: 'Revoke' });
    expect(confirm).toBeDisabled(); // reason required
    await user.type(within(dialog).getByLabelText(/^Reason/), 'topic deleted');
    await user.click(confirm);
    expect(await screen.findByText('topic deleted')).toBeInTheDocument();
    expect(call).toEqual({
      method: 'POST',
      path: `${ADMIN}/resource-exemptions/${target.id}/revoke`,
      ifMatch: '"4"',
      body: { reason: 'topic deleted' },
    });
    expect(screen.queryByRole('button', { name: 'Revoke' })).not.toBeInTheDocument();
  });

  it('on 412 tells the user the exemption changed, reloads it, and retries with the new revision', async () => {
    const user = userEvent.setup();
    const sent: Array<string | null> = [];
    let reads = 0;
    server.use(
      http.get(`${ADMIN}/resource-exemptions/:id`, () => {
        reads++;
        return HttpResponse.json(reads === 1 ? target : { ...target, revision: 5 });
      }),
      http.post(`${ADMIN}/resource-exemptions/:id/revoke`, ({ request }) => {
        sent.push(request.headers.get('If-Match'));
        return sent.length === 1
          ? HttpResponse.json(revisionMismatch(`Resource exemption ${target.id}`, 4, 5), { status: 412 })
          : HttpResponse.json({ ...target, status: 'REVOKED', revision: 6 });
      }),
    );
    renderApp(<ResourceExemptionDetailPage />, detail);
    await user.click(await screen.findByRole('button', { name: 'Revoke' }));
    const dialog = await screen.findByRole('dialog');
    await user.type(within(dialog).getByLabelText(/^Reason/), 'cleanup');
    await user.click(within(dialog).getByRole('button', { name: 'Revoke' }));
    expect(await within(dialog).findByRole('alert')).toHaveTextContent(
      'This exemption changed since the page read it',
    );
    expect(reads).toBe(2);
    await user.click(within(dialog).getByRole('button', { name: 'Revoke' }));
    await waitFor(() => expect(sent).toEqual(['"4"', '"5"']));
  });

  it('hides revoke from auditors and for exemptions that are not active', async () => {
    const auditor = renderApp(<ResourceExemptionDetailPage />, { ...detail, token: AUDITOR_TOKEN });
    await screen.findByRole('heading', { level: 1 });
    expect(screen.queryByRole('button', { name: 'Revoke' })).not.toBeInTheDocument();
    auditor.unmount();
    renderApp(<ResourceExemptionDetailPage />, { ...detail, route: '/resource-exemptions/rex-2' });
    expect(await screen.findByText('Topic renamed')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Revoke' })).not.toBeInTheDocument();
  });

  it('shows an error state for unknown ids', async () => {
    renderApp(<ResourceExemptionDetailPage />, { ...detail, route: '/resource-exemptions/rex-missing' });
    expect(await screen.findByRole('alert')).toHaveTextContent('Resource exemption rex-missing not found');
  });
});
