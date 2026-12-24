import { afterEach, describe, expect, it, vi } from 'vitest';
import { renderHook, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import type { ReactNode } from 'react';
import { api } from './client';
import type { Page } from './items';
import {
  AUDIT_ACTIONS,
  AUDIT_TARGET_TYPES,
  adminAuditLogKeys,
  adminPaymentKeys,
  adminUserKeys,
  describeAdminPayoutsError,
  describeAdminUserError,
  describeAuditLogError,
  describeDashboardError,
  describeMarkPayoutPaidError,
  describeSettlementError,
  describePaymentAttemptsError,
  describeWebhookEventsError,
  describeWebhookReplayError,
  downloadAuditLogCsv,
  formatCents,
  isForbidden,
  useAdminAuditLog,
  useAdminPaymentAttempts,
  useAdminPaymentSettlement,
  useAdminPayouts,
  useAdminWebhookEvents,
  useAdminUsers,
  useDisableAdminUser,
  useEnableAdminUser,
  useMarkPayoutPaid,
  useReplayWebhookEvent,
  useResetAdminUserTotp,
  type AdminPayoutEntry,
  type AdminUser,
  type AuditLogEntry,
  type PaymentAttemptEntry,
  type SettlementSummary,
  type WebhookEventEntry,
  type WebhookReplayAck,
} from './admin';

const getSpy = vi.spyOn(api, 'get');
const postSpy = vi.spyOn(api, 'post');

function envelope(data: unknown) {
  return { data: { code: 0, message: 'ok', data } } as never;
}

function envelopeError(code: number, message: string) {
  return { response: { data: { code, message } } };
}

function makeClient() {
  return new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
}

function wrapperFor(queryClient: QueryClient) {
  return function Wrapper({ children }: { children: ReactNode }) {
    return <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>;
  };
}

const aliceRow: AdminUser = {
  id: 3,
  username: 'alice',
  email: 'alice@example.com',
  roles: ['USER'],
  disabled: false,
  totpEnabled: true,
  createdAt: '2026-09-03T10:00:00Z',
};
const bobRow: AdminUser = {
  id: 4,
  username: 'bob',
  email: 'bob@example.com',
  roles: ['USER'],
  disabled: true,
  totpEnabled: false,
  createdAt: '2026-09-04T10:00:00Z',
};
const usersPage: Page<AdminUser> = {
  content: [aliceRow, bobRow],
  totalElements: 2,
  totalPages: 1,
  number: 0,
};

const auditRow: AuditLogEntry = {
  id: 11,
  actorUserId: 1,
  action: 'USER_DISABLED',
  targetType: 'USER',
  targetId: 3,
  createdAt: '2026-09-05T10:00:00Z',
};
const auditPage: Page<AuditLogEntry> = {
  content: [auditRow],
  totalElements: 1,
  totalPages: 1,
  number: 0,
};

describe('admin query keys', () => {
  it('users keys hang off [admin, users] and carry page + q as passed', () => {
    expect(adminUserKeys.all).toEqual(['admin', 'users']);
    expect(adminUserKeys.list(2, 'alice')).toEqual(['admin', 'users', 'list', 2, 'alice']);
    expect(adminUserKeys.list(0, '')).toEqual(['admin', 'users', 'list', 0, '']);
  });

  it('audit-log keys are a sibling subtree and normalise unset filters', () => {
    expect(adminAuditLogKeys.all).toEqual(['admin', 'audit-log']);
    // The two subtrees must never collide: invalidating one must not
    // refetch the other.
    expect(adminAuditLogKeys.all).not.toEqual(adminUserKeys.all);
    expect(adminAuditLogKeys.list(1, {})).toEqual([
      'admin',
      'audit-log',
      'list',
      1,
      null,
      '',
      '',
      null,
    ]);
    expect(
      adminAuditLogKeys.list(0, {
        actorUserId: 7,
        action: 'ORDER_PAID',
        targetType: 'ORDER',
        targetId: 42,
      }),
    ).toEqual(['admin', 'audit-log', 'list', 0, 7, 'ORDER_PAID', 'ORDER', 42]);
    // null and undefined filters normalise to the same key, so a page
    // that clears a filter hits the cache entry of a page that never set it.
    expect(adminAuditLogKeys.list(0, { actorUserId: null, targetId: null })).toEqual(
      adminAuditLogKeys.list(0, {}),
    );
  });

  it('pins the allowlisted audit actions and target types to the backend enums', () => {
    expect(AUDIT_ACTIONS).toEqual([
      'ACCOUNT_CLOSED',
      'PASSWORD_CHANGED',
      'PASSWORD_RESET_COMPLETED',
      'TOTP_ENABLED',
      'TOTP_DISABLED',
      'RECOVERY_CODES_REGENERATED',
      'SESSION_REVOKED',
      'SESSIONS_REVOKED_OTHERS',
      'TRUSTED_DEVICE_REMOVED',
      'ORDER_PAID',
      'ORDER_CANCELLED',
      'ORDER_COMPLETED',
      'ORDER_SHIPPED',
      'ORDER_RECEIPT_CONFIRMED',
      'ORDER_REFUNDED',
      'HANDOVER_CODE_REGENERATED',
      'OFFER_ACCEPTED',
      'OFFER_DECLINED',
      'OFFER_COUNTERED',
      'OFFER_COUNTER_ACCEPTED',
      'OFFER_EXPIRED',
      'REVIEW_CREATED',
      'REVIEW_EDITED',
      'REVIEW_RESPONDED',
      'REPORT_DISMISSED',
      'LISTING_HIDDEN',
      'DISPUTE_EVIDENCE_UPLOADED',
      'DISPUTE_EVIDENCE_DELETED',
      'PAYOUT_MARKED_PAID',
      'USER_DISABLED',
      'USER_ENABLED',
      'CATEGORY_CREATED',
      'CATEGORY_UPDATED',
      'CATEGORY_DELETED',
      'WEBHOOK_EVENT_REPLAYED',
    ]);
    expect(AUDIT_TARGET_TYPES).toEqual(['USER', 'ORDER', 'CATEGORY', 'WEBHOOK_EVENT', 'OFFER', 'REVIEW', 'PAYOUT', 'REPORT', 'ITEM', 'DISPUTE_EVIDENCE', 'SESSION', 'TRUSTED_DEVICE']);
  });
});

describe('useAdminUsers', () => {
  afterEach(() => {
    vi.clearAllMocks();
  });

  it('GETs /admin/users with page/size, omits a blank q, and unwraps the page envelope', async () => {
    getSpy.mockResolvedValueOnce(envelope(usersPage));

    const { result } = renderHook(() => useAdminUsers(), { wrapper: wrapperFor(makeClient()) });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    expect(getSpy).toHaveBeenCalledTimes(1);
    expect(getSpy).toHaveBeenCalledWith('/admin/users', { params: { page: 0, size: 20 } });
    expect(result.current.data).toEqual(usersPage);
  });

  it('omits a whitespace-only q as well (it is blank after trimming)', async () => {
    getSpy.mockResolvedValueOnce(envelope(usersPage));

    const { result } = renderHook(() => useAdminUsers(0, '   '), {
      wrapper: wrapperFor(makeClient()),
    });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    expect(getSpy).toHaveBeenCalledWith('/admin/users', { params: { page: 0, size: 20 } });
  });

  it('sends page/size through and trims a non-blank q', async () => {
    getSpy.mockResolvedValueOnce(envelope({ ...usersPage, number: 2 }));

    const { result } = renderHook(() => useAdminUsers(2, '  Alice  ', true, 5), {
      wrapper: wrapperFor(makeClient()),
    });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    expect(getSpy).toHaveBeenCalledWith('/admin/users', {
      params: { page: 2, size: 5, q: 'Alice' },
    });
    expect(result.current.data?.number).toBe(2);
  });

  it('stays idle when disabled (anonymous / non-admin page guard)', async () => {
    const { result } = renderHook(() => useAdminUsers(0, '', false), {
      wrapper: wrapperFor(makeClient()),
    });

    expect(result.current.fetchStatus).toBe('idle');
    expect(getSpy).not.toHaveBeenCalled();
  });

  it('propagates the failure shape so the page can render its error state', async () => {
    const failure = {
      isApiError: true,
      response: { status: 403, data: { code: 403, message: 'forbidden', data: null } },
    };
    getSpy.mockRejectedValueOnce(failure);

    const { result } = renderHook(() => useAdminUsers(), { wrapper: wrapperFor(makeClient()) });
    await waitFor(() => expect(result.current.isError).toBe(true));

    expect(result.current.error).toBe(failure);
    expect(result.current.data).toBeUndefined();
  });
});

describe('admin user mutations', () => {
  afterEach(() => {
    vi.clearAllMocks();
  });

  it('useDisableAdminUser posts an empty body to /disable, unwraps, and invalidates the users prefix', async () => {
    const queryClient = makeClient();
    const invalidateSpy = vi.spyOn(queryClient, 'invalidateQueries');
    postSpy.mockResolvedValueOnce(envelope({ ...aliceRow, disabled: true }));

    const { result } = renderHook(() => useDisableAdminUser(), {
      wrapper: wrapperFor(queryClient),
    });
    const returned = await result.current.mutateAsync(3);

    expect(postSpy).toHaveBeenCalledWith('/admin/users/3/disable', {});
    expect(returned).toEqual({ ...aliceRow, disabled: true });
    // Prefix invalidation of the whole subtree, exactly once — every
    // paginated/searched list variant refetches, the audit log does not.
    expect(invalidateSpy).toHaveBeenCalledTimes(1);
    expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: adminUserKeys.all });
    expect(invalidateSpy).not.toHaveBeenCalledWith({ queryKey: adminAuditLogKeys.all });
  });

  it('useEnableAdminUser posts an empty body to /enable, unwraps, and invalidates the users prefix', async () => {
    const queryClient = makeClient();
    const invalidateSpy = vi.spyOn(queryClient, 'invalidateQueries');
    postSpy.mockResolvedValueOnce(envelope(bobRow));

    const { result } = renderHook(() => useEnableAdminUser(), {
      wrapper: wrapperFor(queryClient),
    });
    const returned = await result.current.mutateAsync(4);

    expect(postSpy).toHaveBeenCalledWith('/admin/users/4/enable', {});
    expect(returned).toEqual(bobRow);
    expect(invalidateSpy).toHaveBeenCalledTimes(1);
    expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: adminUserKeys.all });
  });

  it('useResetAdminUserTotp posts an empty body to /totp-reset, unwraps, and invalidates the users prefix', async () => {
    const queryClient = makeClient();
    const invalidateSpy = vi.spyOn(queryClient, 'invalidateQueries');
    postSpy.mockResolvedValueOnce(envelope({ ...aliceRow, totpEnabled: false }));

    const { result } = renderHook(() => useResetAdminUserTotp(), {
      wrapper: wrapperFor(queryClient),
    });
    const returned = await result.current.mutateAsync(3);

    expect(postSpy).toHaveBeenCalledWith('/admin/users/3/totp-reset', {});
    expect(returned).toEqual({ ...aliceRow, totpEnabled: false });
    expect(invalidateSpy).toHaveBeenCalledTimes(1);
    expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: adminUserKeys.all });
  });

  it('a failed disable invalidates nothing', async () => {
    const queryClient = makeClient();
    const invalidateSpy = vi.spyOn(queryClient, 'invalidateQueries');
    postSpy.mockRejectedValueOnce(new Error('network down'));

    const { result } = renderHook(() => useDisableAdminUser(), {
      wrapper: wrapperFor(queryClient),
    });
    await expect(result.current.mutateAsync(3)).rejects.toThrow('network down');

    expect(invalidateSpy).not.toHaveBeenCalled();
  });
});

