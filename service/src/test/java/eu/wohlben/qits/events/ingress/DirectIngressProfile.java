package eu.wohlben.qits.events.ingress;

import eu.wohlben.qits.certificates.client.FixedCertificatesAccess;
import io.quarkus.test.junit.QuarkusTestProfile;
import java.security.cert.TrustAnchor;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A deployment with {@code tls: wildcard} on the domain {@code example.test}. The deployer's
 * variables come from {@link DirectIngressResource}, at run time only, so the build behind this
 * profile is the build that runs behind the edge. The overrides here turn the oidc tenant back on
 * (the shipped file turns it off under {@code %test}) and make the tests fast; none of them turns
 * direct ingress on.
 *
 * <p>qits-certificates-client (qits-3258) checks the deployer's files against the public roots, so
 * the profile selects the library's {@link FixedCertificatesAccess}: {@link TestCa} stands in for
 * the public root and for the server of the fake qits-certificates.
 */
public class DirectIngressProfile implements QuarkusTestProfile {

  public DirectIngressProfile() {
    FixedCertificatesAccess.use(
        FakeCertificates.BEARER, TestCa.trust(), Set.of(new TrustAnchor(TestCa.ROOT, null)), Set.of());
  }

  @Override
  public Set<Class<?>> getEnabledAlternatives() {
    return Set.of(FixedCertificatesAccess.class);
  }

  static final String DOMAIN = "example.test";

  static final String HOST = "events.qits." + DOMAIN;

  @Override
  public Map<String, String> getConfigOverrides() {
    return Map.of(
        "quarkus.oidc.tenant-enabled", "true",
        "qits.ingress.idp.retry-window", "1s");
  }

  @Override
  public List<TestResourceEntry> testResources() {
    return List.of(new TestResourceEntry(DirectIngressResource.class));
  }
}
