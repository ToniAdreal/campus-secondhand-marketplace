package com.toni.marketplace.item;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import com.toni.marketplace.common.InvalidImageException;

/**
 * Pure unit tests for {@link ItemService}: no Spring context, no database.
 * Repositories, the mapper, and the storage service are Mockito mocks, so
 * these tests exercise exactly the service's orchestration logic — category
 * lookups, not-found guards, keyword normalization, and photo wiring.
 */
@ExtendWith(MockitoExtension.class)
class ItemServiceTest {

  @Mock
  private ItemRepository items;

  @Mock
  private CategoryRepository categories;

  @Mock
  private ItemPhotoRepository itemPhotos;

  @Mock
  private ItemMapper mapper;

  @Mock
  private ImageStorageService imageStorage;

  @Mock
  private DataSource dataSource;

  @InjectMocks
  private ItemService service;

  private static ItemCreateRequest request(String title, Long categoryId) {
    return new ItemCreateRequest(title, "a used desk lamp", 2500L, categoryId);
  }

  private static Item listing(long sellerId) {
    return new Item("Desk lamp", "a used desk lamp", 2500L, sellerId);
  }

  // --- listItems ---

  @Test
  void listItems_normalizesKeywordBeforeQuerying() {
    Pageable pageable = PageRequest.of(0, 20);
    Page<ItemDto> page = new PageImpl<>(java.util.List.of());
    when(items.findListViewFiltered(eq(7L), eq("100\\%"), eq(null), eq(null), any(Pageable.class))).thenReturn(page);

    Page<ItemDto> result = service.listItems(pageable, 7L, "  100% ");

    // The service wraps the projection page to merge galleries (one batch
    // query for a non-empty page); an empty page keeps its content untouched.
    assertThat(result.getContent()).isEqualTo(page.getContent());
    assertThat(result.getTotalElements()).isEqualTo(page.getTotalElements());
    verify(items).findListViewFiltered(eq(7L), eq("100\\%"), eq(null), eq(null), any(Pageable.class));
    verifyNoInteractions(itemPhotos);
  }

  @Test
  void listItems_blankKeyword_passesNull() {
    Pageable pageable = PageRequest.of(0, 20);
    when(items.findListViewFiltered(eq(null), eq(null), eq(null), eq(null), any(Pageable.class)))
        .thenReturn(new PageImpl<>(java.util.List.of()));

    service.listItems(pageable, null, "   ");

    verify(items).findListViewFiltered(eq(null), eq(null), eq(null), eq(null), any(Pageable.class));
  }

  // --- listItems: MySQL full-text path (backlog #68) ---

  private void stubDatabaseProduct(String product) throws SQLException {
    Connection connection = mock(Connection.class);
    DatabaseMetaData metaData = mock(DatabaseMetaData.class);
    when(dataSource.getConnection()).thenReturn(connection);
    when(connection.getMetaData()).thenReturn(metaData);
    when(metaData.getDatabaseProductName()).thenReturn(product);
  }

  private static ItemDto dto(long id, String title) {
    return new ItemDto(id, title, "desc", 1000L, ItemStatus.AVAILABLE,
        5L, null, null, null, null, null);
  }

  @Test
  void listItems_mysql_usesFulltextPathWithRelevanceOrder() throws Exception {
    stubDatabaseProduct("MySQL");
    Pageable pageable = PageRequest.of(0, 20);
    // Repository returns ids in relevance order; the projection hydration
    // returns DTOs in arbitrary (IN-clause) order — the service must
    // re-apply relevance. The projected DTOs carry the seller username.
    when(items.findIdsByFulltext(eq(7L), eq("bike"), eq(null), eq(null), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of(2L, 1L), PageRequest.of(0, 20), 2));
    ItemDto bestDto = dto(2L, "Vintage road bike");
    ItemDto weakerDto = dto(1L, "Desk lamp");
    when(items.findListViewsByIds(List.of(2L, 1L))).thenReturn(List.of(weakerDto, bestDto));
    when(itemPhotos.findByItemIdInOrderByPositionAsc(List.of(2L, 1L))).thenReturn(List.of());

    Page<ItemDto> result = service.listItems(pageable, 7L, "  bike  ");

    // Unescaped, trimmed keyword goes to MATCH (natural-language mode has no
    // LIKE wildcards to escape); relevance order is preserved end to end.
    verify(items).findIdsByFulltext(eq(7L), eq("bike"), eq(null), eq(null), any(Pageable.class));
    verify(items, never()).findListViewFiltered(any(), any(), any(), any(), any());
    assertThat(result.getContent()).containsExactly(bestDto, weakerDto);
    assertThat(result.getTotalElements()).isEqualTo(2);
  }