describe('useAdminAuditLog', () => {
  afterEach(() => {
    vi.clearAllMocks();
  });

  it('GETs /admin/audit-log with page/size only when no filters are set, and unwraps the page', async () => {
    getSpy.mockResolvedValueOnce(envelope(auditPage));

    const { result } = renderHook(() => useAdminAuditLog(), { wrapper: wrapperFor(makeClient()) });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    expect(getSpy).toHaveBeenCalledTimes(1);
    expect(getSpy).toHaveBeenCalledWith('/admin/audit-log', { params: { page: 0, size: 20 } });
    expect(result.current.data).toEqual(auditPage);
  });

  it('sends every filter that is set, alongside page/size', async () => {
    getSpy.mockResolvedValueOnce(envelope(auditPage));

    const { result } = renderHook(
      () =>
        useAdminAuditLog(
          1,
          { actorUserId: 7, action: 'ORDER_PAID', targetType: 'ORDER', targetId: 42 },
          true,
          10,
        ),
      { wrapper: wrapperFor(makeClient()) },
    );
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    expect(getSpy).toHaveBeenCalledWith('/admin/audit-log', {
      params: {
        page: 1,
        size: 10,
        actorUserId: 7,
        action: 'ORDER_PAID',
        targetType: 'ORDER',
        targetId: 42,
      },
    });
  });

  it('omits null ids and empty action/targetType filters entirely', async () => {
    getSpy.mockResolvedValueOnce(envelope(auditPage));

    const { result } = renderHook(
      () => useAdminAuditLog(0, { actorUserId: null, action: '', targetType: '', targetId: null }),
      { wrapper: wrapperFor(makeClient()) },
    );
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    expect(getSpy).toHaveBeenCalledWith('/admin/audit-log', { params: { page: 0, size: 20 } });
  });

  it('sends only the filters that are set (partial filter set)', async () => {
    getSpy.mockResolvedValueOnce(envelope(auditPage));

    const { result } = renderHook(() => useAdminAuditLog(0, { action: 'USER_DISABLED' }), {
      wrapper: wrapperFor(makeClient()),
    });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    expect(getSpy).toHaveBeenCalledWith('/admin/audit-log', {
      params: { page: 0, size: 20, action: 'USER_DISABLED' },
    });
  });

  it('stays idle when disabled (anonymous / non-admin page guard)', async () => {
    const { result } = renderHook(() => useAdminAuditLog(0, {}, false), {
      wrapper: wrapperFor(makeClient()),
    });

    expect(result.current.fetchStatus).toBe('idle');
    expect(getSpy).not.toHaveBeenCalled();
  });
});

