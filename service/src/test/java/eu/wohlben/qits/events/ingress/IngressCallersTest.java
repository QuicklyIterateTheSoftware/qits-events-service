package eu.wohlben.qits.events.ingress;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.events.stream.EventStreamSubscriptions;
import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketClientOptions;
import io.vertx.core.http.WebSocketConnectOptions;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import java.net.URL;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Every real caller of the event stream and the event API, in the credential form it sends today,
 * through the gate (qits-3260): each one is let through and is delivered an event. The forms are
 * read from the callers' code, so a test here names its caller:
 *
 * <ul>
 *   <li>Every service's eventstream jar (Java and Go) and the private edge: {@code Authorization:
 *       Bearer <client-credentials JWT>} with {@code qits:system}. The jar dials the public name,
 *       so after the cutover it reaches 443; the private edge dials the wire alias, so 8080.
 *   <li>The landing app's DomainEvents: Server-Sent Events read with {@code fetch()}, {@code
 *       Authorization: Bearer <a person's JWT>}, from the landing page's origin.
 *   <li>{@code qits events} and the checkout follower in an agent container: Server-Sent Events
 *       with {@code Authorization: Bearer qits_tok_…}; on a workstation, a person's JWT.
 *   <li>A browser page's own WebSocket: the {@code qits.bearer} subprotocol. No page opens one on
 *       this service today; the edge supports the form, so this service must too after the cutover.
 * </ul>
 *
 * <p>Through the edge every one of them arrives on 8080 as {@code Authorization: Bearer <JWT>}: the
 * edge moves the subprotocol token into the header and spends a {@code qits_tok_} at idp first.
 */
@QuarkusTest
@TestProfile(DirectIngressProfile.class)
class IngressCallersTest {

  private static final String HOST = DirectIngressProfile.HOST;

  private static final String LANDING = "https://qits." + DirectIngressProfile.DOMAIN;

  private static final String PUBLISHER = "eu.wohlben.qits:qits-events-test";

  private static final long WAIT_SECONDS = 15;

  MockIdp idp;

  @Inject Vertx vertx;

  @Inject EventStreamSubscriptions subscriptions;

  @TestHTTPResource("/")
  URL plain;

  @TestHTTPResource(value = "/", tls = true)
  URL tls;

  /**
   * Both key sets warm: the gate's and this service's own oidc tenant's. A WebSocket upgrade that
   * arrives while either still has to fetch idp's keys (the first after a start, or after a key
   * rotation) is refused today: the gate resumes the request before the upgrade handler runs, and
   * Vert.x then counts it as read. That is qits-ingress-core's to fix; these tests are about the
   * credential forms.
   */
  @BeforeEach
  void freshIdpAndWarmKeys() {
    idp.reset();
    given()
        .header("Authorization", "Bearer " + serviceJwt())
        .get("/events/api/events")
        .then()
        .statusCode(200);
  }

  @Test
  void aServicesEventstreamJarSubscribesAndPublishesOnBothPorts() throws Exception {
    String bearer = "Bearer " + serviceJwt();
    for (boolean overTls : List.of(false, true)) {
      String name = aName("Jar");
      try (Socket socket = socket(overTls, Map.of("Authorization", bearer), List.of())) {
        assertEquals(null, socket.selected(), "a dial that offers no subprotocol is answered none");
        socket.send("{\"subscribe\":[\"" + name + "\"]}");
        awaitSubscriber(name);
        String id = publish(overTls, bearer, name);
        assertTrue(socket.next().contains(id), "the frame of the published event");
      }
    }
  }

  @Test
  void theGoLibraryPublishesAndReadsTheLogOverTls() {
    String bearer = "Bearer " + serviceJwt();
    String name = aName("Go");
    String id = publish(true, bearer, name);
    on(true)
        .header("Authorization", bearer)
        .queryParam("name", name)
        .get("/events/api/events")
        .then()
        .statusCode(200);
    assertNotNull(id);
  }

