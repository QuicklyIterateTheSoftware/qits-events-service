package eu.wohlben.qits.events.stream;

import io.quarkus.websockets.next.CloseReason;
import io.quarkus.websockets.next.WebSocketConnection;
import java.util.concurrent.atomic.AtomicLong;
import org.jboss.logging.Logger;

/**
 * The {@link EventStreamSink} over a websockets-next connection — the transport {@link
 * EventStreamSocket} owns, and the one every sibling service's eventstream jar dials.
 *
 * <p>It carries the send discipline that used to live inside {@code EventStreamSubscriptions.push}
 * and is unchanged by the move: {@code sendText(…)} is a {@code Uni}, subscribed to with a failure
 * handler, and never {@code sendTextAndAwait} — which is {@code sendText(…).await().indefinitely()}
 * under a friendlier name, the shape qits-ci banned by name. The fan-out runs on its one ordered
 * thread (qits-3652); a wait here would let one dead subscriber stall the stream for everybody.
 * The UTF-8 frame Vert.x builds from the String is per connection and allocated here, on that
 * thread, never in the creating transaction's hook.
 *
 * <p>{@code eventId} is ignored, and that is the contract rather than an omission: this transport's
 * frame <em>is</em> the envelope, so the id is already in the bytes being written. Writing it a
 * second time would be a second place for one value to be read from.
 *
 * <p><b>The backlog is bounded (qits-3599), per reader here and across readers in {@link
 * EventStreamSubscriptions} (qits-3652); {@link BoundedSink} keeps the count.</b> A write that was handed over but has
 * not reached the socket yet sits in this process: netty's outbound buffer, and with TLS the engine's queue in
 * front of it. A reader that stops reading (a stalled client or a half-open connection) used to
 * keep every frame it was owed. One paused subscriber on {@code *} held +46 MiB of heap for 10 000
 * frames of 4 KiB, and that grows with the bus for as long as the connection lives. Each frame's
 * size (its UTF-8 length, measured once per event by the fan-out since qits-3652) is counted
 * when it is handed over and uncounted when the write completes or fails. A frame that would take
 * the count past the per-reader bound is not written, unless nothing else is queued: a single frame
 * larger than the bound goes out to an idle reader (qits-3599). The connection is closed instead, once, with
 * {@link #OVERFLOW} ({@code 1013 Try Again Later}), and {@link #isOpen()} answers false from then
 * on, so the fan-out forgets it on the next push. Nothing is dropped silently: the subscriber
 * sees the close, redials and catches up from its cursor on {@code /events/api/events}. That is
 * what the eventstream jar does on every close.
 */
final class WebSocketSink extends BoundedSink {

  private static final Logger LOG = Logger.getLogger(WebSocketSink.class);

  static final String TRANSPORT = "websocket";

  /** Why an overflowing reader is closed: retry later, and catch up from the log when you do. */
  static final CloseReason OVERFLOW =
      new CloseReason(
          1013, "event stream backlog over its bound; reconnect and catch up from /events/api/events");

  private final WebSocketConnection connection;

  WebSocketSink(WebSocketConnection connection, long maxPending, AtomicLong transportPending) {
    super(maxPending, transportPending);
    this.connection = connection;
  }

  @Override
  public String id() {
    return connection.id();
  }

  @Override
  public String transport() {
    return TRANSPORT;
  }

  @Override
  boolean transportOpen() {
    return connection.isOpen();
  }

  @Override
  void write(String eventId, String frame, long bytes) {
    connection
        .sendText(frame)
        .subscribe()
        .with(
            sent -> released(bytes),
            failure -> {
              released(bytes);
              LOG.debugf(
                  "Dropped a stream frame for connection %s: %s",
                  connection.id(), failure.getMessage());
            });
  }

  /**
   * The close frame queues behind what the reader already owes, and Vert.x starts its closing
   * timeout only once that frame is written. A reader that never reads again therefore keeps its
   * backlog until TCP gives up on it; what the close buys is that it leaves the fan-out at once
   * and owes nothing more. The gauge keeps counting what it still holds.
   */
  @Override
  void abort() {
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