describe('downloadAuditLogCsv', () => {
  afterEach(() => {
    vi.clearAllMocks();
  });

  const csvBlob = new Blob(['id,actor_user_id,action\n10,3,ORDER_COMPLETED\n'], {
    type: 'text/csv',
  });

  function exportResponse(headers: Record<string, string>) {
    return { data: csvBlob, headers } as never;
  }

  it('fetches the export as a blob with format=csv and keeps the server filename', async () => {
    getSpy.mockResolvedValueOnce(
      exportResponse({ 'content-disposition': 'attachment; filename="audit-log-2026-11-23.csv"' }),
    );

    const result = await downloadAuditLogCsv({ action: 'ORDER_COMPLETED', targetType: 'ORDER' });

    expect(getSpy).toHaveBeenCalledTimes(1);
    expect(getSpy).toHaveBeenCalledWith('/admin/audit-log/export', {
      responseType: 'blob',
      params: { format: 'csv', action: 'ORDER_COMPLETED', targetType: 'ORDER' },
    });
    expect(result.blob).toBe(csvBlob);
    expect(result.filename).toBe('audit-log-2026-11-23.csv');
    expect(result.truncated).toBe(false);
  });

  it('omits null ids and empty filters entirely', async () => {
    getSpy.mockResolvedValueOnce(
      exportResponse({ 'content-disposition': 'attachment; filename="audit-log-2026-11-23.csv"' }),
    );

    await downloadAuditLogCsv({ actorUserId: null, action: '', targetType: '', targetId: null });

    expect(getSpy).toHaveBeenCalledWith('/admin/audit-log/export', {
      responseType: 'blob',
      params: { format: 'csv' },
    });
  });

  it('reports truncation from the X-Audit-Export-Truncated header', async () => {
    getSpy.mockResolvedValueOnce(
      exportResponse({
        'content-disposition': 'attachment; filename="audit-log-2026-11-23.csv"',
        'x-audit-export-truncated': 'true',
      }),
    );

    const result = await downloadAuditLogCsv();

    expect(result.truncated).toBe(true);
  });

  it('falls back to audit-log.csv when the disposition header is missing', async () => {
    getSpy.mockResolvedValueOnce(exportResponse({}));

    const result = await downloadAuditLogCsv();

    expect(result.filename).toBe('audit-log.csv');
    expect(result.truncated).toBe(false);
  });

  it('reads the filename from a fetch Headers instance', async () => {
    getSpy.mockResolvedValueOnce({
      data: csvBlob,
      headers: new Headers({
        'content-disposition': 'attachment; filename="audit-log-2026-11-23.csv"',
        'x-audit-export-truncated': 'false',
      }),
    } as never);

    const result = await downloadAuditLogCsv();

    expect(result.filename).toBe('audit-log-2026-11-23.csv');
    expect(result.truncated).toBe(false);
  });
});

