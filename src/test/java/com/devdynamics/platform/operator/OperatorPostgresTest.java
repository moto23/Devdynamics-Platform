package com.devdynamics.platform.operator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.devdynamics.platform.sync.GitHubRepositoryVerifier;
import com.fasterxml.jackson.databind.ObjectMapper;

@AutoConfigureMockMvc
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"devdynamics.admin-key=test-only-key", "devdynamics.sync.enabled=false"})
@EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_TEST_JDBC_URL",
        matches = "jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost)(?::[0-9]+)?/[a-zA-Z0-9_]+")
class OperatorPostgresTest {
    private static final String SCHEMA = "devdynamics_operator_" + UUID.randomUUID().toString().replace("-", "");

    @MockitoBean GitHubRepositoryVerifier verifier;

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("DEVDYNAMICS_TEST_JDBC_URL") + "?currentSchema=" + SCHEMA);
        registry.add("spring.datasource.username", () -> System.getenv("DEVDYNAMICS_TEST_DB_USER"));
        registry.add("spring.datasource.password", () -> System.getenv("DEVDYNAMICS_TEST_DB_PASSWORD"));
        registry.add("spring.flyway.schemas", () -> SCHEMA);
        registry.add("spring.web.resources.static-locations", () -> Path.of("frontend/dist/devdynamics/browser")
                .toAbsolutePath().toUri().toString());
        String hash = new BCryptPasswordEncoder().encode("disposable-operator-test");
        registry.add("DEVDYNAMICS_OPERATOR_PASSWORD_HASH", () -> hash);
    }

    @AfterAll
    static void dropSchema(@Autowired JdbcClient jdbc) {
        jdbc.sql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE").update();
    }

    @Test
    void operatorSignInAndPublicationApprovalPersistRedactedAudit(@Autowired MockMvc mvc,
                                                                   @Autowired ObjectMapper json,
                                                                   @Autowired JdbcClient jdbc) throws Exception {
        long auditStart = jdbc.sql("SELECT coalesce(max(id), 0) FROM operator_audit_events").query(Long.class).single();
        var initial = mvc.perform(get("/operator/session")).andExpect(status().isOk()).andReturn();
        var session = (MockHttpSession) initial.getRequest().getSession(false);
        var token = json.readTree(initial.getResponse().getContentAsString());
        var originalId = session.getId();
        mvc.perform(get("/operator/api/operations")).andExpect(status().isUnauthorized());
        var signed = mvc.perform(post("/operator/login").session(session)
                .header(token.path("csrfHeader").asText(), token.path("csrfToken").asText())
                .param("username", "operator").param("password", "disposable-operator-test"))
                .andExpect(status().isNoContent()).andReturn();
        session = (MockHttpSession) signed.getRequest().getSession(false);
        token = json.readTree(mvc.perform(get("/operator/session").session(session)).andReturn()
                .getResponse().getContentAsString());
        assertNotEquals(originalId, session.getId());
        assertEquals(1200, token.path("idleSeconds").asInt());
        assertTrue(java.time.Instant.parse(token.path("absoluteExpiresAt").asText()).isAfter(java.time.Instant.now()));
        mvc.perform(get("/operator/api/operations").session(session)).andExpect(status().isOk());
        String header = token.path("csrfHeader").asText();
        String value = token.path("csrfToken").asText();
        when(verifier.verify("owner/pilot")).thenReturn(new GitHubRepositoryVerifier.VerifiedRepository("30", "trunk", false));
        var registered = mvc.perform(post("/operator/api/repositories").session(session).header(header, value)
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"fullName":"owner/pilot"}
                        """)).andExpect(status().isCreated()).andReturn();
        long id = json.readTree(registered.getResponse().getContentAsString()).get("id").asLong();
        String publication = "/operator/api/repositories/" + id + "/sync/publication";
        mvc.perform(put(publication).session(session).contentType(MediaType.APPLICATION_JSON)
                .content("{\"approved\":true}")).andExpect(status().isForbidden());
        mvc.perform(put(publication).session(session).header(header, value).contentType(MediaType.APPLICATION_JSON)
                .content("{\"approved\":true}")).andExpect(status().isNoContent());
        assertEquals(true, jdbc.sql("SELECT publication_approved FROM tracked_repositories WHERE id = :id")
                .param("id", id).query(Boolean.class).single());
        assertEquals(0, jdbc.sql("SELECT count(*) FROM public_github_repositories").query(Integer.class).single());
        mvc.perform(put(publication).session(session).header(header, value).contentType(MediaType.APPLICATION_JSON)
                .content("{\"approved\":false}")).andExpect(status().isNoContent());
        String repo = "/operator/api/repositories/" + id;
        String policy = """
                {"lookbackDays":7,"requestBudget":5,"pageBudget":2,"recordBudget":100,"executionSeconds":60}
                """;
        mvc.perform(put(repo + "/sync/policy").session(session).header(header, value)
                .contentType(MediaType.APPLICATION_JSON).content(policy.replace("Budget\":5", "Budget\":2")))
                .andExpect(status().isBadRequest());
        mvc.perform(put(repo + "/sync/policy").session(session).header(header, value)
                .contentType(MediaType.APPLICATION_JSON).content(policy)).andExpect(status().isOk());
        mvc.perform(post(repo + "/sync/backfill").session(session).header(header, value)).andExpect(status().isAccepted());
        mvc.perform(post(repo + "/sync/pause").session(session).header(header, value)).andExpect(status().isOk());
        mvc.perform(post(repo + "/sync/resume").session(session).header(header, value)).andExpect(status().isOk());
        mvc.perform(delete(repo).session(session).header(header, value).header("X-Confirm-Repository", "owner/pilot"))
                .andExpect(status().isConflict());
        mvc.perform(patch(repo + "/activation").session(session).header(header, value)
                .contentType(MediaType.APPLICATION_JSON).content("{\"active\":false}")).andExpect(status().isOk());
        mvc.perform(delete(repo).session(session).header(header, value)).andExpect(status().isConflict());
        mvc.perform(delete(repo).session(session).header(header, value).header("X-Confirm-Repository", "owner/pilot"))
                .andExpect(status().isNoContent());
        mvc.perform(post("/operator/logout").session(session).header(header, value)).andExpect(status().isNoContent());
        assertEquals(List.of("OPERATOR:SIGN_IN:SUCCEEDED", "OPERATOR:REGISTER:SUCCEEDED", "OPERATOR:PUBLICATION_APPROVAL:SUCCEEDED",
                "OPERATOR:PUBLICATION_REVOCATION:SUCCEEDED", "OPERATOR:BACKFILL_SETTINGS:SUCCEEDED",
                "OPERATOR:BACKFILL:SUCCEEDED", "OPERATOR:PAUSE:SUCCEEDED", "OPERATOR:RESUME:SUCCEEDED",
                "OPERATOR:ACTIVATE:SUCCEEDED", "OPERATOR:REMOVE:SUCCEEDED", "OPERATOR:SIGN_OUT:SUCCEEDED"),
                jdbc.sql("SELECT actor || ':' || action || ':' || outcome FROM operator_audit_events WHERE id > :start ORDER BY id").param("start", auditStart)
                        .query(String.class).list());
    }
    @Test
    @EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_RELEASE_BROWSER", matches = "true")
    void combinedBrowserUsesTheSpringSessionAndDisposableDatabase(@LocalServerPort int port,
                                                                   @Autowired JdbcClient jdbc) throws Exception {
        when(verifier.verify("fixture/release")).thenReturn(new GitHubRepositoryVerifier.VerifiedRepository("31", "trunk", false));
        var browser = new ProcessBuilder("node", System.getenv("REHEARSAL_TLS") == null
                ? "frontend/verify-spring-operator.mjs" : "frontend/verify-prerelease.mjs", Integer.toString(port))
                .inheritIO().start();
        try {
            assertTrue(browser.waitFor(2, TimeUnit.MINUTES), "Operator browser timed out");
            assertEquals(0, browser.exitValue());
        } finally {
            browser.destroyForcibly();
        }
        assertEquals(0, jdbc.sql("SELECT count(*) FROM tracked_repositories WHERE full_name = 'fixture/release'")
                .query(Integer.class).single());
    }

}