  @Test
  void listItems_mysql_zeroFulltext_fallsBackToLike() throws Exception {
    // Backlog #439: a query of only sub-ft_min_word_len words ("ps5")
    // matches nothing in natural-language MATCH even when a listing
    // exists — the zero-total full-text result falls back to LIKE with
    // the same category/price filters.
    stubDatabaseProduct("MySQL");
    Pageable pageable = PageRequest.of(0, 20);
    when(items.findIdsByFulltext(eq(7L), eq("ps5"), eq(500L), eq(5000L), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of(), PageRequest.of(0, 20), 0));
    ItemDto console = dto(3L, "PS5 console");
    when(items.findListViewFiltered(eq(7L), eq("ps5"), eq(500L), eq(5000L), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of(console), PageRequest.of(0, 20), 1));
    when(itemPhotos.findByItemIdInOrderByPositionAsc(List.of(3L))).thenReturn(List.of());

    Page<ItemDto> result = service.listItems(pageable, 7L, "ps5", 500L, 5000L, null);

    assertThat(result.getContent()).extracting(ItemDto::id).containsExactly(3L);
    assertThat(result.getTotalElements()).isEqualTo(1);
    verify(items).findListViewFiltered(eq(7L), eq("ps5"), eq(500L), eq(5000L),
        any(Pageable.class));
  }

  @Test
  void listItems_mysql_beyondEndPage_neverFallsBackToLike() throws Exception {
    // Empty content with a positive total is a beyond-the-end page of a
    // real result set, not a zero-result search — falling back would
    // serve a duplicate LIKE listing under a different ordering.
    stubDatabaseProduct("MySQL");
    when(items.findIdsByFulltext(eq(null), eq("bike"), eq(null), eq(null), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of(), PageRequest.of(5, 20), 42));

    Page<ItemDto> result = service.listItems(PageRequest.of(5, 20), null, "bike");

    assertThat(result.getContent()).isEmpty();
    assertThat(result.getTotalElements()).isEqualTo(42);
    verify(items, never()).findListViewFiltered(any(), any(), any(), any(), any());
  }

  @Test
  void listItems_mysql_blankKeyword_staysOnLikePath() throws Exception {
    stubDatabaseProduct("MySQL");
    Pageable pageable = PageRequest.of(0, 20);
    when(items.findListViewFiltered(eq(null), eq(null), eq(null), eq(null), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of()));

    service.listItems(pageable, null, "   ");

    verify(items).findListViewFiltered(eq(null), eq(null), eq(null), eq(null), any(Pageable.class));
    verify(items, never()).findIdsByFulltext(any(), any(), any(), any(), any());
  }

  @Test
  void listItems_probeFailure_fallsBackToLikePath() throws Exception {
    when(dataSource.getConnection()).thenThrow(new SQLException("pool down"));
    Pageable pageable = PageRequest.of(0, 20);
    Page<ItemDto> page = new PageImpl<>(List.of());
    when(items.findListViewFiltered(eq(7L), eq("bike"), eq(null), eq(null), any(Pageable.class))).thenReturn(page);

    assertThat(service.listItems(pageable, 7L, "bike").getContent())
        .isEqualTo(page.getContent());
    verify(items, never()).findIdsByFulltext(any(), any(), any(), any(), any());
    verifyNoInteractions(itemPhotos);
  }


  // --- listItems: price range + sort (backlog #96) ---

  @Test
  void listItems_mysql_fulltextReceivesPricePredicate() throws Exception {
    stubDatabaseProduct("MySQL");
    Pageable pageable = PageRequest.of(0, 20);
    when(items.findIdsByFulltext(eq(null), eq("bike"), eq(500L), eq(5000L), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of(), PageRequest.of(0, 20), 0));
    // Zero-total full-text falls back to LIKE (#439) with the same bounds.
    when(items.findListViewFiltered(eq(null), eq("bike"), eq(500L), eq(5000L), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of()));

    service.listItems(pageable, null, "bike", 500L, 5000L, null);

    verify(items).findIdsByFulltext(eq(null), eq("bike"), eq(500L), eq(5000L),
        any(Pageable.class));
    verify(items).findListViewFiltered(eq(null), eq("bike"), eq(500L), eq(5000L),
        any(Pageable.class));
  }

