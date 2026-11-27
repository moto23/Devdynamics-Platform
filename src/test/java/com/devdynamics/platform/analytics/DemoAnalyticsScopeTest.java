package com.devdynamics.platform.analytics;

import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class DemoAnalyticsScopeTest {
    @Test
    void ignoresAttemptsToDisableDemoScopeOnThePublicRoute() throws Exception {
        var analytics = mock(AnalyticsQueries.class);
        var mvc = MockMvcBuilders.standaloneSetup(new AnalyticsController(analytics)).build();
        mvc.perform(get("/api/demo/analytics/summary").param("demo", "false")).andExpect(status().isOk());
        verify(analytics).summary(argThat(filters -> Boolean.TRUE.equals(filters.demo())));
    }
}
