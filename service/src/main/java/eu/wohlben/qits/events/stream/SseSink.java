package eu.wohlben.qits.events.stream;

import io.smallrye.mutiny.subscription.MultiEmitter;
import jakarta.ws.rs.sse.OutboundSseEvent;
import jakarta.ws.rs.sse.Sse;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The {@link EventStreamSink} over a Server-Sent Events response — the transport {@link
 * EventStreamResource} owns, and the one a browser's {@code EventSource} opens.
 *
 * <p>It wraps the Mutiny {@link MultiEmitter} the resource's {@code Multi<OutboundSseEvent>} is
 * built from. {@code emit} hands the event to the emitter's buffer and returns; the write to the
 * socket happens on whatever thread the SSE subscriber is draining on, which is what keeps the
 * fan-out's "never block the thread that committed the write" rule true for this transport too.
 *
 * <p><b>Three deliberate absences in the event this builds, all of them wire-visible.</b>
 *
 * <ul>
 *   <li><b>No media type.</b> RESTEasy Reactive writes a {@code content-type:} field into the SSE
 *       frame if — and only if — the event carries one ({@code OutboundSseEventImpl.isMediaTypeSet}),
 *       and with none set it serializes the data against the resource's stream element type, falling
 *       back to {@code text/plain}. The data here is <em>already</em> a JSON document as a String, so
 *       {@code text/plain} is what writes it verbatim; declaring {@code application/json} would route
 *       it through the Jackson writer and deliver a quoted JSON <em>string</em> — the envelope
 *       escaped inside itself — which is why this route also carries no {@code @RestStreamElementType}.
 *   <li><b>No event name.</b> This stream pushes exactly one shape, so a {@code event:} field would
 *       be a constant, and a browser that listened for it by name would break the moment a second
 *       shape arrived under a different one. Readers take {@code onmessage} and read {@code name}
 *       out of the envelope, which is the same discriminator the websocket transport has always
 *       used.
 *   <li><b>No reconnect delay.</b> {@code retry:} would pin the browser's backoff from here; the
 *       default ({@code EventSource}'s own, typically 3s) is the browser's business, and a stream
 *       that is live-only has nothing to say about how urgently to come back.
 * </ul>
 *
 * <p>{@code id:} <b>is</b> set, and it is the one field that earns its place: it is the event's own
 * id — the same value the JSON carries — and it is what a later catch-up read resumes from. A
 * browser hands the last one back as {@code Last-Event-ID} on reconnect for free, so recording it on
 * the wire today is what keeps that protocol addable without breaking anyone, exactly as the
 * websocket envelope's {@code id} does.
 *
 * <p><b>Bounded by bytes as well as frames (qits-3652).</b> The emitter's buffer holds 256 frames,
 * and the log holds commit messages of 1.8 MiB: 256 of those are 460 MiB against a 256 MiB heap.
 * {@link BoundedSink} counts the buffered frames' UTF-8 bytes, and a reader that owes more than its
 * bound, or the largest one when the global budget is spent, is ended with a reset response. Its
 * {@code EventSource} reconnects and the reader catches up from the log.
 */
final class SseSink extends BoundedSink {

  static final String TRANSPORT = "sse";

  private final String id;
  private final Sse sse;

  /** Ends the HTTP response under the stream: RST_STREAM on HTTP/2, a closed connection on 1.1. */
  private final Runnable reset;

  /**
   * The sizes of the data frames in the emitter's buffer, oldest first. Frames leave the buffer in
   * the order they went in, so {@link #delivered} uncounts the head; comments are never counted.
   */
  private final Queue<Long> sizes = new ConcurrentLinkedQueue<>();

  private volatile MultiEmitter<? super OutboundSseEvent> emitter;

  SseSink(String id, Sse sse, long maxPending, AtomicLong transportPending, Runnable reset) {
    super(maxPending, transportPending);
    this.id = id;
    this.sse = sse;
    this.reset = reset;
  }

  /** The emitter exists only once the response is subscribed; the resource hands it over then. */
  void attach(MultiEmitter<? super OutboundSseEvent> emitter) {
    this.emitter = emitter;
  }

  @Override
  public String id() {
    return id;
  }

  @Override
  public String transport() {
    return TRANSPORT;
  }

  @Override
  boolean transportOpen() {
    MultiEmitter<? super OutboundSseEvent> current = emitter;
    return current != null && !current.isCancelled();
  }

  @Override
  void write(String eventId, String frame, long bytes) {
    sizes.add(bytes);
    emitter.emit(sse.newEventBuilder().id(eventId).data(String.class, frame).build());
  }

  /**
   * An event left the emitter's buffer for RESTEasy's writer, which asks for the next one only
   * once this one is written. So from here on it is one write in flight, not part of the backlog.
   */
  void delivered(OutboundSseEvent event) {
    if (event.getData() == null) {
      return;
    }
    Long bytes = sizes.poll();
    if (bytes != null) {
      released(bytes);
    }
  }

  /** The stream ended, and with it the emitter's buffer: whatever was still owed is gone. */
  void terminated() {
    sizes.clear();
    releasedAll();
  }

  /**
   * Ending the emitter alone would not free anything: a failure is delivered only after the
   * buffered frames, at the stalled reader's pace. The reset drops the response at once, the
   * writer's next write fails and cancels the stream, and the buffer goes with it.
   */
  @Override
  void abort() {
    MultiEmitter<? super OutboundSseEvent> current = emitter;
    if (current != null) {
      current.fail(new IllegalStateException("event stream backlog over its bound"));
    }
    reset.run();
  }
}
