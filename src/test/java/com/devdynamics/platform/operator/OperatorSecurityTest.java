package com.devdynamics.platform.operator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class OperatorSecurityTest {
    @Test
    void throttleUsesABoundedWindowAcrossCallerIdentities() {
        var throttle = new OperatorSecurity.LoginWindow();
        Instant now = Instant.parse("2026-11-23T00:00:00Z");
        for (int attempt = 1; attempt <= 7; attempt++) assertEquals(attempt, throttle.reserve(now));
        assertEquals(7, throttle.reserve(now.plusSeconds(10)));
        assertEquals(1, throttle.reserve(now.plusSeconds(60)));
    }

    @Test
    void publicationAuditPersistsOnlyFixedLabelsAndRepositoryId() {
        var jdbc = mock(JdbcClient.class);
        var statement = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
        when(jdbc.sql(contains("INSERT INTO operator_audit_events"))).thenReturn(statement);
        new OperatorAudit(jdbc).publication(true, 23, false);
        verify(statement).param("actor", "OPERATOR");
        verify(statement).param("action", "PUBLICATION_REVOCATION");
        verify(statement).param("outcome", "SUCCEEDED");
        verify(statement).param("repository", 23L, java.sql.Types.BIGINT);
        verify(statement).update();
        verifyNoMoreInteractions(statement);
    }
}