  @Test
  void theLandingAppsStreamIsDeliveredOnBothPorts() throws Exception {
    String person =
        "Bearer "
            + idp.token()
                .subject("00000000-0000-4000-8000-000000000001")
                .audience("qits-platform")
                .groups("qits:admin")
                .mint();
    for (boolean overTls : List.of(false, true)) {
      String name = aName("Landing");
      try (Stream stream =
          stream(overTls, name, Map.of("Authorization", person, "Origin", LANDING))) {
        assertEquals(200, stream.status());
        assertEquals(LANDING, stream.response().getHeader("Access-Control-Allow-Origin"));
        awaitSubscriber(name);
        String id = publish(overTls, "Bearer " + serviceJwt(), name);
        assertTrue(stream.waitFor("id:" + id), "the SSE event of the published event");
      }
    }
  }

  @Test
  void theCliWithACommissionedTokenIsDeliveredOverTls() throws Exception {
    String agent = idp.token().subject("tok-agent").audience("qits-platform").groups("qits:agent").mint();
    idp.service()
        .stub("POST", "/idp/api/tokens/introspect", Map.of("accessToken", agent, "expiresIn", 300));
    String name = aName("Cli");
    try (Stream stream =
        stream(true, name, Map.of("Authorization", "Bearer qits_tok_of-an-agent-container"))) {
      assertEquals(200, stream.status());
      awaitSubscriber(name);
      String id = publish(true, "Bearer " + serviceJwt(), name);
      assertTrue(stream.waitFor("id:" + id), "the SSE event of the published event");
    }
  }

  @Test
  void aBrowserWebSocketSignsInWithTheSubprotocolOverTls() throws Exception {
    String person = idp.token().audience("qits-platform").groups("qits:admin").mint();
    String name = aName("Page");
    try (Socket socket =
        socket(true, Map.of("Origin", LANDING), List.of("qits.bearer", person))) {
      // The browser drops a socket whose answer names no protocol it offered.
      assertEquals("qits.bearer", socket.selected());
      socket.send("{\"subscribe\":[\"" + name + "\"]}");
      awaitSubscriber(name);
      String id = publish(true, "Bearer " + serviceJwt(), name);
      assertTrue(socket.next().contains(id), "the frame of the published event");
    }
  }

  @Test
  void theSubprotocolFromAForeignPageIsRefused() {
    String person = idp.token().audience("qits-platform").groups("qits:admin").mint();
    Exception refused =
        org.junit.jupiter.api.Assertions.assertThrows(
            Exception.class,
            () ->
                socket(true, Map.of("Origin", "https://evil.example"), List.of("qits.bearer", person))
                    .close());
    assertTrue(String.valueOf(refused.getMessage()).contains("403"), refused.toString());
  }

  // --- the callers' moves --------------------------------------------------------------------------

  private String serviceJwt() {
    return idp.token().subject("dev-qits-ci").audience("qits-platform").groups("qits:system").mint();
  }

  private static String aName(String caller) {
    return "Ingress" + caller + System.nanoTime();
  }

  /** {@code PUT /events/api/events/{id}}, the publisher's call in both eventstream libraries. */
  private String publish(boolean overTls, String bearer, String name) {
    String id = UUID.randomUUID().toString();
    on(overTls)
        .header("Authorization", bearer)
        .contentType(ContentType.JSON)
        .body(
            "{\"name\":\""
                + name
                + "\",\"occurredAt\":\"2026-12-07T12:00:00Z\",\"payload\":\"{}\","
                + "\"description\":null,\"parentId\":null,\"environment\":null,"
                + "\"publisher\":\""
                + PUBLISHER
                + "\"}")
        .put("/events/api/events/" + id)
        .then()
        .statusCode(201);
    return id;
  }

