import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { renderApp } from '@/test/render';
import { server } from '@/test/server';
import { AUDITOR_TOKEN, DEV_TOKEN, REQUEST_ID, requestPage, requestView } from '@/test/fixtures';
import { apiError, notFound } from '@/test/handlers';
import { RequestLookupPage } from './RequestLookupPage';
import { RequestDetailPage, requestStatusTone } from './RequestDetailPage';

const opts = { route: `/requests/${REQUEST_ID}`, path: '/requests/:requestId' };
const bodyRows = (name: string) => within(screen.getByRole('table', { name })).getAllByRole('row').slice(1);

describe('RequestLookupPage', () => {
  it('opens a request by its id', async () => {
    const user = userEvent.setup();
    renderApp(<RequestLookupPage />, { route: '/requests', path: '/requests' });
    expect(screen.getByRole('button', { name: 'Open request' })).toBeDisabled();
    await user.type(screen.getByLabelText('Request id'), ` ${REQUEST_ID} `);
    await user.click(screen.getByRole('button', { name: 'Open request' }));
    expect(await screen.findByTestId('elsewhere')).toBeInTheDocument(); // navigated to /requests/<id>
  });

  it('lists open requests by default with status, reason code and a link to each', async () => {
    const seen: URLSearchParams[] = [];
    server.use(
      http.get('/api/v2/requests', ({ request }) => {
        seen.push(new URL(request.url).searchParams);
        return HttpResponse.json(requestPage);
      }),
    );
    renderApp(<RequestLookupPage />, { route: '/requests', path: '/requests' });
    await screen.findByRole('table', { name: 'Requests' });
    const rows = bodyRows('Requests');
    expect(rows).toHaveLength(2);
    expect(within(rows[0]).getByText('PENDING_APPROVAL')).toBeInTheDocument();
    expect(within(rows[0]).getByText('PLAN_APPROVAL_REQUIRED')).toBeInTheDocument();
    expect(within(rows[0]).getByRole('link')).toHaveAttribute('href', `/requests/${REQUEST_ID}`);
    expect(within(rows[1]).getByText('team registration')).toBeInTheDocument();
    expect(seen[0].get('open')).toBe('true');
    expect(seen[0].get('status')).toBeNull();
    expect(screen.queryByRole('button', { name: 'Load older requests' })).not.toBeInTheDocument();
  });

  it('sends the status, team and environment filters to the API', async () => {
    const user = userEvent.setup();
    const seen: URLSearchParams[] = [];
    server.use(
      http.get('/api/v2/requests', ({ request }) => {
        seen.push(new URL(request.url).searchParams);
        return HttpResponse.json(requestPage);
      }),
    );
    renderApp(<RequestLookupPage />, { route: '/requests', path: '/requests' });
    await screen.findByRole('table', { name: 'Requests' });

    await user.selectOptions(screen.getByLabelText('Status'), 'FAILED');
    await waitFor(() => expect(seen.at(-1)?.get('status')).toBe('FAILED'));
    expect(seen.at(-1)?.get('open')).toBeNull();

    await user.selectOptions(screen.getByLabelText('Status'), 'ended');
    await waitFor(() => expect(seen.at(-1)?.get('open')).toBe('false'));

    await user.type(screen.getByLabelText('Team'), 'team-a');
    await user.type(screen.getByLabelText('Environment'), 'production');
    await user.tab();
    await waitFor(() => expect(seen.at(-1)?.get('environment')).toBe('production'));
    expect(seen.at(-1)?.get('teamId')).toBe('team-a');
  });

  it('loads the next page with the cursor the API returned', async () => {
    const user = userEvent.setup();
    const cursors: (string | null)[] = [];
    server.use(
      http.get('/api/v2/requests', ({ request }) => {
        const cursor = new URL(request.url).searchParams.get('cursor');
        cursors.push(cursor);
        return HttpResponse.json(
          cursor
            ? { requests: [requestPage.requests[1]], nextCursor: null }
            : { requests: [requestPage.requests[0]], nextCursor: '2026-11-01T08:00:00Z_req-1' },
        );
      }),
    );
    renderApp(<RequestLookupPage />, { route: '/requests', path: '/requests' });
    await user.click(await screen.findByRole('button', { name: 'Load older requests' }));
    await waitFor(() => expect(bodyRows('Requests')).toHaveLength(2));
    expect(cursors).toEqual([null, '2026-11-01T08:00:00Z_req-1']);
    expect(screen.queryByRole('button', { name: 'Load older requests' })).not.toBeInTheDocument();
  });

  it('says so when nothing is open', async () => {
    server.use(http.get('/api/v2/requests', () => HttpResponse.json({ requests: [], nextCursor: null })));
    renderApp(<RequestLookupPage />, { route: '/requests', path: '/requests' });
    expect(await screen.findByText('No open requests')).toBeInTheDocument();
  });
});

