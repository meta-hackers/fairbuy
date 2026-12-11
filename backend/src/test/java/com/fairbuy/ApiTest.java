package com.fairbuy;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.util.UUID;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.service.ShoppingService;
import com.fairbuy.store.Store;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import static org.assertj.core.api.Assertions.assertThat;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

@SpringBootTest(properties = {
    "fairbuy.env.FAIRBUY_MODE=demo",
    "fairbuy.env.DATABASE_URL=",
    "fairbuy.env.APP_ACCESS_TOKEN=",
    "fairbuy.env.NODE_ENV=test",
    "fairbuy.env.CATALOG_SYNC_ON_START=false",
    "fairbuy.env.SEARCH_PROVIDER=meta"
})
@AutoConfigureMockMvc
class ApiTest {
  @Autowired MockMvc mvc;
  @Autowired ShoppingService service;
  @Autowired Store store;

  private String ownerCookie(MvcResult result) {
    String header = result.getResponse().getHeader("Set-Cookie");
    if (header == null) return null;
    for (String part : header.split(", ")) {
      if (part.startsWith("fairbuy_owner=")) return part.split(";")[0];
    }
    // Set-Cookie may be a single header value; find owner token inside.
    int start = header.indexOf("fairbuy_owner=");
    if (start < 0) return null;
    String rest = header.substring(start + "fairbuy_owner=".length());
    int semi = rest.indexOf(';');
    return "fairbuy_owner=" + (semi >= 0 ? rest.substring(0, semi) : rest);
  }

  private JsonNode json(MvcResult result) throws Exception {
    return JsonUtils.MAPPER.readTree(result.getResponse().getContentAsString());
  }

  private String write(String path, String body, String cookie) throws Exception {
    var builder = post(path).contentType(MediaType.APPLICATION_JSON)
        .header("X-Fairbuy-Request", "1").content(body);
    if (cookie != null) builder.cookie(new jakarta.servlet.http.Cookie("fairbuy_owner", cookieValue(cookie)));
    return builder.toString();
  }

  private static String cookieValue(String cookieHeader) {
    return cookieHeader.substring("fairbuy_owner=".length());
  }

  @Test
  void healthAndSecurityHeaders() throws Exception {
    mvc.perform(get("/healthz")).andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ok"))
        .andExpect(header().string("Content-Security-Policy", org.hamcrest.Matchers.containsString("script-src 'self'")))
        .andExpect(header().doesNotExist("Strict-Transport-Security"));
    mvc.perform(get("/health")).andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ok"));
  }

  @Test
  void bootstrapSetsOwnerCookieAndIsolatesBrowsers() throws Exception {
    MvcResult first = mvc.perform(get("/api/bootstrap")).andExpect(status().isOk())
        .andExpect(jsonPath("$.mode").value("demo"))
        .andExpect(jsonPath("$.accessRequired").value(false))
        .andReturn();
    String cookie = ownerCookie(first);
    assertThat(cookie).startsWith("fairbuy_owner=");
    // Create a session as browser 1.
    String sessionId = createSession(cookie);
    // Browser 2 (no cookie) cannot read it.
    mvc.perform(get("/api/sessions/" + sessionId)).andExpect(status().isNotFound());
    // Owner can.
    mvc.perform(get("/api/sessions/" + sessionId)
            .cookie(new jakarta.servlet.http.Cookie("fairbuy_owner", cookieValue(cookie))))
        .andExpect(status().isOk());
  }

  private String createSession(String cookie) throws Exception {
    MvcResult result = mvc.perform(post("/api/sessions")
            .header("X-Fairbuy-Request", "1")
            .cookie(new jakarta.servlet.http.Cookie("fairbuy_owner", cookieValue(cookie)))
            .contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isCreated()).andReturn();
    return json(result).path("id").asString();
  }

  @Test
  void csrfMissingHeaderRejected() throws Exception {
    mvc.perform(post("/api/sessions").contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error").value("Missing request verification header."));
  }

  @Test
  void invalidSessionIdRejected() throws Exception {
    MvcResult bootstrap = mvc.perform(get("/api/bootstrap")).andReturn();
    String cookie = ownerCookie(bootstrap);
    mvc.perform(get("/api/sessions/not-a-uuid")
            .cookie(new jakarta.servlet.http.Cookie("fairbuy_owner", cookieValue(cookie))))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("Invalid search ID."));
  }

