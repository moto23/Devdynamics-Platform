package com.devdynamics.platform.registry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import javax.sql.DataSource;

import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import com.devdynamics.platform.search.SearchRevision;
import com.devdynamics.platform.operator.OperatorAudit;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "devdynamics.admin-key=test-only-key",
        "devdynamics.metrics-key=test-only-metrics-key",
        "devdynamics.search.enabled=false",
        "devdynamics.sync.enabled=false",
        "DEVDYNAMICS_PUBLIC_ORIGINS=https://viewer.example.test",
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration",
        "management.health.db.enabled=false"
})
@AutoConfigureMockMvc
@AutoConfigureObservability
class RepositoryApiTest {
    private static final String PATH = RepositoryController.PATH;
    private static final String HEADER = "X-Admin-Key";
    private static final String KEY = "test-only-key";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

    @LocalServerPort
    private int port;

    @MockitoBean
    private TrackedRepositoryStore store;

    @MockitoBean
    private JdbcClient jdbc;

    @MockitoBean
    private DataSource dataSource;

    @MockitoBean
    private SearchRevision searchRevision;

    @MockitoBean
    private OperatorAudit operatorAudit;

    @Test
    void publicSnapshotCorsIsReadOnlyAndNeverCoversOperatorRoutes() throws Exception {
        String origin = "https://viewer.example.test";
        mvc.perform(options("/api/public/snapshot").header("Origin", origin)
                .header("Access-Control-Request-Method", "GET")).andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", origin))
                .andExpect(header().doesNotExist("Access-Control-Allow-Credentials"));
        mvc.perform(options("/api/public/snapshot").header("Origin", origin)
                .header("Access-Control-Request-Method", "POST")).andExpect(status().isForbidden());
        mvc.perform(options("/api/public/snapshot").header("Origin", "https://unapproved.example.test")
                .header("Access-Control-Request-Method", "GET")).andExpect(status().isForbidden());
        mvc.perform(options("/operator/session").header("Origin", origin)
                .header("Access-Control-Request-Method", "GET"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
    }

    @DynamicPropertySource
    static void testOperator(DynamicPropertyRegistry properties) {
        String hash = new BCryptPasswordEncoder().encode("test-only-password");
        properties.add("DEVDYNAMICS_OPERATOR_PASSWORD_HASH", () -> hash);
    }

    @Test
    void operatorRotatesSessionAndRequiresCsrfForSignInAndSignOut() throws Exception {
        var anonymous = mvc.perform(get("/operator/session")).andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(false)).andReturn();
        var session = (MockHttpSession) anonymous.getRequest().getSession(false);
        String anonymousId = session.getId();
        JsonNode token = json.readTree(anonymous.getResponse().getContentAsString());
        mvc.perform(post("/operator/login").session(session).param("username", "operator")
                .param("password", "test-only-password")).andExpect(status().isForbidden());
        mvc.perform(post("/operator/login").session(session).header("X-CSRF-TOKEN", token.path("csrfToken").asText())
                .param("username", "operator").param("password", "wrong")).andExpect(status().isUnauthorized());
        var signed = signIn(session, token);
        assertNotEquals(anonymousId, signed.getId());
        assertEquals(1200, signed.getMaxInactiveInterval());

        var authenticated = mvc.perform(get("/operator/session").session(signed)).andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(true)).andReturn();
        JsonNode authenticatedToken = json.readTree(authenticated.getResponse().getContentAsString());
        assertNotEquals(token.path("csrfToken").asText(), authenticatedToken.path("csrfToken").asText());
        mvc.perform(get(PATH).session(signed)).andExpect(status().isUnauthorized());
        mvc.perform(post("/operator/logout").session(signed)).andExpect(status().isForbidden());
        mvc.perform(post("/operator/logout").session(signed)
                .header("X-CSRF-TOKEN", authenticatedToken.path("csrfToken").asText())).andExpect(status().isNoContent());
        assertTrue(signed.isInvalid());
    }

    @Test
    void operatorExpiresAndRejectsApiKeysAndUnconfirmedMutations() throws Exception {
        String path = "/operator/api/repositories";
        mvc.perform(get(path).header(HEADER, KEY)).andExpect(status().isUnauthorized());
        var anonymous = mvc.perform(get("/operator/session")).andReturn();
        var session = signIn((MockHttpSession) anonymous.getRequest().getSession(false),
                json.readTree(anonymous.getResponse().getContentAsString()));
        mvc.perform(post(path).session(session).contentType(MediaType.APPLICATION_JSON)
                .content("{\"fullName\":\"owner/project\"}")).andExpect(status().isForbidden());
        var token = json.readTree(mvc.perform(get("/operator/session").session(session))
                .andReturn().getResponse().getContentAsString()).path("csrfToken").asText();
        when(store.findLocked(1L)).thenReturn(Optional.of(new TrackedRepository("owner/project")));
        mvc.perform(delete(path + "/1").session(session).header("X-CSRF-TOKEN", token)
                .header("X-Confirm-Repository", "owner/project")).andExpect(status().isConflict());
        mvc.perform(put(path + "/1").session(session).header("X-CSRF-TOKEN", token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"pinned\":false,\"syncIntervalMinutes\":4}"))
                .andExpect(status().isBadRequest());
        session.setAttribute("com.devdynamics.platform.operator.OperatorSecurity.loginTime", Instant.now().minusSeconds(30_000));
        mvc.perform(get(path).session(session)).andExpect(status().isUnauthorized());
        assertTrue(session.isInvalid());
    }

