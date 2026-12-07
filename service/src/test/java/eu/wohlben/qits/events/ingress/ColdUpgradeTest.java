package eu.wohlben.qits.events.ingress;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.events.stream.EventStreamSubscriptions;
import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketClientOptions;
import io.vertx.core.http.WebSocketConnectOptions;
import jakarta.inject.Inject;
import java.net.URL;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * The reconnect wave after a deploy (qits-3260): every service's eventstream jar dials the socket
 * at once, and those upgrades are the FIRST requests the new process gets. Neither the gate nor
 * this service's own oidc tenant holds idp's keys yet, so both fetch them while the upgrades wait.
 * qits-ingress-core before 2026.1207.130104 refused exactly this (no answer, "Request has already
 * been read").
 *
 * <p>One test and nothing before it: a second test, or a warm-up, would find the keys held. It
 * shares {@link DirectIngressProfile}'s application, because another start costs the suite's
 * metaspace, and runs first in it: Quarkus orders the classes of one profile by name. The test
 * checks that idp has served no key set yet, so a change of order fails here instead of passing
 * warm. The upgrades on 8080 (the private edge, and every jar through the edge) and on 443 (every
 * jar after the cutover) start together, so both arrive while the keys are cold.
 */
@QuarkusTest
@TestProfile(DirectIngressProfile.class)
class ColdUpgradeTest {

  private static final long WAIT_SECONDS = 15;

  MockIdp idp;

  @Inject Vertx vertx;

  @Inject EventStreamSubscriptions subscriptions;

  @TestHTTPResource("/")
  URL plain;

  @TestHTTPResource(value = "/", tls = true)
  URL tls;

  @Test
  void theFirstUpgradesAfterAStartOpenOnBothPorts() throws Exception {
    String bearer =
        "Bearer "
            + idp.token()
                .subject("dev-qits-ci")
                .audience("qits-platform")
                .groups("qits:system")
                .mint();
    assertTrue(
        jwksReads() == 0,
        "idp served its key set before this test: it is not the first request after the start");
    WebSocketClient plainClient = vertx.createWebSocketClient();
    WebSocketClient tlsClient =
        vertx.createWebSocketClient(
            new WebSocketClientOptions().setSsl(true).setTrustAll(true).setVerifyHost(false));
    try {
      Future<WebSocket> onPlain = plainClient.connect(options(plain, false, bearer));
      Future<WebSocket> onTls = tlsClient.connect(options(tls, true, bearer));
      List<WebSocket> sockets = List.of(opened(onPlain, "8080"), opened(onTls, "443"));
      assertTrue(jwksReads() > 0, "the upgrades were let through without idp's keys");
      for (WebSocket socket : sockets) {
        String name = "ColdUpgrade" + System.nanoTime();
        BlockingQueue<String> frames = new LinkedBlockingQueue<>();
        socket.textMessageHandler(frames::offer);
        socket
            .writeTextMessage("{\"subscribe\":[\"" + name + "\"]}")
            .toCompletionStage()
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS);
        awaitSubscriber(name);
        String id = publish(bearer, name);
        String frame = frames.poll(WAIT_SECONDS, TimeUnit.SECONDS);
        assertNotNull(frame, "no frame arrived");
        assertTrue(frame.contains(id), frame);
      }
    } finally {
      plainClient.close();
      tlsClient.close();
    }
  }

  private long jwksReads() {
    return idp.service().recordedRequests().stream()
        .filter(request -> request.path().endsWith("/jwks"))
        .count();
  }

  private static WebSocketConnectOptions options(URL at, boolean overTls, String bearer) {
    WebSocketConnectOptions options =
        new WebSocketConnectOptions()
            .setHost(at.getHost())
            .setPort(at.getPort())
            .setURI("/events/stream");
    if (overTls) {
      options.addHeader("Host", DirectIngressProfile.HOST);
    }
    options.addHeader("Authorization", bearer);
    return options;
  }

  private static WebSocket opened(Future<WebSocket> dial, String port) throws Exception {
    try {
      return dial.toCompletionStage().toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS);
    } catch (Exception refused) {
      throw new AssertionError("the first upgrade on " + port + " did not open", refused);
    }
  }

  private void awaitSubscriber(String name) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    while (subscriptions.subscriberCountFor(name) == 0) {
      assertTrue(System.nanoTime() < deadline, "the socket never subscribed " + name);
      Thread.sleep(20);
    }
  }

  private static String publish(String bearer, String name) {
    String id = UUID.randomUUID().toString();
    given()
        .header("Authorization", bearer)
        .contentType(ContentType.JSON)
        .body(
            "{\"name\":\""
                + name
                + "\",\"occurredAt\":\"2026-12-07T12:00:00Z\",\"payload\":\"{}\","
                + "\"description\":null,\"parentId\":null,\"environment\":null,"
                + "\"publisher\":\"eu.wohlben.qits:qits-events-test\"}")
        .put("/events/api/events/" + id)
        .then()
        .statusCode(201);
    return id;
  }
}
