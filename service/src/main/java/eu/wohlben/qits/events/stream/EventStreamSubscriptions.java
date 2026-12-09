package eu.wohlben.qits.events.stream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.events.dto.EventCreated;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Who is listening, to what, and the fan-out itself — the half of the event stream that is not a
 * transport.
 *
 * <p>Single instance, single process, in-memory: the plan says so and it is not a shortcut waiting
 * to be paid for. A subscription is worth exactly as long as the connection holding it, so there is
 * nothing to replicate; a second instance of this service would need a real broker rather than a
 * shared table, and that is a different feature.
 *
 * <p><b>One table, two transports.</b> {@link EventStreamSocket} registers a {@link WebSocketSink}
 * and {@link EventStreamResource} registers an {@link SseSink}, and from here they are
 * indistinguishable — same map, same {@code AFTER_SUCCESS} observer, same {@link #matches} rule,
 * same single serialization of the envelope. That is the whole point of {@link EventStreamSink}: a
 * browser reader and a service's eventstream jar are being told about the same bus, and two fan-outs
 * would be two chances to disagree about what "live" means.
 */
@ApplicationScoped
public class EventStreamSubscriptions {

  private static final Logger LOG = Logger.getLogger(EventStreamSubscriptions.class);

  /** The signature that means "everything" — {@code {"subscribe": ["*"]}}, or {@code ?names=*}. */
  static final String EVERYTHING = "*";

  /**
   * Connection id → what it asked for. Concurrent because frames, closes and the fan-out all arrive
   * on different threads; the value is replaced wholesale rather than mutated, so a broadcast
   * iterating the map always reads one coherent subscription set rather than one being edited.
   */
  private final Map<String, Subscriber> subscribers = new ConcurrentHashMap<>();

  @Inject ObjectMapper objectMapper;

  /**
   * The most UTF-8 bytes one reader may owe, on either transport, before it is ended and left to
   * catch up from the log (qits-3599, qits-3652). 1 MiB is about 1300 frames of the bus's average
   * 0.8 KiB, about an hour of traffic, so a reader that is merely slow for a moment never meets it.
   */
  @ConfigProperty(name = "qits.events.stream.max-pending-bytes", defaultValue = "1048576")
  long maxPendingBytes;

  /**
   * The most every reader's backlog together may hold (qits-3652). Past it the largest backlog is
   * shed first. 32 MiB against a 256 MiB heap whose live set is about 25 MiB: N stalled readers
   * at the per-reader bound can no longer cost N MiB.
   */
  @ConfigProperty(name = "qits.events.stream.max-total-pending-bytes", defaultValue = "33554432")
  long maxTotalPendingBytes;

  /**
   * How many created events may wait for the fan-out thread. It drains them without blocking, so
   * the queue is empty in practice; when it is not, the process is in trouble, and every reader is
   * shed rather than the queue growing.
   */
  static final int FAN_OUT_QUEUE = 1024;

  /** UTF-8 bytes owed per transport, the shed readers' included, for the gauge. */
  private final Map<String, AtomicLong> pending =
      Map.of(
          WebSocketSink.TRANSPORT, new AtomicLong(), SseSink.TRANSPORT, new AtomicLong());

  /**
   * How long a reader with a backlog must have gone without a frame leaving before the global
   * budget may shed it. A reader that keeps up still owes a few frames in flight during a burst;
   * it is not what fills the heap, and shedding it would send healthy consumers into catch-up.
   */
  long stalledAfterNanos = TimeUnit.SECONDS.toNanos(1);

  private ThreadPoolExecutor fanOutThread;

  /**
   * Re-checks the budget once a second. A stall becomes visible only with time, and a quiet bus
   * runs no fan-out that would notice it.
   */
  private ScheduledExecutorService budgetTicker;

  private record Subscriber(EventStreamSink sink, Set<String> signatures) {}

  /**
   * One thread, so frames reach every reader in the order the events committed, and one bounded
   * queue in front of it (qits-3652). The transaction hook hands an event over and returns.
   */
  @PostConstruct
  void start() {
    fanOutThread =
        new ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(FAN_OUT_QUEUE),
            work -> {
              Thread thread = new Thread(work, "qits-events-stream-fan-out");
              thread.setDaemon(true);
              return thread;
            },
            (work, executor) -> overloaded());
    budgetTicker =
        Executors.newSingleThreadScheduledExecutor(
            work -> {
              Thread thread = new Thread(work, "qits-events-stream-budget");
              thread.setDaemon(true);
              return thread;
            });
    budgetTicker.scheduleWithFixedDelay(
        () -> {
          if (backlogBytes() > maxTotalPendingBytes) {
            fanOutThread.execute(this::holdBudget);
          }
        },
        1,
        1,
        TimeUnit.SECONDS);
  }

  @PreDestroy
  void stop() {
    if (budgetTicker != null) {
      budgetTicker.shutdownNow();
    }
    if (fanOutThread != null) {
      fanOutThread.shutdownNow();
    }
  }

  /** The per-reader bound in UTF-8 bytes, for the transports building their sinks. */
  public long maxPendingBytes() {
    return maxPendingBytes;
  }

  /**
   * The running total of bytes owed on one transport. Public rather than package-private for the
   * same reason as {@link #subscriberCountFor}: this bean is reached through its client proxy.
   */
  public AtomicLong pendingCounter(String transport) {
    return pending.get(transport);
  }

  /** UTF-8 bytes owed on one transport right now, the gauge's value. */
  public long pendingBytes(String transport) {
    return pending.get(transport).get();
  }

  /** Open readers on one transport right now, the gauge's value. */
  public long subscriberCount(String transport) {
    return subscribers.values().stream()
        .filter(s -> s.sink().transport().equals(transport))
        .count();
  }

  /**
   * Register a reader that has not named anything yet — the websocket's opening state.
   *
   * <p>Subscribed to nothing until it says otherwise: a connection that has not named a signature
   * has not asked for traffic, and a browser tab that merely opened the socket should not get any.
   */
  void opened(EventStreamSink sink) {
    opened(sink, Set.of());
  }

  /**
   * Register a reader that named its interest at connect time — the SSE route, where {@code ?names=}
   * is on the URL because {@code EventSource} has no way to send a frame afterwards.
   *
   * <p>An empty set is legal and means the same thing it means on the socket: silence. It is
   * <em>not</em> shorthand for everything, on either transport, for the same reason — a reader that
   * has not said what it wants has not asked for the whole log.
   */
  void opened(EventStreamSink sink, Set<String> signatures) {
    subscribers.put(sink.id(), new Subscriber(sink, Set.copyOf(signatures)));
  }

  /** Forget a reader. Idempotent: a close racing a drop-on-write must be able to arrive twice. */
  void closed(String connectionId) {
    subscribers.remove(connectionId);
  }

  /**
   * Apply one {@code {"subscribe": [...]}} frame, replacing the connection's set.
   *
   * <p>Replace rather than add: a client that wants less has no other way to say so, and a set that
   * only ever grew would make a long-lived connection's interest a function of its whole history.
   *
   * <p>A frame that is not that shape is dropped with a debug line and the connection is left open —
   * the same stance qits-ci's daemon socket takes, and for the same reason: one malformed frame from
   * a client must not cost the connection.
   *
   * <p>{@code computeIfPresent}, not {@code put}: a frame racing a close must not resurrect an entry
   * that {@link #closed} has already removed, which would leak a dead connection into every
   * subsequent broadcast.
   *
   * <p>There is no SSE counterpart and there cannot be one — a {@code EventSource} is a one-way
   * response body, so that transport's interest is fixed at connect and changed by reconnecting.
   */
  void subscribe(String connectionId, String frame) {
    Set<String> requested;
    try {
      requested = parseSubscribe(frame);
    } catch (RuntimeException notASubscribeFrame) {
      LOG.debugf(
          "Dropped an unreadable frame from stream connection %s: %s",
          connectionId, notASubscribeFrame.getMessage());
      return;
    }
    subscribers.computeIfPresent(
        connectionId, (id, existing) -> new Subscriber(existing.sink(), requested));
    LOG.debugf("Stream connection %s now subscribed to %s", connectionId, requested);
  }

  /**
   * Push a newly created event to everyone who asked for its name.
   *
   * <p><b>{@code AFTER_SUCCESS}</b>, so a create that rolls back pushes nothing. The alternative —
   * observing the fire itself — would broadcast events that never became rows, and a subscriber has
   * no way to un-see one.
   *
   * <p>Nothing here blocks and nothing here throws upwards. The observer runs on the thread that
   * completed the create's transaction and only hands the event to the fan-out thread (qits-3652),
   * which in turn must not be held by a slow or dead subscriber;
   * every {@link EventStreamSink} owes that guarantee and the two that exist keep it in their own
   * ways (a subscribed {@code Uni} on the socket, a buffered emit on SSE). One broken reader costs
   * its own frame and nothing else — least of all the write that produced it.
   *
   * <p><b>The envelope is serialized once, here, for every reader on every transport.</b> Not once
   * per reader and not once per transport: the bytes a browser reads out of {@code data:} are the
   * bytes a consumer's eventstream jar reads off the socket, and one {@link ObjectMapper} call is
   * what makes that a fact rather than a hope.
   */
  void onEventCreated(@Observes(during = TransactionPhase.AFTER_SUCCESS) EventCreated created) {
    if (subscribers.isEmpty()) {
      return;
    }
    // Handed off, not done here (qits-3652): the 2026-12-09 15:45Z OOM landed in this hook. The
    // serialization and every reader's frame are allocated on the fan-out thread instead.
    fanOutThread.execute(() -> fanOut(created));
  }

  /** Serialize once, measure once, push to every reader that asked, then hold the budget. */
  void fanOut(EventCreated created) {
    String frame;
    try {
      frame = objectMapper.writeValueAsString(created);
    } catch (Exception unserializable) {
      // Cannot happen for a record of Strings and an Instant, and is logged rather than thrown
      // because the row is already committed: there is no caller left to tell.
      LOG.errorf(unserializable, "Could not serialize event %s for the stream", created.id());
      return;
    }
    long bytes = utf8Length(frame);
    for (Subscriber subscriber : subscribers.values()) {
      if (matches(subscriber.signatures(), created.name())) {
        push(subscriber, created.id(), frame, bytes);
      }
    }
    holdBudget();
  }

  /**
   * The global budget (qits-3652). Each reader is bounded on its own, but N stalled readers used
   * to cost N bounds. When the readers' backlogs together pass {@link #maxTotalPendingBytes}, the
   * largest stalled one is shed first, and the next, until the rest fit. Only a backlog counts: a
   * reader owed one frame is being written to. Only a stalled reader is shed: one that keeps up
   * drains its burst on its own, and the ticker comes back for a stall the bus is too quiet to see.
   */
  void holdBudget() {
    long total = backlogBytes();
    if (total <= maxTotalPendingBytes) {
      return;
    }
    long now = System.nanoTime();
    List<EventStreamSink> largestFirst = new ArrayList<>();
    for (Subscriber subscriber : subscribers.values()) {
      EventStreamSink sink = subscriber.sink();
      if (sink.backlogBytes() > 0 && now - sink.lastProgressNanos() >= stalledAfterNanos) {
        largestFirst.add(sink);
      }
    }
    largestFirst.sort(Comparator.comparingLong(EventStreamSink::backlogBytes).reversed());
    for (EventStreamSink sink : largestFirst) {
      if (total <= maxTotalPendingBytes) {
        break;
      }
      long backlog = sink.backlogBytes();
      sink.shed(
          "owes the largest stalled backlog ("
              + backlog
              + " bytes) while the stream owes "
              + total
              + ", past its "
              + maxTotalPendingBytes
              + " budget");
      subscribers.remove(sink.id());
      total -= backlog;
    }
  }

  /** Every reader's backlog together, the figure the budget holds. */
  private long backlogBytes() {
    long total = 0;
    for (Subscriber subscriber : subscribers.values()) {
      total += subscriber.sink().backlogBytes();
    }
    return total;
  }

  /** The fan-out queue is full: shed every reader, which catches up from the log on redial. */
  private void overloaded() {
    LOG.warnf(
        "The stream fan-out has %d events queued: ending every stream connection", FAN_OUT_QUEUE);
    for (Subscriber subscriber : subscribers.values()) {
      subscriber.sink().shed("was open while the fan-out queue was full");
      subscribers.remove(subscriber.sink().id());
    }
  }

  /** A String's length in UTF-8, counted without encoding it. */
  static long utf8Length(String text) {
    long bytes = 0;
    int length = text.length();
    for (int i = 0; i < length; i++) {
      char c = text.charAt(i);
      if (c < 0x80) {
        bytes += 1;
      } else if (c < 0x800) {
        bytes += 2;
      } else if (Character.isHighSurrogate(c)
          && i + 1 < length
          && Character.isLowSurrogate(text.charAt(i + 1))) {
        bytes += 4;
        i++;
      } else {
        bytes += 3;
      }
    }
    return bytes;
  }

  private static boolean matches(Set<String> signatures, String name) {
    return signatures.contains(EVERYTHING) || signatures.contains(name);
  }

  /**
   * How many open connections would be pushed an event named {@code name} right now.
   *
   * <p>A seam for the suite and nothing in this service calls it. Neither transport acknowledges a
   * subscription — the socket's frame takes effect when the server gets round to it, and the SSE
   * route is registered when the response's {@code Multi} is subscribed, which is after the method
   * returned — so a test that recorded an event before that had happened would lose the push forever
   * and flake. Public rather than package-private because this bean is normal-scoped: a client proxy
   * forwards public methods only, and a package-private call would land on the uninitialised proxy
   * instance.
   */
  public int subscriberCountFor(String name) {
    return (int) subscribers.values().stream().filter(s -> matches(s.signatures(), name)).count();
  }

  private void push(Subscriber subscriber, String eventId, String frame, long bytes) {
    EventStreamSink sink = subscriber.sink();
    try {
      if (!sink.isOpen()) {
        // A close this registry has not been told about yet. Drop it here rather than send into it.
        subscribers.remove(sink.id());
        return;
      }
      sink.send(eventId, frame, bytes);
      if (!sink.isOpen()) {
        // It overflowed its own bound on this frame and was shed: out of the fan-out now.
        subscribers.remove(sink.id());
      }
    } catch (RuntimeException wontSend) {
      LOG.debugf("Stream connection %s refused a frame: %s", sink.id(), wontSend.getMessage());
    }
  }

  /**
   * The subscribe frame's one shape. Non-textual and blank entries are ignored rather than rejected:
   * the array is a statement of interest, and there is no interest a blank string could express.
   */
  private Set<String> parseSubscribe(String frame) {
    JsonNode root;
    try {
      root = objectMapper.readTree(frame);
    } catch (Exception notJson) {
      throw new IllegalArgumentException("not JSON: " + notJson.getMessage());
    }
    JsonNode subscribe = root == null ? null : root.get("subscribe");
    if (subscribe == null || !subscribe.isArray()) {
      throw new IllegalArgumentException("no 'subscribe' array");
    }
    Set<String> signatures = new HashSet<>();
    for (JsonNode entry : subscribe) {
      if (entry.isTextual() && !entry.asText().isBlank()) {
        signatures.add(entry.asText());
      }
    }
    return Set.copyOf(signatures);
  }

  /**
   * The same statement of interest spelled as a query parameter — {@code ?names=A,B} — which is the
   * only way an {@code EventSource} can make it, since it cannot send a frame.
   *
   * <p>It lives here rather than on the SSE resource so that the <em>vocabulary</em> has one
   * definition even though it has two syntaxes: {@code *} means everything, blank entries express no
   * interest and are ignored, and <b>absent or empty means nothing at all</b> rather than
   * everything. That last clause is the one worth spelling twice — a missing parameter is a reader
   * that has not said what it wants, and answering it with the whole bus would be the opposite of
   * what the socket does for a connection that has not sent a frame.
   *
   * <p>Never a 400. A parameter that names only blanks is a request for silence, and refusing the
   * connection over it would tell a browser nothing it could act on — {@code EventSource} surfaces a
   * failed connect as an untyped error and then retries it forever.
   */
  static Set<String> parseNames(String names) {
    if (names == null || names.isBlank()) {
      return Set.of();
    }
    Set<String> signatures = new HashSet<>();
    for (String entry : names.split(",")) {
      if (!entry.isBlank()) {
        signatures.add(entry.trim());
      }
    }
    return Set.copyOf(signatures);
  }
}