  @Test
  void fullDemoFlowThroughHttp() throws Exception {
    MvcResult bootstrap = mvc.perform(get("/api/bootstrap")).andReturn();
    String cookie = ownerCookie(bootstrap);
    var ownerCookieObj = new jakarta.servlet.http.Cookie("fairbuy_owner", cookieValue(cookie));
    String sessionId = createSession(cookie);

    mvc.perform(post("/api/sessions/" + sessionId + "/ask")
            .header("X-Fairbuy-Request", "1").cookie(ownerCookieObj)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"message\":\"A laptop for coding in Italy, budget \\u20ac700\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.ready").value(true))
        .andExpect(jsonPath("$.config.country").value("IT"));

    mvc.perform(post("/api/sessions/" + sessionId + "/discovery")
            .header("X-Fairbuy-Request", "1").cookie(ownerCookieObj)
            .contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isAccepted());

    // Run the queued job deterministically (worker may race; either path completes).
    long deadline = System.currentTimeMillis() + 15000;
    String status = "queued";
    while (System.currentTimeMillis() < deadline) {
      Store.Job job = store.claim();
      if (job != null) service.runJob(job);
      MvcResult poll = mvc.perform(get("/api/sessions/" + sessionId).cookie(ownerCookieObj))
          .andExpect(status().isOk()).andReturn();
      JsonNode body = json(poll);
      JsonNode rounds = body.path("rounds");
      if (rounds.size() > 0) {
        status = rounds.get(rounds.size() - 1).path("status").asString();
        if ("complete".equals(status)) {
          assertThat(rounds.get(rounds.size() - 1).path("products").size()).isEqualTo(6);
          break;
        }
      }
      if ("failed".equals(status)) break;
      Thread.sleep(200);
    }
    assertThat(status).isEqualTo("complete");
  }

  @Test
  void oversizedBodyRejected() throws Exception {
    MvcResult bootstrap = mvc.perform(get("/api/bootstrap")).andReturn();
    String cookie = ownerCookie(bootstrap);
    String big = "{\"message\":\"" + "x".repeat(40000) + "\"}";
    mvc.perform(post("/api/sessions")
            .header("X-Fairbuy-Request", "1")
            .cookie(new jakarta.servlet.http.Cookie("fairbuy_owner", cookieValue(cookie)))
            .contentType(MediaType.APPLICATION_JSON).content(big))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("INVALID_BODY"));
  }

  @Test
  void unknownApiRoute404() throws Exception {
    mvc.perform(get("/api/nope")).andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error").value("API endpoint not found."));
  }

  @Test
  void imageProxyRejectsPrivateTargets() throws Exception {
    MvcResult bootstrap = mvc.perform(get("/api/bootstrap")).andReturn();
    String cookie = ownerCookie(bootstrap);
    mvc.perform(get("/api/image?url=" + java.net.URLEncoder.encode("https://127.0.0.1/a.jpg", "UTF-8"))
            .cookie(new jakarta.servlet.http.Cookie("fairbuy_owner", cookieValue(cookie))))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("Invalid image URL."));
  }

  @Test
  void clientEventsValidation() throws Exception {
    MvcResult bootstrap = mvc.perform(get("/api/bootstrap")).andReturn();
    String cookie = ownerCookie(bootstrap);
    var ownerCookieObj = new jakarta.servlet.http.Cookie("fairbuy_owner", cookieValue(cookie));
    mvc.perform(post("/api/client-events").header("X-Fairbuy-Request", "1").cookie(ownerCookieObj)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"kind\":\"runtime_error\",\"errorType\":\"TypeError\",\"asset\":\"/assets/index-abcd.js\",\"line\":4,\"column\":20}"))
        .andExpect(status().isNoContent());
    mvc.perform(post("/api/client-events").header("X-Fairbuy-Request", "1").cookie(ownerCookieObj)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"kind\":\"runtime_error\",\"errorType\":\"TypeError\",\"message\":\"private chat\"}"))
        .andExpect(status().isBadRequest());
    mvc.perform(post("/api/client-events").header("X-Fairbuy-Request", "1").cookie(ownerCookieObj)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"kind\":\"image_unavailable\",\"sessionId\":\"" + UUID.randomUUID() + "\",\"productId\":\"p1\"}"))
        .andExpect(status().isNotFound());
  }
}
