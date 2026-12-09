package eu.wohlben.qits.events.stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.events.dto.EventCreated;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.export.CollectionRegistration;
import io.opentelemetry.sdk.metrics.export.MetricReader;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.helpers.test.AssertSubscriber;
import io.smallrye.mutiny.subscription.MultiEmitter;
import jakarta.ws.rs.sse.OutboundSseEvent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.jboss.resteasy.reactive.server.jaxrs.SseImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The stream's memory bounds without a socket in sight (qits-3652): the global budget across every
 * reader, the SSE reader's bound in bytes, and the gauges that report both. The fan-out is driven
 * directly, on this thread, so "who was shed, in what order" is exact rather than a race against
 * kernel socket buffers. {@code SlowSubscriberTest} proves the same over real TLS sockets.
 */
class StreamBudgetTest {

  private static final long KIB = 1024;

  private EventStreamSubscriptions subscriptions;

  @BeforeEach
  void fanOut() {
    subscriptions = new EventStreamSubscriptions();
    subscriptions.objectMapper = new ObjectMapper().findAndRegisterModules();
    subscriptions.maxPendingBytes = 1024 * KIB;
    subscriptions.maxTotalPendingBytes = 64 * KIB;
    // Every reader that owes a backlog counts as stalled at once; the next test says otherwise.
    subscriptions.stalledAfterNanos = 0;
  }

  /** A websocket-shaped reader that never reads: nothing it is handed is ever released. */
  private class Stalled extends BoundedSink {
    final String id;
    final AtomicBoolean shed = new AtomicBoolean();
    int written;

    Stalled(String id) {
      super(
          subscriptions.maxPendingBytes(),
          subscriptions.pendingCounter(WebSocketSink.TRANSPORT));
      this.id = id;
    }

    @Override
    public String id() {
      return id;
    }

    @Override
    public String transport() {
      return WebSocketSink.TRANSPORT;
    }

    @Override
    boolean transportOpen() {
      return true;
    }

    @Override
    void write(String eventId, String frame, long bytes) {
      written++;
    }

    @Override
    void abort() {
      shed.set(true);
    }
  }

  /** A reader that keeps up: every frame is written as soon as it is handed over. */
  private final class Healthy extends Stalled {
    final List<String> received = new ArrayList<>();

    Healthy(String id) {
      super(id);
    }

    @Override
    void write(String eventId, String frame, long bytes) {
      received.add(eventId);
      released(bytes);
    }
  }

  private int sequence;

  private EventCreated event(String name, int payloadChars) {
    return new EventCreated(
        "evt-" + sequence++,
        name,
        Instant.parse("2026-12-09T15:45:00Z"),
        "{\"pad\":\"" + "x".repeat(payloadChars) + "\"}",
        null,
        null,
        "dev",
        "qits-probe",
        null,
        null,
        "qits-probe");
  }

  @Test
  void stalledReadersOverTheBudgetLoseTheLargestFirstAndHealthyOnesKeepReceiving() {
    Stalled both = new Stalled("both");
    Stalled one = new Stalled("one");
    Stalled other = new Stalled("other");
    Healthy healthy = new Healthy("healthy");
    subscriptions.opened(both, Set.of("A", "B"));
    subscriptions.opened(one, Set.of("A"));
    subscriptions.opened(other, Set.of("A"));
    subscriptions.opened(healthy, Set.of("*"));

    // 4 KiB frames, A and B alternating: "both" owes twice what each of the others owes, and the
    // three together pass 64 KiB long before any one of them reaches its own 1 MiB bound.
    int events = 0;
    while (!both.shed.get()) {
      subscriptions.fanOut(event(events % 2 == 0 ? "A" : "B", 4096));
      events++;
      assertTrue(events < 100, "the budget never shed anybody");
    }
    assertFalse(one.shed.get(), "a smaller backlog was shed before the largest");
    assertFalse(other.shed.get(), "a smaller backlog was shed before the largest");
    assertEquals(1, subscriptions.subscriberCountFor("B"), "the shed reader is still pushed B");

    // The rest keep owing until they pass the budget on their own, and the healthy one hears all.
    for (int i = 0; i < 40; i++) {
      subscriptions.fanOut(event("A", 4096));
      events++;
    }
    assertTrue(one.shed.get() || other.shed.get(), "the budget stopped holding after one shed");
    assertEquals(events, healthy.received.size(), "the healthy reader missed frames");
    assertEquals(0, healthy.pendingBytes());
    assertTrue(
        subscriptions.pendingBytes(WebSocketSink.TRANSPORT) > subscriptions.maxTotalPendingBytes,
        "a shed reader's bytes are still held until its connection lets go of them");
  }

