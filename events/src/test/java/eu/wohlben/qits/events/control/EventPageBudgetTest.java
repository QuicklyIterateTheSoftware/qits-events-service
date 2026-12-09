package eu.wohlben.qits.events.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.events.entity.Event;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;
import org.hibernate.SessionFactory;
import org.hibernate.engine.spi.SessionImplementor;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;

/**
 * A page is bounded in bytes as well as in rows (qits-3599).
 *
 * <p>qits-events ran out of a 256 MiB heap because a page was bounded by {@code limit} alone: the
 * log holds {@code SCMPublishCommit} rows whose commit messages run from 100 KiB to 1.8 MiB, and a
 * catch-up through them materialized every payload of a 200-row page several times over. These
 * tests hold the page to {@link EventQuery#MAX_PAGE_BYTES}, prove that only the rows of the page are
 * ever loaded, and prove a consumer still walks the whole log by its cursor.
 */
@QuarkusTest
class EventPageBudgetTest extends EventsTestSupport {

  private static final String PUBLISHER = "eu.wohlben.qits:qits-events-test";
  private static final String SENDER = "dev-qits-events-test";
  private static final int LARGE = 300 * 1024;

  @Inject EventService eventService;

  @Test
  void aPageOfLargeEventsStopsAtTheByteBudgetAndOffersACursor() {
    for (int i = 0; i < 12; i++) {
      record("SCMPublishCommit", i, LARGE);
    }

    EventService.EventPage page = ascending("SCMPublishCommit", null, "200");

    // 3 × 300 KiB fit in 1 MiB, a fourth would not: the page is short of its limit, and says more
    // follows the only way this route ever says it.
    assertEquals(3, page.events().size());
    assertTrue(bytesOf(page.events()) <= EventQuery.MAX_PAGE_BYTES);
    assertNotNull(page.nextCursor());
  }

  @Test
  void onlyThePageIsLoadedNotTheLimitsWorthOfRows() {
    for (int i = 0; i < 12; i++) {
      record("SCMPublishCommit", i, LARGE);
    }

    // The memory bound itself: inside one session, the persistence context holds exactly the rows
    // the page returns. Read by the row limit alone, it held all twelve 300 KiB rows (limit + 1 of
    // them), and a 200-row page of October's commits held tens of MB.
    inFreshTx(
        () -> {
          EventService.EventPage page = ascending("SCMPublishCommit", null, "200");
          SessionImplementor session =
              eventRepository.getEntityManager().unwrap(SessionImplementor.class);
          int managed = session.getPersistenceContextInternal().getNumberOfManagedEntities();
          assertEquals(page.events().size(), managed);
          assertTrue(
              (long) managed * LARGE <= EventQuery.MAX_PAGE_BYTES,
              "loaded " + managed + " rows of " + LARGE + " bytes");
        });
  }

  @Test
  void aRowLargerThanTheBudgetStillComesAloneSoTheWalkMakesProgress() {
    int huge = (int) EventQuery.MAX_PAGE_BYTES + 512 * 1024;
    record("SCMPublishCommit", 0, huge);
    record("SCMPublishCommit", 1, 100);

    EventService.EventPage first = ascending("SCMPublishCommit", null, "200");
    assertEquals(1, first.events().size());
    assertEquals(huge, payloadBytes(first.events().get(0)));
    assertNotNull(first.nextCursor());

    EventService.EventPage second =
        ascending("SCMPublishCommit", first.nextCursor().format(), "200");
    assertEquals(1, second.events().size());
    assertNull(second.nextCursor());
  }

  @Test
  void aCursorWalksLargeAndSmallRowsInOrderEachExactlyOnce() {
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      // Every third row is large, the rest are the log's usual size.
      expected.add(record("SCMPublishCommit", i, i % 3 == 0 ? LARGE : 600).id);
    }

    List<String> walked = new ArrayList<>();
    String cursor = null;
    int pages = 0;
    EventService.EventPage page;
    do {
      page = ascending("SCMPublishCommit", cursor, "200");
      assertTrue(
          page.events().size() == 1 || bytesOf(page.events()) <= EventQuery.MAX_PAGE_BYTES,
          "a page of " + bytesOf(page.events()) + " bytes");
      assertTrue(!page.events().isEmpty(), "a non-final page is never empty");
      page.events().forEach(e -> walked.add(e.id));
      cursor = page.nextCursor() == null ? null : page.nextCursor().format();
      pages++;
    } while (cursor != null);

