package com.fairbuy;

import static org.junit.jupiter.api.Assertions.*;
import java.util.Map;
import com.fairbuy.config.Scrypt;
import com.fairbuy.config.Settings;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.core.Validators;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import tools.jackson.databind.JsonNode;

class SettingsAndValidatorsTest {
  private static Settings settings(Map<String, String> env) { return TestSettings.fromMap(env); }

  @Test
  void defaultsAndEfforts() {
    var s = settings(Map.of());
    assertEquals("low", s.askReasoningEffort());
    assertEquals("xhigh", s.discoveryReasoningEffort());
    assertEquals("xhigh", s.sellerSearchReasoningEffort());
    assertEquals("meta", s.searchProvider());
    assertEquals(1100, s.braveMinIntervalMs());
    assertEquals("wsrv", s.imageProxyFallback());
    assertEquals("muse-spark-1.3-contributor", s.discoveryModel());
    assertEquals("muse-spark-1.3-contributor", s.sellerSearchModel());
    assertEquals("medium", settings(Map.of("DISCOVERY_REASONING_EFFORT", "medium")).discoveryReasoningEffort());
    assertThrows(BindException.class,
        () -> settings(Map.of("DISCOVERY_MODEL", "muse-spark-1.3-contributor", "DISCOVERY_REASONING_EFFORT", "max")));
    assertThrows(BindException.class, () -> settings(Map.of("SEARCH_PROVIDER", "bing")));
    assertThrows(BindException.class, () -> settings(Map.of("BRAVE_MIN_INTERVAL_MS", "-1")));
    assertThrows(BindException.class, () -> settings(Map.of("NODE_ENV", "production")));
  }

  @Test
  void classifierSettingsValidation() {
    var s = settings(Map.of());
    assertEquals("disabled", s.instantClassifierProvider());
    assertEquals("@cf/meta/llama-3.1-8b-instruct-fp8-fast", s.instantClassifierModel());
    assertEquals("@cf/ibm-granite/granite-4.0-h-micro", s.illustrationClassifierModel());
    assertEquals("@cf/another-provider/small-instruct",
        settings(Map.of("ILLUSTRATION_CLASSIFIER_MODEL", "@cf/another-provider/small-instruct")).illustrationClassifierModel());
    for (String bad : new String[]{"", "https://evil.test/model", "@cf/meta/../secret", "@cf/meta/model?token=x"}) {
      assertThrows(BindException.class,
          () -> settings(Map.of("ILLUSTRATION_CLASSIFIER_MODEL", bad)), bad);
    }
    for (String bad : new String[]{"muse-spark-1.3", "@cf/meta/llama-3.2-1b-instruct", "@cf/meta/llama-3.1-8b-instruct-fp8"}) {
      assertThrows(BindException.class,
          () -> settings(Map.of("INSTANT_CLASSIFIER_MODEL", bad)), bad);
    }
    assertThrows(BindException.class, () -> settings(Map.of("CLOUDFLARE_ACCOUNT_ID", "invalid/account")));
    assertEquals("cloudflare", settings(Map.of(
        "INSTANT_CLASSIFIER_PROVIDER", "cloudflare", "CLOUDFLARE_ACCOUNT_ID", "a".repeat(32))).instantClassifierProvider());
  }

  @Test
  void adminPasswordHashingIsStableAndSecretFree() {
    var env = Map.of("BACKOFFICE_ADMINS",
        "[{\"username\":\"FirstAdmin\",\"password\":\"first-test-password\"},{\"username\":\"SecondAdmin\",\"password\":\"second-test-password\"}]");
    var a = settings(env);
    var b = settings(env);
    assertEquals(a.backofficeAdmins().entries(), b.backofficeAdmins().entries());
    assertFalse(JsonUtils.write(a.backofficeAdmins().entries()).contains("first-test-password"));
    assertTrue(Scrypt.verify("first-test-password", a.backofficeAdmins().entries().get(0).passwordHash()));
    assertTrue(Scrypt.verify("second-test-password", a.backofficeAdmins().entries().get(1).passwordHash()));
    assertFalse(Scrypt.verify("wrong", a.backofficeAdmins().entries().get(0).passwordHash()));
    // Node-format hash from the TS generator verifies too (scrypt defaults).
    assertTrue(Scrypt.verify("e2e-only-password",
        "scrypt:" + "a".repeat(32) + ":" + Scrypt.hashWithSalt("e2e-only-password", "a".repeat(32)).split(":")[2]));
  }

  @Test
  void adminValidationRejectsAmbiguity() {
    assertThrows(BindException.class,
        () -> settings(Map.of("BACKOFFICE_ADMINS", "[{\"username\":\"Admin\",\"password\":\"\"}]")));
    assertThrows(BindException.class, () -> settings(Map.of("BACKOFFICE_ADMINS",
        "[{\"username\":\"Admin\",\"password\":\"test\",\"passwordHash\":\"scrypt:" + "a".repeat(32) + ":" + "b".repeat(128) + "\"}]")));
    assertThrows(BindException.class, () -> settings(Map.of("BACKOFFICE_ADMINS",
        "[{\"username\":\"Admin\",\"password\":\"test\"},{\"username\":\"ADMIN\",\"password\":\"other\"}]")));
    assertThrows(BindException.class,
        () -> settings(Map.of("BACKOFFICE_ADMINS", "[{\"username\":\"Admin\"}]")));
  }

  private static JsonNode json(String text) { return JsonUtils.MAPPER.readTree(text); }

  @Test
  void configValidationMatrix() {
    String base = "{\"category\":\"laptop\",\"purpose\":\"coding\",\"budgetMax\":700,\"budgetHard\":true,"
        + "\"currency\":\"EUR\",\"country\":\"IT\",\"city\":null,\"requirements\":[]}";
    assertNotNull(Validators.config(json(base)));
    // budgetMin absent -> null (legacy configs)
    assertNull(Validators.config(json(base)).budgetMin);
    assertThrows(Validators.InvalidInput.class, () -> Validators.config(json(
        base.replace("\"budgetMax\":700", "\"budgetMin\":-1,\"budgetMax\":700"))));
    assertThrows(Validators.InvalidInput.class, () -> Validators.config(json(
        base.replace("\"budgetMax\":700", "\"budgetMin\":701,\"budgetMax\":700"))));
    assertNotNull(Validators.config(json(base.replace("\"budgetMax\":700", "\"budgetMin\":700,\"budgetMax\":700"))));
    assertThrows(Validators.InvalidInput.class, () -> Validators.config(json(
        base.replace("\"currency\":\"EUR\"", "\"currency\":\"XXX\""))));
    assertThrows(Validators.InvalidInput.class, () -> Validators.config(json(
        base.replace("\"country\":\"IT\"", "\"country\":\"it\""))));
    assertThrows(Validators.InvalidInput.class, () -> Validators.config(json(
        base.replace("\"requirements\":[]", "\"requirements\":[" + "{\"label\":\"x\",\"hard\":true,\"attribute\":\"ramGb\",\"op\":\">=\",\"value\":16,\"unit\":\"GB\"}".repeat(21).replace("}{", "},{") + "]"))));
  }
}