  @Test
  void aReaderThatIsStillMakingProgressIsNotShedForTheBudget() {
    // A burst: the readers owe past the budget, but each one moved within the stall window, so
    // they are draining rather than piling up. Shedding them would send healthy consumers into
    // catch-up for a moment's lag.
    subscriptions.stalledAfterNanos = java.util.concurrent.TimeUnit.HOURS.toNanos(1);
    List<Stalled> readers = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      Stalled reader = new Stalled("bursting-" + i);
      readers.add(reader);
      subscriptions.opened(reader, Set.of("A"));
    }
    for (int i = 0; i < 10; i++) {
      subscriptions.fanOut(event("A", 4096));
    }
    assertTrue(subscriptions.pendingBytes(WebSocketSink.TRANSPORT) > 4 * 40 * KIB);
    assertTrue(readers.stream().noneMatch(r -> r.shed.get()), "a reader in progress was shed");

    subscriptions.stalledAfterNanos = 0;
    subscriptions.holdBudget();
    assertEquals(3, readers.stream().filter(r -> r.shed.get()).count(), "the stall was not shed");
  }

  @Test
  void oneLargeFrameToManyIdleReadersShedsNobody() {
    List<Stalled> readers = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      Stalled reader = new Stalled("idle-" + i);
      readers.add(reader);
      subscriptions.opened(reader, Set.of("SCMPublishCommit"));
    }
    // 20 × 1.8 MiB owed at once is far past 64 KiB, but it is one write per reader, not a backlog.
    subscriptions.fanOut(event("SCMPublishCommit", 1_800 * 1024));

    assertTrue(readers.stream().noneMatch(r -> r.shed.get()), "an idle reader was shed");
    assertEquals(20, subscriptions.subscriberCountFor("SCMPublishCommit"));
  }

  @Test
  void anSseReaderWithLargeEventsIsBoundedByBytesNotOnlyFrames() {
    subscriptions.maxTotalPendingBytes = Long.MAX_VALUE;
    subscriptions.maxPendingBytes = 256 * KIB;
    AtomicBoolean reset = new AtomicBoolean();
    SseSink sink =
        new SseSink(
            "sse-test",
            new SseImpl(),
            subscriptions.maxPendingBytes(),
            subscriptions.pendingCounter(SseSink.TRANSPORT),
            () -> reset.set(true));
    AtomicReference<MultiEmitter<? super OutboundSseEvent>> emitter = new AtomicReference<>();
    // The same shape the resource builds, with a reader that asks for nothing: a stalled tab.
    AssertSubscriber<OutboundSseEvent> reader =
        Multi.createFrom()
            .<OutboundSseEvent>emitter(
                e -> {
                  e.onTermination(
                      () -> {
                        subscriptions.closed(sink.id());
                        sink.terminated();
                      });
                  emitter.set(e);
                  sink.attach(e);
                  subscriptions.opened(sink, Set.of("SCMPublishCommit"));
                },
                256)
            .onItem()
            .invoke(sink::delivered)
            .subscribe()
            .withSubscriber(AssertSubscriber.create(0));
    assertEquals(1, subscriptions.subscriberCount(SseSink.TRANSPORT));

    // Three 100 KiB events are three frames of 256, but 300 KiB of a 256 KiB bound.
    subscriptions.fanOut(event("SCMPublishCommit", 100 * 1024));
    subscriptions.fanOut(event("SCMPublishCommit", 100 * 1024));
    assertTrue(sink.isOpen(), "two frames within the bound ended the reader");
    subscriptions.fanOut(event("SCMPublishCommit", 100 * 1024));

    assertFalse(sink.isOpen(), "the reader owes past its bound in bytes and is still open");
    assertTrue(reset.get(), "the response was not reset, so the buffer would drain at its pace");
    assertEquals(0, subscriptions.subscriberCount(SseSink.TRANSPORT));
    assertTrue(subscriptions.pendingBytes(SseSink.TRANSPORT) > 200 * KIB);

    // The reset fails the writer's next write, which cancels the stream and drops the buffer.
    reader.cancel();
    assertEquals(0, sink.pendingBytes());
    assertEquals(0, subscriptions.pendingBytes(SseSink.TRANSPORT));
  }

  @Test
  void anSseReaderThatReadsReleasesWhatItWasOwed() {
    SseSink sink =
        new SseSink(
            "sse-reading",
            new SseImpl(),
            subscriptions.maxPendingBytes(),
            subscriptions.pendingCounter(SseSink.TRANSPORT),
            () -> {});
    AssertSubscriber<OutboundSseEvent> reader =
        Multi.createFrom()
            .<OutboundSseEvent>emitter(
                e -> {
                  e.emit(new SseImpl().newEventBuilder().comment("open").build());
                  sink.attach(e);
                  subscriptions.opened(sink, Set.of("A"));
                },
                256)
            .onItem()
            .invoke(sink::delivered)
            .subscribe()
            .withSubscriber(AssertSubscriber.create(Long.MAX_VALUE));
    for (int i = 0; i < 10; i++) {
      subscriptions.fanOut(event("A", 8 * 1024));
    }
    assertEquals(11, reader.getItems().size());
    assertTrue(sink.isOpen());
    assertEquals(0, subscriptions.pendingBytes(SseSink.TRANSPORT));
  }

  @Test
  void theGaugesReportPendingBytesAndSubscribersPerTransport() {
    Stalled stalled = new Stalled("gauged");
    subscriptions.opened(stalled, Set.of("A"));
    subscriptions.opened(new Healthy("gauged-healthy"), Set.of("A"));
    subscriptions.fanOut(event("A", 1000));
    subscriptions.fanOut(event("A", 1000));

    Reader reader = new Reader();
    try (SdkMeterProvider provider = SdkMeterProvider.builder().registerMetricReader(reader).build()) {
      StreamGauges.register(provider.get("qits-events"), subscriptions);
      Collection<MetricData> metrics = reader.collect();

      assertEquals(
          stalled.pendingBytes(),
          value(metrics, StreamGauges.PENDING, WebSocketSink.TRANSPORT));
      assertTrue(stalled.pendingBytes() > 2000);
      assertEquals(0, value(metrics, StreamGauges.PENDING, SseSink.TRANSPORT));
      assertEquals(2, value(metrics, StreamGauges.SUBSCRIBERS, WebSocketSink.TRANSPORT));
      assertEquals(0, value(metrics, StreamGauges.SUBSCRIBERS, SseSink.TRANSPORT));
      assertEquals(
          "By",
          metrics.stream()
              .filter(m -> m.getName().equals(StreamGauges.PENDING))
              .findFirst()
              .orElseThrow()
              .getUnit());
    }
  }

  @Test
  void utf8LengthCountsBytesNotChars() {
    assertEquals(3, EventStreamSubscriptions.utf8Length("abc"));
    assertEquals(2, EventStreamSubscriptions.utf8Length("ü"));
    assertEquals(3, EventStreamSubscriptions.utf8Length("€"));
    assertEquals(4, EventStreamSubscriptions.utf8Length("😀"));
  }

  private static long value(Collection<MetricData> metrics, String name, String transport) {
    return metrics.stream()
        .filter(m -> m.getName().equals(name))
        .flatMap(m -> m.getLongGaugeData().getPoints().stream())
        .filter(p -> p.getAttributes().equals(Attributes.of(StreamGauges.TRANSPORT, transport)))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no " + name + " point for " + transport))
        .getValue();
  }

  /** The smallest pull reader: collects whatever the provider holds when asked. */
  private static final class Reader implements MetricReader {
    private CollectionRegistration registration;

    @Override
    public void register(CollectionRegistration registration) {
      this.registration = registration;
    }

    Collection<MetricData> collect() {
      return registration.collectAllMetrics();
    }

    @Override
    public AggregationTemporality getAggregationTemporality(InstrumentType instrumentType) {
      return AggregationTemporality.CUMULATIVE;
    }

    @Override
    public CompletableResultCode forceFlush() {
      return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode shutdown() {
      return CompletableResultCode.ofSuccess();
    }
  }
}
