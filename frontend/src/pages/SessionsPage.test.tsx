import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { api, getAccessToken, setAccessToken } from '../api/client';
import type { AuthSession, AuthUser, LoginEvent, TrustedDevice } from '../api/auth';
import { useAuthStore } from '../store/useAuthStore';
import SessionsPage from './SessionsPage';

const getSpy = vi.spyOn(api, 'get');
const deleteSpy = vi.spyOn(api, 'delete');
const postSpy = vi.spyOn(api, 'post');
const confirmSpy = vi.spyOn(window, 'confirm');

const user: AuthUser = { id: 5, username: 'toni', email: 'toni@example.com', roles: ['USER'] };

const currentSession: AuthSession = {
  id: 'family-current',
  userAgent: 'Mozilla/5.0 (X11; Linux x86_64) Chrome/126.0',
  ipAddress: '203.0.113.7',
  createdAt: '2026-10-08T01:00:00Z',
  lastActiveAt: '2026-10-09T01:30:00Z',
  current: true,
};

// a pre-capture session: no User-Agent was stored, so the page must fall
// back to "Unknown device" instead of rendering a blank label
const otherSession: AuthSession = {
  id: 'family-other',
  userAgent: null,
  ipAddress: '198.51.100.23',
  createdAt: '2026-10-07T12:00:00Z',
  lastActiveAt: '2026-10-08T12:00:00Z',
  current: false,
};

const successEvent: LoginEvent = {
  id: 11,
  outcome: 'SUCCESS',
  identifier: 'toni',
  ipAddress: '203.0.113.7',
  userAgent: 'Mozilla/5.0 (X11; Linux x86_64) Chrome/126.0',
  createdAt: '2026-10-09T02:00:00Z',
};

// a failed attempt whose client sent no User-Agent and whose IP was not
// captured: the history row must fall back like the session rows do
const failedEvent: LoginEvent = {
  id: 10,
  outcome: 'BAD_PASSWORD',
  identifier: 'toni',
  ipAddress: null,
  userAgent: null,
  createdAt: '2026-10-09T01:00:00Z',
};

function envelope(data: unknown) {
  return { data: { code: 0, message: 'ok', data } } as never;
}

const trustedDevice: TrustedDevice = {
  id: 7,
  userAgent: 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) Safari/605.1',
  ipAddress: '192.0.2.44',
  createdAt: '2026-10-08T09:00:00Z',
  lastUsedAt: null,
  expiresAt: '2026-11-07T09:00:00Z',
};

function historyPage(content: LoginEvent[]) {
  return { content, totalElements: content.length, totalPages: 1, number: 0 };
}

/** Routes the page's GETs: sessions list vs login-history page vs trusted devices. */
function mockGets(history: LoginEvent[], trusted: TrustedDevice[] = []) {
  getSpy.mockImplementation(((path: string) => {
    if (path === '/auth/login-history') {
      return Promise.resolve(envelope(historyPage(history)));
    }
    if (path === '/auth/trusted-devices') {
      return Promise.resolve(envelope(trusted));
    }
    return Promise.resolve(envelope([currentSession, otherSession]));
  }) as never);
}

function apiFailure(status: number, message: string) {
  return {
    isApiError: true,
    response: { status, data: { code: status, message, data: null } },
  };
}

