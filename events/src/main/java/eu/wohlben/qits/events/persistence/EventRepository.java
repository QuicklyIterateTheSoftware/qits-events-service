package eu.wohlben.qits.events.persistence;

import eu.wohlben.qits.events.control.EventOrder;
import eu.wohlben.qits.events.control.EventQuery;
import eu.wohlben.qits.events.entity.Event;
import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import io.quarkus.panache.common.Parameters;
import io.quarkus.panache.common.Sort;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@ApplicationScoped
public class EventRepository implements PanacheRepositoryBase<Event, String> {

  /**
   * Newest first, by the caller's {@code occurredAt} rather than by insertion order — a backfilled
   * event belongs where it happened, which is the only ordering an event log can be read by — and
   * then <b>by id</b>, descending.
   *
   * <p>The id is not decoration. {@code occurredAt} is not unique and cannot be made unique: the
   * events one pipeline run publishes carry the run's finish instant, so a fork's siblings tie by
   * construction. Sorted on {@code occurredAt} alone the order of a tied pair is whatever the
   * database felt like this time, which makes two identical requests disagree and makes any cursor
   * over the list lossy. Adding the primary key makes the order <b>total</b>, and that is a
   * correctness property this list needs whether or not anyone pages it.
   */
  private static final Sort NEWEST_FIRST =
      Sort.by("occurredAt", Sort.Direction.Descending).and("id", Sort.Direction.Descending);

  /**
   * The same total order read the other way — for a durable consumer catching up from its watermark,
   * which walks forward through history rather than backwards from the head.
   *
   * <p><b>Both halves are reversed, not just the first.</b> Sorting ascending by {@code occurredAt}
   * and descending by id would still be a total order and would still be wrong: the cursor predicate
   * compares the id in the direction the page runs, so a sort that disagreed with it would skip rows
   * inside a tie — the exact failure the composite cursor exists to prevent.
   */
  private static final Sort OLDEST_FIRST =
      Sort.by("occurredAt", Sort.Direction.Ascending).and("id", Sort.Direction.Ascending);

  /**
   * Oldest first by when this log stored the row, then by id — {@link EventOrder#STORED}, the order
   * a durable consumer's watermark can trust (qits-3633). {@code createdAt} ties far less than
   * {@code occurredAt} does, but it can, so the id makes it total exactly as above.
   */
  private static final Sort FIRST_STORED =
      Sort.by("createdAt", Sort.Direction.Ascending).and("id", Sort.Direction.Ascending);

  /**
   * One page of the log, and whether more rows lie past it.
   *
   * @param events the rows, in the page's order
   * @param more whether the query matches rows beyond the last one — the only thing a {@code
   *     nextCursor} is decided by
   */
  public record Page(List<Event> events, boolean more) {}

  /**
   * One page of the log, in the order the query asks for, filtered as it says, and at most {@code
   * query.limit()} rows <b>and</b> at most {@code maxBytes} of payload and description — but never
   * fewer than one row while any match (qits-3599).
   *
   * <p><b>Two reads, so that only the page is ever loaded.</b> The first reads each matching row's
   * id and size and nothing else, one row more than the limit — {@code octet_length} answers from
   * the stored value's header, so a 1.8 MiB payload costs PostgreSQL no more than a 1 KiB one and
   * crosses the wire as a number. The page is cut where the next row would pass either bound. The
   * second loads exactly the rows that made the cut. A single read with the limit alone, which this
   * used to be, materialized every payload of the page whatever its size: 200 rows of October's
   * commit messages are tens of MB as JDBC bytes, again as strings and again as the JSON answer,
   * and a few such catch-ups at once filled the heap (qits-3599).
   *
   * <p>A row the first read named and the second no longer finds was deleted in between; the page is
   * simply one row shorter, and the cursor of its last row is still a true watermark.
   */
  public Page listPage(EventQuery query, long maxBytes) {
    return listPage(query, maxBytes, null);
  }

