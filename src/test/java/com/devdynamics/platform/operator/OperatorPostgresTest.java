package com.devdynamics.platform.operator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.ObjectMapper;

@AutoConfigureMockMvc
@SpringBootTest(properties = {"devdynamics.admin-key=test-only-key", "devdynamics.sync.enabled=false"})
@EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_TEST_JDBC_URL",
        matches = "jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost)(?::[0-9]+)?/[a-zA-Z0-9_]+")
class OperatorPostgresTest {
    private static final String SCHEMA = "devdynamics_operator_" + UUID.randomUUID().toString().replace("-", "");

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("DEVDYNAMICS_TEST_JDBC_URL") + "?currentSchema=" + SCHEMA);
        registry.add("spring.datasource.username", () -> System.getenv("DEVDYNAMICS_TEST_DB_USER"));
        registry.add("spring.datasource.password", () -> System.getenv("DEVDYNAMICS_TEST_DB_PASSWORD"));
        registry.add("spring.flyway.schemas", () -> SCHEMA);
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
        long id = jdbc.sql("""
                INSERT INTO tracked_repositories (full_name, external_id) VALUES ('owner/pilot', '30') RETURNING id
                """).query(Long.class).single();
        String publication = "/operator/api/repositories/" + id + "/sync/publication";
        var initial = mvc.perform(get("/operator/session")).andExpect(status().isOk()).andReturn();
        var session = (MockHttpSession) initial.getRequest().getSession(false);
        var token = json.readTree(initial.getResponse().getContentAsString());
        var signed = mvc.perform(post("/operator/login").session(session)
                .header(token.path("csrfHeader").asText(), token.path("csrfToken").asText())
                .param("username", "operator").param("password", "disposable-operator-test"))
                .andExpect(status().isNoContent()).andReturn();
        session = (MockHttpSession) signed.getRequest().getSession(false);
        token = json.readTree(mvc.perform(get("/operator/session").session(session)).andReturn()
                .getResponse().getContentAsString());
        String header = token.path("csrfHeader").asText();
        String value = token.path("csrfToken").asText();
        mvc.perform(put(publication).session(session).contentType(MediaType.APPLICATION_JSON)
                .content("{\"approved\":true}")).andExpect(status().isForbidden());
        mvc.perform(put(publication).session(session).header(header, value).contentType(MediaType.APPLICATION_JSON)
                .content("{\"approved\":true}")).andExpect(status().isNoContent());
        assertEquals(true, jdbc.sql("SELECT publication_approved FROM tracked_repositories WHERE id = :id")
                .param("id", id).query(Boolean.class).single());
        assertEquals(0, jdbc.sql("SELECT count(*) FROM public_github_repositories").query(Integer.class).single());
        mvc.perform(put(publication).session(session).header(header, value).contentType(MediaType.APPLICATION_JSON)
                .content("{\"approved\":false}")).andExpect(status().isNoContent());
        mvc.perform(post("/operator/logout").session(session).header(header, value)).andExpect(status().isNoContent());
        assertEquals(List.of("OPERATOR:SIGN_IN:SUCCEEDED", "OPERATOR:PUBLICATION_APPROVAL:SUCCEEDED",
                "OPERATOR:PUBLICATION_REVOCATION:SUCCEEDED", "OPERATOR:SIGN_OUT:SUCCEEDED"),
                jdbc.sql("SELECT actor || ':' || action || ':' || outcome FROM operator_audit_events ORDER BY id")
                        .query(String.class).list());
    }
}