  @Test
  void listItems_mysql_priceAscUsesPriceOrderedFulltextQuery() throws Exception {
    stubDatabaseProduct("MySQL");
    Pageable pageable = PageRequest.of(0, 20);
    when(items.findIdsByFulltextPriceAsc(eq(null), eq("bike"), eq(null), eq(null),
        any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of(), PageRequest.of(0, 20), 0));
    // Zero-total full-text falls back to LIKE (#439), price sort kept.
    when(items.findListViewFiltered(eq(null), eq("bike"), eq(null), eq(null), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of()));

    service.listItems(pageable, null, "bike", null, null, "price-asc");

    verify(items).findIdsByFulltextPriceAsc(eq(null), eq("bike"), eq(null), eq(null),
        any(Pageable.class));
    verify(items, never()).findIdsByFulltext(any(), any(), any(), any(), any());
  }

  @Test
  void listItems_minAboveMax_rejectedBeforeQuerying() {
    assertThatThrownBy(() -> service.listItems(PageRequest.of(0, 20), null, null,
        5000L, 500L, null))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(ex -> ((ResponseStatusException) ex).getStatusCode().value())
        .isEqualTo(400);
    verifyNoInteractions(items);
  }

  @Test
  void listItems_unknownSort_rejectedBeforeQuerying() {
    assertThatThrownBy(() -> service.listItems(PageRequest.of(0, 20), null, null,
        null, null, "priceCents;drop"))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(ex -> ((ResponseStatusException) ex).getStatusCode().value())
        .isEqualTo(400);
    verifyNoInteractions(items);
  }

  @Test
  void validatePriceRangeAndSort_canonicalizes() {
    assertThat(ItemService.validatePriceRangeAndSort(null, null, null)).isEqualTo("newest");
    assertThat(ItemService.validatePriceRangeAndSort(0L, 0L, "price-asc")).isEqualTo("price-asc");
    assertThat(ItemService.sortFor("price-asc").toString()).contains("priceCents");
    assertThat(ItemService.sortFor("newest").toString()).contains("createdAt");
  }

  // --- getItem ---

  @Test
  void getItem_returnsDtoWhenFound() {
    // The detail projection carries the seller username; the gallery merge
    // (empty here) must preserve it.
    ItemDto dto = new ItemDto(3L, "Desk lamp", "a used desk lamp", 2500L, ItemStatus.AVAILABLE,
        5L, "seller-five", null, null, null, null, null);
    when(items.findDetailViewById(3L)).thenReturn(Optional.of(dto));
    when(itemPhotos.findByItemIdInOrderByPositionAsc(List.of(3L))).thenReturn(List.of());

    ItemDto result = service.getItem(3L);

    assertThat(result.sellerUsername()).isEqualTo("seller-five");
    assertThat(result.photos()).isEmpty();
  }

