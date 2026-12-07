package eu.wohlben.qits.events.ingress;

import io.quarkus.test.junit.QuarkusTestProfile;
import java.util.List;
import java.util.Map;

/**
 * A deployment with {@code tls: wildcard} on the domain {@code example.test}. The deployer's
 * variables come from {@link DirectIngressResource}, at run time only, so the build behind this
 * profile is the build that runs behind the edge. The overrides here turn the oidc tenant back on
 * (the shipped file turns it off under {@code %test}) and make the tests fast; none of them turns
 * direct ingress on.
 */
public class DirectIngressProfile implements QuarkusTestProfile {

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
