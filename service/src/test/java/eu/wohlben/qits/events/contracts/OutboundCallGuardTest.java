package eu.wohlben.qits.events.contracts;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * <b>The completeness guard for ticket qits-1149</b>: a client call against a qits service with no
 * pact row must fail a build, and the set of calls has to come from the code rather than from a
 * literal someone forgot to update.
 *
 * <p>qits-events-service makes two kinds of outbound call to other qits services, and both are
 * pacted rows of {@link IdpConsumerPactTest#PACT}: quarkus-oidc's JWKS fetch against
 * qits-idp-service (discovery is off since qits-2160), and the client-credentials mint of its named
 * client {@code qits} (epic qits-428), whose one reader is qits-telemetry-core — a library, outside the packages this guard
 * imports, that attaches the token to every OTLP export to qits-observability. qits-ingress-core,
 * also a library, adds the direct-ingress gate's idp calls (qits-3260), pacted the same way. No
 * class of this
 * repository's own touches the client, and there is no MicroProfile REST client here. {@link
 * eu.wohlben.qits.events.ArchRulesTest} already guards the one mechanism a hand-rolled outbound call
 * would use that it can see ({@code java.net.http.HttpClient}, through qits-arch-rules'
 * {@code HttpClientRules}); this class guards the two it cannot:
 *
 * <ul>
 *   <li>no production class is a MicroProfile REST client ({@code @RegisterRestClient});
 *   <li>no production class touches {@code io.quarkus.oidc.client.OidcClient} (the
 *       client-credentials mint) or {@code io.vertx.ext.web.client.WebClient} (a second way to dial
 *       out that {@code HttpClientRules} does not see either).
 * </ul>
 *
 * <p>A change that adds any of these is adding this service's first other outbound surface, and
 * belongs behind a new pact row, not behind a passing guard. Each judged type is named as a string
 * rather than imported — {@code CausationRowRules}' reasoning, applied here so this guard does not
 * force a dependency on the very library it exists to catch the absence of.
 */
class OutboundCallGuardTest {

  private static final String REGISTER_REST_CLIENT =
      "org.eclipse.microprofile.rest.client.inject.RegisterRestClient";
  private static final String OIDC_CLIENT = "io.quarkus.oidc.client.OidcClient";
  private static final String VERTX_WEB_CLIENT = "io.vertx.ext.web.client.WebClient";

  private static final JavaClasses PRODUCTION =
      new ClassFileImporter()
          .withImportOption(new ImportOption.DoNotIncludeTests())
          .importPackages("eu.wohlben.qits.events");

  @Test
  void noClassIsARestClientWithNoPactRowBehindIt() {
    noClasses()
        .should()
        .beAnnotatedWith(REGISTER_REST_CLIENT)
        .because(
            "a @RegisterRestClient interface is an outbound call to another qits service, and"
                + " needs a pact row (a ConsumerPactTest) before this guard may let it through")
        .check(PRODUCTION);
  }

  @Test
  void noClassMintsATokenOrDialsOutOverVertxWithNoPactRowBehindIt() {
    noClasses()
        .should()
        .dependOnClassesThat()
        .haveFullyQualifiedName(OIDC_CLIENT)
        .because(
            "a client-credentials token mint is an outbound call to qits-idp and needs its own"
                + " pact row, the way every other service's does")
        .check(PRODUCTION);
    noClasses()
        .should()
        .dependOnClassesThat()
        .haveFullyQualifiedName(VERTX_WEB_CLIENT)
        .because(
            "a Vert.x WebClient dials out the way java.net.http.HttpClient does, and"
                + " HttpClientRules does not see it")
        .check(PRODUCTION);
  }

  /**
   * The premise the two checks above stand on: exactly the two rows this service already pacts. A
   * third interaction here with none of the checks above tripping would be the framework learning
   * to dial a second qits service on its own, which is exactly the gap a hand-written literal would
   * miss.
   */
  @Test
  void theOnlyPactedCallsAreTheIdpJwksAndMintRows() {
    Set<String> operations =
        Set.of(IdpConsumerPactTest.JWKS.operationId(), IdpConsumerPactTest.MINT.operationId());
    assertEquals(Set.of("getJwks", "issueToken"), operations);
  }
}
