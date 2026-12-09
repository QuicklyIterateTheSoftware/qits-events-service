package eu.wohlben.qits.events.stream;

/**
 * One open reader of the event stream, seen by the fan-out — everything {@link
 * EventStreamSubscriptions} needs to know about a connection, and nothing about how that connection
 * is carried.
 *
 * <p><b>This interface exists so there is one subscription table and not two.</b> The stream has two
 * transports now — the {@code @WebSocket} at {@code /events/stream} that every sibling service's
 * eventstream jar dials, and the Server-Sent Events route at {@code /events/api/stream} that a
 * browser's {@code EventSource} opens — and they differ in exactly three things: how a client says
 * what it wants, how a frame is written, and how the connection ends. Everything else is shared: the
 * signature vocabulary, the {@code *} wildcard, "subscribed to nothing until you say otherwise",
 * matching, the {@code AFTER_SUCCESS} observer, one serialization of {@link
 * eu.wohlben.qits.events.dto.EventCreated}. A second implementation of that would be a second place
 * for the bus's live semantics to be wrong in, and the two would drift the first time either was
 * touched.
 *
 * <p>Three methods answer the three questions the fan-out asks; the rest is the budget's
 * bookkeeping ({@link BoundedSink} keeps it once for both transports):
 *
 * <ul>
 *   <li>{@link #id()} — the key this reader is held under. It has to be stable for the whole life of
 *       the connection, because a subscribe frame and a close both find the entry by it.
 *   <li>{@link #isOpen()} — a cheap "is this worth writing to", checked immediately before a push.
 *       It is not a guarantee: a connection can die between the check and the write, which is why
 *       the write itself must also survive a dead peer.
 *   <li>{@link #send(String, String, long)} — write one frame, <b>without blocking and without
 *       throwing</b>. The fan-out runs on the thread that completed the create's transaction, so an
 *       implementation that waited on the wire would hold a committed write hostage to the slowest
 *       reader on the bus. Failure is the implementation's own to log and drop; one broken reader
 *       costs its own frame and nothing else.
 * </ul>
 *
 * <p><b>{@code send} takes the event id beside the frame</b>, rather than the frame alone, because
 * the two transports carry it in different places. The websocket carries it only inside the JSON —
 * the frame <em>is</em> the envelope — while SSE has an {@code id:} field of its own that the
 * protocol reserves for exactly this, and that a client sends back as {@code Last-Event-ID} when it
 * reconnects. Handing both to the sink lets the SSE side fill that field without re-parsing the JSON
 * it was just given, and costs the websocket side an ignored parameter. The id is the same value in
 * both places; it is not two ids.
 */
interface EventStreamSink {

  /** The key this reader is registered under, stable for the life of the connection. */
  String id();

  /** Which transport carries it, as the gauges label it: {@code websocket} or {@code sse}. */
  String transport();

  /** A cheap pre-check, not a promise: a connection can still die before the next write lands. */
  boolean isOpen();

  /**
   * Write one frame. Never blocks, never throws upwards — see the class comment.
   *
   * @param eventId the id of the event this frame describes, for transports with a field for it
   * @param frame the serialized {@link eu.wohlben.qits.events.dto.EventCreated}, one per transport
   *     and byte-identical across them
   * @param bytes the frame's length in UTF-8, measured once per event by the fan-out (qits-3652)
   */
  void send(String eventId, String frame, long bytes);

  /** UTF-8 bytes of frames handed to this reader and not yet written, failed or dropped. */
  long pendingBytes();

  /**
   * The part of {@link #pendingBytes()} that is a backlog: all of it once two or more frames are
   * owed, nothing while at most one is. A single large frame owed to an otherwise idle reader is
   * being written, not piling up, and shedding readers for it would send every subscriber of a
   * 1.8 MiB commit message into catch-up together (qits-3599, qits-3652).
   */
  long backlogBytes();

  /**
   * {@link System#nanoTime()} when a frame last left for this reader, or when it was last handed a
   * frame while owing nothing. A reader that keeps up moves it all the time; a stalled one does
   * not, and only a stalled one is shed for the global budget (qits-3652).
   */
  long lastProgressNanos();

  /**
   * End this reader because the stream's global budget is spent (qits-3652): 1013 on a websocket,
   * a reset response on SSE. Idempotent, non-blocking; {@link #isOpen()} answers false from then on.
   */
  void shed(String why);
}