describe('describeAdminUserError', () => {
  it.each([
    ['self-disable guard', envelopeError(403, 'you cannot disable yourself'), 'You cannot disable your own account.'],
    ['admin guard', envelopeError(403, 'cannot disable an admin user'), 'Admin accounts cannot be disabled here — they are managed out-of-band.'],
    ['generic forbidden', envelopeError(403, 'forbidden'), 'You are not authorized to do that.'],
    ['anonymous', envelopeError(401, 'unauthorized'), 'Please log in again to manage users.'],
    ['unknown user', envelopeError(404, 'not found'), 'That user no longer exists.'],
    ['totp reset on an admin target', envelopeError(422, 'cannot reset two-factor authentication for an admin user'), 'Admin accounts cannot have two-factor authentication reset here — they are managed out-of-band.'],
    ['totp reset without 2FA', envelopeError(422, 'two-factor authentication is not enabled'), 'That account does not have two-factor authentication enabled.'],
    ['unknown error keeps the server message', envelopeError(500, 'database unavailable'), 'database unavailable'],
    ['no envelope at all', new Error('boom'), 'Something went wrong. Please try again.'],
    ['empty object', {}, 'Something went wrong. Please try again.'],
  ])('%s', (_label, error, expected) => {
    expect(describeAdminUserError(error)).toBe(expected);
  });

  it('the yourself guard wins when a 403 message mentions both yourself and admin', () => {
    // describeAdminUserError checks /yourself/ before /admin/ — pin the
    // order so a future reorder cannot silently change the copy a user
    // disabling their own ADMIN account sees.
    expect(describeAdminUserError(envelopeError(403, 'an admin cannot disable yourself'))).toBe(
      'You cannot disable your own account.',
    );
  });
});

describe('describeAuditLogError', () => {
  it.each([
    ['forbidden', envelopeError(403, 'forbidden'), 'You are not authorized to view the audit log.'],
    ['anonymous', envelopeError(401, 'unauthorized'), 'Please log in again to view the audit log.'],
    ['invalid filter', envelopeError(400, 'unknown action'), 'That filter is not valid.'],
    ['unknown error keeps the server message', envelopeError(500, 'database unavailable'), 'database unavailable'],
    ['no envelope at all', new Error('boom'), 'Something went wrong. Please try again.'],
    ['empty object', {}, 'Something went wrong. Please try again.'],
    // Backlog #428: a blob error body (the CSV export) carries no
    // envelope, so the HTTP status is the only signal.
    ['blob 403 falls back to the HTTP status', { isApiError: true, response: { status: 403, data: new Blob(['forbidden']) } }, 'You are not authorized to view the audit log.'],
    ['blob 401 falls back to the HTTP status', { isApiError: true, response: { status: 401, data: new Blob(['unauthorized']) } }, 'Please log in again to view the audit log.'],
    ['blob 400 falls back to the HTTP status', { isApiError: true, response: { status: 400, data: new Blob(['bad filter']) } }, 'That filter is not valid.'],
    ['blob 500 with no envelope message', { isApiError: true, response: { status: 500, data: new Blob(['boom']) } }, 'Something went wrong. Please try again.'],
  ])('%s', (_label, error, expected) => {
    expect(describeAuditLogError(error)).toBe(expected);
  });
});

