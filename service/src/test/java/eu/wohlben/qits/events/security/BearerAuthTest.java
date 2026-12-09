package eu.wohlben.qits.events.security;

import static eu.wohlben.qits.events.security.BearerTokens.bearer;
import static eu.wohlben.qits.events.security.BearerTokens.cliToken;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.events.stream.FakeSubscriber;
import eu.wohlben.qits.events.stream.SseReader;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A bearer token, checked by the real quarkus-oidc against a local key. It is the only credential:
 * the forward-auth headers authenticate nothing (qits-1363; forward-auth goes with qits-1338).
 *
 * <p>Why tokens reach this service at all: a person's command-line tool calls through the edge with
 * that person's token, and the edge strips the {@code X-Qits-*} headers from any request that
 * carries one. So the token is the only thing that can say who the person is, and its {@code
 * groups} claim is what the {@code @RolesAllowed} boundaries read.
 */
@QuarkusTest
@TestProfile(BearerAuthProfile.class)
class BearerAuthTest {

  private static final String NAMES = "/events/api/events/names";
  private static final String LOG = "/events/api/events";

  @TestHTTPResource("/events/api/stream")
  URI sse;

  @TestHTTPResource("/events/stream")
  URI socket;

  // --- a person's CLI token -----------------------------------------------------------------------

  @Test
  void aCliTokenBecomesTheIdentityWithItsGroupsAsRoles() {
    given()
        .header("Authorization", bearer(cliToken("qits:admin")))
        .when()
        .get("/events/api/test-identity")
        .then()
        .statusCode(200)
        .body("anonymous", equalTo(false))
        .body("principal", equalTo(BearerTokens.SUBJECT))
        .body("roles", contains("qits:admin"));
  }

  @Test
  void aCliTokenReadsTheEventNames() {
    given()
        .header("Authorization", bearer(cliToken("qits:admin")))
        .when()
        .get(NAMES)
        .then()
        .statusCode(200);
  }

  @Test
  void aCliTokenOpensTheSseStream() throws Exception {
    try (SseReader reader =
        SseReader.open(sse, Map.of("Authorization", bearer(cliToken("qits:admin"))))) {
      assertEquals(200, reader.status());
      assertTrue(
          reader.contentType().startsWith("text/event-stream"),
          "an opened stream must answer as SSE; got: " + reader.contentType());
      assertNotNull(reader.nextLine(Duration.ofSeconds(10)), "the opened stream said nothing");
    }
  }

  @Test
  void aCliTokenOpensTheSocket() {
    assertDoesNotThrow(
        () ->
            FakeSubscriber.dial(socket, Map.of("Authorization", bearer(cliToken("qits:admin"))))
                .close());
  }

  @Test
  void aPublishUnderABearerIsStampedWithTheTokensSubject() {
    // qits-3552: the sender is the token's `sub`, named outright by principal-claim=sub — not a
    // preferred_username the default chain would have preferred, and not the publisher claim.
    String id = java.util.UUID.randomUUID().toString();
    given()
        .header(
            "Authorization",
            bearer(BearerTokens.tokenWithUsername("dev-qits-ci", "not-the-subject", "qits:system")))
        .contentType("application/json")
        .body(
            "{\"name\":\"BearerStamped\",\"occurredAt\":\"2026-07-31T12:46:03Z\","
                + "\"publisher\":\"eu.wohlben.qits:qits-ci-service\"}")
        .when()
        .put("/events/api/events/" + id)
        .then()
        .statusCode(201)
        .body("event.sender", equalTo("dev-qits-ci"))
        .body("event.publisher", equalTo("eu.wohlben.qits:qits-ci-service"));
  }

  // --- tokens that do not get in ------------------------------------------------------------------

  @Test
  void aTokenWithoutAnAllowedRoleIsForbidden() {
    // It authenticates, so the answer is 403 and not 401: the person is known, the role is not
    // granted. `qits:reader` is outside both roles these doors admit.
    String reader = bearer(cliToken("qits:reader"));
    given().header("Authorization", reader).when().get(NAMES).then().statusCode(403);
    given()
        .header("Authorization", reader)
        .header("Accept", "text/event-stream")
        .when()
        .get("/events/api/stream")
        .then()
        .statusCode(403);
    assertThrows(
        Exception.class, () -> FakeSubscriber.dial(socket, Map.of("Authorization", reader)));
  }

  // --- the issuer: only the one the idp publishes is accepted (qits-730) -----------------------

  @Test
  void aTokenFromThePublishedIssuerIsAccepted() {
    given()
        .header(
            "Authorization", bearer(BearerTokens.tokenFrom(BearerTokens.ISSUER, "qits:admin")))
        .when()
        .get(NAMES)
        .then()
        .statusCode(200);
  }

  @Test
  void aTokenFromTheLegacyIssuerIsNowRefused() {
    given()
        .header(
            "Authorization",
            bearer(BearerTokens.tokenFrom(BearerTokens.LEGACY_ISSUER, "qits:admin")))
        .when()
        .get(NAMES)
        .then()
        .statusCode(401);
  }

  @Test
  void aTokenFromAForeignIssuerIsUnauthorized() {
    // Correctly signed with the trusted key; only `iss` is wrong.
    given()
        .header(
            "Authorization",
            bearer(BearerTokens.tokenFrom(BearerTokens.FOREIGN_ISSUER, "qits:admin")))
        .when()
        .get(NAMES)
        .then()
        .statusCode(401);
  }

  @Test
  void aTokenForAnAudienceOutsideThePlatformIsUnauthorized() {
    // Not a sibling service's token: every token this idp mints carries `qits-platform`, so a
    // sibling's gets in and its roles decide from there. What the audience check refuses is a
    // token addressed to something that is not this platform at all.
    given()
        .header(
            "Authorization",
            bearer(BearerTokens.tokenFor(BearerTokens.OUTSIDE_AUDIENCE, "qits:admin")))
        .when()
        .get(NAMES)
        .then()
        .statusCode(401);
  }

  @Test
  void aTokenFromAnUntrustedSignerIsUnauthorized() {
    given()
        .header("Authorization", bearer(BearerTokens.foreignToken("qits:admin")))
        .when()
        .get(NAMES)
        .then()
        .statusCode(401);
  }

  // --- the forwarded identity headers -----------------------------------------------------------

  /**
   * The one test that sends {@code X-Qits-User} / {@code X-Qits-Roles}: they are not a credential.
   * With no bearer the request is anonymous, so every door answers 401 and the socket refuses.
   */
  @Test
  void forwardedIdentityHeadersAreIgnored() {
    Map<String, String> forwarded = Map.of("X-Qits-User", "alice", "X-Qits-Roles", "qits:admin");
    given()
        .headers(forwarded)
        .when()
        .get("/events/api/test-identity")
        .then()
        .statusCode(200)
        .body("anonymous", equalTo(true));
    given().headers(forwarded).when().get(LOG + "?limit=1").then().statusCode(401);
    given().headers(forwarded).when().get(NAMES).then().statusCode(401);
    assertThrows(Exception.class, () -> FakeSubscriber.dial(socket, forwarded).close());
  }

  // --- no credential at all -----------------------------------------------------------------------

  @Test
  void noCredentialIsUnauthorized() {
    given().when().get(NAMES).then().statusCode(401);
    given()
        .header("Accept", "text/event-stream")
        .when()
        .get("/events/api/stream")
        .then()
        .statusCode(401);
    assertThrows(Exception.class, () -> FakeSubscriber.dial(socket, Map.of()));
  }
}
