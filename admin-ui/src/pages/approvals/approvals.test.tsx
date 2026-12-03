import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { AppRoutes } from '@/App';
import { renderApp } from '@/test/render';
import { server } from '@/test/server';
import { APPROVAL_ID, APPROVER_TOKEN, REQUEST_ID, approvalDetail, approvals } from '@/test/fixtures';
import { apiError } from '@/test/handlers';
import { ApprovalsPage } from './ApprovalsPage';
import { ApprovalDetailPage } from './ApprovalDetailPage';
import { decidableRequirements, quorumText } from './votes';

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const detail = { route: `/approvals/${APPROVAL_ID}`, path: '/approvals/:approvalId', token: APPROVER_TOKEN };

/** Records every decision request the page sends. */
function captureDecisions(respond: (n: number) => Response = () => HttpResponse.json(approvalDetail)) {
  const calls: Array<{ key: string | null; body: Record<string, unknown>; path: string }> = [];
  server.use(
    http.post('/api/v1/approvals/:id/decisions', async ({ request }) => {
      calls.push({
        key: request.headers.get('Idempotency-Key'),
        body: (await request.json()) as Record<string, unknown>,
        path: new URL(request.url).pathname,
      });
      return respond(calls.length);
    }),
  );
  return calls;
}

describe('approval votes', () => {
  it('lets a caller vote only on requirements naming one of their groups', () => {
    const reqs = approvalDetail.approval.requirements;
    expect(decidableRequirements(reqs, ['governance-approver']).map((r) => r.requirementId)).toEqual([
      'PROD_TOPIC_DELETE',
    ]);
    expect(decidableRequirements(reqs, ['platform-security'])).toHaveLength(2);
    expect(decidableRequirements(reqs, ['governance-admin'])).toEqual([]);
    expect(quorumText({ approvals: 1, quorum: 2 })).toBe('1 of 2 approvals');
  });
});

describe('ApprovalsPage', () => {
  it('lists pending cases by default, linking the case and its request', async () => {
    const queries: string[] = [];
    server.use(
      http.get('/api/v1/approvals', ({ request }) => {
        const url = new URL(request.url);
        queries.push(url.search);
        const status = url.searchParams.get('status');
        return HttpResponse.json(approvals.filter((a) => !status || a.status === status));
      }),
    );
    renderApp(<ApprovalsPage />, { route: '/approvals', path: '/approvals' });
    const table = await screen.findByRole('table', { name: 'Approval cases' });
    const rows = within(table).getAllByRole('row').slice(1);
    expect(rows).toHaveLength(1);
    expect(queries[0]).toContain('status=PENDING');
    // Vote progress per requirement, as the API returns it.
    expect(within(rows[0]).getByText(/1 of \d+ approvals?/)).toBeInTheDocument();
    expect(within(rows[0]).getByRole('link', { name: /^apc-/ })).toHaveAttribute(
      'href',
      `/approvals/${APPROVAL_ID}`,
    );
    expect(within(rows[0]).getByRole('link', { name: /^req-/ })).toHaveAttribute(
      'href',
      `/requests/${REQUEST_ID}`,
    );
    expect(within(rows[0]).getByText('PROD_TOPIC_DELETE')).toBeInTheDocument();
    expect(within(rows[0]).getByText('PENDING')).toBeInTheDocument();
  });

  it('filters by status', async () => {
    const user = userEvent.setup();
    renderApp(<ApprovalsPage />, { route: '/approvals', path: '/approvals' });
    await screen.findByRole('table', { name: 'Approval cases' });
    await user.selectOptions(screen.getByLabelText('Status'), 'all');
    await waitFor(() =>
      expect(
        within(screen.getByRole('table', { name: 'Approval cases' }))
          .getAllByRole('row')
          .slice(1),
      ).toHaveLength(2),
    );
    await user.selectOptions(screen.getByLabelText('Status'), 'REJECTED');
    expect(await screen.findByText('No approvals match')).toBeInTheDocument();
  });

  it('says so when nothing is pending, and shows API errors', async () => {
    server.use(http.get('/api/v1/approvals', () => HttpResponse.json([])));
    const first = renderApp(<ApprovalsPage />, { route: '/approvals', path: '/approvals' });
    expect(await screen.findByText('No pending approvals')).toBeInTheDocument();
    first.unmount();
    server.use(
      http.get('/api/v1/approvals', () =>
        HttpResponse.json(apiError('FORBIDDEN', 'Specify one of your teams'), { status: 403 }),
      ),
    );
    renderApp(<ApprovalsPage />, { route: '/approvals', path: '/approvals' });
    expect(await screen.findByRole('alert')).toHaveTextContent('Specify one of your teams');
  });
});