describe('describeDashboardError', () => {
  // Backlog #287 follow-up: describeDashboardError (src/api/admin.ts
  // 563-578) was the one mapper range with zero coverage — all 26 of
  // its Stryker mutants were NoCoverage in the 2026-10-31 mapper-only
  // report. This matrix mirrors the describeAuditLogError cases above
  // plus the envelope-shape edges that distinguish the optional-chain
  // and ?? mutants: a response without data, and data without a
  // message must both fall through to the generic copy, while a
  // server message on an unknown code is kept verbatim.
  it.each([
    ['forbidden', envelopeError(403, 'forbidden'), 'You are not authorized to view the dashboard.'],
    ['anonymous', envelopeError(401, 'unauthorized'), 'Please log in again to view the dashboard.'],
    ['invalid window', envelopeError(400, 'unknown window'), 'That window is not valid.'],
    ['unknown error keeps the server message', envelopeError(500, 'database unavailable'), 'database unavailable'],
    ['unknown code with an empty message falls back', envelopeError(500, ''), 'Something went wrong. Please try again.'],
    ['response without data falls back', { response: {} }, 'Something went wrong. Please try again.'],
    ['data without a message falls back', { response: { data: { code: 500 } } }, 'Something went wrong. Please try again.'],
    ['no envelope at all', new Error('boom'), 'Something went wrong. Please try again.'],
    ['empty object', {}, 'Something went wrong. Please try again.'],
  ])('%s', (_label, error, expected) => {
    expect(describeDashboardError(error)).toBe(expected);
  });
});

const settlementFixture: SettlementSummary = {
  capturedCents: 35000,
  refundedCents: 5000,
  netCents: 30000,
  totalOrders: 5,
  pendingCount: 1,
  paidCount: 1,
  completedCount: 1,
  cancelledCount: 1,
  refundedCount: 1,
};

describe('useAdminPaymentSettlement', () => {
  afterEach(() => {
    vi.clearAllMocks();
  });

  it('settlement keys hang off [admin, payments] as their own subtree', () => {
    expect(adminPaymentKeys.all).toEqual(['admin', 'payments']);
    expect(adminPaymentKeys.settlement()).toEqual(['admin', 'payments', 'settlement', null, null]);
    expect(adminPaymentKeys.all).not.toEqual(adminUserKeys.all);
    expect(adminPaymentKeys.all).not.toEqual(adminAuditLogKeys.all);
  });

  it('GETs /admin/payments/settlement with no params and unwraps the envelope', async () => {
    getSpy.mockResolvedValueOnce(envelope(settlementFixture));

    const { result } = renderHook(() => useAdminPaymentSettlement(), {
      wrapper: wrapperFor(makeClient()),
    });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    expect(getSpy).toHaveBeenCalledTimes(1);
    expect(getSpy).toHaveBeenCalledWith('/admin/payments/settlement');
    expect(result.current.data).toEqual(settlementFixture);
  });

  it('stays idle when disabled (anonymous / non-admin page guard)', async () => {
    const { result } = renderHook(() => useAdminPaymentSettlement(false), {
      wrapper: wrapperFor(makeClient()),
    });

    expect(result.current.fetchStatus).toBe('idle');
    expect(getSpy).not.toHaveBeenCalled();
  });

  it('propagates the failure shape so the page can render its error state', async () => {
    const failure = {
      isApiError: true,
      response: { status: 403, data: { code: 403, message: 'forbidden', data: null } },
    };
    getSpy.mockRejectedValueOnce(failure);

    const { result } = renderHook(() => useAdminPaymentSettlement(), {
      wrapper: wrapperFor(makeClient()),
    });
    await waitFor(() => expect(result.current.isError).toBe(true));

    expect(result.current.error).toBe(failure);
    expect(result.current.data).toBeUndefined();
  });
});

describe('describeSettlementError', () => {
  it.each([
    ['forbidden', envelopeError(403, 'forbidden'), 'You are not authorized to view the settlement summary.'],
    ['anonymous', envelopeError(401, 'unauthorized'), 'Please log in again to view the settlement summary.'],
    ['unknown error keeps the server message', envelopeError(500, 'database unavailable'), 'database unavailable'],
    ['no envelope at all', new Error('boom'), 'Something went wrong. Please try again.'],
    ['empty object', {}, 'Something went wrong. Please try again.'],
  ])('%s', (_label, error, expected) => {
    expect(describeSettlementError(error)).toBe(expected);
  });
});

const webhookPageFixture: Page<WebhookEventEntry> = {
  content: [
    {
      id: 1,
      eventId: 'evt_1',
      eventType: 'capture.succeeded',
      pspReference: 'cap_1',
      outcome: 'MATCHED',
      createdAt: '2026-01-10T00:00:00Z',
    },
  ],
  totalElements: 1,
  totalPages: 1,
  number: 0,
};