    assertEquals(expected, walked);
    assertTrue(pages > 1, "the budget split the walk");
  }

  @Test
  void rowsOfTheUsualSizeStillFillTheLimit() {
    for (int i = 0; i < 25; i++) {
      record("BuildStatusChanged", i, 600);
    }

    EventService.EventPage page =
        eventService.list(EventQuery.of("BuildStatusChanged", null, null, null, "20"));
    assertEquals(20, page.events().size());
    assertNotNull(page.nextCursor());
  }

  // ---- qits-3649: what one request reads, counted by Hibernate rather than inferred ----

  @Test
  void aCatchUpOverThirtyThousandSmallEventsLoadsOnlyEachPagesRows() {
    // The shape of 2026-12-09: qits-3598's backfill stored ~32k SoftwareReleaseUnchanged rows in one
    // instant, spread over two months of occurredAt, and every consumer walked them.
    int total = 30_000;
    bulkInsert("SoftwareReleaseUnchanged", total, 600);

    // A client asking loosely for 5,000 rows is walked 500 at a time, and no request reads more
    // than its page and the one row past it.
    Set<String> seen = walk("SoftwareReleaseUnchanged", "asc", "5000", EventQuery.MAX_LIMIT);
    assertEquals(total, seen.size());

    // The stored order is the one the backfill's single instant lands in: every row ties on
    // created_at, and the id alone orders the walk.
    Set<String> stored = walk("SoftwareReleaseUnchanged", "stored", "200", 200);
    assertEquals(total, stored.size());
  }

  @Test
  void aCatchUpOverLargeEventsLoadsOnlyEachPagesRowsAndStaysWithinTheBudget() {
    for (int i = 0; i < 24; i++) {
      record("SCMPublishCommit", i, i % 4 == 0 ? (int) EventQuery.MAX_PAGE_BYTES + 4096 : LARGE);
    }

    assertEquals(24, walk("SCMPublishCommit", "asc", "500", 500).size());
    assertEquals(24, walk("SCMPublishCommit", "stored", "500", 500).size());
  }

  /**
   * Walks the whole log by its cursor and, for every request, asserts what Hibernate counted: the
   * rows it materialized as events are exactly the page's, no statement returned more than the
   * page plus the one look-ahead row, and the page is within the byte budget unless it is a single
   * row. Returns every id walked, asserting none came twice.
   */
  private Set<String> walk(String name, String order, String limit, int pageCap) {
    Statistics statistics =
        eventRepository
            .getEntityManager()
            .getEntityManagerFactory()
            .unwrap(SessionFactory.class)
            .getStatistics();
    statistics.setStatisticsEnabled(true);
    Set<String> seen = new HashSet<>();
    String cursor = null;
    do {
      String from = cursor;
      statistics.clear();
      EventService.EventPage page =
          measured(
              () ->
                  eventService.list(
                      EventQuery.of(name, null, null, from, limit, List.of(), order)));
      int rows = page.events().size();
      assertTrue(rows >= 1 && rows <= pageCap, "a page of " + rows + " rows");
      assertEquals(rows, statistics.getEntityLoadCount(), "rows loaded for a page of " + rows);
      assertEquals(2, statistics.getQueryExecutionCount(), "the id read and the row load");
      for (String statement : statistics.getQueries()) {
        long returned = statistics.getQueryStatistics(statement).getExecutionRowCount();
        assertTrue(
            returned <= pageCap + 1L, returned + " rows from one statement: " + statement);
      }
      assertTrue(
          rows == 1 || bytesOf(page.events()) <= EventQuery.MAX_PAGE_BYTES,
          "a page of " + bytesOf(page.events()) + " bytes");
      page.events().forEach(e -> assertTrue(seen.add(e.id), "walked twice: " + e.id));
      cursor = page.nextCursor() == null ? null : page.nextCursor().format();
    } while (cursor != null);
    statistics.setStatisticsEnabled(false);
    return seen;
  }

  /** One request's worth of work, in a session of its own as an HTTP request would have. */
  private static <T> T measured(Supplier<T> request) {
    return QuarkusTransaction.requiringNew().call(request::get);
  }

  /** {@code count} rows of about {@code payloadBytes} each, stored in one statement and one instant. */
  private void bulkInsert(String name, int count, int payloadBytes) {
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                eventRepository
                    .getEntityManager()
                    .createNativeQuery(
                        "insert into event (id, name, occurred_at, payload, publisher, sender,"
                            + " created_at, updated_at)"
                            + " select gen_random_uuid()::text, :name,"
                            + " timestamp with time zone '2026-10-02T00:00:00Z' + g * interval '3 minutes',"
                            + " '{\"n\":' || g || ',\"pad\":\"' || repeat('x', :pad) || '\"}',"
                            + " :publisher, :sender, now(), now()"
                            + " from generate_series(1, :count) g")
                    .setParameter("name", name)
                    .setParameter("pad", payloadBytes)
                    .setParameter("publisher", PUBLISHER)
                    .setParameter("sender", SENDER)
                    .setParameter("count", count)
                    .executeUpdate());
  }

  private EventService.EventPage ascending(String name, String cursor, String limit) {
    return eventService.list(EventQuery.of(name, null, null, cursor, limit, List.of(), "asc"));
  }

  private Event record(String name, int second, int payloadBytes) {
    String message = "m".repeat(Math.max(0, payloadBytes - "{\"message\":\"\"}".length()));
    return eventService.create(
        name,
        Instant.parse("2026-10-31T13:00:00Z").plusSeconds(second),
        "{\"message\":\"" + message + "\"}",
        null,
        null,
        null,
        PUBLISHER,
        SENDER);
  }

  private static long bytesOf(List<Event> events) {
    return events.stream().mapToLong(EventPageBudgetTest::payloadBytes).sum();
  }

  private static int payloadBytes(Event event) {
    return event.payload.getBytes(StandardCharsets.UTF_8).length;
  }
}