  /**
   * As {@link #listPage(EventQuery, long)}, and for {@link EventOrder#STORED} only rows stored at or
   * before {@code settledBefore}: a row whose insert is still in flight can commit with a {@code
   * created_at} earlier than one already visible, and holding the newest few seconds back is what
   * stops a reader from paging past it. Null holds nothing back; the other orders ignore it.
   */
  public Page listPage(EventQuery query, long maxBytes, Instant settledBefore) {
    List<String> clauses = new ArrayList<>();
    Parameters parameters = new Parameters();

    if (!query.names().isEmpty()) {
      clauses.add("name in :names");
      parameters.and("names", query.names());
    }
    if (query.since() != null) {
      clauses.add("occurredAt >= :since");
      parameters.and("since", query.since());
    }
    if (query.search() != null) {
      // The payload is text the server treats as opaque, so this is a scan and no index can help
      // it — see V1__init.sql for why that is the honest answer at this table's size.
      clauses.add("lower(payload) like :search escape '!'");
      parameters.and("search", query.search());
    }
    if (query.environment() != null) {
      // An equality on the event's own column — what idx_event_environment exists for — rather
      // than a payload scan: the tier is envelope data, so the filter never touches the payload.
      clauses.add("environment = :environment");
      parameters.and("environment", query.environment());
    }
    for (int i = 0; i < query.attrFilters().size(); i++) {
      // One clause per ?attr=, same scan as ?q= above, narrowed to one "key":"value" fragment —
      // AttrFilter.patterns already built the escaped patterns, this just binds them. A filter
      // ProjectNames widened (a project's slug and its UUID, qits-2947) accepts any of its values.
      List<String> patterns = query.attrFilters().get(i).patterns();
      List<String> alternatives = new ArrayList<>();
      for (int j = 0; j < patterns.size(); j++) {
        String name = "attr" + i + "_" + j;
        alternatives.add("lower(payload) like :" + name + " escape '!'");
        parameters.and(name, patterns.get(j));
      }
      clauses.add(
          alternatives.size() == 1
              ? alternatives.get(0)
              : "(" + String.join(" or ", alternatives) + ")");
    }
    boolean stored = query.order() == EventOrder.STORED;
    boolean ascending = query.order() == EventOrder.ASC || stored;
    // The column the order and the cursor's instant half run on: the publisher's clock, or this
    // log's own for the stored order.
    String at = stored ? "createdAt" : "occurredAt";
    if (stored && settledBefore != null) {
      clauses.add("createdAt <= :settledBefore");
      parameters.and("settledBefore", settledBefore);
    }
    if (query.cursor() != null) {
      // The composite predicate: strictly past the cursor's instant, or the same instant and an id
      // past its id. This is the half a scalar `before=<occurredAt>` cursor cannot express, and the
      // reason a fork's siblings survive a page boundary. Descending reads it as "older, or a
      // smaller id at the same instant"; ascending is the same sentence with both comparisons
      // turned round, so the row the cursor names is excluded either way and nothing beside it is.
      String past = ascending ? ">" : "<";
      clauses.add(
          "(" + at + " " + past + " :cursorAt"
              + " or (" + at + " = :cursorAt and id " + past + " :cursorId))");
      parameters.and("cursorAt", query.cursor().occurredAt()).and("cursorId", query.cursor().id());
    }

    // `1 = 1` is the unfiltered reading. Panache appends the sort to a where clause, so there has to
    // be one to append to.
    String where = clauses.isEmpty() ? "1 = 1" : String.join(" and ", clauses);
    // The same total order as FIRST_STORED / OLDEST_FIRST / NEWEST_FIRST, spelled for the two
    // hand-written selects below (the id read and the row load).
    String direction = ascending ? "asc" : "desc";
    var sizes =
        getEntityManager()
            .createQuery(
                "select e.id, octet_length(coalesce(e.payload, ''))"
                    + " + octet_length(coalesce(e.description, ''))"
                    + " from Event e where " + where
                    + " order by e." + at + " " + direction + ", e.id " + direction,
                Object[].class)
            .setMaxResults(query.limit() + 1);
    parameters.map().forEach(sizes::setParameter);
    List<Object[]> candidates = sizes.getResultList();

    List<String> ids = new ArrayList<>();
    long bytes = 0;
    for (Object[] candidate : candidates) {
      long size = ((Number) candidate[1]).longValue();
      if (ids.size() == query.limit() || (!ids.isEmpty() && bytes + size > maxBytes)) {
        break;
      }
      ids.add((String) candidate[0]);
      bytes += size;
    }
    boolean more = candidates.size() > ids.size();
    if (ids.isEmpty()) {
      return new Page(List.of(), false);
    }
    return new Page(rowsOf(ids, stored ? "created_at" : "occurred_at", direction), more);
  }

