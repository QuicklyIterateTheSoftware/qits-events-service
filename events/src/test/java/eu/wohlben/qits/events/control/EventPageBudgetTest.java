package eu.wohlben.qits.events.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.events.entity.Event;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.hibernate.engine.spi.SessionImplementor;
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