function renderAt(initialEntry: string) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return render(
    <QueryClientProvider client={queryClient}>
      <MemoryRouter initialEntries={[initialEntry]}>
        <Routes>
          <Route path="/settings/sessions" element={<SessionsPage />} />
          <Route path="/settings" element={<div>settings page stub</div>} />
          <Route path="/login" element={<div>login page stub</div>} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe('SessionsPage', () => {
  beforeEach(() => {
    // synchronous reset — store logout() calls the server (would pollute spies)
    useAuthStore.setState({ user });
    setAccessToken('tok');
    confirmSpy.mockReturnValue(true);
  });

  afterEach(() => {
    cleanup(); // vitest runs with globals off, so RTL's auto-cleanup is not registered
    vi.clearAllMocks();
  });

  it('renders the session list with device, IP, last-active and the current flag', async () => {
    getSpy.mockResolvedValue(envelope([currentSession, otherSession]));
    renderAt('/settings/sessions');

    // both rows render: the raw User-Agent as the device label, and the
    // "Unknown device" fallback for the session with no stored label
    await waitFor(() =>
      expect(screen.getByText('Mozilla/5.0 (X11; Linux x86_64) Chrome/126.0')).toBeTruthy(),
    );
    expect(screen.getByText('Unknown device')).toBeTruthy();
    expect(screen.getByText((content) => content.includes('203.0.113.7'))).toBeTruthy();
    expect(screen.getByText((content) => content.includes('198.51.100.23'))).toBeTruthy();
    expect(screen.getAllByText((content) => content.startsWith('Last active:'))).toHaveLength(2);

    // exactly one row is flagged as this device — the current session
    expect(screen.getAllByText('This device')).toHaveLength(1);

    expect(getSpy).toHaveBeenCalledWith('/auth/sessions');
  });

  it('states the concurrent-session cap and the oldest-session eviction (#191)', async () => {
    getSpy.mockResolvedValue(envelope([currentSession]));
    renderAt('/settings/sessions');

    await waitFor(() =>
      expect(screen.getByText((content) => content.includes('at most 5 devices'))).toBeTruthy(),
    );
    expect(
      screen.getByText((content) => content.includes('signs out your oldest session')),
    ).toBeTruthy();
  });

  it('revoking another session fires DELETE and drops only that row', async () => {
    getSpy.mockResolvedValueOnce(envelope([currentSession, otherSession]));
    // the post-revoke refetch (invalidation) sees the surviving list
    getSpy.mockResolvedValue(envelope([currentSession]));
    deleteSpy.mockResolvedValue(envelope(null));
    renderAt('/settings/sessions');

    await waitFor(() => expect(screen.getByText('Unknown device')).toBeTruthy());
    fireEvent.click(screen.getByRole('button', { name: 'Revoke session on Unknown device' }));

    await waitFor(() =>
      expect(deleteSpy).toHaveBeenCalledWith('/auth/sessions/family-other'),
    );
    // the revoked row is gone; the current session's row survives, and no
    // confirmation was needed for a non-current session
    await waitFor(() => expect(screen.queryByText('Unknown device')).toBeNull());
    expect(screen.getByText('Mozilla/5.0 (X11; Linux x86_64) Chrome/126.0')).toBeTruthy();
    expect(confirmSpy).not.toHaveBeenCalled();
    // still signed in on this device — no logout call, user intact
    expect(postSpy).not.toHaveBeenCalled();
    expect(useAuthStore.getState().user).toEqual(user);
  });

  it('revoking the current session asks first; declining fires no request', async () => {
    getSpy.mockResolvedValue(envelope([currentSession, otherSession]));
    confirmSpy.mockReturnValue(false);
    renderAt('/settings/sessions');

    await waitFor(() =>
      expect(screen.getByText('Mozilla/5.0 (X11; Linux x86_64) Chrome/126.0')).toBeTruthy(),
    );
    fireEvent.click(
      screen.getByRole('button', { name: /Revoke session on Mozilla/ }),
    );

    expect(confirmSpy).toHaveBeenCalledTimes(1);
    expect(deleteSpy).not.toHaveBeenCalled();
    // still on the page, still signed in
    expect(screen.queryByText('login page stub')).toBeNull();
    expect(useAuthStore.getState().user).toEqual(user);
  });

  it('revoking the current session (confirmed) signs this tab out to /login', async () => {
    getSpy.mockResolvedValue(envelope([currentSession, otherSession]));
    deleteSpy.mockResolvedValue(envelope(null));
    renderAt('/settings/sessions');

    await waitFor(() =>
      expect(screen.getByText('Mozilla/5.0 (X11; Linux x86_64) Chrome/126.0')).toBeTruthy(),
    );
    fireEvent.click(
      screen.getByRole('button', { name: /Revoke session on Mozilla/ }),
    );

    await waitFor(() =>
      expect(deleteSpy).toHaveBeenCalledWith('/auth/sessions/family-current'),
    );
    // local state cleared and bounced to /login — WITHOUT the all-sessions
    // server logout (the other session must survive)
    await waitFor(() => expect(screen.getByText('login page stub')).toBeTruthy());
    expect(useAuthStore.getState().user).toBeNull();
    expect(getAccessToken()).toBeNull();
    expect(postSpy).not.toHaveBeenCalled();
  });

  it('hides the revoke-all-others button when only one session exists', async () => {
    getSpy.mockResolvedValue(envelope([currentSession]));
    renderAt('/settings/sessions');

    await waitFor(() =>
      expect(screen.getByText('Mozilla/5.0 (X11; Linux x86_64) Chrome/126.0')).toBeTruthy(),
    );
    expect(screen.queryByRole('button', { name: 'Revoke all other sessions' })).toBeNull();
  });

  it('revoke-all-others posts, reports the count and refetches the surviving list', async () => {
    getSpy.mockResolvedValueOnce(envelope([currentSession, otherSession]));
    // the post-revoke refetch (invalidation) sees only the current session
    getSpy.mockResolvedValue(envelope([currentSession]));
    postSpy.mockResolvedValue(envelope({ revokedCount: 1 }));
    renderAt('/settings/sessions');

    await waitFor(() => expect(screen.getByText('Unknown device')).toBeTruthy());
    fireEvent.click(screen.getByRole('button', { name: 'Revoke all other sessions' }));

    await waitFor(() =>
      expect(postSpy).toHaveBeenCalledWith('/auth/sessions/revoke-others'),
    );
    // the server's count is reported and the revoked row disappears after
    // the refetch; this device stays signed in (no logout, user intact)
    await waitFor(() =>
      expect(
        screen.getByText('Revoked 1 other session. This device stays signed in.'),
      ).toBeTruthy(),
    );
    await waitFor(() => expect(screen.queryByText('Unknown device')).toBeNull());
    expect(screen.getByText('Mozilla/5.0 (X11; Linux x86_64) Chrome/126.0')).toBeTruthy();
    expect(useAuthStore.getState().user).toEqual(user);
  });

  it('revoke-all-others failure shows the envelope message and keeps the list', async () => {
    getSpy.mockResolvedValue(envelope([currentSession, otherSession]));
    postSpy.mockRejectedValue(apiFailure(500, 'revoke failed'));
    renderAt('/settings/sessions');

    await waitFor(() => expect(screen.getByText('Unknown device')).toBeTruthy());
    fireEvent.click(screen.getByRole('button', { name: 'Revoke all other sessions' }));

    await waitFor(() => expect(screen.getByRole('alert').textContent).toContain('revoke failed'));
    expect(screen.getByText('Unknown device')).toBeTruthy();
    expect(useAuthStore.getState().user).toEqual(user);
  });

  it('bounces anonymous users to /login without firing any request', () => {
    useAuthStore.setState({ user: null });
    renderAt('/settings/sessions');

    expect(screen.getByText('login page stub')).toBeTruthy();
    expect(getSpy).not.toHaveBeenCalled();
    expect(deleteSpy).not.toHaveBeenCalled();
  });

  it('a 401 mid-session redirects to /login', async () => {
    getSpy.mockRejectedValue(apiFailure(401, 'invalid or expired credential'));
    renderAt('/settings/sessions');

    await waitFor(() => expect(screen.getByText('login page stub')).toBeTruthy());
  });

  it('shows the empty state when the caller has no live sessions', async () => {
    getSpy.mockResolvedValue(envelope([]));
    renderAt('/settings/sessions');

    await waitFor(() => expect(screen.getByText('No active sessions.')).toBeTruthy());
  });

  it('renders the login history section with outcome, device, IP and time', async () => {
    mockGets([successEvent, failedEvent]);
    renderAt('/settings/sessions');

    await waitFor(() => expect(screen.getByText('Login history')).toBeTruthy());
    await waitFor(() => expect(screen.getByText('SUCCESS')).toBeTruthy());
    expect(screen.getByText('BAD_PASSWORD')).toBeTruthy();
    // the failed attempt's row falls back to "Unknown device" / "Unknown IP"
    // (the sessions list's other row accounts for the second occurrence —
    // its label is the bare text, the history row's carries a "Device:" prefix)
    expect(
      screen.getAllByText((content) => content.includes('Unknown device')),
    ).toHaveLength(2);
    expect(screen.getByText((content) => content.includes('Unknown IP'))).toBeTruthy();
    expect(screen.getAllByText((content) => content.startsWith('Time:'))).toHaveLength(2);

    // the first page is requested with the documented page params
    expect(getSpy).toHaveBeenCalledWith('/auth/login-history', {
      params: { page: 0, size: 20 },
    });
  });

  it('renders the trusted devices section with device, IP and expiry (backlog #199)', async () => {
    mockGets([], [trustedDevice]);
    renderAt('/settings/sessions');

    await waitFor(() => expect(screen.getByText('Trusted devices')).toBeTruthy());
    await waitFor(() =>
      expect(
        screen.getByText('Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) Safari/605.1'),
      ).toBeTruthy(),
    );
    expect(screen.getByText((content) => content.includes('192.0.2.44'))).toBeTruthy();
    expect(screen.getByText((content) => content.startsWith('Expires:'))).toBeTruthy();
    // never used yet — the row says so instead of rendering a bogus date
    expect(screen.getByText((content) => content.includes('Not used yet'))).toBeTruthy();
    expect(getSpy).toHaveBeenCalledWith('/auth/trusted-devices');
  });

  it('shows the trusted-devices empty state when nothing was trusted (backlog #199)', async () => {
    mockGets([]);
    renderAt('/settings/sessions');

    await waitFor(() => expect(screen.getByText('No trusted devices.')).toBeTruthy());
  });

  it('revoking a trusted device DELETEs it and drops the row (backlog #199)', async () => {
    let revoked = false;
    getSpy.mockImplementation(((path: string) => {
      if (path === '/auth/login-history') {
        return Promise.resolve(envelope(historyPage([])));
      }
      if (path === '/auth/trusted-devices') {
        // the post-revoke refetch (invalidation) sees the surviving list
        return Promise.resolve(envelope(revoked ? [] : [trustedDevice]));
      }
      return Promise.resolve(envelope([currentSession, otherSession]));
    }) as never);
    deleteSpy.mockImplementation((() => {
      revoked = true;
      return Promise.resolve(envelope(null));
    }) as never);
    renderAt('/settings/sessions');

    await waitFor(() =>
      expect(
        screen.getByText('Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) Safari/605.1'),
      ).toBeTruthy(),
    );
    fireEvent.click(
      screen.getByRole('button', {
        name: 'Revoke trusted device Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) Safari/605.1',
      }),
    );

    await waitFor(() => expect(deleteSpy).toHaveBeenCalledWith('/auth/trusted-devices/7'));
    await waitFor(() =>
      expect(
        screen.queryByText('Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) Safari/605.1'),
      ).toBeNull(),
    );
    // revoking trust never signs anyone out — the sessions stay untouched
    expect(useAuthStore.getState().user).toEqual(user);
  });

  it('"Load more" appends the older login-history page; the control hides at the last page (backlog #440)', async () => {
    const olderEvent: LoginEvent = {
      id: 9,
      outcome: 'LOCKED',
      identifier: 'toni',
      ipAddress: '192.0.2.9',
      userAgent: 'OlderBrowser/1.0',
      createdAt: '2026-10-01T01:00:00Z',
    };
    getSpy.mockImplementation(((path: string, config?: { params?: { page?: number } }) => {
      if (path === '/auth/login-history') {
        const page = config?.params?.page ?? 0;
        return Promise.resolve(
          envelope(
            page === 0
              ? { content: [successEvent], totalElements: 2, totalPages: 2, number: 0 }
              : { content: [olderEvent], totalElements: 2, totalPages: 2, number: 1 },
          ),
        );
      }
      if (path === '/auth/trusted-devices') {
        return Promise.resolve(envelope([]));
      }
      return Promise.resolve(envelope([currentSession]));
    }) as never);
    renderAt('/settings/sessions');

    // first page renders newest-first; the older row is not there yet
    await waitFor(() => expect(screen.getByText('SUCCESS')).toBeTruthy());
    expect(screen.queryByText('LOCKED')).toBeNull();

    fireEvent.click(screen.getByRole('button', { name: 'Load more' }));

    // second page appends below and the control disappears at the end
    await waitFor(() => expect(screen.getByText('LOCKED')).toBeTruthy());
    expect(getSpy).toHaveBeenCalledWith('/auth/login-history', {
      params: { page: 1, size: 20 },
    });
    await waitFor(() =>
      expect(screen.queryByRole('button', { name: 'Load more' })).toBeNull(),
    );
  });

  it('shows the login-history empty state when no attempt was recorded', async () => {
    mockGets([]);
    renderAt('/settings/sessions');

    await waitFor(() => expect(screen.getByText('No login history yet.')).toBeTruthy());
  });

  it('a login-history failure shows the envelope message and keeps the sessions list', async () => {
    getSpy.mockImplementation(((path: string) => {
      if (path === '/auth/login-history') {
        return Promise.reject(apiFailure(500, 'history failed'));
      }
      return Promise.resolve(envelope([currentSession, otherSession]));
    }) as never);
    renderAt('/settings/sessions');

    await waitFor(() => expect(screen.getByRole('alert').textContent).toContain('history failed'));
    expect(screen.getByText('Mozilla/5.0 (X11; Linux x86_64) Chrome/126.0')).toBeTruthy();
    expect(useAuthStore.getState().user).toEqual(user);
  });

  describe('step-up re-auth for revoke-others (backlog #218)', () => {
    const stepUpMessage =
      'Sensitive action requires re-authentication: re-authentication required';

    it('opens the re-auth dialog on the 403 step-up envelope and retries exactly once after proving', async () => {
      getSpy.mockResolvedValueOnce(envelope([currentSession, otherSession]));
      // the post-retry refetch (invalidation) sees only the current session
      getSpy.mockResolvedValue(envelope([currentSession]));
      postSpy
        .mockRejectedValueOnce(apiFailure(403, stepUpMessage))
        .mockResolvedValueOnce(
          envelope({ accessToken: 'fresh-token', tokenType: 'Bearer', expiresInSeconds: 900 }),
        )
        .mockResolvedValue(envelope({ revokedCount: 1 }));
      renderAt('/settings/sessions');

      await waitFor(() => expect(screen.getByText('Unknown device')).toBeTruthy());
      fireEvent.click(screen.getByRole('button', { name: 'Revoke all other sessions' }));

      // the step-up dialog opens instead of an error banner
      await waitFor(() => expect(screen.getByRole('dialog')).toBeTruthy());
      expect(screen.queryByRole('alert')).toBeNull();

      fireEvent.change(screen.getByLabelText('Current password'), {
        target: { value: 'pw' },
      });
      fireEvent.click(screen.getByRole('button', { name: 'Verify' }));

      // proof posted, token swapped, gated action retried exactly once
      await waitFor(() =>
        expect(postSpy).toHaveBeenCalledWith('/auth/step-up', { currentPassword: 'pw' }),
      );
      expect(getAccessToken()).toBe('fresh-token');
      await waitFor(() =>
        expect(
          screen.getByText('Revoked 1 other session. This device stays signed in.'),
        ).toBeTruthy(),
      );
      expect(postSpy).toHaveBeenCalledTimes(3); // attempt + proof + the single retry
      expect(screen.queryByRole('dialog')).toBeNull();
    });

    it('a second step-up 403 on the retry surfaces as an error instead of reopening the dialog', async () => {
      getSpy.mockResolvedValue(envelope([currentSession, otherSession]));
      postSpy
        .mockRejectedValueOnce(apiFailure(403, stepUpMessage))
        .mockResolvedValueOnce(
          envelope({ accessToken: 'fresh-token', tokenType: 'Bearer', expiresInSeconds: 900 }),
        )
        .mockRejectedValue(apiFailure(403, stepUpMessage));
      renderAt('/settings/sessions');

      await waitFor(() => expect(screen.getByText('Unknown device')).toBeTruthy());
      fireEvent.click(screen.getByRole('button', { name: 'Revoke all other sessions' }));
      await waitFor(() => expect(screen.getByRole('dialog')).toBeTruthy());

      fireEvent.change(screen.getByLabelText('Current password'), {
        target: { value: 'pw' },
      });
      fireEvent.click(screen.getByRole('button', { name: 'Verify' }));

      // exactly one retry happened; its 403 surfaces verbatim, no dialog loop
      await waitFor(() =>
        expect(screen.getByRole('alert').textContent).toContain('re-authentication required'),
      );
      expect(postSpy).toHaveBeenCalledTimes(3);
      expect(screen.queryByRole('dialog')).toBeNull();
    });

    it('shows the code field in the dialog when the account has 2FA enabled', async () => {
      useAuthStore.setState({ user: { ...user, totpEnabled: true } });
      getSpy.mockResolvedValue(envelope([currentSession, otherSession]));
      postSpy.mockRejectedValue(apiFailure(403, stepUpMessage));
      renderAt('/settings/sessions');

      await waitFor(() => expect(screen.getByText('Unknown device')).toBeTruthy());
      fireEvent.click(screen.getByRole('button', { name: 'Revoke all other sessions' }));

      await waitFor(() => expect(screen.getByRole('dialog')).toBeTruthy());
      expect(screen.getByLabelText('Two-factor code')).toBeTruthy();
    });

    it('cancelling the dialog leaves the action unretried and shows no error', async () => {
      getSpy.mockResolvedValue(envelope([currentSession, otherSession]));
      postSpy.mockRejectedValue(apiFailure(403, stepUpMessage));
      renderAt('/settings/sessions');

      await waitFor(() => expect(screen.getByText('Unknown device')).toBeTruthy());
      fireEvent.click(screen.getByRole('button', { name: 'Revoke all other sessions' }));
      await waitFor(() => expect(screen.getByRole('dialog')).toBeTruthy());

      fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));

      await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
      expect(postSpy).toHaveBeenCalledTimes(1); // only the original attempt
      expect(screen.queryByRole('alert')).toBeNull();
      expect(getAccessToken()).toBe('tok');
    });
  });
});