describe('useAdminWebhookEvents', () => {
  afterEach(() => {
    vi.clearAllMocks();
  });

  it('webhook keys hang off the payments subtree', () => {
    expect(adminPaymentKeys.webhooks(0, '')).toEqual(['admin', 'payments', 'webhooks', 0, '']);
    expect(adminPaymentKeys.webhooks(1, 'MISMATCH')).toEqual([
      'admin',
      'payments',
      'webhooks',
      1,
      'MISMATCH',
    ]);
  });

  it('GETs /admin/payments/webhooks paginated and unwraps the envelope', async () => {
    getSpy.mockResolvedValueOnce(envelope(webhookPageFixture));

    const { result } = renderHook(() => useAdminWebhookEvents(0, ''), {
      wrapper: wrapperFor(makeClient()),
    });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    expect(getSpy).toHaveBeenCalledWith('/admin/payments/webhooks', {
      params: { page: 0, size: 20 },
    });
    expect(result.current.data).toEqual(webhookPageFixture);
  });

  it('passes the outcome filter only when set', async () => {
    getSpy.mockResolvedValueOnce(envelope(webhookPageFixture));

    const { result } = renderHook(() => useAdminWebhookEvents(0, 'MISMATCH'), {
      wrapper: wrapperFor(makeClient()),
    });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    expect(getSpy).toHaveBeenCalledWith('/admin/payments/webhooks', {
      params: { page: 0, size: 20, outcome: 'MISMATCH' },
    });
  });

  it('stays idle when disabled (anonymous / non-admin page guard)', async () => {
    const { result } = renderHook(() => useAdminWebhookEvents(0, '', false), {
      wrapper: wrapperFor(makeClient()),
    });

    expect(result.current.fetchStatus).toBe('idle');
    expect(getSpy).not.toHaveBeenCalled();
  });
});

// Webhook replay (backlog #358): POST /admin/payments/webhooks/{id}/replay.
const replayAckFixture: WebhookReplayAck = {
  id: 2,
  eventId: 'evt_new',
  outcome: 'MATCHED',
  duplicate: false,
  applied: true,
  replayCount: 1,
  lastReplayAt: '2026-01-12T00:01:00Z',
};

describe('useReplayWebhookEvent', () => {
  afterEach(() => {
    vi.clearAllMocks();
  });

  it('posts an empty body to /replay, unwraps the ack, and invalidates the webhooks prefix', async () => {
    const queryClient = makeClient();
    const invalidateSpy = vi.spyOn(queryClient, 'invalidateQueries');
    postSpy.mockResolvedValueOnce(envelope(replayAckFixture));

    const { result } = renderHook(() => useReplayWebhookEvent(), {
      wrapper: wrapperFor(queryClient),
    });
    const returned = await result.current.mutateAsync(2);

    expect(postSpy).toHaveBeenCalledWith('/admin/payments/webhooks/2/replay', {});
    expect(returned).toEqual(replayAckFixture);
    // Prefix invalidation of the webhooks subtree, exactly once — every
    // paginated/filtered list variant refetches; settlement and attempts
    // are untouched.
    expect(invalidateSpy).toHaveBeenCalledTimes(1);
    expect(invalidateSpy).toHaveBeenCalledWith({
      queryKey: adminPaymentKeys.webhooksRoot,
    });
    expect(invalidateSpy).not.toHaveBeenCalledWith({ queryKey: adminPaymentKeys.all });
    expect(adminPaymentKeys.webhooksRoot).toEqual(['admin', 'payments', 'webhooks']);
  });

  it('a failed replay invalidates nothing', async () => {
    const queryClient = makeClient();
    const invalidateSpy = vi.spyOn(queryClient, 'invalidateQueries');
    postSpy.mockRejectedValueOnce(new Error('network down'));

    const { result } = renderHook(() => useReplayWebhookEvent(), {
      wrapper: wrapperFor(queryClient),
    });
    await expect(result.current.mutateAsync(2)).rejects.toThrow('network down');

    expect(invalidateSpy).not.toHaveBeenCalled();
  });
});

describe('describeWebhookReplayError', () => {
  it.each([
    [404, 'webhook event not found', 'That webhook event no longer exists.'],
    [
      401,
      'stale webhook event: replay re-verifies the recorded timestamp',
      'That event is too old to replay — replays only cover events inside the signature freshness window.',
    ],
    [401, 'unauthorized', 'Please log in again to replay webhook events.'],
    [403, 'Access Denied', 'You are not authorized to replay webhook events.'],
    [500, 'replay unavailable', 'replay unavailable'],
  ])('maps %s %s to user-facing copy', (code, message, expected) => {
    expect(describeWebhookReplayError(envelopeError(code, message))).toBe(expected);
  });

  it('falls back to the generic copy when the envelope carries no message', () => {
    expect(describeWebhookReplayError({})).toBe('Something went wrong. Please try again.');
  });
});

const attemptPageFixture: Page<PaymentAttemptEntry> = {
  content: [
    {
      id: 7,
      orderId: 42,
      outcome: 'DECLINED',
      idempotencyKey: 'cap_attempt42',
      refundReason: null,
      createdAt: '2026-01-12T00:00:00Z',
    },
  ],
  totalElements: 1,
  totalPages: 1,
  number: 0,
};

