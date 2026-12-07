package eu.wohlben.qits.events.ingress;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * qits-events with {@code tls: wildcard} (qits-3260): TLS on 443 from the handed-over certificate,
 * and the edge's checks done by the service itself, on the TLS port and on the plain port alike.
 * Every caller the edge let through still gets through: a platform bearer, a {@code qits_tok_}
 * value, a Basic client pair, and a browser session on the API document.
 */
@QuarkusTest
@TestProfile(DirectIngressProfile.class)
class DirectIngressTest {

  private static final String HOST = DirectIngressProfile.HOST;

  private static final String LANDING = "https://qits." + DirectIngressProfile.DOMAIN;

  MockIdp idp;

  @Inject Vertx vertx;

  @TestHTTPResource(value = "/", tls = true)
  URL tls;

  @BeforeEach
  void freshIdp() {
    idp.reset();
  }

  @Test
  void theGateTlsAndCorsAreOn() {
    var config = ConfigProvider.getConfig();
    assertEquals(true, config.getValue("qits.ingress.auth.enabled", Boolean.class));
    assertEquals(true, config.getValue("qits.ingress.cors.enabled", Boolean.class));
    assertEquals(
        "qits-wildcard", config.getValue("quarkus.http.tls-configuration-name", String.class));
    assertEquals(HOST, config.getValue("qits.ingress.hosts", String.class));
  }

  @Test
  void anAnonymousReadIsRefusedOnBothPortsAndHealthStaysOpen() {
    for (RequestSpecification on : List.of(given(), overTls())) {
      List<String> challenges =
          on.get("/events/api/events")
              .then()
              .statusCode(401)
              .extract()
              .headers()
              .getValues("WWW-Authenticate");
      // The edge's challenge: Bearer first, then Basic.
      assertTrue(challenges.get(0).startsWith("Bearer realm="), challenges.toString());
    }
    given().get("/events/q/health/ready").then().statusCode(200);
    overTls().get("/events/q/health/ready").then().statusCode(200);
  }

  @Test
  void aPlatformBearerReadsTheLogOnBothPorts() {
    String bearer = "Bearer " + idp.token().audience("qits-platform").groups("qits:admin").mint();
    for (RequestSpecification on : List.of(given(), overTls())) {
      on.header("Authorization", bearer).get("/events/api/events").then().statusCode(200);
    }
    // A token for another audience is refused before any role is read.
    given()
        .header("Authorization", "Bearer " + idp.token().audience("dev-qits-ci").mint())
        .get("/events/api/events")
        .then()
        .statusCode(401);
  }

  @Test
  void theRolesStillDecide() {
    // A bearer the gate accepts, with no role this route admits: the service refuses it.
    String bearer = "Bearer " + idp.token().audience("qits-platform").groups("qits:nobody").mint();
    overTls().header("Authorization", bearer).get("/events/api/events").then().statusCode(403);
  }

  @Test
  void aCommissionedTokenIsIntrospected() {
    String jwt = idp.token().audience("qits-platform").groups("qits:agent").mint();
    idp.service()
        .stub("POST", "/idp/api/tokens/introspect", Map.of("accessToken", jwt, "expiresIn", 300));
    overTls()
        .header("Authorization", "Bearer qits_tok_from-a-checkout-follower")
        .get("/events/api/events")
        .then()
        .statusCode(200);
  }

  @Test
  void aBasicClientPairIsSpentAtIdp() {
    String jwt = idp.token().audience("qits-platform").groups("qits:system").mint();
    idp.service().stub("POST", "/idp/token", Map.of("access_token", jwt, "expires_in", 300));
    overTls()
        .header("Authorization", basic("dev-qits-ci:secret"))
        .get("/events/api/events")
        .then()
        .statusCode(200);
  }

  @Test
  void theLiveStreamOpensOverTlsWithABearer() throws Exception {
    String bearer = "Bearer " + idp.token().audience("qits-platform").groups("qits:admin").mint();
    HttpClient client =
        vertx.createHttpClient(
            new HttpClientOptions().setSsl(true).setTrustAll(true).setVerifyHost(false));
    try {
      RequestOptions options =
          new RequestOptions()
              .setMethod(HttpMethod.GET)
              .setServer(SocketAddress.inetSocketAddress(tls.getPort(), tls.getHost()))
              .setHost(HOST)
              .setPort(tls.getPort())
              .setURI("/events/api/stream")
              .putHeader("Accept", "text/event-stream")
              .putHeader("Authorization", bearer);
      String[] head =
          client
              .request(options)
              .compose(request -> request.send())
              .map(
                  response -> {
                    String type = response.getHeader("Content-Type");
                    response.request().reset();
                    return new String[] {String.valueOf(response.statusCode()), type};
                  })
              .toCompletionStage()
              .toCompletableFuture()
              .get(10, TimeUnit.SECONDS);
      assertEquals("200", head[0]);
      assertTrue(head[1].startsWith("text/event-stream"), head[1]);
    } finally {
      client.close();
    }
  }

  @Test
  void theApiDocumentOpensWithALiveBrowserSession() {
    idp.service()
        .stub(
            "POST",
            "/idp/api/sessions/introspect",
            Map.of(
                "userId", "00000000-0000-4000-8000-000000000001",
                "username", "someone",
                "roles", List.of("qits:admin"),
                "expiresAt", "2099-01-01T00:00:00Z"));
    overTls().cookie("qits-session", "a-live-session").get("/events/q/openapi").then().statusCode(200);
    // The session opens the page, not the API: it writes no identity.
    overTls()
        .cookie("qits-session", "a-live-session")
        .header("Sec-Fetch-Mode", "cors")
        .get("/events/api/events")
        .then()
        .statusCode(401);
  }

  @Test
  void aBrowserWithoutASessionIsSentToTheLoginPage() {
    overTls()
        .redirects()
        .follow(false)
        .header("Accept", "text/html")
        .header("Sec-Fetch-Mode", "navigate")
        .get("/events/q/swagger-ui")
        .then()
        .statusCode(302)
        .header("Location", startsWith("https://idp.qits." + DirectIngressProfile.DOMAIN + "/idp/login?"));
  }

  @Test
  void theLandingPagesPreflightIsAnswered() {
    overTls()
        .header("Origin", LANDING)
        .header("Access-Control-Request-Method", "GET")
        .header("Access-Control-Request-Headers", "authorization")
        .options("/events/api/stream")
        .then()
        .statusCode(204)
        .header("Access-Control-Allow-Origin", equalTo(LANDING))
        .header("Access-Control-Allow-Credentials", "true")
        .header("Access-Control-Allow-Headers", containsString("authorization"));
  }

  @Test
  void aTlsRequestForAnotherNameIs421() {
    overTls().get("/events/q/health/live").then().statusCode(200);
    overTls("idp.qits." + DirectIngressProfile.DOMAIN)
        .get("/events/q/health/live")
        .then()
        .statusCode(421);
    given()
        .header("Host", "idp.qits." + DirectIngressProfile.DOMAIN)
        .get("/events/q/health/live")
        .then()
        .statusCode(200);
  }

  private RequestSpecification overTls() {
    return overTls(HOST);
  }

  private RequestSpecification overTls(String host) {
    return given()
        .relaxedHTTPSValidation()
        .baseUri("https://" + tls.getHost())
        .port(tls.getPort())
        .header("Host", host);
  }

  private static String basic(String pair) {
    return "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8));
  }
}
