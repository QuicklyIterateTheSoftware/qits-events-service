package eu.wohlben.qits.events.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.core.JsonGenerationException;
import com.fasterxml.jackson.core.JsonGenerator;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import java.io.IOException;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * A page of the log is answered whole or not at all (qits-3649).
 *
 * <p>On 2026-12-09 qits-events ran out of heap while serializing pages that had already answered
 * {@code 200}, and qits-projects and qits-ci parsed bodies that stopped mid-JSON. A page is now
 * serialized before its status is written, so a failure is a 5xx a consumer retries, and a whole
 * page says how long it is.
 */
@QuarkusTest
@TestSecurity(user = "alice", roles = "qits:admin")
class EventPageWriterTest {

  private static final String PUBLISHER = "eu.wohlben.qits:qits-events-test";

  @Test
  void aPageCarriesTheContentLengthOfItsWholeBody() {
    String name = "PageLength" + UUID.randomUUID().toString().substring(0, 8);
    for (int i = 0; i < 30; i++) {
      create(name, "2026-12-09T15:00:" + String.format("%02d", i) + "Z", "{\"n\":" + i + "}");
    }

    Response response =
        given().queryParam("name", name).queryParam("order", "asc").when().get("/events/api/events");

    response.then().statusCode(200).body("events.size()", equalTo(30));
    byte[] body = response.asByteArray();
    assertEquals(String.valueOf(body.length), response.header("Content-Length"));
  }

  @Test
  void aPageThatCannotBeSerializedIsAServerErrorNotATruncated200() {
    String name = "PageUnserializable" + UUID.randomUUID().toString().substring(0, 8);
    for (int i = 0; i < 40; i++) {
      create(
          name,
          "2026-12-09T15:00:" + String.format("%02d", i) + "Z",
          "{\"pad\":\"" + "x".repeat(400) + "\"}");
    }
    // What the heap running out half-way through a page looked like to the writer: serialization
    // fails. The stock writer had already committed a 200 and the first 8 KiB by then.
    QuarkusMock.installMockForType(
        new EventPageSerializer() {
          @Override
          public byte[] serialize(EventController.ListEventsRequest.Response page)
              throws IOException {
            throw new JsonGenerationException("ran out half-way", (JsonGenerator) null);
          }
        },
        EventPageSerializer.class);

    Response response =
        given()
            .queryParam("name", name)
            .queryParam("order", "asc")
            .queryParam("limit", "100")
            .when()
            .get("/events/api/events");

    assertEquals(500, response.statusCode());
    assertFalse(response.asString().contains("\"events\""), "no part of the page was sent");
  }

  private void create(String name, String occurredAt, String payload) {
    given()
        .contentType(ContentType.JSON)
        .body(
            new EventController.CreateEventRequest(
                name, Instant.parse(occurredAt), payload, null, null, null, PUBLISHER))
        .when()
        .post("/events/api/events")
        .then()
        .statusCode(200);
  }
}
