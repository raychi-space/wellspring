package space.raychi.wellspring;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:innerquality;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "raychi.admin.username=iq-admin", "raychi.analytics.enabled=true",
        "raychi.analytics.token=private-test-token-not-for-browser",
        "raychi.analytics.url=http://127.0.0.1:1",
        "raychi.analytics.origin=http://127.0.0.1:3000"
})
@AutoConfigureMockMvc
class InnerQualityWebTest {
    @org.springframework.test.context.DynamicPropertySource
    static void props(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("raychi.admin.password-hash",
                () -> new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder().encode("iq-password"));
    }
    @Autowired MockMvc mvc;

    @Test
    void ws02_publicAnalyticsDoesNotCreateSessionForInvalidOriginOrBot() throws Exception {
        String payload = "{\"id\":\"00000000-0000-0000-0000-000000000001\",\"path\":\"/\",\"occurredAt\":\"2026-12-24T12:00:00Z\"}";

        MvcResult badOrigin = mvc.perform(post("/api/v1/public/analytics/events")
                        .with(csrf())
                        .header("Origin", "https://evil.example")
                        .header("User-Agent", "Mozilla/5.0")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isForbidden())
                .andReturn();
        var s1 = badOrigin.getRequest().getSession(false);
        assertTrue(s1 == null || s1.getAttribute("analytics.budget") == null,
                "Invalid origin request must not allocate analytics budget in HttpSession");

        MvcResult bot = mvc.perform(post("/api/v1/public/analytics/events")
                        .with(csrf())
                        .header("Origin", "http://127.0.0.1:3000")
                        .header("User-Agent", "Googlebot/2.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isNoContent())
                .andReturn();
        var s2 = bot.getRequest().getSession(false);
        assertTrue(s2 == null || s2.getAttribute("analytics.budget") == null,
                "Bot request must not allocate analytics budget in HttpSession");
    }

    @Test
    void ws03_allAdminEndpointsRequireAdminRoleWithUniformErrorCode() throws Exception {
        for (String path : new String[]{
                "/api/v1/admin/analytics/status",
                "/api/v1/admin/analytics/report?from=2026-10-01&to=2026-10-09",
                "/api/v1/admin/analytics/settings",
                "/api/v1/admin/contents",
                "/api/v1/admin/trash",
                "/api/v1/admin/ai/assistants"
        }) {
            mvc.perform(get(path).with(user("reader").roles("USER")))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        }
    }
}
