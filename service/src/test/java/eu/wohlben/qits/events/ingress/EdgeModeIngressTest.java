package eu.wohlben.qits.events.ingress;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;

/**
 * Without {@code tls: wildcard} the service runs exactly as behind the edge: plain HTTP only, no
 * gate, no CORS of its own and no TLS port. The declared session paths and the idp dial act only
 * while the gate is on.
 */
@QuarkusTest
class EdgeModeIngressTest {

  @Test
  void nothingOfDirectIngressIsOn() {
    var config = ConfigProvider.getConfig();
    assertFalse(config.getValue("qits.ingress.auth.enabled", Boolean.class));
    assertFalse(config.getValue("qits.ingress.cors.enabled", Boolean.class));
    assertTrue(config.getOptionalValue("quarkus.http.tls-configuration-name", String.class).isEmpty());
    assertTrue(config.getOptionalValue("qits.ingress.hosts", String.class).isEmpty());
  }

  @Test
  void anonymousCallersMeetTheServiceAsToday() {
    // The API refuses with the service's own challenge, never the gate's Basic one.
    given()
        .get("/events/api/events")
        .then()
        .statusCode(401)
        .header("WWW-Authenticate", nullValue());
    // The API document stays open on the plain port.
    given().get("/events/q/openapi").then().statusCode(200);
    given().get("/events/q/health/ready").then().statusCode(200);
  }

  @Test
  void theServiceWritesNoCorsHeaderOfItsOwn() {
    given()
        .header("Origin", "https://qits.example.test")
        .get("/events/q/openapi")
        .then()
        .statusCode(200)
        .header("Access-Control-Allow-Origin", nullValue());
  }
}
