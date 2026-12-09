package eu.wohlben.qits.events.control;

import eu.wohlben.qits.events.error.BadRequestException;
import java.util.Locale;

/**
 * Which way a page of the log runs: newest first, or oldest first.
 *
 * <p><b>Newest first is what a person reads and oldest first is what a machine catches up on.</b> A
 * durable consumer keeps a watermark — the last row it handled — and after a restart or a cutover it
 * has to read <em>forward</em> from it until it reaches the head. Descending cannot express that: it
 * walks away from the watermark, so a consumer would have to page all of history back to its own
 * position and reverse it. Ascending is the same page, the same cursor and the same filters, with the
 * comparison flipped.
 *
 * <p>The tie-safety is flipped with it, and that is the half worth naming. Sibling events published
 * by one pipeline run share the run's finish instant, so both directions need the id in the
 * comparison as well as in the sort — see {@link EventCursor}:
 *
 * <pre>
 * DESC: occurred_at &lt; :at or (occurred_at = :at and id &lt; :id)
 * ASC:  occurred_at &gt; :at or (occurred_at = :at and id &gt; :id)
 * </pre>
 */
public enum EventOrder {

  /** Newest first — the log as a person reads it, and what a request that says nothing gets. */
  DESC,

  /** Oldest first — the direction a durable consumer catches up in, from its watermark forward. */
  ASC,

  /**
   * Oldest first <b>by when this log stored the row</b> — {@code created_at}, then id — rather than
   * by when the publisher says it happened (qits-3633).
   *
   * <p>{@link #ASC} is the wrong axis for a watermark. A publisher's outbox retries a row it could
   * not deliver with its original {@code occurredAt}, so a row can be stored minutes after rows that
   * happened later — measured on 2026-12-09: four {@code BuildSuccessful} rows of 08:03-08:04
   * stored at 08:05:40-45, after one of 08:05:29 had been stored at 08:05:39. A consumer paging by
   * {@code occurredAt} had already read past 08:05:29, so the four landed below its watermark and
   * were never offered. Storage order is the order rows become readable in, so a watermark on it
   * can only be overtaken by rows that are genuinely new.
   *
   * <p>Its cursor is the id of the last row handled — the log resolves where that row was stored —
   * or the {@code <createdAt>,<id>} pair a page hands back. Rows stored within the last few seconds
   * are held back (see {@code EventService}) so that a slower concurrent insert, whose {@code
   * created_at} is earlier than a row that committed first, cannot be paged past either.
   */
  STORED;

  /**
   * The caller's {@code ?order=} text, or {@link #DESC} when there is none.
   *
   * <p>Blank is absent, the rule every filter here follows. A value that is neither spelling is a
   * 400 naming the parameter rather than a silent fall back to descending: {@code order} is a
   * parameter this service defined, so a misspelling is a client error, and answering it with the
   * <em>opposite</em> direction would hand a catch-up consumer the head of the log and let it record
   * a watermark it never reached.
   *
   * <p>Case is not part of the vocabulary — {@code ASC} and {@code asc} are one value — because the
   * two spellings could not mean different things and refusing one would only be ceremony.
   */
  public static EventOrder parse(String raw) {
    if (raw == null || raw.isBlank()) {
      return DESC;
    }
    String spelling = raw.trim().toLowerCase(Locale.ROOT);
    if (spelling.equals("asc")) {
      return ASC;
    }
    if (spelling.equals("desc")) {
      return DESC;
    }
    if (spelling.equals("stored")) {
      return STORED;
    }
    throw new BadRequestException("order must be asc, desc or stored");
  }
}
