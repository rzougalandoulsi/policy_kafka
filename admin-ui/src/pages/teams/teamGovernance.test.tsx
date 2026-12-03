import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { renderApp } from '@/test/render';
import { server } from '@/test/server';
import { AUDITOR_TOKEN, teamGovernance } from '@/test/fixtures';
import { apiError, revisionMismatch } from '@/test/handlers';
import { TeamGovernanceSection } from './TeamGovernanceSection';

const ADMIN = '/api/v1/admin';

interface Call {
  method: string;
  path: string;
  search: string;
  ifMatch: string | null;
  body: unknown;
}

/** Records one mutating call and answers with `response`. */
function capture(method: 'patch' | 'post' | 'put' | 'delete', path: string, response: () => Response) {
  const calls: Call[] = [];
  server.use(
    http[method](`${ADMIN}${path}`, async ({ request }) => {
      const url = new URL(request.url);
      const text = await request.text();
      calls.push({
        method: request.method,
        path: url.pathname,
        search: url.search,
        ifMatch: request.headers.get('If-Match'),
        body: text ? JSON.parse(text) : null,
      });
      return response();
    }),
  );
  return calls;
}

const render = (teamId = 'team-a', token?: string) =>
  renderApp(<TeamGovernanceSection teamId={teamId} />, { token });
const ready = () => screen.findByRole('table', { name: 'Authorized prefixes' });