  @Test
  void getItem_missing_throws404() {
    when(items.findDetailViewById(9L)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.getItem(9L))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
            .isEqualTo(HttpStatus.NOT_FOUND));
  }

  // --- createItem ---

  @Test
  void createItem_withoutCategory_skipsCategoryLookup() {
    ItemCreateRequest req = request("Desk lamp", null);
    Item entity = listing(5L);
    ItemDto dto = new ItemDto(1L, "Desk lamp", "a used desk lamp", 2500L, ItemStatus.AVAILABLE,
        5L, null, null, null, null, null);
    when(mapper.toEntity(req, 5L, null)).thenReturn(entity);
    when(items.save(entity)).thenReturn(entity);
    when(mapper.toDto(entity)).thenReturn(dto);

    assertThat(service.createItem(5L, req)).isSameAs(dto);
    verify(categories, never()).findById(any());
    verify(items).save(entity);
  }

  @Test
  void createItem_withCategory_resolvesItFirst() {
    ItemCreateRequest req = request("Desk lamp", 2L);
    Category category = new Category("Electronics", "electronics");
    Item entity = listing(5L);
    ItemDto dto = new ItemDto(1L, "Desk lamp", "a used desk lamp", 2500L, ItemStatus.AVAILABLE,
        5L, 2L, "Electronics", null, null, null);
    when(categories.findById(2L)).thenReturn(Optional.of(category));
    when(mapper.toEntity(req, 5L, category)).thenReturn(entity);
    when(items.save(entity)).thenReturn(entity);
    when(mapper.toDto(entity)).thenReturn(dto);

    assertThat(service.createItem(5L, req)).isSameAs(dto);
    verify(items).save(entity);
  }

  @Test
  void createItem_unknownCategory_throws404AndSavesNothing() {
    ItemCreateRequest req = request("Desk lamp", 99L);
    when(categories.findById(99L)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.createItem(5L, req))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
            .isEqualTo(HttpStatus.NOT_FOUND));
    verify(items, never()).save(any());
  }

  // --- deleteItem ---

  @Test
  void deleteItem_deletesExistingListing() {
    Item item = listing(5L);
    when(items.findById(3L)).thenReturn(Optional.of(item));

    service.deleteItem(3L);

    verify(items).delete(item);
  }

  @Test
  void deleteItem_missing_throws404AndNeverDeletes() {
    when(items.findById(9L)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.deleteItem(9L))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
            .isEqualTo(HttpStatus.NOT_FOUND));
    verify(items, never()).delete(any());
  }

  @Test
  void deleteItem_deletesStoredPhotoFile() throws IOException {
    Item item = listing(5L);
    item.setPhotoUrl("/uploads/old.png");
    when(items.findById(3L)).thenReturn(Optional.of(item));

    service.deleteItem(3L);

    verify(items).delete(item);
    verify(imageStorage).delete("/uploads/old.png");
  }

  @Test
  void deleteItem_withoutPhoto_neverTouchesStorage() throws IOException {
    Item item = listing(5L);
    when(items.findById(3L)).thenReturn(Optional.of(item));

    service.deleteItem(3L);

    verify(items).delete(item);
    verify(imageStorage, never()).delete(anyString());
  }

  /**
   * A filesystem failure during cleanup must never roll back (or block) the
   * row delete — the file is best-effort, the row is the source of truth.
   */
  @Test
  void deleteItem_storageFailure_doesNotBlockRowDelete() throws IOException {
    Item item = listing(5L);
    item.setPhotoUrl("/uploads/old.png");
    when(items.findById(3L)).thenReturn(Optional.of(item));
    doThrow(new IOException("disk on fire")).when(imageStorage).delete("/uploads/old.png");

    service.deleteItem(3L); // must not throw

    verify(items).delete(item);
  }

  // --- markSold ---

  @Test
  void markSold_flipsAvailableToSoldAndReturnsDto() {
    Item item = listing(5L);
    ItemDto dto = new ItemDto(3L, "Desk lamp", "a used desk lamp", 2500L, ItemStatus.SOLD,
        5L, null, null, null, null, null);
    when(items.findById(3L)).thenReturn(Optional.of(item));
    when(mapper.toDto(item)).thenReturn(dto);

    assertThat(service.markSold(3L, ItemStatus.SOLD)).isSameAs(dto);
    assertThat(item.getStatus()).isEqualTo(ItemStatus.SOLD);
  }

  @Test
  void markSold_reservedListingCanBeMarkedSold() {
    Item item = listing(5L);
    item.setStatus(ItemStatus.RESERVED);
    ItemDto dto = new ItemDto(3L, "Desk lamp", "a used desk lamp", 2500L, ItemStatus.SOLD,
        5L, null, null, null, null, null);
    when(items.findById(3L)).thenReturn(Optional.of(item));
    when(mapper.toDto(item)).thenReturn(dto);

    service.markSold(3L, ItemStatus.SOLD);

    assertThat(item.getStatus()).isEqualTo(ItemStatus.SOLD);
  }

  @Test
  void markSold_nonSoldRequested_throws422AndKeepsStatus() {
    Item item = listing(5L);
    when(items.findById(3L)).thenReturn(Optional.of(item));

    assertThatThrownBy(() -> service.markSold(3L, ItemStatus.AVAILABLE))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
            .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
    assertThat(item.getStatus()).isEqualTo(ItemStatus.AVAILABLE);
    verify(mapper, never()).toDto(any());
  }

  @Test
  void markSold_alreadySold_throws422() {
    Item item = listing(5L);
    item.setStatus(ItemStatus.SOLD);
    when(items.findById(3L)).thenReturn(Optional.of(item));

    assertThatThrownBy(() -> service.markSold(3L, ItemStatus.SOLD))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
            .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
  }

  @Test
  void markSold_missing_throws404() {
    when(items.findById(9L)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.markSold(9L, ItemStatus.SOLD))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
            .isEqualTo(HttpStatus.NOT_FOUND));
    verify(mapper, never()).toDto(any());
  }

  // --- attachPhoto ---

  @Test
  void attachPhoto_storesFileAndRecordsUrl() {
    Item item = listing(5L);
    var file = new MockMultipartFile("file", "lamp.png", "image/png", new byte[]{1, 2, 3});
    ItemDto dto = new ItemDto(3L, "Desk lamp", "a used desk lamp", 2500L, ItemStatus.AVAILABLE,
        5L, null, null, "/uploads/abc.png", null, null);
    when(items.findById(3L)).thenReturn(Optional.of(item));
    when(imageStorage.store(file)).thenReturn("/uploads/abc.png");
    when(mapper.toDto(item)).thenReturn(dto);

    assertThat(service.attachPhoto(3L, file)).isSameAs(dto);
    assertThat(item.getPhotoUrl()).isEqualTo("/uploads/abc.png");
    verify(imageStorage).store(file);
  }

  @Test
  void attachPhoto_missingItem_throws404AndNeverStores() {
    var file = new MockMultipartFile("file", "lamp.png", "image/png", new byte[]{1, 2, 3});
    when(items.findById(9L)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.attachPhoto(9L, file))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
            .isEqualTo(HttpStatus.NOT_FOUND));
    verify(imageStorage, never()).store(any());
  }

  @Test
  void attachPhoto_replacesOldPhotoAndDeletesOldFile() throws IOException {
    Item item = listing(5L);
    item.setPhotoUrl("/uploads/old.png");
    var file = new MockMultipartFile("file", "lamp.png", "image/png", new byte[]{1, 2, 3});
    ItemDto dto = new ItemDto(3L, "Desk lamp", "a used desk lamp", 2500L, ItemStatus.AVAILABLE,
        5L, null, null, "/uploads/new.png", null, null);
    when(items.findById(3L)).thenReturn(Optional.of(item));
    when(imageStorage.store(file)).thenReturn("/uploads/new.png");
    when(mapper.toDto(item)).thenReturn(dto);

    assertThat(service.attachPhoto(3L, file)).isSameAs(dto);
    assertThat(item.getPhotoUrl()).isEqualTo("/uploads/new.png");
    verify(imageStorage).delete("/uploads/old.png");
  }

  @Test
  void attachPhoto_withoutOldPhoto_neverDeletes() throws IOException {
    Item item = listing(5L);
    var file = new MockMultipartFile("file", "lamp.png", "image/png", new byte[]{1, 2, 3});
    ItemDto dto = new ItemDto(3L, "Desk lamp", "a used desk lamp", 2500L, ItemStatus.AVAILABLE,
        5L, null, null, "/uploads/first.png", null, null);
    when(items.findById(3L)).thenReturn(Optional.of(item));
    when(imageStorage.store(file)).thenReturn("/uploads/first.png");
    when(mapper.toDto(item)).thenReturn(dto);

    service.attachPhoto(3L, file);

    verify(imageStorage, never()).delete(anyString());
  }

  /**
   * A rejected upload must not delete the listing's current photo: the new
   * file is stored (validated) before the old URL is touched.
   */
  @Test
  void attachPhoto_storeFailure_keepsOldPhotoAndNeverDeletes() throws IOException {
    Item item = listing(5L);
    item.setPhotoUrl("/uploads/old.png");
    var file = new MockMultipartFile("file", "lamp.png", "image/png", new byte[]{1, 2, 3});
    when(items.findById(3L)).thenReturn(Optional.of(item));
    when(imageStorage.store(file))
        .thenThrow(new InvalidImageException("unsupported image type: text/plain"));

    assertThatThrownBy(() -> service.attachPhoto(3L, file))
        .isInstanceOf(InvalidImageException.class);
    assertThat(item.getPhotoUrl()).isEqualTo("/uploads/old.png");
    verify(imageStorage, never()).delete(anyString());
  }
}
