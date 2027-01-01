package io.queueforge;

import io.queueforge.security.RateLimitService;
import io.queueforge.service.ApiKeyService;
import io.queueforge.service.EndpointService;
import io.queueforge.service.EventService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.mock.web.MockHttpSession;
import org.testcontainers.containers.PostgreSQLContainer;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "app.worker.enabled=false",
        "app.role=all",
        "app.security.rate-limit.api-per-minute=3",
        "app.security.rate-limit.login-per-minute=3"
})
@AutoConfigureMockMvc
@ActiveProfiles({"test", "dev"})
class WebSecurityAndUiIntegrationTest {

    private static final String TEST_ADMIN_PASSWORD = "correct-horse-test-pw";
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("queueforge_web_test")
            .withUsername("queueforge")
            .withPassword("queueforge_test_pw");
    private static final String TEST_MASTER_KEY;
    private static final String TEST_ADMIN_HASH = new BCryptPasswordEncoder(4).encode(TEST_ADMIN_PASSWORD);

    static {
        POSTGRES.start();
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        TEST_MASTER_KEY = Base64.getEncoder().encodeToString(key);
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("app.security.master-key", () -> TEST_MASTER_KEY);
        registry.add("app.security.admin-password-hash", () -> TEST_ADMIN_HASH);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private RateLimitService rateLimitService;

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private EndpointService endpointService;

    @Autowired
    private EventService eventService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeEach
    void resetState() {
        rateLimitService.clearAll();
        jdbcTemplate.execute("TRUNCATE delivery_attempts, deliveries, events, idempotency_keys, endpoints, api_keys CASCADE");
    }

    @Test
    void publicPagesRenderWithSecurityHeadersAndPortfolioDisclaimer() throws Exception {
        for (String path : List.of("/", "/docs", "/about", "/privacy", "/terms", "/login")) {
            MvcResult res = mockMvc.perform(get(path))
                    .andExpect(status().isOk())
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                    .andExpect(header().string("X-Frame-Options", "DENY"))
                    .andExpect(header().exists("Content-Security-Policy"))
                    .andExpect(header().exists("Referrer-Policy"))
                    .andReturn();
            String csp = res.getResponse().getHeader("Content-Security-Policy");
            assertThat(csp).contains("default-src 'self'").contains("script-src 'self'").doesNotContain("unsafe-inline");
            String html = res.getResponse().getContentAsString();
            assertThat(html).doesNotContain("delivery-pipeline.svg").doesNotContain("brand-tag");
            if (path.equals("/")) {
                assertThat(html)
                        .contains("Webhooks that don't get lost when servers crash.")
                        .contains("How it works")
                        .contains("flow-svg-desktop")
                        .contains("flow-svg-mobile")
                        .contains("Admin Sign In");
            }
            if (path.equals("/about") || path.equals("/privacy") || path.equals("/terms")) {
                assertThat(html).contains("independent student portfolio project");
            }
        }

        // Static assets served cleanly
        mockMvc.perform(get("/css/queueforge.css")).andExpect(status().isOk());
        mockMvc.perform(get("/js/theme-init.js")).andExpect(status().isOk());
        mockMvc.perform(get("/js/queueforge.js")).andExpect(status().isOk());
        mockMvc.perform(get("/favicon.svg")).andExpect(status().isOk());

        // Unknown GET path returns 404 (not login redirect)
        mockMvc.perform(get("/does-not-exist-404"))
                .andExpect(status().isNotFound());
    }

    @Test
    void adminAuthRedirectsUnauthenticatedRejectsBadPasswordAndAcceptsBcryptLogin() throws Exception {
        mockMvc.perform(get("/admin")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("http://localhost/login"));
        mockMvc.perform(get("/admin/endpoints")).andExpect(status().is3xxRedirection());
        mockMvc.perform(get("/admin/api/summary")).andExpect(status().is3xxRedirection());

        // Wrong password rejected
        mockMvc.perform(post("/login").with(csrf())
                        .param("username", "admin")
                        .param("password", "wrong-password"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?error"));

        // Valid BCrypt password authenticates session
        MvcResult loginResult = mockMvc.perform(post("/login").with(csrf())
                        .param("username", "admin")
                        .param("password", TEST_ADMIN_PASSWORD))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin"))
                .andReturn();

        MockHttpSession session = (MockHttpSession) loginResult.getRequest().getSession(false);
        assertThat(session).isNotNull();
        MvcResult dashRes = mockMvc.perform(get("/admin").session(session))
                .andExpect(status().isOk())
                .andReturn();
        String dashHtml = dashRes.getResponse().getContentAsString();
        assertThat(dashHtml)
                .contains("Operations Dashboard")
                .contains("Delivery Status Breakdown")
                .contains("status-bar-svg")
                .contains("Recent Activity")
                .contains("href=\"/admin\" aria-current=\"page\"")
                .doesNotContain("Admin Sign In");

        // Home page also hides Admin Sign In while signed in
        String signedInHome = mockMvc.perform(get("/").session(session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(signedInHome).doesNotContain("Admin Sign In").contains("Open Admin Console");

        // Second consecutive login must also succeed (guards against eraseCredentials() mutating a shared UserDetails)
        mockMvc.perform(post("/login").with(csrf())
                        .param("username", "admin")
                        .param("password", TEST_ADMIN_PASSWORD))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin"));
    }

    @Test
    void csrfRejectsStateChangingFormsWithoutToken() throws Exception {
        mockMvc.perform(post("/login")
                        .param("username", "admin")
                        .param("password", TEST_ADMIN_PASSWORD))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/admin/endpoints").with(user("admin").roles("ADMIN"))
                        .param("api_key_id", UUID.randomUUID().toString())
                        .param("url", "https://example.com/hook"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/admin/dlq/replay-bulk").with(user("admin").roles("ADMIN"))
                        .param("all_eligible", "true"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/admin/receiver/mode").with(user("admin").roles("ADMIN"))
                        .param("mode", "FAIL"))
                .andExpect(status().isForbidden());
    }

    @Test
    void rateLimitingEnforces429OnLoginAndApi() throws Exception {
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(post("/login").with(csrf())
                            .param("username", "admin")
                            .param("password", "wrong"))
                    .andExpect(status().is3xxRedirection());
        }
        mockMvc.perform(post("/login").with(csrf())
                        .param("username", "admin")
                        .param("password", "wrong"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"));

        String rawKey = apiKeyService.createApiKey("rl-key").rawKey();
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/api/v1/endpoints").header("Authorization", "Bearer " + rawKey))
                    .andExpect(status().isOk());
        }
        mockMvc.perform(get("/api/v1/endpoints").header("Authorization", "Bearer " + rawKey))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON));
    }

    @Test
    void adminSeesAcrossAllApiKeysAndEscapesXssPayloads() throws Exception {
        var keyA = apiKeyService.createApiKey("Tenant Alpha");
        var keyB = apiKeyService.createApiKey("Tenant Beta");

        endpointService.create(keyA.id(), new EndpointService.CreateEndpointRequest(
                "http://127.0.0.1:9991/alpha", "<script>alert('xss-ep')</script>", List.of("a.event")));
        endpointService.create(keyB.id(), new EndpointService.CreateEndpointRequest(
                "http://127.0.0.1:9992/beta", "Beta receiver", List.of("b.event")));

        eventService.ingestEvent(keyA.id(), "adm-a-1", "a.event",
                objectMapper.readTree("{\"note\":\"<script>alert('xss-body')</script>\"}"));
        eventService.ingestEvent(keyB.id(), "adm-b-1", "b.event",
                objectMapper.readTree("{\"note\":\"beta-ok\"}"));

        UUID delA = jdbcTemplate.queryForObject("SELECT id FROM deliveries WHERE api_key_id = ?", UUID.class, keyA.id());
        jdbcTemplate.update("UPDATE deliveries SET status = 'DEAD_LETTER', last_error = 'Simulated fail' WHERE id = ?", delA);

        // Admin sees both Tenant Alpha and Tenant Beta on endpoints, deliveries, and DLQ
        MvcResult epPage = mockMvc.perform(get("/admin/endpoints").with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andReturn();
        String epHtml = epPage.getResponse().getContentAsString();
        assertThat(epHtml).contains("Tenant Alpha").contains("Tenant Beta");
        assertThat(epHtml).doesNotContain("<script>alert('xss-ep')</script>");
        assertThat(epHtml).contains("&lt;script&gt;alert(&#39;xss-ep&#39;)&lt;/script&gt;");

        MvcResult delPage = mockMvc.perform(get("/admin/deliveries").with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(delPage.getResponse().getContentAsString()).contains("a.event").contains("b.event");

        MvcResult detailPage = mockMvc.perform(get("/admin/deliveries/" + delA).with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andReturn();
        String detailHtml = detailPage.getResponse().getContentAsString();
        assertThat(detailHtml).doesNotContain("<script>alert('xss-body')</script>");
        assertThat(detailHtml).contains("&lt;script&gt;alert(&#39;xss-body&#39;)&lt;/script&gt;");

        mockMvc.perform(get("/admin/dlq").with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Simulated fail")));

        mockMvc.perform(get("/admin/receiver").with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Demo Receiver Panel")));

        // Unknown delivery ID returns 404 (not JSON / not 500)
        mockMvc.perform(get("/admin/deliveries/" + UUID.randomUUID()).with(user("admin").roles("ADMIN")))
                .andExpect(status().isNotFound());

        // Bulk replay across keys works with CSRF
        mockMvc.perform(post("/admin/dlq/replay-bulk").with(user("admin").roles("ADMIN")).with(csrf())
                        .param("all_eligible", "true"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/admin/dlq"));

        assertThat(jdbcTemplate.queryForObject("SELECT status FROM deliveries WHERE id = ?", String.class, delA))
                .isEqualTo("PENDING");
    }
}
