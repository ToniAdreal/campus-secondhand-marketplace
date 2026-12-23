import { type FormEvent, useState } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { useCategories } from '../api/categories';
import {
  describeMarkSoldError,
  describeUpdateItemError,
  listingPhotoUrls,
  useItem,
  useMarkSold,
  usePriceHistory,
  useSimilarItems,
  useUpdateItem,
} from '../api/items';
import { describeOfferError, useCreateOffer } from '../api/offers';
import { describeOrderError, useCreateOrder } from '../api/orders';
import {
  REPORT_REASONS,
  describeReportError,
  useCreateReport,
  type ReportReason,
} from '../api/reports';
import { useAuthStore } from '../store/useAuthStore';
import AddToCartButton from '../components/AddToCartButton';
import FavoriteButton from '../components/FavoriteButton';
import GalleryOrderEditor from '../components/GalleryOrderEditor';
import ListingGallery from '../components/ListingGallery';
import ListingPhoto from '../components/ListingPhoto';
import { ListingDetailSkeleton } from '../components/ListingSkeleton';
import MessageThread from '../components/MessageThread';

export default function ItemDetailPage() {
  const { id } = useParams();
  const navigate = useNavigate();
  const user = useAuthStore((s) => s.user);
  const { data, isLoading, isError } = useItem(Number(id));
  // Price history (backlog #201): the listing's price timeline under
  // the current price. A failed read (e.g. the listing was withdrawn —
  // 404) or an empty timeline hides the section entirely.
  const { data: priceHistory } = usePriceHistory(Number(id));
  // Similar listings (backlog #202): same-category AVAILABLE listings
  // in the backend's pinned order. A failed read or an empty rail
  // hides the section entirely — the detail page is never blocked by
  // its rail.
  const { data: similarItems } = useSimilarItems(Number(id));
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const createOrder = useCreateOrder();
  const markSold = useMarkSold();
  // Edit listing (backlog #436): the form opens prefilled from the
  // loaded listing and only fires the categories query while open.
  // The fields initialise on open (not on mount) so a refetch landing
  // mid-edit never clobbers typed values, and reopening picks up the
  // fresh values.
  const [editOpen, setEditOpen] = useState(false);
  const [editTitle, setEditTitle] = useState('');
  const [editDescription, setEditDescription] = useState('');
  const [editPrice, setEditPrice] = useState('');
  const [editCategoryId, setEditCategoryId] = useState('');
  const [editFieldErrors, setEditFieldErrors] = useState<Record<string, string>>({});
  const [editError, setEditError] = useState<string | null>(null);
  const updateItem = useUpdateItem();
  const categoriesQuery = useCategories({ enabled: editOpen });
  // Report dialog (backlog #160): local form state — reason defaults to
  // the first allowlisted value so the select always carries a valid
  // backend enum; on success the dialog is replaced by a plain
  // confirmation note (no auto-hide exists — a human ADMIN decides).
  const [reportOpen, setReportOpen] = useState(false);
  const [reportReason, setReportReason] = useState<ReportReason>('SPAM');
  const [reportNote, setReportNote] = useState('');
  const [reportError, setReportError] = useState<string | null>(null);
  const [reportDone, setReportDone] = useState(false);
  const createReport = useCreateReport();
  // Price offer (backlog #168): the amount is typed in yuan and sent in
  // cents, mirroring the create-listing form's money handling. One live
  // offer per buyer+listing server-side — a second submit answers 409
  // and the copy says so; success swaps the form for a plain note.
  const [offerYuan, setOfferYuan] = useState('');
  const [offerError, setOfferError] = useState<string | null>(null);
  const [offerDone, setOfferDone] = useState(false);
  const createOffer = useCreateOffer();

  if (isLoading) return <ListingDetailSkeleton />;
  if (isError || !data) return <p className="text-red-600">Item not found.</p>;

  // useItem returns the listing plus the detail GET's strong ETag
  // (#166); the edit form sends it back as If-Match (#436).
  const item = data.item;
  const etag = data.etag;

  const isSeller = user !== null && user.id === item.sellerId;
  const isAdmin = user !== null && user.roles.includes('ADMIN');
  const canBuy = user !== null && !isSeller && item.status === 'AVAILABLE';
  // Mirrors the backend's ItemSecurity.canMarkSold: the listing's seller or
  // an ADMIN may mark it SOLD. SOLD is terminal server-side, so the button
  // is only offered on AVAILABLE/RESERVED listings.
  const canMarkSold =
    user !== null &&
    (isSeller || isAdmin) &&
    (item.status === 'AVAILABLE' || item.status === 'RESERVED');
  // Edit (backlog #436): mirrors the backend's ItemSecurity.canEdit —
  // the listing's seller or an ADMIN, on any status (title, description
  // and category stay editable everywhere; only the price locks).
  const canEdit = user !== null && (isSeller || isAdmin);
  // Price lock (backlog #77): a RESERVED or SOLD listing has a buyer
  // whose order snapshotted the price, so the price field is disabled
  // and the 422 the server would answer is never reachable from here —
  // the mapper still covers it for a status flip mid-edit.
  const priceLocked = item.status === 'RESERVED' || item.status === 'SOLD';
  // Mirrors the backend's ItemSecurity.canAttachPhoto (which guards the
  // reorder endpoint): the listing's seller or an ADMIN may reorder the
  // gallery — and only when there is an order to change (2+ photos).
  const canReorderPhotos =
    user !== null && (isSeller || isAdmin) && item.photos.length > 1;

  const handleBuy = () => {
    setErrorMessage(null);
    createOrder.mutate(item.id, {
      onSuccess: (order) => navigate(`/orders/${order.id}`),
      onError: (error) => setErrorMessage(describeOrderError(error)),
    });
  };

  // Mirrors the backend rule: any signed-in user except the seller may
  // report (the seller reporting their own listing is a 422 server-side).
  const canReport = user !== null && !isSeller;

  const handleOffer = () => {
    setOfferError(null);
    const priceCents = Math.round(Number(offerYuan) * 100);
    if (!Number.isFinite(priceCents) || priceCents <= 0) {
      setOfferError('Please enter a price above ¥0.');
      return;
    }
    createOffer.mutate(
      { itemId: item.id, priceCents },
      {
        onSuccess: () => setOfferDone(true),
        onError: (error) => setOfferError(describeOfferError(error)),
      },
    );
  };

  const handleReport = () => {
    setReportError(null);
    createReport.mutate(
      { itemId: item.id, reason: reportReason, note: reportNote },
      {
        onSuccess: () => {
          setReportOpen(false);
          setReportDone(true);
        },
        onError: (error) => setReportError(describeReportError(error)),
      },
    );
  };

  const handleMarkSold = () => {
    setErrorMessage(null);
    // SOLD is terminal on the backend (no onward transition), so the
    // invalidated detail refetch shows SOLD and the button disappears.
    markSold.mutate(item.id, {
      onError: (error) => setErrorMessage(describeMarkSoldError(error)),
    });
  };

  // Edit listing (backlog #436): the form opens prefilled from the
  // loaded listing. Validation copies the create form exactly (title
  // required + ≤200 chars, description ≤5000, price > 0) so a seller
  // sees the same rules in both places.
  const openEdit = () => {
    setEditTitle(item.title);
    setEditDescription(item.description ?? '');
    setEditPrice((item.priceCents / 100).toFixed(2));
    setEditCategoryId(item.categoryId != null ? String(item.categoryId) : '');
    setEditFieldErrors({});
    setEditError(null);
    setEditOpen(true);
  };

  function validateEdit(): Record<string, string> {
    const errors: Record<string, string> = {};
    if (editTitle.trim() === '') {
      errors.title = 'Title is required.';
    } else if (editTitle.trim().length > 200) {
      errors.title = 'Title must be at most 200 characters.';
    }
    if (editDescription.length > 5000) {
      errors.description = 'Description must be at most 5000 characters.';
    }
    if (!priceLocked) {
      const dollars = Number(editPrice.trim());
      if (editPrice.trim() === '' || !Number.isFinite(dollars)) {
        errors.price = 'Enter a price in USD, e.g. 12.50.';
      } else if (dollars <= 0) {
        errors.price = 'Price must be greater than 0.';
      }
    }
    return errors;
  }

  const handleEditSubmit = (e: FormEvent) => {
    e.preventDefault();
    const errors = validateEdit();
    setEditFieldErrors(errors);
    setEditError(null);
    if (Object.keys(errors).length > 0) return;

    // Partial update: only the fields that actually changed ride along
    // (the backend leaves omitted fields untouched), and the detail
    // GET's ETag rides as If-Match when the response carried one.
    const input: {
      title?: string;
      description?: string;
      priceCents?: number;
      categoryId?: number | null;
      etag?: string | null;
    } = { etag };
    if (editTitle.trim() !== item.title) input.title = editTitle.trim();
    if (editDescription !== (item.description ?? '')) input.description = editDescription;
    if (!priceLocked) {
      const priceCents = Math.round(Number(editPrice.trim()) * 100);
      if (priceCents !== item.priceCents) input.priceCents = priceCents;
    }
    const selectedCategory = editCategoryId === '' ? null : Number(editCategoryId);
    if (selectedCategory !== null && selectedCategory !== item.categoryId) {
      input.categoryId = selectedCategory;
    }
    updateItem.mutate(
      { itemId: item.id, input },
      {
        onSuccess: () => setEditOpen(false),
        onError: (error) => setEditError(describeUpdateItemError(error)),
      },
    );
  };

  // The save button stays disabled until something actually changed,
  // so opening the form and saving immediately never fires a no-op
  // PATCH (the backend would answer 200 with nothing to do).
  const editChanged =
    editTitle.trim() !== item.title ||
    editDescription !== (item.description ?? '') ||
    (!priceLocked &&
      Number.isFinite(Number(editPrice.trim())) &&
      Math.round(Number(editPrice.trim()) * 100) !== item.priceCents) ||
    (editCategoryId !== '' && Number(editCategoryId) !== item.categoryId);

  return (
    <article className="rounded-lg bg-white p-6 shadow-sm">
      <h1 className="text-2xl font-bold">{item.title}</h1>
      <div className="mt-4">
        <ListingGallery title={item.title} photoUrls={listingPhotoUrls(item)} />
      </div>
      {canReorderPhotos && <GalleryOrderEditor itemId={item.id} photos={item.photos} />}
      <p className="mt-2 text-lg">¥{(item.priceCents / 100).toFixed(2)}</p>
      {Array.isArray(priceHistory) && priceHistory.length > 0 && (
        <section aria-label="Price history" className="mt-2">
          <h2 className="text-sm font-semibold">Price history</h2>
          <ul className="mt-1 text-sm text-neutral-600">
            {priceHistory.map((point, index) => (
              <li key={index}>
                ¥{(point.priceCents / 100).toFixed(2)} —{' '}
                {new Date(point.changedAt).toLocaleDateString()}
              </li>
            ))}
          </ul>
        </section>
      )}
      <p className="mt-4 whitespace-pre-wrap text-neutral-700">{item.description}</p>
      <span className="mt-4 inline-block rounded bg-neutral-200 px-2 py-0.5 text-xs">
        {item.status}
      </span>{' '}
      <FavoriteButton itemId={item.id} />
      {item.sellerUsername && (
        <p className="mt-2 text-sm text-neutral-600">
          Sold by{' '}
          <Link to={`/seller/${item.sellerId}`} className="text-blue-600 hover:underline">
            {item.sellerUsername}
          </Link>
        </p>
      )}
      {item.viewCount != null && (
        <p className="mt-1 text-sm text-neutral-500">
          {item.viewCount} {item.viewCount === 1 ? 'view' : 'views'}
        </p>
      )}

      {canEdit && editOpen && (
        <form
          onSubmit={handleEditSubmit}
          className="mt-6 space-y-4 rounded-lg border border-neutral-200 bg-neutral-50 p-4"
          noValidate
        >
          <h2 className="text-sm font-semibold">Edit listing</h2>
          <div>
            <label htmlFor="edit-title" className="mb-1 block text-sm font-medium">
              Title
            </label>
            <input
              id="edit-title"
              type="text"
              value={editTitle}
              onChange={(e) => setEditTitle(e.target.value)}
              className="w-full rounded-lg border border-neutral-300 bg-white px-3 py-2 text-sm shadow-sm focus:border-sky-500 focus:outline-none"
              placeholder="e.g. Used road bike"
            />
            {editFieldErrors.title && (
              <p className="mt-1 text-sm text-red-600">{editFieldErrors.title}</p>
            )}
          </div>
          <div>
            <label htmlFor="edit-description" className="mb-1 block text-sm font-medium">
              Description <span className="font-normal text-neutral-500">(optional)</span>
            </label>
            <textarea
              id="edit-description"
              rows={4}
              value={editDescription}
              onChange={(e) => setEditDescription(e.target.value)}
              className="w-full rounded-lg border border-neutral-300 bg-white px-3 py-2 text-sm shadow-sm focus:border-sky-500 focus:outline-none"
              placeholder="Condition, pickup location, …"
            />
            {editFieldErrors.description && (
              <p className="mt-1 text-sm text-red-600">{editFieldErrors.description}</p>
            )}
          </div>
          <div className="grid grid-cols-2 gap-4">
            <div>
              <label htmlFor="edit-price" className="mb-1 block text-sm font-medium">
                Price (USD)
              </label>
              <input
                id="edit-price"
                type="text"
                inputMode="decimal"
                value={editPrice}
                onChange={(e) => setEditPrice(e.target.value)}
                disabled={priceLocked}
                className="w-full rounded-lg border border-neutral-300 bg-white px-3 py-2 text-sm shadow-sm focus:border-sky-500 focus:outline-none disabled:opacity-50"
                placeholder="12.50"
              />
              {priceLocked && (
                <p className="mt-1 text-sm text-neutral-500">
                  The price is locked while this listing has a buyer.
                </p>
              )}
              {editFieldErrors.price && (
                <p className="mt-1 text-sm text-red-600">{editFieldErrors.price}</p>
              )}
            </div>
            <div>
              <label htmlFor="edit-category" className="mb-1 block text-sm font-medium">
                Category <span className="font-normal text-neutral-500">(optional)</span>
              </label>
              <select
                id="edit-category"
                value={editCategoryId}
                onChange={(e) => setEditCategoryId(e.target.value)}
                disabled={categoriesQuery.isLoading || categoriesQuery.isError}
                className="w-full rounded-lg border border-neutral-300 bg-white px-3 py-2 text-sm shadow-sm focus:border-sky-500 focus:outline-none"
              >
                <option value="">No category</option>
                {(categoriesQuery.data ?? []).map((c) => (
                  <option key={c.id} value={c.id}>
                    {c.name}
                  </option>
                ))}
              </select>
              {categoriesQuery.isError && (
                <p className="mt-1 text-sm text-neutral-500">
                  Couldn&apos;t load categories — you can still edit without one.
                </p>
              )}
            </div>
          </div>
          {editError && (
            <p role="alert" className="text-sm text-red-600">
              {editError}
            </p>
          )}
          <div className="flex gap-3">
            <button
              type="submit"
              disabled={updateItem.isLoading || !editChanged}
              className="rounded bg-blue-600 px-4 py-1.5 text-sm font-medium text-white hover:bg-blue-700 disabled:opacity-50"
            >
              {updateItem.isLoading ? 'Saving…' : 'Save changes'}
            </button>
            <button
              type="button"
              onClick={() => setEditOpen(false)}
              className="rounded bg-neutral-200 px-4 py-1.5 text-sm font-medium text-neutral-800 hover:bg-neutral-300"
            >
              Cancel
            </button>
          </div>
        </form>
      )}

      <div className="mt-6">
        {canBuy && (
          <button
            type="button"
            onClick={handleBuy}
            disabled={createOrder.isLoading}
            className="rounded bg-blue-600 px-5 py-2 font-medium text-white hover:bg-blue-700 disabled:opacity-50"
          >
            {createOrder.isLoading ? 'Placing order…' : 'Buy now'}
          </button>
        )}
        {canBuy && <AddToCartButton item={item} />}
        {!user && item.status === 'AVAILABLE' && (
          <p className="text-sm text-neutral-600">
            <Link to="/login" className="text-blue-600 hover:underline">
              Log in
            </Link>{' '}
            to buy this item.
          </p>
        )}
        {canBuy && !offerDone && (
          <div className="mt-4">
            <label htmlFor="offer-price" className="mb-1 block text-sm font-medium">
              Make an offer (¥)
            </label>
            <div className="flex gap-3">
              <input
                id="offer-price"
                type="number"
                min="0"
                step="0.01"
                value={offerYuan}
                onChange={(e) => setOfferYuan(e.target.value)}
                className="w-40 rounded-lg border border-neutral-300 bg-white px-3 py-2 text-sm shadow-sm focus:border-sky-500 focus:outline-none"
              />
              <button
                type="button"
                onClick={handleOffer}
                disabled={createOffer.isLoading}
                className="rounded bg-neutral-800 px-5 py-2 font-medium text-white hover:bg-neutral-900 disabled:opacity-50"
              >
                {createOffer.isLoading ? 'Sending…' : 'Make an offer'}
              </button>
            </div>
            <p className="mt-2 text-sm text-neutral-500">
              The seller can accept or decline; accepting creates your order at the
              offered price.
            </p>
            {offerError && (
              <p role="alert" className="mt-2 text-sm text-red-600">
                {offerError}
              </p>
            )}
          </div>
        )}
        {canBuy && offerDone && (
          <p className="mt-4 text-sm text-neutral-600">
            Offer sent — the seller can accept or decline it. Track it under Offers.
          </p>
        )}
        {canMarkSold && (
          <div className="mt-4">
            <button
              type="button"
              onClick={handleMarkSold}
              disabled={markSold.isLoading}
              className="rounded bg-neutral-800 px-5 py-2 font-medium text-white hover:bg-neutral-900 disabled:opacity-50"
            >
              {markSold.isLoading ? 'Marking…' : 'Mark as sold'}
            </button>
            <p className="mt-2 text-sm text-neutral-500">
              Sold is final on this demo — the listing stops being offered.
            </p>
          </div>
        )}
        {canEdit && !editOpen && (
          <div className="mt-4">
            <button
              type="button"
              onClick={openEdit}
              className="rounded bg-neutral-200 px-5 py-2 font-medium text-neutral-800 hover:bg-neutral-300"
            >
              Edit listing
            </button>
          </div>
        )}
        {errorMessage && (
          <p role="alert" className="mt-2 text-sm text-red-600">
            {errorMessage}
          </p>
        )}
      </div>

      {canReport && !reportDone && !reportOpen && (
        <div className="mt-4">
          <button
            type="button"
            onClick={() => setReportOpen(true)}
            className="text-sm text-neutral-500 underline hover:text-neutral-700"
          >
            Report this listing
          </button>
        </div>
      )}
      {canReport && reportDone && (
        <p className="mt-4 text-sm text-neutral-600">
          Report submitted — a moderator will review this listing. It stays visible until a
          moderator acts on it.
        </p>
      )}
      {canReport && reportOpen && (
        <div className="mt-4 rounded-lg border border-neutral-200 bg-neutral-50 p-4">
          <h2 className="text-sm font-semibold">Report this listing</h2>
          <div className="mt-3">
            <label htmlFor="report-reason" className="mb-1 block text-sm font-medium">
              Reason
            </label>
            <select
              id="report-reason"
              value={reportReason}
              onChange={(e) => setReportReason(e.target.value as ReportReason)}
              className="w-full rounded-lg border border-neutral-300 bg-white px-3 py-2 text-sm shadow-sm focus:border-sky-500 focus:outline-none"
            >
              {REPORT_REASONS.map((value) => (
                <option key={value} value={value}>
                  {value}
                </option>
              ))}
            </select>
          </div>
          <div className="mt-3">
            <label htmlFor="report-note" className="mb-1 block text-sm font-medium">
              Details (optional)
            </label>
            <textarea
              id="report-note"
              value={reportNote}
              onChange={(e) => setReportNote(e.target.value)}
              rows={3}
              maxLength={1000}
              className="w-full rounded-lg border border-neutral-300 bg-white px-3 py-2 text-sm shadow-sm focus:border-sky-500 focus:outline-none"
            />
          </div>
          {reportError && (
            <p role="alert" className="mt-2 text-sm text-red-600">
              {reportError}
            </p>
          )}
          <div className="mt-3 flex gap-3">
            <button
              type="button"
              onClick={handleReport}
              disabled={createReport.isLoading}
              className="rounded bg-red-600 px-4 py-1.5 text-sm font-medium text-white hover:bg-red-700 disabled:opacity-50"
            >
              {createReport.isLoading ? 'Submitting…' : 'Submit report'}
            </button>
            <button
              type="button"
              onClick={() => setReportOpen(false)}
              className="rounded bg-neutral-200 px-4 py-1.5 text-sm font-medium text-neutral-800 hover:bg-neutral-300"
            >
              Cancel
            </button>
          </div>
        </div>
      )}

      {user && (
        <div className="mt-8 border-t pt-6">
          <MessageThread itemId={item.id} sellerId={item.sellerId} />
        </div>
      )}

      {Array.isArray(similarItems) && similarItems.length > 0 && (
        <section aria-label="Similar listings" className="mt-8 border-t pt-6">
          <h2 className="mb-3 text-xl font-bold">Similar listings</h2>
          <ul className="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
            {similarItems.map((item) => {
              const photoUrls = listingPhotoUrls(item);
              return (
                <li key={item.id} className="rounded-lg bg-white p-4 shadow-sm">
                  {photoUrls.length > 0 ? (
                    <ListingPhoto
                      src={photoUrls[0]}
                      alt={item.title}
                      imgClassName="mb-3 h-40 w-full rounded object-cover"
                      placeholderClassName="mb-3 flex h-40 items-center justify-center rounded bg-neutral-100 text-sm text-neutral-500"
                    />
                  ) : (
                    <div
                      data-testid="no-photo-placeholder"
                      className="mb-3 flex h-40 items-center justify-center rounded bg-neutral-100 text-sm text-neutral-500"
                    >
                      No photo
                    </div>
                  )}
                  <Link to={`/items/${item.id}`} className="font-semibold hover:underline">
                    {item.title}
                  </Link>
                  <p className="mt-1 text-sm text-neutral-500">
                    ¥{(item.priceCents / 100).toFixed(2)}
                  </p>
                  <span className="mt-2 inline-block rounded bg-neutral-200 px-2 py-0.5 text-xs">
                    {item.status}
                  </span>{' '}
                  <FavoriteButton itemId={item.id} />
                </li>
              );
            })}
          </ul>
        </section>
      )}
    </article>
  );
}