    @Test
    void servletIssuesOnlyAPathScopedSecureOperatorCookie() {
        var reply = RestClient.create("http://127.0.0.1:" + port).get().uri("/operator/session").retrieve().toBodilessEntity();
        String cookie = reply.getHeaders().getFirst("Set-Cookie");
        assertTrue(cookie != null && cookie.startsWith("DD_OPERATOR=") && cookie.contains("Path=/operator")
                && cookie.contains("HttpOnly") && cookie.contains("Secure") && cookie.contains("SameSite=Strict"));
    }

    private MockHttpSession signIn(MockHttpSession session, JsonNode token) throws Exception {
        return (MockHttpSession) mvc.perform(post("/operator/login").session(session)
                .header(token.path("csrfHeader").asText(), token.path("csrfToken").asText())
                .param("username", "operator").param("password", "test-only-password"))
                .andExpect(status().isNoContent()).andReturn().getRequest().getSession(false);
    }

    @Test
    void healthIsPublicAndRegistryRequiresTheAdminKey() throws Exception {
        JsonNode health = RestClient.create("http://127.0.0.1:" + port)
                .get().uri("/actuator/health").retrieve().body(JsonNode.class);
        assertEquals("UP", health.path("status").asText());
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/analytics/summary")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/search")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/search").header("X-Metrics-Key", "test-only-metrics-key"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/demo")).andExpect(status().isUnauthorized());
        mvc.perform(delete(PATH + "/1").header(HEADER, "wrong"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(store);
    }

    @Test
    void publicSpaRoutesForwardWithoutOpeningProtectedEndpoints() throws Exception {
        mvc.perform(get("/")).andExpect(forwardedUrl("/index.html"));
        mvc.perform(get("/repositories/1")).andExpect(forwardedUrl("/index.html"));
        mvc.perform(get("/repositories/owner~project")).andExpect(forwardedUrl("/index.html"));
        mvc.perform(get("/search").param("q", "fixture")).andExpect(forwardedUrl("/index.html"));
        mvc.perform(get("/workspace.json")).andExpect(status().isOk()).andExpect(jsonPath("$.operator").value(false));
        mvc.perform(get("/api/v1/repositories/1")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/repositories/1/sync")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/search/reindex")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/demo/search")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/demo/search")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/demo/analytics/summary")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/demo").header(HEADER, KEY)).andExpect(status().isUnauthorized());
    }

    @Test
    void publicationAndBackfillMutationsRequireAdminAndPublicQueriesAreBounded() throws Exception {
        String sync = PATH + "/1/sync";
        for (String endpoint : List.of("/backfill", "/pause", "/resume")) {
            mvc.perform(post(sync + endpoint)).andExpect(status().isUnauthorized());
        }
        mvc.perform(put(sync + "/publication").header("X-Metrics-Key", "test-only-metrics-key")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"approved\":true}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(put(sync + "/policy").header(HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"requestBudget\":101}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/public/analytics/contributors")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/public/search").param("repository", "owner/project").param("q", "private text"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/public/analytics/summary").param("startDate", "2024-01-01T00:00:00Z")
                        .param("endDate", "2026-01-01T00:00:00Z")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/public/analytics/commit-history").param("offset", "10001")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/public/analytics/pr-history")).andExpect(status().isUnauthorized());
        verifyNoInteractions(jdbc);
    }

    @Test
    void servesRealPrometheusExpositionWithProtectedMetricsAccess() {
        var client = RestClient.create("http://127.0.0.1:" + port);
        client.get().uri("/actuator/health").retrieve().toBodilessEntity();
        assertThrows(HttpClientErrorException.Unauthorized.class,
                () -> client.get().uri("/actuator/prometheus").retrieve().toBodilessEntity());
        assertThrows(HttpClientErrorException.Unauthorized.class,
                () -> client.get().uri("/actuator/metrics").retrieve().toBodilessEntity());
        var scrape = client.get().uri("/actuator/prometheus").header("X-Metrics-Key", "test-only-metrics-key")
                .accept(MediaType.parseMediaType("text/plain;version=0.0.4")).retrieve().toEntity(String.class);

        assertTrue(scrape.getHeaders().getContentType().isCompatibleWith(MediaType.TEXT_PLAIN));
        for (String metric : List.of("http_server_requests_seconds_bucket",
                "http_server_requests_seconds_count", "jvm_memory_used_bytes", "process_cpu_usage",
                "devdynamics_sync_runs_total", "devdynamics_sync_records_total",
                "devdynamics_sync_duration_seconds_count")) {
            assertTrue(scrape.getBody().contains(metric), metric);
        }
        assertTrue(scrape.getBody().contains("status=\"401\""));
        var metric = client.get().uri("/actuator/metrics/jvm.memory.used").header(HEADER, KEY)
                .retrieve().body(JsonNode.class);
        assertEquals("jvm.memory.used", metric.path("name").asText());
    }

    @Test
    void rejectsInvalidAnalyticsFiltersAndCursorsWithoutQueryingPostgres() throws Exception {
        String analytics = "/api/v1/analytics";
        mvc.perform(get(analytics + "/activity").header(HEADER, KEY).param("after", "@not-base64"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(analytics + "/activity").header(HEADER, KEY).param("first", "101"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(analytics + "/summary").header(HEADER, KEY)
                        .param("startDate", "2026-01-02T00:00:00Z").param("endDate", "2026-01-01T00:00:00Z"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(jdbc);
    }

    @Test
    void createsAndReturnsTheCanonicalRepository() throws Exception {
        when(store.saveAndFlush(any(TrackedRepository.class))).thenAnswer(invocation -> {
            TrackedRepository repository = invocation.getArgument(0);
            ReflectionTestUtils.setField(repository, "id", 1L);
            return repository;
        });

        mvc.perform(post(PATH).header(HEADER, KEY).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fullName":"Example/Project"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", PATH + "/1"))
                .andExpect(jsonPath("$.fullName").value("example/project"))
                .andExpect(jsonPath("$.active").value(true));
    }

    @Test
    void validatesNamesAndPageBoundsBeforeAccessingTheStore() throws Exception {
        mvc.perform(post(PATH).header(HEADER, KEY).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fullName":"owner/.."}
                                """))
                .andExpect(status().isBadRequest());
        mvc.perform(get(PATH).header(HEADER, KEY).param("size", "101"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(store);
    }

    @Test
    void mapsTheDatabaseUniquenessConstraintToConflict() throws Exception {
        var violation = new ConstraintViolationException("duplicate", new SQLException("duplicate", "23505"),
                "uq_repository_provider_full_name");
        when(store.saveAndFlush(any(TrackedRepository.class)))
                .thenThrow(new DataIntegrityViolationException("duplicate", violation));

        mvc.perform(post(PATH).header(HEADER, KEY).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fullName":"Example/Project"}
                                """))
                .andExpect(status().isConflict());
    }

    @Test
    void listsGetsEditsDisablesEnablesAndRemovesRepositories() throws Exception {
        var repository = new TrackedRepository("example/project");
        ReflectionTestUtils.setField(repository, "id", 1L);
        var page = PageRequest.of(0, 2, Sort.by("id"));
        when(store.findByActiveTrue(page)).thenReturn(new PageImpl<>(List.of(repository), page, 1));
        when(store.findById(1L)).thenReturn(Optional.of(repository));

        mvc.perform(get(PATH).header(HEADER, KEY).param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(1))
                .andExpect(jsonPath("$.totalCount").value(1))
                .andExpect(jsonPath("$.hasNext").value(false));
        mvc.perform(get(PATH + "/1").header(HEADER, KEY))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(1));
        mvc.perform(put(PATH + "/1").header(HEADER, KEY).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"nickname":"Example","pinned":true,"syncIntervalMinutes":60}
                                """))
                .andExpect(status().isOk()).andExpect(jsonPath("$.nickname").value("Example"))
                .andExpect(jsonPath("$.syncIntervalMinutes").value(60));
        mvc.perform(patch(PATH + "/1/activation").header(HEADER, KEY).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"active":false}
                                """))
                .andExpect(status().isOk()).andExpect(jsonPath("$.active").value(false));

        when(store.findAll(page)).thenReturn(new PageImpl<>(List.of(repository), page, 1));
        mvc.perform(get(PATH).header(HEADER, KEY).param("includeInactive", "true").param("size", "2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].active").value(false));
        verify(store).findAll(page);

        mvc.perform(patch(PATH + "/1/activation").header(HEADER, KEY).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"active":true}
                                """))
                .andExpect(status().isOk()).andExpect(jsonPath("$.active").value(true));
        mvc.perform(delete(PATH + "/1").header(HEADER, KEY)).andExpect(status().isNoContent());
        verify(store).delete(repository);
        mvc.perform(get(PATH + "/2").header(HEADER, KEY)).andExpect(status().isNotFound());
    }
}
