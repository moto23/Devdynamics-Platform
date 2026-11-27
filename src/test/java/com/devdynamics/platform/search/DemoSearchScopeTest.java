package com.devdynamics.platform.search;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class DemoSearchScopeTest {
    @Test
    void ignoresAttemptsToDisableDemoScopeOnThePublicRoute() throws Exception {
        var search = mock(ActivitySearch.class);
        var mvc = MockMvcBuilders.standaloneSetup(new SearchController(search)).build();
        mvc.perform(get("/api/demo/search").param("demo", "false")).andExpect(status().isOk());
        verify(search).search(null, null, null, "", true, 0, 25);
    }
}