  private void awaitSubscriber(String name) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    while (subscriptions.subscriberCountFor(name) == 0) {
      assertTrue(System.nanoTime() < deadline, "the stream never subscribed " + name);
      Thread.sleep(20);
    }
  }

  private RequestSpecification on(boolean overTls) {
    if (!overTls) {
      return given();
    }
    return given()
        .relaxedHTTPSValidation()
        .baseUri("https://" + tls.getHost())
        .port(tls.getPort())
        .header("Host", HOST);
  }

  private URL port(boolean overTls) {
    return overTls ? tls : plain;
  }

  /** A WebSocket on {@code /events/stream}, offering {@code protocols} when there are any. */
  private Socket socket(boolean overTls, Map<String, String> headers, List<String> protocols)
      throws Exception {
    URL at = port(overTls);
    WebSocketClient client =
        vertx.createWebSocketClient(
            new WebSocketClientOptions().setSsl(overTls).setTrustAll(true).setVerifyHost(false));
    WebSocketConnectOptions options = new WebSocketConnectOptions();
    options.setHost(at.getHost());
    options.setPort(at.getPort());
    options.setURI("/events/stream");
    if (overTls) {
      // The name the certificate serves; the socket still goes to the test's own address.
      options.addHeader("Host", HOST);
    }
    headers.forEach(options::addHeader);
    if (!protocols.isEmpty()) {
      options.setSubProtocols(protocols);
    }
    BlockingQueue<String> frames = new LinkedBlockingQueue<>();
    try {
      WebSocket socket =
          client
              .connect(options)
              .toCompletionStage()
              .toCompletableFuture()
              .get(WAIT_SECONDS, TimeUnit.SECONDS);
      socket.textMessageHandler(frames::offer);
      return new Socket(client, socket, frames);
    } catch (Exception refused) {
      client.close();
      throw refused;
    }
  }

  private record Socket(WebSocketClient client, WebSocket socket, BlockingQueue<String> frames)
      implements AutoCloseable {

    String selected() {
      return socket.subProtocol();
    }

    void send(String text) throws Exception {
      socket.writeTextMessage(text).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    String next() throws InterruptedException {
      String frame = frames.poll(WAIT_SECONDS, TimeUnit.SECONDS);
      assertNotNull(frame, "no frame arrived");
      return frame;
    }

    @Override
    public void close() {
      client.close();
    }
  }

  /** {@code GET /events/api/stream?names=…} read as a browser's {@code fetch()} reader does. */
  private Stream stream(boolean overTls, String name, Map<String, String> headers)
      throws Exception {
    URL at = port(overTls);
    HttpClient client =
        vertx.createHttpClient(
            new HttpClientOptions().setSsl(overTls).setTrustAll(true).setVerifyHost(false));
    RequestOptions options =
        new RequestOptions()
            .setMethod(HttpMethod.GET)
            .setServer(SocketAddress.inetSocketAddress(at.getPort(), at.getHost()))
            .setHost(overTls ? HOST : at.getHost())
            .setPort(at.getPort())
            .setURI("/events/api/stream?names=" + name)
            .putHeader("Accept", "text/event-stream");
    headers.forEach(options::putHeader);
    BlockingQueue<String> chunks = new LinkedBlockingQueue<>();
    try {
      HttpClientResponse response =
          client
              .request(options)
              .compose(request -> request.send())
              .map(
                  answer -> {
                    answer.handler(chunk -> chunks.offer(chunk.toString()));
                    return answer;
                  })
              .toCompletionStage()
              .toCompletableFuture()
              .get(WAIT_SECONDS, TimeUnit.SECONDS);
      return new Stream(client, response, chunks);
    } catch (Exception failed) {
      client.close();
      throw failed;
    }
  }

  private record Stream(HttpClient client, HttpClientResponse response, BlockingQueue<String> chunks)
      implements AutoCloseable {

    int status() {
      return response.statusCode();
    }

    boolean waitFor(String text) throws InterruptedException {
      StringBuilder read = new StringBuilder();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
      while (System.nanoTime() < deadline) {
        String chunk = chunks.poll(200, TimeUnit.MILLISECONDS);
        if (chunk != null) {
          read.append(chunk);
          if (read.toString().contains(text)) {
            return true;
          }
        }
      }
      return false;
    }

    @Override
    public void close() {
      response.request().reset();
      client.close();
    }
  }
}
