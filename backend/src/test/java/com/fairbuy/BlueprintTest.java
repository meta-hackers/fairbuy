package com.fairbuy;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Render Blueprint invariants (port of backend/test/blueprint.test.ts + deployment.test.ts). */
class BlueprintTest {

  private static String renderYaml() throws Exception {
    for (Path candidate : List.of(Path.of("render.yaml"), Path.of("../render.yaml"))) {
      if (Files.isRegularFile(candidate)) return Files.readString(candidate);
    }
    fail("render.yaml not found relative to working directory " + Path.of("").toAbsolutePath());
    return "";
  }

  @Test
  void preservesSingleVirginiaFreeServiceWithoutRenderDatabase() throws Exception {
    String yaml = renderYaml();
    assertTrue(yaml.contains("name: fairbuy"));
    assertTrue(yaml.contains("region: virginia"));
    assertTrue(yaml.contains("plan: free"));
    assertTrue(yaml.contains("numInstances: 1"));
    assertTrue(yaml.contains("healthCheckPath: /healthz"));
    assertTrue(yaml.contains("autoDeployTrigger: checksPass"));
    assertFalse(yaml.contains("databases:"));
    assertFalse(yaml.contains("fromDatabase:"));
    assertFalse(yaml.contains("preDeployCommand"));
  }

  @Test
  void deploysJavaViaDockerfile() throws Exception {
    String yaml = renderYaml();
    assertTrue(yaml.contains("runtime: docker"), yaml);
    assertTrue(yaml.contains("dockerfilePath: ./Dockerfile"));
    String dockerfile = Files.readString(Files.isRegularFile(Path.of("Dockerfile")) ? Path.of("Dockerfile") : Path.of("../Dockerfile"));
    assertTrue(dockerfile.contains("eclipse-temurin:25-jdk-alpine"));
    assertTrue(dockerfile.contains("eclipse-temurin:25-jre-alpine"));
    assertTrue(dockerfile.contains("fairbuy-backend-1.0.0.jar"));
  }

  @Test
  void secretsAndDiscoveryModelSurviveBlueprintSyncs() throws Exception {
    String yaml = renderYaml();
    for (String secret : List.of("DATABASE_URL", "MODEL_API_KEY", "APP_ACCESS_TOKEN", "BACKOFFICE_ADMINS",
        "CLOUDFLARE_ACCOUNT_ID", "CLOUDFLARE_API_TOKEN", "BRAVE_API_KEY", "DISCOVERY_MODEL", "ILLUSTRATION_CLASSIFIER_MODEL")) {
      // Each secret is declared sync:false (operator-managed in Render).
      assertTrue(yaml.contains("key: " + secret), secret);
      int idx = yaml.indexOf("key: " + secret);
      String following = yaml.substring(idx, Math.min(yaml.length(), idx + 220));
      assertTrue(following.contains("sync: false"), secret + " must be sync:false: " + following);
    }
    assertTrue(yaml.contains("value: muse-spark-1.3-contributor"));
  }

  @Test
  void supabaseCaCertificateBundled() throws Exception {
    Path cert = Files.isRegularFile(Path.of("certs/supabase-ca.crt")) ? Path.of("certs/supabase-ca.crt") : Path.of("../certs/supabase-ca.crt");
    assertTrue(Files.isRegularFile(cert));
    String pem = Files.readString(cert);
    assertTrue(pem.contains("BEGIN CERTIFICATE"));
  }
}