describe('TeamGovernanceSection', () => {
  it('shows status and revision, the authorized prefixes, and each quota with its definition, override and effective limit', async () => {
    render();
    const prefixes = await ready();
    expect(screen.getByText('revision 7')).toBeInTheDocument();
    expect(screen.getByText('ACTIVE')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: /^req-reg/ })).toHaveAttribute('href', '/requests/req-reg-0001');
    expect(within(prefixes).getAllByRole('row').slice(1)).toHaveLength(2);
    expect(within(prefixes).getByText('orders.')).toBeInTheDocument();

    const quotas = await screen.findByRole('table', { name: 'Quotas' });
    const row = (metric: string, scope: string) =>
      within(quotas)
        .getAllByRole('row')
        .map((r) =>
          within(r)
            .queryAllByRole('cell')
            .map((c) => c.textContent),
        )
        .find((c) => c[0] === metric && c[1] === scope)!;
    expect(row('TOPICS', 'each environment').slice(2, 5)).toEqual(['20', '—', '20global definition']);
    expect(row('TOPIC_PARTITIONS', 'production').slice(2, 5)).toEqual([
      '—',
      '200no expiry',
      '200team override',
    ]);
    expect(row('CONNECTORS', 'each environment').slice(2, 5)).toEqual(['5not enforced', '—', 'no limit']);
  });

  it('changes the status with PATCH and the revision it read in If-Match', async () => {
    const user = userEvent.setup();
    const calls = capture('patch', '/teams/:teamId/governance', () =>
      HttpResponse.json({ ...teamGovernance, status: 'SUSPENDED', revision: 8 }),
    );
    render();
    await ready();
    await user.click(screen.getByRole('button', { name: 'Change status' }));
    const dialog = await screen.findByRole('dialog');
    expect(within(dialog).getByRole('button', { name: 'Change status' })).toBeDisabled(); // nothing changed yet
    expect(within(dialog).queryByRole('option', { name: 'PENDING_REGISTRATION' })).not.toBeInTheDocument();
    await user.selectOptions(within(dialog).getByLabelText('Status'), 'SUSPENDED');
    await user.type(within(dialog).getByLabelText('Reason'), 'incident 42');
    await user.click(within(dialog).getByRole('button', { name: 'Change status' }));
    await waitFor(() => expect(calls).toHaveLength(1));
    expect(calls[0]).toEqual({
      method: 'PATCH',
      path: `${ADMIN}/teams/team-a/governance`,
      search: '',
      ifMatch: '"7"',
      body: { status: 'SUSPENDED', reason: 'incident 42' },
    });
  });

  it('adds and removes an authorized prefix with If-Match', async () => {
    const user = userEvent.setup();
    const added = capture('post', '/teams/:teamId/prefixes', () =>
      HttpResponse.json(
        { prefix: teamGovernance.prefixes[0], revision: 8, overlapsWithOtherTeams: [] },
        { status: 201 },
      ),
    );
    const removed = capture('delete', '/teams/:teamId/prefixes/:prefixId', () =>
      HttpResponse.json({ prefix: teamGovernance.prefixes[1], revision: 8, overlapsWithOtherTeams: [] }),
    );
    render();
    await ready();
    await user.click(screen.getByRole('button', { name: 'Add prefix' }));
    let dialog = await screen.findByRole('dialog');
    expect(within(dialog).getByRole('button', { name: 'Add prefix' })).toBeDisabled();
    await user.type(within(dialog).getByLabelText(/^Prefix/), 'billing.');
    await user.selectOptions(within(dialog).getByLabelText('Resource type'), 'TOPIC');
    await user.click(within(dialog).getByRole('button', { name: 'Add prefix' }));
    await waitFor(() => expect(added).toHaveLength(1));
    expect(added[0]).toMatchObject({
      method: 'POST',
      path: `${ADMIN}/teams/team-a/prefixes`,
      ifMatch: '"7"',
      body: { prefix: 'billing.', resourceType: 'TOPIC' },
    });
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    await user.click(await screen.findByRole('button', { name: 'Remove prefix orders.' }));
    dialog = await screen.findByRole('dialog');
    await user.type(within(dialog).getByLabelText('Reason'), 'moved');
    await user.click(within(dialog).getByRole('button', { name: 'Remove prefix' }));
    await waitFor(() => expect(removed).toHaveLength(1));
    expect(removed[0]).toMatchObject({
      method: 'DELETE',
      path: `${ADMIN}/teams/team-a/prefixes/pfx-2`,
      search: '?reason=moved',
      ifMatch: '"7"',
    });
  });

  it('sets and removes a quota override per metric and scope with If-Match', async () => {
    const user = userEvent.setup();
    const set = capture('put', '/teams/:teamId/quotas/:metric', () =>
      HttpResponse.json({ override: teamGovernance.quotaOverrides[0], revision: 8 }),
    );
    const removed = capture(
      'delete',
      '/teams/:teamId/quotas/:metric',
      () => new HttpResponse(null, { status: 204 }),
    );
    render();
    await ready();
    await screen.findByRole('table', { name: 'Quotas' });
    await user.click(screen.getByRole('button', { name: 'Set override' }));
    let dialog = await screen.findByRole('dialog');
    const confirm = within(dialog).getByRole('button', { name: 'Set override' });
    expect(confirm).toBeDisabled();
    await user.selectOptions(within(dialog).getByLabelText('Metric'), 'TOPICS');
    await user.type(within(dialog).getByLabelText(/^Limit/), '30');
    await user.selectOptions(within(dialog).getByLabelText('Applies to'), 'one');
    await user.type(within(dialog).getByLabelText(/^Environment/), 'production');
    expect(confirm).toBeDisabled(); // reason is required for an override
    await user.type(within(dialog).getByLabelText(/^Reason/), 'migration');
    await user.click(confirm);
    await waitFor(() => expect(set).toHaveLength(1));
    expect(set[0]).toEqual({
      method: 'PUT',
      path: `${ADMIN}/teams/team-a/quotas/TOPICS`,
      search: '',
      ifMatch: '"7"',
      body: { scopeKey: 'ENV:production', limit: 30, reason: 'migration' },
    });
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    await user.click(
      await screen.findByRole('button', { name: 'Remove override for TOPIC_PARTITIONS in production' }),
    );
    dialog = await screen.findByRole('dialog');
    await user.click(within(dialog).getByRole('button', { name: 'Remove override' }));
    await waitFor(() => expect(removed).toHaveLength(1));
    expect(removed[0]).toMatchObject({
      method: 'DELETE',
      path: `${ADMIN}/teams/team-a/quotas/TOPIC_PARTITIONS`,
      search: '?scopeKey=ENV%3Aproduction',
      ifMatch: '"7"',
    });
  });

  it('on 412 says the configuration changed, reloads it, and repeats the change against the new revision', async () => {
    const user = userEvent.setup();
    let reads = 0;
    server.use(
      http.get(`${ADMIN}/teams/:teamId/governance`, () => {
        reads++;
        return HttpResponse.json(reads === 1 ? teamGovernance : { ...teamGovernance, revision: 8 });
      }),
    );
    const calls: Call[] = [];
    server.use(
      http.patch(`${ADMIN}/teams/:teamId/governance`, ({ request }) => {
        calls.push({
          method: 'PATCH',
          path: '',
          search: '',
          ifMatch: request.headers.get('If-Match'),
          body: null,
        });
        return calls.length === 1
          ? HttpResponse.json(revisionMismatch('Team team-a', 7, 8), {
              status: 412,
              headers: { ETag: '"8"' },
            })
          : HttpResponse.json({ ...teamGovernance, status: 'DISABLED', revision: 9 });
      }),
    );
    render();
    await ready();
    await user.click(screen.getByRole('button', { name: 'Change status' }));
    const dialog = await screen.findByRole('dialog');
    await user.selectOptions(within(dialog).getByLabelText('Status'), 'DISABLED');
    await user.click(within(dialog).getByRole('button', { name: 'Change status' }));
    expect(await within(dialog).findByRole('alert')).toHaveTextContent(
      'The configuration of this team changed since this page read it',
    );
    expect(await screen.findByText('revision 8')).toBeInTheDocument(); // reloaded
    await user.click(within(dialog).getByRole('button', { name: 'Change status' }));
    await waitFor(() => expect(calls.map((c) => c.ifMatch)).toEqual(['"7"', '"8"']));
  });

  it('shows a refusal with its code and the reason the API gave', async () => {
    const user = userEvent.setup();
    capture('post', '/teams/:teamId/prefixes', () =>
      HttpResponse.json(
        apiError('BAD_REQUEST', 'Invalid request', [
          'prefix is a literal string; pattern characters are not accepted',
        ]),
        {
          status: 400,
        },
      ),
    );
    render();
    await ready();
    await user.click(screen.getByRole('button', { name: 'Add prefix' }));
    const dialog = await screen.findByRole('dialog');
    await user.type(within(dialog).getByLabelText(/^Prefix/), 'orders.*');
    await user.click(within(dialog).getByRole('button', { name: 'Add prefix' }));
    expect(await within(dialog).findByRole('alert')).toHaveTextContent(
      'BAD_REQUEST: Invalid request (prefix is a literal string; pattern characters are not accepted)',
    );
  });

  it('explains a team without a governance profile and still lists the global quota definitions', async () => {
    render('team-z');
    expect(await screen.findByText(/This team has no governance profile/)).toBeInTheDocument();
    const quotas = await screen.findByRole('table', { name: 'Quotas' });
    expect(within(quotas).getAllByRole('row').slice(1)).toHaveLength(3);
    expect(screen.queryByRole('button', { name: 'Set override' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Change status' })).not.toBeInTheDocument();
  });

  it('hides every write control from auditors', async () => {
    render('team-a', AUDITOR_TOKEN);
    await ready();
    await screen.findByRole('table', { name: 'Quotas' });
    expect(screen.queryAllByRole('button')).toEqual([]);
  });
});