describe('ApprovalDetailPage', () => {
  it('shows the case, each requirement with its vote progress, and the recorded actions', async () => {
    renderApp(<ApprovalDetailPage />, detail);
    expect(await screen.findByRole('heading', { level: 1 })).toHaveTextContent('Approval');
    expect(screen.getByRole('link', { name: REQUEST_ID })).toHaveAttribute('href', `/requests/${REQUEST_ID}`);
    expect(screen.getByText('PENDING_APPROVAL_STAGE2')).toBeInTheDocument();
    expect(screen.getByText('sha256:plan-digest-9')).toBeInTheDocument();
    expect(screen.getByText(/^\d{4}-\d{2}-\d{2} .* \(3 days from now\)$/)).toBeInTheDocument(); // deadline

    const requirement = screen.getByRole('listitem', { name: 'Requirement PROD_TOPIC_DELETE' });
    expect(within(requirement).getByText('1 of 2 approvals')).toBeInTheDocument();
    expect(
      within(requirement).getByText("Deleting topic 'team-a.old' in production requires approval"),
    ).toBeInTheDocument();
    expect(within(requirement).getByText('platform-security')).toBeInTheDocument();
    expect(within(requirement).getByText('approver-2')).toBeInTheDocument();
    expect(within(requirement).getByText(/PROD_TOPIC_DELETE_REQUIRES_APPROVAL\|TOPIC/)).toBeInTheDocument();
    const other = screen.getByRole('listitem', { name: 'Requirement SENSITIVE_ROLE' });
    expect(within(other).getByText('0 of 1 approval')).toBeInTheDocument();
    expect(within(other).getByText('none yet')).toBeInTheDocument();

    const actions = screen.getByRole('table', { name: 'Recorded actions' });
    expect(within(actions).getByText('Checked with the owning team')).toBeInTheDocument();
  });

  it('offers no vote to someone who holds none of the eligible groups', async () => {
    renderApp(<ApprovalDetailPage />, { ...detail, token: undefined }); // admin: no eligible group
    await screen.findByRole('heading', { level: 1 });
    expect(screen.queryByRole('button', { name: 'Approve' })).not.toBeInTheDocument();
    expect(screen.getByText(/You hold none of the eligible groups/)).toBeInTheDocument();
  });

  it('approves with an idempotency key and the digest that was reviewed', async () => {
    const user = userEvent.setup();
    const calls = captureDecisions();
    renderApp(<ApprovalDetailPage />, detail);
    await user.click(await screen.findByRole('button', { name: 'Approve' }));
    const dialog = await screen.findByRole('dialog');
    await user.click(within(dialog).getByRole('button', { name: 'Approve' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    expect(calls).toHaveLength(1);
    expect(calls[0].path).toBe(`/api/v1/approvals/${APPROVAL_ID}/decisions`);
    expect(calls[0].key).toMatch(UUID);
    expect(calls[0].body).toEqual({ action: 'APPROVE', expectedTargetDigest: 'sha256:plan-digest-9' });
  });

  it('requires a comment to reject, and can reject one chosen requirement', async () => {
    const user = userEvent.setup();
    const calls = captureDecisions();
    renderApp(<ApprovalDetailPage />, detail);
    await user.click(await screen.findByRole('button', { name: 'Reject' }));
    const dialog = await screen.findByRole('dialog');
    await user.click(within(dialog).getByRole('button', { name: 'Reject' }));
    expect(await within(dialog).findByRole('alert')).toHaveTextContent('A comment is required to reject');
    expect(calls).toHaveLength(0);

    await user.selectOptions(within(dialog).getByLabelText('Requirement'), 'SENSITIVE_ROLE');
    await user.type(within(dialog).getByLabelText(/^Comment/), 'Not justified');
    await user.click(within(dialog).getByRole('button', { name: 'Reject' }));
    await waitFor(() => expect(calls).toHaveLength(1));
    expect(calls[0].body).toEqual({
      action: 'REJECT',
      requirementId: 'SENSITIVE_ROLE',
      expectedTargetDigest: 'sha256:plan-digest-9',
      comment: 'Not justified',
    });
  });

  it('shows a 409 rule error with its code in the dialog; a retry keeps the key, a new dialog gets a new one', async () => {
    const user = userEvent.setup();
    const calls = captureDecisions((n) =>
      n === 1
        ? HttpResponse.json(
            apiError('APPROVAL_RULE', 'Separation of duties: the requester cannot approve their own request'),
            { status: 409 },
          )
        : HttpResponse.json(approvalDetail),
    );
    renderApp(<ApprovalDetailPage />, detail);
    await user.click(await screen.findByRole('button', { name: 'Approve' }));
    let dialog = await screen.findByRole('dialog');
    await user.click(within(dialog).getByRole('button', { name: 'Approve' }));
    const alert = await within(dialog).findByRole('alert');
    expect(alert).toHaveTextContent('APPROVAL_RULE');
    expect(alert).toHaveTextContent('Separation of duties: the requester cannot approve their own request');

    // The same dialog: the same click repeated is the same decision.
    await user.click(within(dialog).getByRole('button', { name: 'Approve' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    expect(calls).toHaveLength(2);
    expect(calls[1].key).toBe(calls[0].key);

    await user.click(screen.getByRole('button', { name: 'Approve' }));
    dialog = await screen.findByRole('dialog');
    await user.click(within(dialog).getByRole('button', { name: 'Approve' }));
    await waitFor(() => expect(calls).toHaveLength(3));
    expect(calls[2].key).toMatch(UUID);
    expect(calls[2].key).not.toBe(calls[0].key);
  });

  it('shows an error state for an unknown approval', async () => {
    renderApp(<ApprovalDetailPage />, { ...detail, route: '/approvals/apc-missing' });
    expect(await screen.findByRole('alert')).toHaveTextContent('Approval apc-missing not found');
  });
});

describe('approver access', () => {
  it('opens the approvals to an approver without read access and hides the administration pages', async () => {
    renderApp(<AppRoutes />, { route: '/', token: APPROVER_TOKEN });
    expect(await screen.findByRole('heading', { level: 1, name: 'Approvals' })).toBeInTheDocument();
    const nav = screen.getByRole('navigation', { name: 'Main' });
    expect(
      within(nav)
        .getAllByRole('link')
        .map((l) => l.textContent),
    ).toEqual(['Approvals', 'Requests']);
  });

  it('shows every entry to an admin, grouped', async () => {
    renderApp(<AppRoutes />, { route: '/approvals' });
    await screen.findByRole('heading', { level: 1, name: 'Approvals' });
    const nav = screen.getByRole('navigation', { name: 'Main' });
    expect(
      within(nav)
        .getAllByRole('link')
        .map((l) => l.textContent),
    ).toEqual([
      'Overview',
      'Approvals',
      'Requests',
      'Teams',
      'Exceptions',
      'Resource exemptions',
      'Policy configuration',
      'Policy bundles',
      'Policy releases',
      'Approval rules',
      'Shadow findings',
      'Audit',
    ]);
  });
});
