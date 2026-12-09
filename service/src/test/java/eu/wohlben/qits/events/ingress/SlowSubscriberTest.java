package eu.wohlben.qits.events.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.events.control.EventService;
import eu.wohlben.qits.events.stream.EventStreamSubscriptions;
import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketClientOptions;
import io.vertx.core.http.WebSocketConnectOptions;
import jakarta.inject.Inject;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * A subscriber that stops reading costs the service a bounded backlog and then its connection, not
 * the heap (qits-3599). Over TLS, the transport every caller uses since qits-3289, one healthy and
 * one paused subscriber are owed far more than the paused one's socket buffers can absorb. The
 * paused one is closed with 1013 and leaves the fan-out, and the healthy one still gets every frame.
 * Before the bound, the paused one's frames piled up in the process for as long as it lived.
 */
@QuarkusTest
@TestProfile(SlowSubscriberTest.SmallBacklog.class)
class SlowSubscriberTest {

  /**
   * The direct-ingress profile with a small global budget (qits-3652) and a per-reader bound no
   * paused reader here reaches, so the budget (and its once-a-second stall check) is what ends a
   * paused reader, and the suite need not publish tens of megabytes.
   */
  public static class SmallBacklog extends DirectIngressProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
      overrides.put("qits.events.stream.max-pending-bytes", String.valueOf(64 * 1024 * 1024));
      overrides.put("qits.events.stream.max-total-pending-bytes", String.valueOf(BUDGET));
      return overrides;
    }
  }

  private static final int BUDGET = 256 * 1024;

  /** 32 KiB frames, 400 of them: 12.5 MiB, far beyond loopback socket buffers and the bound. */
  private static final int PAYLOAD_CHARS = 32 * 1024;

  private static final int EVENTS = 400;

  private static final long WAIT_SECONDS = 30;

  MockIdp idp;

  @Inject Vertx vertx;

  @Inject EventService events;

  @Inject EventStreamSubscriptions subscriptions;

  @TestHTTPResource(value = "/", tls = true)
  URL tls;

  @Test
  void aPausedSubscriberIsClosedAtTheBoundAndAHealthyOneGetsEveryFrame() throws Exception {
    String bearer = "Bearer " + idp.token().audience("qits-platform").groups("qits:system").mint();
    String name = "SlowSubscriber" + System.nanoTime();
    WebSocketClient client =
        vertx.createWebSocketClient(
            new WebSocketClientOptions()
                .setSsl(true)
                .setTrustAll(true)
                .setVerifyHost(false)
                .setMaxFrameSize(PAYLOAD_CHARS * 2)
                .setMaxMessageSize(PAYLOAD_CHARS * 2));
    try {
      WebSocket healthy = open(client, bearer);
      WebSocket paused = open(client, bearer);
      AtomicInteger received = new AtomicInteger();
      healthy.textMessageHandler(frame -> received.incrementAndGet());
      CompletableFuture<Short> closedWith = new CompletableFuture<>();
      paused.textMessageHandler(frame -> {});
      paused.closeHandler(ignored -> closedWith.complete(paused.closeStatusCode()));
      subscribe(healthy, name);
      subscribe(paused, name);
      awaitSubscribers(name, 2);
      paused.pause();

      String pad = "x".repeat(PAYLOAD_CHARS);
      for (int i = 0; i < EVENTS; i++) {
        events.create(
            name, null, "{\"pad\":\"" + pad + "\"}", null, null, null, "qits-probe", "qits-probe");
      }

      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
      while (received.get() < EVENTS && System.nanoTime() < deadline) {
        Thread.sleep(50);
      }
      assertEquals(EVENTS, received.get(), "the healthy subscriber missed frames");
      // The budget sheds a reader once it has stalled for a second, which may be after the last
      // frame: the ticker comes back for it.
      awaitSubscribersDown(name, 1);
      assertEquals(
          1, subscriptions.subscriberCountFor(name), "the paused subscriber is still pushed to");

      // Reading again, it drains what was already in flight and then reads the close.
      paused.resume();
      assertEquals(
          (short) 1013,
          closedWith.get(WAIT_SECONDS, TimeUnit.SECONDS),
          "the paused subscriber was not told to come back later");
    } finally {
      client.close();
    }
  }

  @Test
  void stalledSubscribersOverTheGlobalBudgetAreClosedAndAHealthyOneGetsEveryFrame()
      throws Exception {
    // Three paused readers under a 64 MiB bound each, and a 256 KiB budget for all of them
    // (qits-3652). Which one goes first depends on when each one's socket buffers fill, so the
    // order is StreamBudgetTest's to prove; here every one of them is closed and the healthy reader
    // misses nothing.
    String bearer = "Bearer " + idp.token().audience("qits-platform").groups("qits:system").mint();
    String a = "BudgetA" + System.nanoTime();
    String b = "BudgetB" + System.nanoTime();
    WebSocketClient client =
        vertx.createWebSocketClient(
            new WebSocketClientOptions()
                .setSsl(true)
                .setTrustAll(true)
                .setVerifyHost(false)
                .setMaxFrameSize(PAYLOAD_CHARS * 2)
                .setMaxMessageSize(PAYLOAD_CHARS * 2));
    try {
      WebSocket healthy = open(client, bearer);
      AtomicInteger received = new AtomicInteger();
      healthy.textMessageHandler(frame -> received.incrementAndGet());
      subscribe(healthy, a, b);
      List<WebSocket> paused = new ArrayList<>();
      List<CompletableFuture<Short>> closedWith = new ArrayList<>();
      for (int reader = 0; reader < 3; reader++) {
        WebSocket socket = open(client, bearer);
        CompletableFuture<Short> closed = new CompletableFuture<>();
        socket.textMessageHandler(frame -> {});
        socket.closeHandler(ignored -> closed.complete(socket.closeStatusCode()));
        subscribe(socket, a, b);
        paused.add(socket);
        closedWith.add(closed);
      }
      awaitSubscribers(a, 4);
      awaitSubscribers(b, 4);
      paused.forEach(WebSocket::pause);

      // More than the single-reader test: the last paused reader has to owe more than its socket
      // buffers absorb plus the budget on its own.
      int published = 3 * EVENTS / 2;
      String pad = "x".repeat(PAYLOAD_CHARS);
      for (int i = 0; i < published; i++) {
        events.create(
            i % 2 == 0 ? a : b,
            null,
            "{\"pad\":\"" + pad + "\"}",
            null,
            null,
            null,
            "qits-probe",
            "qits-probe");
      }

      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
      while (received.get() < published && System.nanoTime() < deadline) {
        Thread.sleep(50);
      }
      assertEquals(published, received.get(), "the healthy subscriber missed frames");
      awaitSubscribersDown(a, 1);
      awaitSubscribersDown(b, 1);
      assertEquals(1, subscriptions.subscriberCountFor(b), "a stalled subscriber is still pushed to");
      assertEquals(
          1, subscriptions.subscriberCountFor(a), "a stalled subscriber is still pushed to");

      paused.forEach(WebSocket::resume);
      for (CompletableFuture<Short> closed : closedWith) {
        assertEquals(
            (short) 1013,
            closed.get(WAIT_SECONDS, TimeUnit.SECONDS),
            "a stalled subscriber was not told to come back later");
      }
      deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
      while (subscriptions.pendingBytes("websocket") > 0 && System.nanoTime() < deadline) {
        Thread.sleep(50);
      }
      assertEquals(
          0, subscriptions.pendingBytes("websocket"), "the gauge still counts drained frames");
    } finally {
      client.close();
    }
  }

  @Test
  void aHealthySubscriberGetsOneFrameLargerThanTheBoundAndStaysOpen() throws Exception {
    // A 1.8 MiB commit message, the largest the log holds, against a 256 KiB budget: with nothing
    // else queued it is written, not counted as a backlog.
    int huge = 1_800 * 1024;
    String bearer = "Bearer " + idp.token().audience("qits-platform").groups("qits:system").mint();
    String name = "LargeFrame" + System.nanoTime();
    WebSocketClient client =
        vertx.createWebSocketClient(
            new WebSocketClientOptions()
                .setSsl(true)
                .setTrustAll(true)
                .setVerifyHost(false)
                .setMaxFrameSize(huge * 2)
                .setMaxMessageSize(huge * 2));
    try {
      WebSocket healthy = open(client, bearer);
      CompletableFuture<Integer> receivedChars = new CompletableFuture<>();
      CompletableFuture<Short> closedWith = new CompletableFuture<>();
      healthy.textMessageHandler(frame -> receivedChars.complete(frame.length()));
      healthy.closeHandler(ignored -> closedWith.complete(healthy.closeStatusCode()));
      subscribe(healthy, name);
      awaitSubscribers(name, 1);

      events.create(
          name,
          null,
          "{\"pad\":\"" + "x".repeat(huge) + "\"}",
          null,
          null,
          null,
          "qits-probe",
          "qits-probe");

      assertTrue(
          receivedChars.get(WAIT_SECONDS, TimeUnit.SECONDS) > huge,
          "the large frame did not arrive whole");
      assertFalse(closedWith.isDone(), "the subscriber was closed for one large frame");
      assertEquals(1, subscriptions.subscriberCountFor(name), "the subscriber left the fan-out");
    } finally {
      client.close();
    }
  }

  private WebSocket open(WebSocketClient client, String bearer) throws Exception {
    WebSocketConnectOptions options =
        new WebSocketConnectOptions()
            .setHost(tls.getHost())
            .setPort(tls.getPort())
            .setURI("/events/stream")
            .addHeader("Host", DirectIngressProfile.HOST)
            .addHeader("Authorization", bearer);
    return client
        .connect(options)
        .toCompletionStage()
        .toCompletableFuture()
        .get(WAIT_SECONDS, TimeUnit.SECONDS);
  }

  private static void subscribe(WebSocket socket, String... names) throws Exception {
    socket
        .writeTextMessage("{\"subscribe\":[\"" + String.join("\",\"", names) + "\"]}")
        .toCompletionStage()
        .toCompletableFuture()
        .get(WAIT_SECONDS, TimeUnit.SECONDS);
  }

  private void awaitSubscribersDown(String name, int count) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    while (subscriptions.subscriberCountFor(name) > count && System.nanoTime() < deadline) {
      Thread.sleep(50);
    }
  }

  private void awaitSubscribers(String name, int count) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    while (subscriptions.subscriberCountFor(name) < count) {
      assertTrue(System.nanoTime() < deadline, "the sockets never subscribed " + name);
      Thread.sleep(20);
    }
  }
}