describe('useAdminPaymentAttempts', () => {
  afterEach(() => {
    vi.clearAllMocks();
  });

  it('attempt keys hang off the payments subtree', () => {
    expect(adminPaymentKeys.attempts(0, 'DECLINED')).toEqual([
      'admin',
      'payments',
      'attempts',
      0,
      'DECLINED',
    ]);
  });

  it('GETs /admin/payments/attempts paginated and unwraps the envelope', async () => {
    getSpy.mockResolvedValueOnce(envelope(attemptPageFixture));

    const { result } = renderHook(() => useAdminPaymentAttempts(0, 'DECLINED'), {
      wrapper: wrapperFor(makeClient()),
    });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    expect(getSpy).toHaveBeenCalledWith('/admin/payments/attempts', {
      params: { page: 0, size: 20, outcome: 'DECLINED' },
    });
    expect(result.current.data).toEqual(attemptPageFixture);
  });

  it('omits the outcome filter when unset', async () => {
    getSpy.mockResolvedValueOnce(envelope(attemptPageFixture));

    const { result } = renderHook(() => useAdminPaymentAttempts(0, ''), {
      wrapper: wrapperFor(makeClient()),
    });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    expect(getSpy).toHaveBeenCalledWith('/admin/payments/attempts', {
      params: { page: 0, size: 20 },
    });
  });

  it('stays idle when disabled (anonymous / non-admin page guard)', async () => {
    const { result } = renderHook(() => useAdminPaymentAttempts(0, 'DECLINED', false), {
      wrapper: wrapperFor(makeClient()),
    });

    expect(result.current.fetchStatus).toBe('idle');
    expect(getSpy).not.toHaveBeenCalled();
  });
});

describe('describePaymentAttemptsError', () => {
  it.each([
    ['forbidden', envelopeError(403, 'forbidden'), 'You are not authorized to view payment attempts.'],
    ['anonymous', envelopeError(401, 'unauthorized'), 'Please log in again to view payment attempts.'],
    ['invalid filter', envelopeError(400, 'unknown outcome'), 'That filter is not valid.'],
    ['unknown error keeps the server message', envelopeError(500, 'database unavailable'), 'database unavailable'],
    ['no envelope at all', new Error('boom'), 'Something went wrong. Please try again.'],
  ])('%s', (_label, error, expected) => {
    expect(describePaymentAttemptsError(error)).toBe(expected);
  });
});

describe('describeWebhookEventsError', () => {
  it.each([
    ['forbidden', envelopeError(403, 'forbidden'), 'You are not authorized to view webhook events.'],
    ['anonymous', envelopeError(401, 'unauthorized'), 'Please log in again to view webhook events.'],
    ['invalid filter', envelopeError(400, 'unknown outcome'), 'That filter is not valid.'],
    ['unknown error keeps the server message', envelopeError(500, 'database unavailable'), 'database unavailable'],
    ['no envelope at all', new Error('boom'), 'Something went wrong. Please try again.'],
  ])('%s', (_label, error, expected) => {
    expect(describeWebhookEventsError(error)).toBe(expected);
  });
});

describe('formatCents', () => {
  it.each([
    [0, '¥0.00'],
    [999, '¥9.99'],
    [35000, '¥350.00'],
    [30000, '¥300.00'],
  ])('%i cents -> %s', (cents, expected) => {
    expect(formatCents(cents)).toBe(expected);
  });
});

describe('isForbidden', () => {
  it.each([
    ['api 403', { isApiError: true, response: { status: 403 } }, true],
    ['api 401', { isApiError: true, response: { status: 401 } }, false],
    ['api 404', { isApiError: true, response: { status: 404 } }, false],
    ['api error without a response', { isApiError: true }, false],
    ['plain error', new Error('boom'), false],
    ['null', null, false],
    ['undefined', undefined, false],
  ])('%s', (_label, error, expected) => {
    expect(isForbidden(error)).toBe(expected);
  });
});

const payoutPageFixture: Page<AdminPayoutEntry> = {
  content: [
    {
      id: 11,
      orderId: 42,
      sellerId: 7,
      amountCents: 5000,
      adjustmentsCents: 0,
      netCents: 5000,
      status: 'PAYABLE',
      createdAt: '2026-01-12T00:00:00Z',
      payableAt: '2026-01-15T00:00:00Z',
      paidAt: null,
    },
  ],
  totalElements: 1,
  totalPages: 1,
  number: 0,
};