describe('RequestDetailPage', () => {
  it('colours statuses by what they mean for the requester', () => {
    expect(requestStatusTone('COMPLETED')).toBe('ok');
    expect(requestStatusTone('PENDING_APPROVAL')).toBe('warn');
    expect(requestStatusTone('RECOVERY_REQUIRED')).toBe('danger');
    expect(requestStatusTone('WAITING_FOR_PLAN')).toBe('info');
  });

  it('shows status with its reason code, mode, plan attempts, plan actions, findings and decisions', async () => {
    renderApp(<RequestDetailPage />, opts);
    const heading = await screen.findByRole('heading', { level: 1 });
    expect(heading).toHaveTextContent('PENDING_APPROVAL');
    expect(heading).toHaveTextContent('Apply');
    expect(screen.getByText('PLAN_APPROVAL_REQUIRED')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'team-a' })).toHaveAttribute('href', '/teams/team-a');

    await screen.findByRole('table', { name: 'Plan attempts' });
    const attempts = bodyRows('Plan attempts');
    expect(attempts).toHaveLength(2);
    expect(within(attempts[0]).getByText('STALE')).toBeInTheDocument();
    expect(within(attempts[1]).getByText('current')).toBeInTheDocument();

    await screen.findByRole('table', { name: 'Plan actions' });
    const actions = bodyRows('Plan actions');
    expect(within(actions[0]).getByText('TOPIC_DELETE')).toBeInTheDocument();
    expect(within(actions[0]).getByText('inc-77')).toBeInTheDocument();
    expect(within(actions[1]).getByText('a-1')).toBeInTheDocument(); // depends on
    expect(screen.getByText('Attempt 2 (PROPOSED), state version 12.')).toBeInTheDocument();

    await screen.findByRole('table', { name: 'Findings' });
    const findings = bodyRows('Findings');
    expect(findings).toHaveLength(2);
    expect(
      within(findings[0])
        .getAllByRole('cell')
        .slice(0, 4)
        .map((c) => c.textContent),
    ).toEqual(['MAX_PARTITIONS_PER_TOPIC', 'TOPIC team-a.orders.v2', 'EXEMPTED', 'exc-11111111…']);

    await screen.findByRole('table', { name: 'Decisions' });
    const decisions = bodyRows('Decisions');
    expect(decisions).toHaveLength(2);
    expect(within(decisions[1]).getByText('REQUIRE_APPROVAL')).toBeInTheDocument();
    expect(within(decisions[1]).getByText('2 findings, 1 approval requirement')).toBeInTheDocument();
  });

  it('filters findings by disposition through the API', async () => {
    const user = userEvent.setup();
    const seen: Array<string | null> = [];
    server.use(
      http.get('/api/v2/requests/:id/findings', ({ request }) => {
        const url = new URL(request.url);
        seen.push(url.searchParams.get('disposition'));
        expect(url.searchParams.get('size')).toBe('50');
        return HttpResponse.json({
          decisionId: 'dec-9',
          stage: 'ACTION_PLAN',
          outcome: 'DENY',
          page: 0,
          size: 50,
          total: 0,
          findings: [],
        });
      }),
    );
    renderApp(<RequestDetailPage />, opts);
    await user.selectOptions(await screen.findByLabelText('Disposition'), 'BLOCKING');
    await waitFor(() => expect(seen).toEqual([null, 'BLOCKING']));
    expect(await screen.findByText('No findings')).toBeInTheDocument();
  });

  it('explains a request without a plan or an evaluation instead of failing', async () => {
    server.use(
      http.get('/api/v2/requests/:id/plan', () =>
        HttpResponse.json(notFound('No plan proposed yet for request x'), { status: 404 }),
      ),
      http.get('/api/v2/requests/:id/plans', () => HttpResponse.json([])),
      http.get('/api/v2/requests/:id/decisions', () => HttpResponse.json([])),
      http.get('/api/v2/requests/:id/findings', () =>
        HttpResponse.json(notFound('Request x has not been evaluated yet'), { status: 404 }),
      ),
    );
    renderApp(<RequestDetailPage />, opts);
    await screen.findByRole('heading', { level: 1 });
    await waitFor(() => expect(screen.getAllByText('No plan proposed yet')).toHaveLength(2));
    expect(await screen.findAllByText('Not evaluated yet')).toHaveLength(2);
    expect(screen.queryByRole('alert')).not.toBeInTheDocument();
  });

  it('cancels after confirmation with the reason in the body', async () => {
    const user = userEvent.setup();
    let call: { method: string; path: string; body: unknown } | null = null;
    let cancelled = false;
    server.use(
      http.post('/api/v2/requests/:id/cancel', async ({ request }) => {
        call = { method: request.method, path: new URL(request.url).pathname, body: await request.json() };
        cancelled = true;
        return HttpResponse.json({ ...requestView, status: 'CANCELLED', terminal: true });
      }),
      http.get('/api/v2/requests/:id', () =>
        HttpResponse.json(
          cancelled
            ? {
                ...requestView,
                status: 'CANCELLED',
                statusReasonCode: 'CANCELLED_BY_REQUESTER',
                terminal: true,
              }
            : requestView,
        ),
      ),
    );
    renderApp(<RequestDetailPage />, opts);
    await user.click(await screen.findByRole('button', { name: 'Cancel request' }));
    const dialog = await screen.findByRole('dialog');
    await user.type(within(dialog).getByLabelText('Reason'), 'wrong manifest');
    await user.click(within(dialog).getByRole('button', { name: 'Cancel request' }));
    expect(await screen.findByText('CANCELLED_BY_REQUESTER')).toBeInTheDocument();
    expect(call).toEqual({
      method: 'POST',
      path: `/api/v2/requests/${REQUEST_ID}/cancel`,
      body: { reason: 'wrong manifest' },
    });
    expect(screen.queryByRole('button', { name: 'Cancel request' })).not.toBeInTheDocument(); // terminal now
  });

  it('shows the 409 code when the request can no longer be cancelled', async () => {
    const user = userEvent.setup();
    server.use(
      http.post('/api/v2/requests/:id/cancel', () =>
        HttpResponse.json(
          apiError('EXECUTION_ISSUED', 'An execution command was already issued for request x'),
          {
            status: 409,
          },
        ),
      ),
    );
    renderApp(<RequestDetailPage />, opts);
    await user.click(await screen.findByRole('button', { name: 'Cancel request' }));
    const dialog = await screen.findByRole('dialog');
    await user.click(within(dialog).getByRole('button', { name: 'Cancel request' }));
    expect(await within(dialog).findByRole('alert')).toHaveTextContent(
      'EXECUTION_ISSUED: An execution command was already issued for request x',
    );
    expect(within(dialog).getByRole('button', { name: 'Keep request' })).toBeInTheDocument();
  });

  it('offers cancellation to admins and members of the team only, and never for an ended request', async () => {
    const auditor = renderApp(<RequestDetailPage />, { ...opts, token: AUDITOR_TOKEN });
    await screen.findByRole('heading', { level: 1 });
    expect(screen.queryByRole('button', { name: 'Cancel request' })).not.toBeInTheDocument();
    auditor.unmount();

    const member = renderApp(<RequestDetailPage />, { ...opts, token: DEV_TOKEN }); // member of team-a
    expect(await screen.findByRole('button', { name: 'Cancel request' })).toBeInTheDocument();
    member.unmount();

    server.use(
      http.get('/api/v2/requests/:id', () =>
        HttpResponse.json({ ...requestView, status: 'DRY_RUN_COMPLETED', terminal: true, mode: 'DRY_RUN' }),
      ),
    );
    renderApp(<RequestDetailPage />, opts);
    expect(await screen.findByRole('heading', { level: 1 })).toHaveTextContent('Dry run');
    expect(screen.queryByRole('button', { name: 'Cancel request' })).not.toBeInTheDocument();
  });

  it('shows an error state for an unknown request', async () => {
    renderApp(<RequestDetailPage />, { ...opts, route: '/requests/req-missing' });
    expect(await screen.findByRole('alert')).toHaveTextContent('Request req-missing not found');
  });
});
