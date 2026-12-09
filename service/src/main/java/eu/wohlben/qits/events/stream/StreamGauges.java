package eu.wohlben.qits.events.stream;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.Meter;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.List;

/**
 * The stream's two gauges (qits-3652), exported beside {@code jvm.memory.*} so the next incident is
 * measurable rather than inferred:
 *
 * <ul>
 *   <li>{@value #PENDING}: UTF-8 bytes of frames owed to readers, per transport, a shed reader's
 *       included until its connection lets go of them.
 *   <li>{@value #SUBSCRIBERS}: readers in the fan-out, per transport.
 * </ul>
 *
 * <p>Both are read at collection time from {@link EventStreamSubscriptions}; nothing on the fan-out
 * path records anything.
 */
@ApplicationScoped
public class StreamGauges {

  static final String PENDING = "qits.events.stream.pending";

  static final String SUBSCRIBERS = "qits.events.stream.subscribers";

  static final AttributeKey<String> TRANSPORT = AttributeKey.stringKey("transport");

  private static final List<String> TRANSPORTS = List.of(WebSocketSink.TRANSPORT, SseSink.TRANSPORT);

  @Inject OpenTelemetry openTelemetry;

  @Inject EventStreamSubscriptions subscriptions;

  void onStart(@Observes StartupEvent start) {
    register(openTelemetry.getMeter("qits-events"), subscriptions);
  }

  /** Register both gauges on {@code meter}; a seam so the suite can read them from an SDK. */
  static void register(Meter meter, EventStreamSubscriptions subscriptions) {
    meter
        .gaugeBuilder(PENDING)
        .ofLongs()
        .setUnit("By")
        .setDescription("UTF-8 bytes of event stream frames owed to readers")
        .buildWithCallback(
            gauge -> {
              for (String transport : TRANSPORTS) {
                gauge.record(
                    subscriptions.pendingBytes(transport), Attributes.of(TRANSPORT, transport));
              }
            });
    meter
        .gaugeBuilder(SUBSCRIBERS)
        .ofLongs()
        .setUnit("{subscriber}")
        .setDescription("Event stream readers in the fan-out")
        .buildWithCallback(
            gauge -> {
              for (String transport : TRANSPORTS) {
                gauge.record(
                    subscriptions.subscriberCount(transport), Attributes.of(TRANSPORT, transport));
              }
            });
  }
}
