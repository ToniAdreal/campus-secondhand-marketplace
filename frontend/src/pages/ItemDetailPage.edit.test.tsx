import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { api, setAccessToken } from '../api/client';
import type { AuthUser } from '../api/auth';
import type { Item } from '../api/items';
import { useAuthStore } from '../store/useAuthStore';
import ItemDetailPage from './ItemDetailPage';

const getSpy = vi.spyOn(api, 'get');
const patchSpy = vi.spyOn(api, 'patch');

const buyer: AuthUser = { id: 5, username: 'buyer', email: 'buyer@example.com', roles: ['USER'] };
const seller: AuthUser = { id: 3, username: 'seller', email: 'seller@example.com', roles: ['USER'] };
const admin: AuthUser = { id: 99, username: 'admin', email: 'admin@example.com', roles: ['ADMIN'] };

const fakeItem: Item = {
  id: 7,
  title: 'Used bike',
  description: 'Rides fine',
  priceCents: 12000,
  status: 'AVAILABLE',
  sellerId: 3,
  sellerUsername: 'seller',
  categoryId: 1,
  categoryName: 'Bikes',
  photoUrl: null,
  photos: [],
};

const fakeCategories = [
  { id: 1, name: 'Bikes', slug: 'bikes' },
  { id: 2, name: 'Books', slug: 'books' },
];

// Mutable per-test fixtures: the routed GET mock below reads these,
// so a test changes the listing (or drops its ETag) by assigning
// before rendering.
let currentItem: Item = fakeItem;
let detailEtag: string | null = '"v1"';

function envelope(data: unknown) {
  return { data: { code: 0, message: 'ok', data } } as never;
}

