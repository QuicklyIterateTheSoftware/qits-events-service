package eu.wohlben.qits.events.security;

import io.smallrye.jwt.build.Jwt;
import io.smallrye.jwt.util.KeyUtils;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.time.Duration;
import java.util.Set;

/**
 * The test issuer. It signs RS256 tokens shaped like the ones qits-platform-idp gives a person's
 * command-line tool (idp client {@code qits-cli}): {@code iss} the idp, {@code aud} the one
 * platform-wide audience {@code qits-platform}, {@code sub} the user id, {@code groups} the person's
 * roles, {@code credential_type} {@code cli}, and a {@code kid} in the header.
 *
 * <p>The real extension checks every token made here: {@link BearerAuthProfile} and the story
 * catalogue's {@code StoryProfile} give it the public half of the key pair in {@code
 * src/test/resources}, and {@link JwksStub} serves that half as a JWKS. No identity is faked past
 * it. The key pair exists for this suite only and protects nothing.
 */
public final class BearerTokens {

  static final String SIGNING_KEY = "/bearer-token-signing-key.pem";
  static final String VERIFICATION_KEY = "/bearer-token-verification-key.pem";

  /** The key id in every token's header. {@link JwksStub} serves the key under it. */
  static final String KEY_ID = "events-suite-key";

  /**
   * The issuer the idp stamps, {@code https://idp.qits.<domain>}, here for the {@code localhost}
   * domain. {@link JwksStub} gets it from the shipped expression, and {@link BearerAuthProfile}
   * names it outright.
   */
  public static final String ISSUER = "https://idp.qits.localhost";

  /** What qits-platform-idp used to write into {@code iss}; refused since qits-730 wave 3. */
  static final String LEGACY_ISSUER = "http://qits-platform-idp:8080/idp";

  /** An issuer this service trusts under neither name: another environment's idp address. */
  static final String FOREIGN_ISSUER = "http://dev-qits-idp:8080/idp";

  /** The one platform-wide audience, which every token qits-platform-idp mints carries. */
  static final String PLATFORM_AUDIENCE = "qits-platform";

  /** An audience that is not this platform's at all, for the door that refuses one. */
  static final String OUTSIDE_AUDIENCE = "some-other-platform";

  /** A user id, as the idp writes it into {@code sub}. */
  static final String SUBJECT = "0b6f4d2e-7a31-4c1e-9d55-3f2a8e6c9b10";

  /** A person's CLI token with {@code roles} in {@code groups}. */
  static String cliToken(String... roles) {
    return token(ISSUER, PLATFORM_AUDIENCE, privateKey(), roles);
  }

  /**
   * A platform token for {@code subject} with {@code roles} in {@code groups} — what the story
   * catalogue presents for a sibling service's machine client or a named person.
   */
  public static String tokenAs(String subject, String... roles) {
    return token(ISSUER, subject, PLATFORM_AUDIENCE, privateKey(), roles);
  }

  /**
   * A machine token for {@code subject} that also carries a {@code preferred_username} naming
   * somebody else — which quarkus-oidc's default principal chain (upn, preferred_username, sub)
   * would pick over {@code sub}. Used to prove the shipped {@code principal-claim=sub} (qits-3552).
   */
  static String tokenWithUsername(String subject, String preferredUsername, String... roles) {
    return Jwt.claims()
        .issuer(ISSUER)
        .subject(subject)
        .preferredUserName(preferredUsername)
        .audience(Set.of(PLATFORM_AUDIENCE))
        .groups(Set.of(roles))
        .expiresIn(Duration.ofMinutes(5))
        .jws()
        .keyId(KEY_ID)
        .sign(privateKey());
  }

  /** The same token, addressed to {@code audience} instead. */
  static String tokenFor(String audience, String... roles) {
    return token(ISSUER, audience, privateKey(), roles);
  }

  /** The same token, from {@code issuer} instead. Correctly signed. */
  static String tokenFrom(String issuer, String... roles) {
    return token(issuer, PLATFORM_AUDIENCE, privateKey(), roles);
  }

  /** A well-formed CLI token, same {@code kid}, signed by a key this service does not trust. */
  static String foreignToken(String... roles) {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048);
      return token(ISSUER, PLATFORM_AUDIENCE, generator.generateKeyPair().getPrivate(), roles);
    } catch (Exception e) {
      throw new IllegalStateException("Cannot make a foreign key", e);
    }
  }

  /** The value of an {@code Authorization} header that carries {@code token}. */
  public static String bearer(String token) {
    return "Bearer " + token;
  }

  /** The public key without its PEM armour: quarkus.oidc.public-key takes the key itself. */
  public static String verificationKey() {
    return pem(VERIFICATION_KEY)
        .replace("-----BEGIN PUBLIC KEY-----", "")
        .replace("-----END PUBLIC KEY-----", "")
        .replaceAll("\\s", "");
  }

  private static String token(String issuer, String audience, PrivateKey key, String... roles) {
    return token(issuer, SUBJECT, audience, key, roles);
  }

  private static String token(
      String issuer, String subject, String audience, PrivateKey key, String... roles) {
    return Jwt.claims()
        .issuer(issuer)
        .subject(subject)
        .audience(Set.of(audience))
        .groups(Set.of(roles))
        .claim("credential_type", "cli")
        .expiresIn(Duration.ofMinutes(5))
        .jws()
        .keyId(KEY_ID)
        .sign(key);
  }

  private static String pem(String resource) {
    try (var in = BearerTokens.class.getResourceAsStream(resource)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (Exception e) {
      throw new IllegalStateException("Missing test key " + resource, e);
    }
  }

  private static PrivateKey privateKey() {
    try {
      return KeyUtils.decodePrivateKey(pem(SIGNING_KEY));
    } catch (Exception e) {
      throw new IllegalStateException("Cannot read the test signing key", e);
    }
  }

  private BearerTokens() {}
}
