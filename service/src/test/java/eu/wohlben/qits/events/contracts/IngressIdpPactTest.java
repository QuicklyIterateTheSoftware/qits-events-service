package eu.wohlben.qits.events.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import au.com.dius.pact.consumer.ConsumerPactRunnerKt;
import au.com.dius.pact.consumer.PactVerificationResult;
import au.com.dius.pact.consumer.model.MockProviderConfig;
import au.com.dius.pact.core.model.PactSpecVersion;
import eu.wohlben.qits.ingress.IdpCalls;
import eu.wohlben.qits.ingress.IdpKeys;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * The direct-ingress gate's idp rows of {@link IdpConsumerPactTest#PACT} (qits-3260), made by
 * qits-ingress-core's own {@link IdpCalls} and {@link IdpKeys} against the pact mock server, so the
 * pact holds what the library really sends. Copied from qits-mirror-service, plus the key lookup
 * and the session rows this service's session paths add. It shares {@link IdpTokenMintPactTest}'s
 * profile, and so its application and its {@link PactMockRelay}.
 */
@QuarkusTest
@TestProfile(IdpTokenMintPactTest.MockIdp.class)
class IngressIdpPactTest {

  static {
    System.setProperty("pact_do_not_track", "true");
  }

  @Inject IdpCalls calls;

  @Inject IdpKeys keys;

  @Test
  void theKeySetIsFoundThroughTheDiscoveryDocument() {
    String kid = IdpConsumerPactTest.IDP.params(IdpConsumerPactTest.STATE).get("kid");
    verify(
        List.of(IdpConsumerPactTest.GATE_DISCOVERY, IdpConsumerPactTest.JWKS),
        () -> assertNotNull(await(keys.find(kid)), "the state's signing key"));
  }

  @Test
  void aBasicClientIdAndSecretIsSpentAsItCame() {
    String authorization = params(IdpConsumerPactTest.GRANT).get("authorization");
    String minted = answer(IdpConsumerPactTest.GRANT).getString("access_token");
    verify(
        List.of(IdpConsumerPactTest.GRANT),
        () -> {
          IdpCalls.Answer answer = await(calls.grant(authorization));
          assertEquals(200, answer.status());
          assertEquals(minted, new JsonObject(answer.body()).getString("access_token"));
        });
  }

  @Test
  void aCommissionedTokenIsIntrospectedWithTheServicesOwnClient() {
    String token = params(IdpConsumerPactTest.INTROSPECT).get("token");
    JsonObject expected = answer(IdpConsumerPactTest.INTROSPECT);
    verify(
        List.of(IdpConsumerPactTest.INTROSPECT),
        () -> {
          IdpCalls.Answer answer = await(calls.introspectToken(token));
          assertEquals(200, answer.status());
          JsonObject body = new JsonObject(answer.body());
          assertEquals(expected.getString("accessToken"), body.getString("accessToken"));
          assertEquals(expected.getValue("expiresIn"), body.getValue("expiresIn"));
        });
  }

  @Test
  void aDeletedTokenIsRefused() {
    String token = params(IdpConsumerPactTest.INTROSPECT_REFUSED).get("token");
    verify(
        List.of(IdpConsumerPactTest.INTROSPECT_REFUSED),
        () -> assertEquals(404, await(calls.introspectToken(token)).status()));
  }

  @Test
  void aSessionCookieIsIntrospectedWithTheServicesOwnClient() {
    String cookie = params(IdpConsumerPactTest.SESSION).get("sessionToken");
    JsonObject expected = answer(IdpConsumerPactTest.SESSION);
    verify(
        List.of(IdpConsumerPactTest.SESSION),
        () -> {
          IdpCalls.Answer answer = await(calls.introspectSession(cookie));
          assertEquals(200, answer.status());
          JsonObject body = new JsonObject(answer.body());
          assertEquals(expected.getString("userId"), body.getString("userId"));
          assertEquals(expected.getString("expiresAt"), body.getString("expiresAt"));
        });
  }

  @Test
  void anUnknownSessionIsRefused() {
    String cookie = params(IdpConsumerPactTest.SESSION_REFUSED).get("sessionToken");
    verify(
        List.of(IdpConsumerPactTest.SESSION_REFUSED),
        () -> assertEquals(404, await(calls.introspectSession(cookie)).status()));
  }

  private interface Body {
    void run() throws Exception;
  }

  private static void verify(List<GoldenInteraction> rows, Body body) {
    PactVerificationResult result =
        ConsumerPactRunnerKt.runConsumerTest(
            IdpConsumerPactTest.PACT.pact(rows),
            MockProviderConfig.Companion.httpConfig("127.0.0.1", 0, PactSpecVersion.V4),
            (mockServer, context) -> {
              PactMockRelay.target(IdpTokenMintPactTest.RELAY, mockServer.getPort());
              body.run();
              return null;
            });
    assertInstanceOf(PactVerificationResult.Ok.class, result, String.valueOf(result));
  }

  private static <T> T await(io.vertx.core.Future<T> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
  }

  private static Map<String, String> params(GoldenInteraction row) {
    return IdpConsumerPactTest.IDP.params(row.state());
  }

  private static JsonObject answer(GoldenInteraction row) {
    return new JsonObject(
        IdpConsumerPactTest.IDP.json(row.state(), row.operationId()).toString());
  }
}