function envelopeWithHeaders(data: unknown, etag: string | null) {
  return {
    data: { code: 0, message: 'ok', data },
    headers: etag === null ? undefined : new Headers({ etag }),
  } as never;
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
          <Route path="/items/:id" element={<ItemDetailPage />} />
          <Route path="/login" element={<div>login probe</div>} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe('ItemDetailPage edit listing (backlog #436)', () => {
  beforeEach(() => {
    currentItem = fakeItem;
    detailEtag = '"v1"';
    // synchronous reset — store logout() now calls the server (would pollute spies)
    useAuthStore.setState({ user: null });
    setAccessToken(null);
    // Routed mock: the detail GET carries the strong ETag, the
    // categories GET answers the taxonomy, everything else (price
    // history, similar rail, message thread) answers an empty page.
    getSpy.mockImplementation((url: string) => {
      if (url === '/items/7') return Promise.resolve(envelopeWithHeaders(currentItem, detailEtag));
      if (url === '/categories') return Promise.resolve(envelope(fakeCategories));
      return Promise.resolve(
        envelope({ content: [], totalElements: 0, totalPages: 0, number: 0 }),
      );
    });
    patchSpy.mockImplementation(() =>
      Promise.resolve(envelope({ ...currentItem })),
    );
  });

  afterEach(() => {
    cleanup(); // vitest runs with globals off, so RTL's auto-cleanup is not registered
    vi.clearAllMocks();
  });

  async function openEditAs(user: AuthUser) {
    useAuthStore.setState({ user });
    renderAt('/items/7');
    await waitFor(() => expect(screen.getByText('Used bike')).toBeTruthy());
    fireEvent.click(screen.getByRole('button', { name: 'Edit listing' }));
    await waitFor(() => expect(screen.getByLabelText('Title')).toBeTruthy());
  }

  it('a buyer and an anonymous visitor see no Edit button; the seller and an admin do', async () => {
    useAuthStore.setState({ user: buyer });
    const { unmount } = renderAt('/items/7');
    await waitFor(() => expect(screen.getByText('Used bike')).toBeTruthy());
    expect(screen.queryByRole('button', { name: 'Edit listing' })).toBeNull();
    unmount();
    cleanup();

    useAuthStore.setState({ user: null });
    const { unmount: unmountAnon } = renderAt('/items/7');
    await waitFor(() => expect(screen.getByText('Used bike')).toBeTruthy());
    expect(screen.queryByRole('button', { name: 'Edit listing' })).toBeNull();
    unmountAnon();
    cleanup();

    useAuthStore.setState({ user: admin });
    renderAt('/items/7');
    await waitFor(() => expect(screen.getByText('Used bike')).toBeTruthy());
    expect(screen.getByRole('button', { name: 'Edit listing' })).toBeTruthy();
  });

  it('the form opens prefilled from the listing and Save stays disabled until something changes', async () => {
    await openEditAs(seller);

    // The category options arrive on the async taxonomy query; the
    // select only carries the listing's category once they land.
    await waitFor(() =>
      expect(screen.getByRole('option', { name: 'Bikes' })).toBeTruthy(),
    );

    expect((screen.getByLabelText('Title') as HTMLInputElement).value).toBe('Used bike');
    expect((screen.getByLabelText(/Description/) as HTMLTextAreaElement).value).toBe(
      'Rides fine',
    );
    expect((screen.getByLabelText('Price (USD)') as HTMLInputElement).value).toBe('120.00');
    expect((screen.getByLabelText(/Category/) as HTMLSelectElement).value).toBe('1');
    expect(
      (screen.getByRole('button', { name: 'Save changes' }) as HTMLButtonElement).disabled,
    ).toBe(true);
    expect(patchSpy).not.toHaveBeenCalled();
  });

  it('a blank title shows the create-form copy and fires no PATCH', async () => {
    await openEditAs(seller);

    fireEvent.change(screen.getByLabelText('Title'), { target: { value: '   ' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save changes' }));

    await waitFor(() => expect(screen.getByText('Title is required.')).toBeTruthy());
    expect(patchSpy).not.toHaveBeenCalled();
  });

  it('a stale ETag answers the #425 copy, sends If-Match and applies nothing', async () => {
    patchSpy.mockRejectedValueOnce(
      apiFailure(412, 'listing was modified — reload and retry'),
    );
    await openEditAs(seller);

    fireEvent.change(screen.getByLabelText('Title'), { target: { value: 'Used road bike' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save changes' }));

    // `alert` is a name-prohibited role, so the copy is asserted on
    // the element's text (the codebase convention) rather than a
    // getByRole name match, which can never match.
    await waitFor(() => expect(screen.getByRole('alert')).toBeTruthy());
    expect(screen.getByRole('alert').textContent).toContain('modified — reload and retry');
    expect(patchSpy).toHaveBeenCalledWith(
      '/items/7',
      { title: 'Used road bike' },
      { headers: { 'If-Match': '"v1"' } },
    );
    // The form stays open on the 412 so the seller can reload and retry.
    expect(screen.getByLabelText('Title')).toBeTruthy();
  });

  it('a 422 answers the price-lock copy', async () => {
    patchSpy.mockRejectedValueOnce(
      apiFailure(422, 'price is locked while the listing has a buyer'),
    );
    await openEditAs(seller);

    fireEvent.change(screen.getByLabelText('Price (USD)'), { target: { value: '99.00' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save changes' }));

    // `alert` is a name-prohibited role: assert the copy on the
    // element's text (the codebase convention), not a getByRole name
    // match, which can never match.
    await waitFor(() => expect(screen.getByRole('alert')).toBeTruthy());
    expect(screen.getByRole('alert').textContent).toContain('price is locked');
  });

  it('a successful save sends only the changed fields, closes the form and refetches the detail', async () => {
    await openEditAs(seller);

    fireEvent.change(screen.getByLabelText('Title'), { target: { value: 'Used road bike' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save changes' }));

    await waitFor(() => expect(patchSpy).toHaveBeenCalled());
    expect(patchSpy).toHaveBeenCalledWith(
      '/items/7',
      { title: 'Used road bike' },
      { headers: { 'If-Match': '"v1"' } },
    );
    // Success closes the form; the invalidated ['items'] subtree
    // refetches the detail (a second GET /items/7).
    await waitFor(() => expect(screen.queryByLabelText('Title')).toBeNull());
    await waitFor(() =>
      expect(getSpy.mock.calls.filter((call) => call[0] === '/items/7').length).toBeGreaterThan(
        1,
      ),
    );
  });

  it('a missing ETag keeps the edit unconditional', async () => {
    detailEtag = null;
    await openEditAs(seller);

    fireEvent.change(screen.getByLabelText('Title'), { target: { value: 'Used road bike' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save changes' }));

    await waitFor(() => expect(patchSpy).toHaveBeenCalled());
    expect(patchSpy).toHaveBeenCalledWith(
      '/items/7',
      { title: 'Used road bike' },
      undefined,
    );
  });

  it('a RESERVED listing locks the price field and a title-only save sends no price', async () => {
    currentItem = { ...fakeItem, status: 'RESERVED' };
    await openEditAs(seller);

    const priceInput = screen.getByLabelText('Price (USD)') as HTMLInputElement;
    expect(priceInput.disabled).toBe(true);
    expect(
      screen.getByText('The price is locked while this listing has a buyer.'),
    ).toBeTruthy();

    fireEvent.change(screen.getByLabelText('Title'), { target: { value: 'Used road bike' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save changes' }));

    await waitFor(() => expect(patchSpy).toHaveBeenCalled());
    expect(patchSpy).toHaveBeenCalledWith(
      '/items/7',
      { title: 'Used road bike' },
      { headers: { 'If-Match': '"v1"' } },
    );
  });
});
