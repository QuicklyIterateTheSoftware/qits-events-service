package eu.wohlben.qits.events.stream;

import io.quarkus.websockets.next.CloseReason;
import io.quarkus.websockets.next.WebSocketConnection;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jboss.logging.Logger;

/**
 * The {@link EventStreamSink} over a websockets-next connection — the transport {@link
 * EventStreamSocket} owns, and the one every sibling service's eventstream jar dials.
 *
 * <p>It carries the send discipline that used to live inside {@code EventStreamSubscriptions.push}
 * and is unchanged by the move: {@code sendText(…)} is a {@code Uni}, subscribed to with a failure
 * handler, and never {@code sendTextAndAwait} — which is {@code sendText(…).await().indefinitely()}
 * under a friendlier name, the shape qits-ci banned by name. The fan-out runs on the thread that
 * completed the create's transaction; a wait here would let one dead subscriber hold a committed
 * write forever.
 *
 * <p>{@code eventId} is ignored, and that is the contract rather than an omission: this transport's
 * frame <em>is</em> the envelope, so the id is already in the bytes being written. Writing it a
 * second time would be a second place for one value to be read from.
 *
 * <p><b>The backlog is bounded (qits-3599).</b> A write that was handed over but has not reached the
 * socket yet sits in this process: netty's outbound buffer, and with TLS the engine's queue in
 * front of it. A reader that stops reading (a stalled client or a half-open connection) used to
 * keep every frame it was owed. One paused subscriber on {@code *} held +46 MiB of heap for 10 000
 * frames of 4 KiB, and that grows with the bus for as long as the connection lives. Each frame's
 * size (its length in chars, which is close enough to its UTF-8 bytes for a bound) is counted
 * when it is handed over and uncounted when the write completes or fails. A frame that would take
 * the count past {@link #maxPending} is not written, unless nothing else is queued: a single frame
 * larger than the bound goes out to an idle reader (qits-3599). The connection is closed instead, once, with
 * {@link #OVERFLOW} ({@code 1013 Try Again Later}), and {@link #isOpen()} answers false from then
 * on, so the fan-out forgets it on the next push. Nothing is dropped silently: the subscriber
 * sees the close, redials and catches up from its cursor on {@code /events/api/events}. That is
 * what the eventstream jar does on every close.
 */
final class WebSocketSink implements EventStreamSink {

  private static final Logger LOG = Logger.getLogger(WebSocketSink.class);

  /** Why an overflowing reader is closed: retry later, and catch up from the log when you do. */
  static final CloseReason OVERFLOW =
      new CloseReason(
          1013, "event stream backlog over its bound; reconnect and catch up from /events/api/events");

  private final WebSocketConnection connection;

  /** The most chars of frames this reader may owe at once before it is closed. */
  private final long maxPending;

  /** Chars of frames handed to the connection and not yet written or failed. */
  private final AtomicLong pending = new AtomicLong();

  /** Set once, by the frame that overflowed: the close is sent at most once. */
  private final AtomicBoolean overflowed = new AtomicBoolean();

  WebSocketSink(WebSocketConnection connection, long maxPending) {
    this.connection = connection;
    this.maxPending = maxPending;
  }

  @Override
  public String id() {
    return connection.id();
  }

  @Override
  public boolean isOpen() {
    return !overflowed.get() && connection.isOpen();
  }

  /** Chars of frames owed right now; a seam for the suite. */
  long pending() {
    return pending.get();
  }

  @Override
  public void send(String eventId, String frame) {
    if (overflowed.get()) {
      return;
    }
    long size = frame.length();
    long owed = pending.addAndGet(size);
    // The bound is on the BACKLOG, not on one frame: a frame larger than the bound is still
    // written when nothing else is queued (qits-3599). The log holds 1.8 MiB commit messages, and
    // a 1 MiB bound per frame would close every subscriber of such an event at once and send them
    // all into catch-up together. Only a frame queued behind others can overflow.
    if (owed > maxPending && owed != size) {
      pending.addAndGet(-size);
      overflow();
      return;
    }
    connection
        .sendText(frame)
        .subscribe()
        .with(
            sent -> pending.addAndGet(-size),
            failure -> {
              pending.addAndGet(-size);
              LOG.debugf(
                  "Dropped a stream frame for connection %s: %s",
                  connection.id(), failure.getMessage());
            });
  }

  private void overflow() {
    if (!overflowed.compareAndSet(false, true)) {
      return;
    }
    LOG.warnf(
        "Stream connection %s owes %d chars of frames, past the %d bound: closing it so it"
            + " reconnects and catches up",
        connection.id(), pending.get(), maxPending);
    connection
        .close(OVERFLOW)
        .subscribe()
        .with(
            closed -> {},
            failure ->
                LOG.debugf(
                    "Could not close overflowing stream connection %s: %s",
                    connection.id(), failure.getMessage()));
  }
}
