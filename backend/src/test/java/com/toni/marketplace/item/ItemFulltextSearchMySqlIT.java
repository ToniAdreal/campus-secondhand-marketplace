package com.toni.marketplace.item;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * MySQL full-text listing search (backlog #68): {@code MATCH(title,
 * description) AGAINST (? IN NATURAL LANGUAGE MODE)} served by the
 * {@code FULLTEXT(title, description)} index from Flyway
 * {@code db/vendor/mysql/V15__item_fulltext_index.sql}.
 *
 * <p>Also proves the runtime dual-path switch in
 * {@link ItemService#listItems}: on this real MySQL the service must take
 * the full-text path (relevance-ordered), not the H2 LIKE path (which would
 * return plain id order). Requires Docker; runs in CI via
 * {@code mvn verify -Pintegration}, not in the default unit-test phase.
 *
 * <p>Backlog #386 triage: the two search tests failed with zero matches
 * not because of the mode, the index, or {@code ft_min_word_len} — the
 * matcher *IT ({@code SavedSearchMatchMySqlIT}) passes under the same
 * natural-language mode with its keyword in 3 of 4 rows — but because
 * these tests seeded inside a {@code @Transactional} method: the MySQL
 * 8.0 manual (§17.6.2.4, "InnoDB Full-Text Index Transaction
 * Handling") states that full-text index updates "are processed at
 * transaction commit time, which means that a full-text search can only
 * see committed data", so the uncommitted seeds were invisible to
 * {@code MATCH}. The tests therefore seed without an outer transaction
 * (each save commits at once) and clean up in {@code @AfterEach},
 * mirroring {@code OrderDisputeTest} / {@code SavedSearchMatchMySqlIT}.
 *
 * <p>Backlog #435 — root cause of the #422 failure (CI run 45038439452,
 * #422 tree 8bf5af0): the #422 premise was wrong, but not in the way it
 * first looked. The MySQL 8.0 source
 * ({@code storage/innobase/fts/fts0que.cc}: {@code fts_query_calculate_idf}
 * and {@code fts_query_calculate_ranking}) scores a natural-language query
 * as rank = sum over terms of freq * idf^2 with idf = log10(N / n), where
 * N is the table's <em>estimated</em> row count
 * ({@code dict_table_get_n_rows} returns {@code stat_n_rows}) and n the
 * number of documents containing the term. That formula can never invert
 * this corpus: the bike listing carries strictly more of every term than
 * the lamp, with positive weights. What can tie the scores is N itself:
 * a freshly created table starts with {@code stat_n_rows = 0}
 * ({@code dict_stats_empty_table}), inserts do not update it
 * synchronously, and the persistent-statistics recalculation runs on a
 * background thread — so a query issued milliseconds after seeding (the
 * failing test ran in 0.061 s) can read N = 0, giving idf = log10(0) =
 * -inf for every term and rank = +inf for every matching document. Both
 * rows then tie and the {@code i.id DESC} tiebreak puts the
 * later-inserted lamp first — the same tie the "bike"-only query showed
 * in #386. The production ORDER BY and the service hydration were both
 * re-read this round and are correct; the corpus and the statistics were
 * the degenerate part. The fix is at the seed layer: the test now seeds
 * a corpus where every query term is in a minority of rows (five
 * fillers containing neither term, so "bike" is 2 of 8 rows and "road"
 * 1 of 8) and runs {@code ANALYZE TABLE item} after seeding, which
 * recalculates the persistent statistics synchronously so N is the true
 * row count instead of the stale zero. The scores are asserted directly,
 * so a future tie fails here with the numbers visible instead of
 * silently passing on the id tiebreak.
 *
 * <p>Measured on a real MySQL 8.0.46 (local, socket-only): the eight-row
 * corpus scores bike 2.356095552444458 vs lamp 0.3624762296676636, the
 * textbook and all five fillers exactly 0.0, and the production ORDER BY
 * returns bike first — identical with and without ANALYZE TABLE on this
 * build, which did not reproduce the N = 0 tie in any sequence tried
 * (fresh table, delete-and-re-seed, immediate probe). ANALYZE TABLE stays
 * because CI's {@code mysql:8.0} image is where the tie was observed
 * (run 45038439452, ~2 s after the V76 table rebuild), and it is what
 * forces the estimate true there.
 */
@Testcontainers
@SpringBootTest
class ItemFulltextSearchMySqlIT {

  @Container
  @ServiceConnection
  static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0");

  @Autowired
  private ItemService itemService;

  @Autowired
  private ItemRepository items;

  @Autowired
  private CategoryRepository categories;

  @Autowired
  private JdbcTemplate jdbcTemplate;

  @AfterEach
  void cleanUp() {
    // No @Transactional rollback here (see the class javadoc): the seeds
    // commit at once, so they are deleted explicitly. Categories are
    // Flyway-seeded and untouched by these tests.
    items.deleteAll();
  }

  private Item listing(String title, String description, Long categoryId) {
    Item item = new Item(title, description, 1000L, 7L);
    if (categoryId != null) {
      item.setCategory(categories.findById(categoryId)
          .orElseThrow(() -> new IllegalStateException("category missing: " + categoryId)));
    }
    return items.save(item);
  }

  @Test
  void fulltextSearch_returnsRelevanceOrderedMatches() {
    // Backlog #435: the corpus must genuinely separate the two matches
    // under the true scoring formula (rank = sum of freq * idf^2, idf =
    // log10(N / n) with N the table's estimated row count — see the class
    // javadoc). The old 3-row corpus could not separate them, not because
    // any term weighed negative, but because the query ran while the
    // freshly created table's estimated row count was still 0, so every
    // matching document scored +inf and the i.id DESC tiebreak decided.
    // Five fillers containing neither term make "bike" 2 of 8 rows and
    // "road" 1 of 8, and ANALYZE TABLE forces the statistics
    // recalculation synchronously, so N is the true row count when the
    // query runs. The textbook and the fillers match neither term and
    // are excluded.
    Item bike = listing("Vintage road bike",
        "Lightweight road bike, perfect for campus commuting", null);
    Item lamp = listing("Desk lamp", "LED lamp, handy for bike repairs", null);
    Item textbook = listing("Calculus textbook", "Chapters on integrals and derivatives", null);
    List<Item> fillers = List.of(
        listing("Ceramic coffee mug", "Handmade mug for morning coffee", null),
        listing("Wooden bookshelf", "Sturdy shelf for novels and magazines", null),
        listing("Yoga mat", "Non-slip mat for morning stretches", null),
        listing("Desk fan", "Quiet fan for summer study sessions", null),
        listing("Water bottle", "Insulated bottle keeps drinks cold all day", null));

    // Backlog #435: force the persistent-statistics recalculation now —
    // the row-count estimate a fresh table carries is 0 until the
    // background statistics thread runs, and the MATCH scores are
    // computed from that estimate (see the class javadoc). Without this
    // the query can run against N = 0 and tie every match at +inf.
    jdbcTemplate.execute("ANALYZE TABLE item");

    Page<ItemDto> page = itemService.listItems(PageRequest.of(0, 20), null, "road bike");

    assertThat(page.getTotalElements()).isEqualTo(2);
    assertThat(page.getContent()).extracting(ItemDto::title)
        .containsExactly("Vintage road bike", "Desk lamp");

    // Score-aware pin (backlog #435): the order above must come from the
    // MATCH scores, not from the i.id DESC tiebreak. The probe reads the
    // same natural-language scores the production query orders by.
    Map<Long, Double> scores = jdbcTemplate.query(
        "SELECT id, MATCH(title, description) AGAINST(? IN NATURAL LANGUAGE MODE) AS score "
            + "FROM item",
        ps -> ps.setString(1, "road bike"),
        rs -> {
          Map<Long, Double> byId = new LinkedHashMap<>();
          while (rs.next()) {
            byId.put(rs.getLong("id"), rs.getDouble("score"));
          }
          return byId;
        });
    assertThat(scores).as("MATCH scores for 'road bike': %s", scores).hasSize(8);
    double bikeScore = scores.getOrDefault(bike.getId(), -1.0);
    double lampScore = scores.getOrDefault(lamp.getId(), -1.0);
    assertThat(bikeScore).as("bike listing MATCH score, scores=%s", scores)
        .isGreaterThan(lampScore);
    assertThat(lampScore).as("lamp MATCH score, scores=%s", scores).isGreaterThan(0.0);
    assertThat(scores.getOrDefault(textbook.getId(), -1.0))
        .as("textbook MATCH score, scores=%s", scores).isZero();
    assertThat(fillers).allSatisfy(filler ->
        assertThat(scores.getOrDefault(filler.getId(), -1.0))
            .as("filler '%s' MATCH score, scores=%s", filler.getTitle(), scores).isZero());
  }

  @Test
  void fulltextSearch_composesWithCategoryFilter() {
    Long electronics = categories.findBySlug("electronics")
        .orElseThrow(() -> new IllegalStateException("Flyway V3 did not seed categories"))
        .getId();
    listing("Vintage road bike", "Lightweight road bike for commuting", electronics);
    listing("Road bike bell", "A loud bike bell", null);

    Page<ItemDto> page = itemService.listItems(PageRequest.of(0, 20), electronics, "bike");

    assertThat(page.getTotalElements()).isEqualTo(1);
    assertThat(page.getContent()).extracting(ItemDto::title)
        .containsExactly("Vintage road bike");
  }

  @Test
  void fulltextSearch_blankKeyword_fallsBackToUnfilteredList() {
    listing("Vintage road bike", "Lightweight road bike for commuting", null);

    Page<ItemDto> page = itemService.listItems(PageRequest.of(0, 20), null, "   ");

    assertThat(page.getTotalElements()).isEqualTo(1);
  }
}