describe('useAdminPayouts', () => {
  afterEach(() => {
    vi.clearAllMocks();
  });

  it('payout keys hang off the payments subtree', () => {
    expect(adminPaymentKeys.payouts(0, 'PAYABLE')).toEqual([
      'admin',
      'payments',
      'payouts',
      0,
      'PAYABLE',
    ]);
    expect(adminPaymentKeys.payouts(1, 'PAID')).toEqual([
      'admin',
      'payments',
      'payouts',
      1,
      'PAID',
    ]);
    expect(adminPaymentKeys.payoutsRoot).toEqual(['admin', 'payments', 'payouts']);
  });

  it('GETs /admin/payouts defaulting to PAYABLE and unwraps the envelope', async () => {
    getSpy.mockResolvedValueOnce(envelope(payoutPageFixture));

    const { result } = renderHook(() => useAdminPayouts(), {
      wrapper: wrapperFor(makeClient()),
    });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    expect(getSpy).toHaveBeenCalledTimes(1);
    expect(getSpy).toHaveBeenCalledWith('/admin/payouts', {
      params: { page: 0, size: 20, status: 'PAYABLE' },
    });
    expect(result.current.data).toEqual(payoutPageFixture);
  });

  it('stays idle when disabled (anonymous / non-admin page guard)', async () => {
    const { result } = renderHook(() => useAdminPayouts(0, 'PAYABLE', false), {
      wrapper: wrapperFor(makeClient()),
    });

    expect(result.current.fetchStatus).toBe('idle');
    expect(getSpy).not.toHaveBeenCalled();
  });

  it('propagates the failure shape so the page can render its error state', async () => {
    const failure = {
      isApiError: true,
      response: { status: 403, data: { code: 403, message: 'forbidden', data: null } },
    };
    getSpy.mockRejectedValueOnce(failure);

    const { result } = renderHook(() => useAdminPayouts(), {
      wrapper: wrapperFor(makeClient()),
    });
    await waitFor(() => expect(result.current.isError).toBe(true));

    expect(result.current.error).toBe(failure);
    expect(result.current.data).toBeUndefined();
  });
});

describe('describeAdminPayoutsError', () => {
  it.each([
    ['forbidden', envelopeError(403, 'forbidden'), 'You are not authorized to view the payout ledger.'],
    ['anonymous', envelopeError(401, 'unauthorized'), 'Please log in again to view the payout ledger.'],
    ['invalid filter', envelopeError(400, 'unknown status'), 'That filter is not valid.'],
    ['unknown error keeps the server message', envelopeError(500, 'database unavailable'), 'database unavailable'],
    ['no envelope at all', new Error('boom'), 'Something went wrong. Please try again.'],
    ['empty object', {}, 'Something went wrong. Please try again.'],
  ])('%s', (_label, error, expected) => {
    expect(describeAdminPayoutsError(error)).toBe(expected);
  });
});

describe('useMarkPayoutPaid', () => {
  afterEach(() => {
    vi.clearAllMocks();
  });

  it('posts an empty body to /mark-paid, unwraps the row, and invalidates the payouts prefix', async () => {
    const queryClient = makeClient();
    const invalidateSpy = vi.spyOn(queryClient, 'invalidateQueries');
    const paidRow: AdminPayoutEntry = {
      ...payoutPageFixture.content[0],
      status: 'PAID',
      paidAt: '2026-01-16T00:00:00Z',
    };
    postSpy.mockResolvedValueOnce(envelope(paidRow));

    const { result } = renderHook(() => useMarkPayoutPaid(), {
      wrapper: wrapperFor(queryClient),
    });
    const returned = await result.current.mutateAsync(11);

    expect(postSpy).toHaveBeenCalledWith('/admin/payouts/11/mark-paid', {});
    expect(returned).toEqual(paidRow);
    // Prefix invalidation of the payouts subtree, exactly once — every
    // paginated/filtered list variant refetches; settlement, webhooks
    // and attempts are untouched.
    expect(invalidateSpy).toHaveBeenCalledTimes(1);
    expect(invalidateSpy).toHaveBeenCalledWith({
      queryKey: adminPaymentKeys.payoutsRoot,
    });
    expect(invalidateSpy).not.toHaveBeenCalledWith({ queryKey: adminPaymentKeys.all });
  });

  it('a failed mark-paid invalidates nothing', async () => {
    const queryClient = makeClient();
    const invalidateSpy = vi.spyOn(queryClient, 'invalidateQueries');
    postSpy.mockRejectedValueOnce(new Error('network down'));

    const { result } = renderHook(() => useMarkPayoutPaid(), {
      wrapper: wrapperFor(queryClient),
    });
    await expect(result.current.mutateAsync(11)).rejects.toThrow('network down');

    expect(invalidateSpy).not.toHaveBeenCalled();
  });
});

describe('describeMarkPayoutPaidError', () => {
  it.each([
    ['unknown payout', envelopeError(404, 'payout not found'), 'That payout no longer exists.'],
    // A 422 is never "already paid" — the re-mark answers 200 — so it
    // can only be a row that is not payable yet.
    ['not payable yet', envelopeError(422, 'payout cannot be marked paid in its current state'), 'That payout cannot be marked paid yet — it is still pending, held, or disputed.'],
    ['forbidden', envelopeError(403, 'forbidden'), 'You are not authorized to mark payouts paid.'],
    ['anonymous', envelopeError(401, 'unauthorized'), 'Please log in again to mark payouts paid.'],
    ['unknown error keeps the server message', envelopeError(500, 'database unavailable'), 'database unavailable'],
    ['no envelope at all', new Error('boom'), 'Something went wrong. Please try again.'],
    ['empty object', {}, 'Something went wrong. Please try again.'],
  ])('%s', (_label, error, expected) => {
    expect(describeMarkPayoutPaidError(error)).toBe(expected);
  });
});
