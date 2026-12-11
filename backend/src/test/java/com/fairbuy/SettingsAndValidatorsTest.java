package com.fairbuy;

import static org.junit.jupiter.api.Assertions.*;
import java.util.Map;
import com.fairbuy.config.Scrypt;
import com.fairbuy.config.Settings;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.core.Validators;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class SettingsAndValidatorsTest {
  private static Settings settings(Map<String, String> env) { return Settings.fromMap(env); }

  @Test
  void portFallbackAndValidation() {
    assertEquals(4000, settings(Map.of()).PORT);
    assertEquals(4000, settings(Map.of("PORT", "")).PORT);
    assertEquals(10000, settings(Map.of("PORT", "10000")).PORT);
    for (String bad : new String[]{"0", "-1", "65536", "4000.5", "invalid"}) {
      assertThrows(IllegalStateException.class, () -> settings(Map.of("PORT", bad)), bad);
    }
  }

  @Test
  void defaultsAndEfforts() {
    var s = settings(Map.of());
    assertEquals("low", s.ASK_REASONING_EFFORT);
    assertEquals("xhigh", s.DISCOVERY_REASONING_EFFORT);
    assertEquals("xhigh", s.SELLER_SEARCH_REASONING_EFFORT);
    assertEquals("meta", s.SEARCH_PROVIDER);
    assertEquals(1100, s.BRAVE_MIN_INTERVAL_MS);
    assertEquals("wsrv", s.IMAGE_PROXY_FALLBACK);
    assertEquals("muse-spark-1.3-contributor", s.DISCOVERY_MODEL);
    assertEquals("muse-spark-1.3-contributor", s.SELLER_SEARCH_MODEL);
    assertEquals(4000, s.PORT);
    assertEquals("medium", settings(Map.of("DISCOVERY_REASONING_EFFORT", "medium")).DISCOVERY_REASONING_EFFORT);
    assertThrows(IllegalStateException.class,
        () -> settings(Map.of("DISCOVERY_MODEL", "muse-spark-1.3-contributor", "DISCOVERY_REASONING_EFFORT", "max")));
    assertThrows(IllegalStateException.class, () -> settings(Map.of("SEARCH_PROVIDER", "bing")));
    assertThrows(IllegalStateException.class, () -> settings(Map.of("BRAVE_MIN_INTERVAL_MS", "-1")));
    assertThrows(IllegalStateException.class, () -> settings(Map.of("NODE_ENV", "production")));
  }

  @Test
  void classifierSettingsValidation() {
    var s = settings(Map.of());
    assertEquals("disabled", s.INSTANT_CLASSIFIER_PROVIDER);
    assertEquals("@cf/meta/llama-3.1-8b-instruct-fp8-fast", s.INSTANT_CLASSIFIER_MODEL);
    assertEquals("@cf/ibm-granite/granite-4.0-h-micro", s.ILLUSTRATION_CLASSIFIER_MODEL);
    assertEquals("@cf/another-provider/small-instruct",
        settings(Map.of("ILLUSTRATION_CLASSIFIER_MODEL", "@cf/another-provider/small-instruct")).ILLUSTRATION_CLASSIFIER_MODEL);
    for (String bad : new String[]{"", "https://evil.test/model", "@cf/meta/../secret", "@cf/meta/model?token=x"}) {
      assertThrows(IllegalStateException.class,
          () -> settings(Map.of("ILLUSTRATION_CLASSIFIER_MODEL", bad)), bad);
    }
    for (String bad : new String[]{"muse-spark-1.3", "@cf/meta/llama-3.2-1b-instruct", "@cf/meta/llama-3.1-8b-instruct-fp8"}) {
      assertThrows(IllegalStateException.class,
          () -> settings(Map.of("INSTANT_CLASSIFIER_MODEL", bad)), bad);
    }
    assertThrows(IllegalStateException.class, () -> settings(Map.of("CLOUDFLARE_ACCOUNT_ID", "invalid/account")));
    assertEquals("cloudflare", settings(Map.of(
        "INSTANT_CLASSIFIER_PROVIDER", "cloudflare", "CLOUDFLARE_ACCOUNT_ID", "a".repeat(32))).INSTANT_CLASSIFIER_PROVIDER);
  }

  @Test
  void adminPasswordHashingIsStableAndSecretFree() {
    var env = Map.of("BACKOFFICE_ADMINS",
        "[{\"username\":\"FirstAdmin\",\"password\":\"first-test-password\"},{\"username\":\"SecondAdmin\",\"password\":\"second-test-password\"}]");
    var a = settings(env);
    var b = settings(env);
    assertEquals(a.BACKOFFICE_ADMINS, b.BACKOFFICE_ADMINS);
    assertFalse(JsonUtils.write(a.BACKOFFICE_ADMINS).contains("first-test-password"));
    assertTrue(Scrypt.verify("first-test-password", a.BACKOFFICE_ADMINS.get(0).passwordHash()));
    assertTrue(Scrypt.verify("second-test-password", a.BACKOFFICE_ADMINS.get(1).passwordHash()));
    assertFalse(Scrypt.verify("wrong", a.BACKOFFICE_ADMINS.get(0).passwordHash()));
    // Node-format hash from the TS generator verifies too (scrypt defaults).
    assertTrue(Scrypt.verify("e2e-only-password",
        "scrypt:" + "a".repeat(32) + ":" + Scrypt.hashWithSalt("e2e-only-password", "a".repeat(32)).split(":")[2]));
  }

  @Test
  void adminValidationRejectsAmbiguity() {
    assertThrows(IllegalStateException.class,
        () -> settings(Map.of("BACKOFFICE_ADMINS", "[{\"username\":\"Admin\",\"password\":\"\"}]")));
    assertThrows(IllegalStateException.class, () -> settings(Map.of("BACKOFFICE_ADMINS",
        "[{\"username\":\"Admin\",\"password\":\"test\",\"passwordHash\":\"scrypt:" + "a".repeat(32) + ":" + "b".repeat(128) + "\"}]")));
    assertThrows(IllegalStateException.class, () -> settings(Map.of("BACKOFFICE_ADMINS",
        "[{\"username\":\"Admin\",\"password\":\"test\"},{\"username\":\"ADMIN\",\"password\":\"other\"}]")));
    assertThrows(IllegalStateException.class,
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

  @Test
  void inputValidators() {
    assertEquals("hello", Validators.messageInput(json("{\"message\":\"  hello  \"}")));
    assertThrows(Validators.InvalidInput.class, () -> Validators.messageInput(json("{\"message\":\"\"}")));
    assertThrows(Validators.InvalidInput.class, () -> Validators.messageInput(json("{\"message\":\"hi\",\"extra\":1}")));
    assertThrows(Validators.InvalidInput.class, () -> Validators.learnInput(json("{\"productId\":null,\"reason\":\"\"}")));
    assertEquals("why", Validators.learnInput(json("{\"productId\":null,\"reason\":\" why \"}")).reason());
    assertThrows(Validators.InvalidInput.class, () -> Validators.coordinates(json("{\"latitude\":999,\"longitude\":0}")));
    assertThrows(Validators.InvalidInput.class, () -> Validators.stageInput(json("{\"stage\":\"checkout\"}")));
    assertEquals("ab", Validators.queryInput(json("{\"query\":\" ab \"}")));
    var loc = Validators.locationInput(json("{\"country\":\"IT\",\"city\":\"Milan\",\"currency\":\"EUR\",\"onlyIfMissing\":true}"), true);
    assertTrue(loc.onlyIfMissing());
    assertEquals("IT", loc.location().country);
    assertThrows(Validators.InvalidInput.class, () -> Validators.clientEvent(json(
        "{\"kind\":\"runtime_error\",\"errorType\":\"TypeError\",\"asset\":\"https://evil.example/x.js\"}")));
    assertThrows(Validators.InvalidInput.class, () -> Validators.clientEvent(json(
        "{\"kind\":\"runtime_error\",\"errorType\":\"TypeError\",\"message\":\"private\"}")));
  }
}
