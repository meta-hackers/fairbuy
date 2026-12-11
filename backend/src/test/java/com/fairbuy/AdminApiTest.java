package com.fairbuy;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fairbuy.core.JsonUtils;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import static org.assertj.core.api.Assertions.assertThat;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
    "fairbuy.env.FAIRBUY_MODE=demo",
    "fairbuy.env.DATABASE_URL=",
    "fairbuy.env.APP_ACCESS_TOKEN=",
    "fairbuy.env.NODE_ENV=test",
    "fairbuy.env.CATALOG_SYNC_ON_START=false",
    "fairbuy.env.BACKOFFICE_ADMINS=[{\"username\":\"TestAdmin\",\"password\":\"e2e-only-password\"}]"
})
@AutoConfigureMockMvc
class AdminApiTest {
  @Autowired MockMvc mvc;

  private String extractCookie(MvcResult result, String name) {
    String header = result.getResponse().getHeader("Set-Cookie");
    if (header == null) return null;
    // Multiple Set-Cookie headers may be joined; take tokens after name= up to ';' or ','
    int start = header.lastIndexOf(name + "=");
    if (start < 0) return null;
    String rest = header.substring(start + name.length() + 1);
    int end = rest.length();
    int semi = rest.indexOf(';');
    if (semi >= 0) end = Math.min(end, semi);
    return rest.substring(0, end).trim();
  }

  private jakarta.servlet.http.Cookie login() throws Exception {
    MvcResult result = mvc.perform(post("/api/admin/login")
            .header("X-Fairbuy-Request", "1")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"username\":\"TestAdmin\",\"password\":\"e2e-only-password\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.username").value("TestAdmin"))
        .andReturn();
    String token = extractCookie(result, "fairbuy_admin");
    assertThat(token).isNotBlank();
    assertThat(result.getResponse().getHeader("Set-Cookie")).contains("SameSite=Strict");
    assertThat(result.getResponse().getContentAsString()).doesNotContain("e2e-only-password");
    return new jakarta.servlet.http.Cookie("fairbuy_admin", token);
  }

  @Test
  void adminEndpointsRequireLogin() throws Exception {
    mvc.perform(get("/api/admin/me")).andExpect(status().isUnauthorized());
    mvc.perform(get("/api/admin/sessions")).andExpect(status().isUnauthorized());
    mvc.perform(get("/api/admin/sources")).andExpect(status().isUnauthorized());
  }

  @Test
  void loginWithWrongPasswordRejected() throws Exception {
    mvc.perform(post("/api/admin/login")
            .header("X-Fairbuy-Request", "1")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"username\":\"TestAdmin\",\"password\":\"wrong\"}"))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void loginRequiresCsrfHeader() throws Exception {
    mvc.perform(post("/api/admin/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"username\":\"TestAdmin\",\"password\":\"e2e-only-password\"}"))
        .andExpect(status().isForbidden());
  }

  @Test
  void adminSessionFlowAndLogout() throws Exception {
    var admin = login();
    mvc.perform(get("/api/admin/me").cookie(admin))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.username").value("TestAdmin"))
        .andExpect(jsonPath("$.retentionDays").value(org.hamcrest.Matchers.nullValue()));
    mvc.perform(post("/api/admin/logout").header("X-Fairbuy-Request", "1").cookie(admin))
        .andExpect(status().isNoContent());
    mvc.perform(get("/api/admin/me").cookie(admin)).andExpect(status().isUnauthorized());
  }

  @Test
  void adminListsSessionsAndDiagnostics() throws Exception {
    var admin = login();
    mvc.perform(get("/api/admin/sessions").cookie(admin))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.pageSize").value(30));
    mvc.perform(get("/api/admin/diagnostics").cookie(admin))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.pageSize").value(50))
        .andExpect(jsonPath("$.retentionDays").value(org.hamcrest.Matchers.nullValue()));
    mvc.perform(get("/api/admin/sources").cookie(admin))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.roles").isArray());
  }

  @Test
  void purgeRequiresExactConfirmation() throws Exception {
    var admin = login();
    String other = java.util.UUID.randomUUID().toString();
    mvc.perform(post("/api/admin/sessions/" + java.util.UUID.randomUUID() + "/purge")
            .header("X-Fairbuy-Request", "1").cookie(admin)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"confirmSessionId\":\"" + other + "\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("CONFIRMATION_REQUIRED"));
  }
}