  /**
   * The rows the id read named, in the page's order — <b>one SQL statement whatever the page's
   * size</b> (qits-3649).
   *
   * <p>This was {@code list("id in ?1", sort, ids)}, which Hibernate expands into {@code in
   * (?,?,…)} with one placeholder per id: a page of 1 row, of 37 rows and of 200 rows were three
   * different statements, up to {@link EventQuery#MAX_LIMIT} of them. pgjdbc keeps a parsed copy of
   * each statement it prepares in a per-connection cache (256 statements, 5 MiB by its own
   * estimate), so each pooled connection could hold a long statement for every page size the
   * catch-ups happened to produce — heap no page ever needed. {@code id = any(?)} binds the ids as a
   * single array, so the statement is the same text for every page, and the primary key still
   * answers it.
   *
   * <p>The order is spelled again because {@code any} does not keep the array's order: the page's
   * own total order, by the instant column it runs on and then the id.
   */
  private List<Event> rowsOf(List<String> ids, String atColumn, String direction) {
    @SuppressWarnings("unchecked")
    List<Event> rows =
        getEntityManager()
            .createNativeQuery(
                "select * from event where id = any(:ids)"
                    + " order by " + atColumn + " " + direction + ", id " + direction,
                Event.class)
            .setParameter("ids", ids.toArray(String[]::new))
            .getResultList();
    return rows;
  }

  /**
   * The events caused by one event, newest first — the downward half of a chain walk, and the query
   * {@code idx_event_parent_id} exists for.
   *
   * <p>Unpaged, deliberately: a parent's children are one per artifact a pipeline declares, so the
   * shape is bounded by a file in a repository rather than by history. It takes the same total order
   * as the log, and that matters here more than anywhere — a fork's two children carry the run's
   * finish instant to the microsecond, so without the id they are the one pair of rows a database is
   * free to hand back in a different order each time.
   *
   * <p>An unknown parent yields an empty list rather than an absence: this log does not know whether
   * an id it has never seen is wrong or merely not here yet, and "no children" is the true answer
   * to the question that was asked either way.
   */
  public List<Event> listChildrenOf(String parentId) {
    // Capped in SQL all the same (qits-3649): a parent's children are bounded by a pipeline file in
    // practice, but nothing in the log enforces that, and no read here may load an unbounded set.
    return find("parentId", NEWEST_FIRST, parentId).range(0, EventQuery.MAX_LIMIT - 1).list();
  }

  /**
   * The payloads of the {@code ProjectChanged} events that name {@code value} as their project's
   * {@code projectId} or {@code slug} — what {@link eu.wohlben.qits.events.control.ProjectNames}
   * learns a project's names from. The same exact-fragment scan as {@code ?attr=}, over one name,
   * which {@code idx_event_name_occurred_at} narrows.
   *
   * @param patterns {@code lower(payload) like} patterns, built by {@code AttrFilter}; any matches
   */
  public List<String> projectChangedPayloadsMatching(List<String> patterns) {
    if (patterns.isEmpty()) {
      return List.of();
    }
    StringBuilder jpql =
        new StringBuilder("select e.payload from Event e where e.name = 'ProjectChanged' and (");
    for (int i = 0; i < patterns.size(); i++) {
      jpql.append(i == 0 ? "" : " or ")
          .append("lower(e.payload) like :p")
          .append(i)
          .append(" escape '!'");
    }
    // Newest first and capped in SQL (qits-3649): a project's renames are few, and the newest
    // MAX_LIMIT of them hold every name it can still be asked by.
    jpql.append(") order by e.occurredAt desc, e.id desc");
    var query =
        getEntityManager()
            .createQuery(jpql.toString(), String.class)
            .setMaxResults(EventQuery.MAX_LIMIT);
    for (int i = 0; i < patterns.size(); i++) {
      query.setParameter("p" + i, patterns.get(i));
    }
    return query.getResultList();
  }

  /**
   * Every name the log holds, once each, in alphabetical order — the vocabulary a filter offers and
   * a subscriber names in its subscribe frame.
   *
   * <p>It is a route of its own because the alternative is fetching all of history to learn five
   * strings, which is the thing paging exists to stop.
   */
  public List<String> distinctNames() {
    return getEntityManager()
        .createQuery("select distinct e.name from Event e order by e.name", String.class)
        .getResultList();
  }
}
