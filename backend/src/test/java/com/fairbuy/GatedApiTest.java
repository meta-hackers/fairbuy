package com.fairbuy;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
    "fairbuy.env.FAIRBUY_MODE=demo",
    "fairbuy.env.DATABASE_URL=",
    "fairbuy.env.APP_ACCESS_TOKEN=secret-app-password",
    "fairbuy.env.NODE_ENV=test",
    "fairbuy.env.CATALOG_SYNC_ON_START=false"
})
@AutoConfigureMockMvc
class GatedApiTest {
  @Autowired MockMvc mvc;

  private String ownerToken(MvcResult result) {
    String header = result.getResponse().getHeader("Set-Cookie");
    if (header == null) return null;
    int start = header.lastIndexOf("fairbuy_owner=");
    if (start < 0) return null;
    String rest = header.substring(start + "fairbuy_owner=".length());
    int end = rest.indexOf(';');
    return end >= 0 ? rest.substring(0, end) : rest;
  }

  @Test
  void appPasswordGateProtectsSpendingEndpoints() throws Exception {
    MvcResult bootstrap = mvc.perform(get("/api/bootstrap"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.accessRequired").value(true))
        .andExpect(jsonPath("$.session").value(org.hamcrest.Matchers.nullValue()))
        .andReturn();
    String token = ownerToken(bootstrap);
    var owner = new jakarta.servlet.http.Cookie("fairbuy_owner", token);

    // Gated endpoints refuse before access.
    mvc.perform(post("/api/sessions").header("X-Fairbuy-Request", "1").cookie(owner)
            .contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("ACCESS_REQUIRED"));
    mvc.perform(post("/api/client-events").header("X-Fairbuy-Request", "1").cookie(owner)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"kind\":\"runtime_error\",\"errorType\":\"TypeError\"}"))
        .andExpect(status().isUnauthorized());

    // Wrong password rejected; correct password sets the access cookie.
    mvc.perform(post("/api/access").header("X-Fairbuy-Request", "1").cookie(owner)
            .contentType(MediaType.APPLICATION_JSON).content("{\"token\":\"wrong\"}"))
        .andExpect(status().isUnauthorized());
    MvcResult access = mvc.perform(post("/api/access").header("X-Fairbuy-Request", "1").cookie(owner)
            .contentType(MediaType.APPLICATION_JSON).content("{\"token\":\"secret-app-password\"}"))
        .andExpect(status().isOk()).andReturn();
    String setCookie = access.getResponse().getHeader("Set-Cookie");
    org.assertj.core.api.Assertions.assertThat(setCookie).contains("fairbuy_access=");
    int start = setCookie.lastIndexOf("fairbuy_access=");
    String rest = setCookie.substring(start + "fairbuy_access=".length());
    String accessValue = rest.substring(0, rest.indexOf(';'));
    var accessCookie = new jakarta.servlet.http.Cookie("fairbuy_access", accessValue);

    mvc.perform(post("/api/sessions").header("X-Fairbuy-Request", "1").cookie(owner, accessCookie)
            .contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isCreated());
    mvc.perform(get("/api/bootstrap").cookie(owner, accessCookie))
        .andExpect(jsonPath("$.accessRequired").value(false));
  }
}
