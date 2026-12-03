package com.sftmaster;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sftmaster.config.WorkspaceFilter;
import com.sftmaster.controller.DatasetController;
import com.sftmaster.service.PlatformService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WorkspaceApiTest {
    @Test void authenticatedIdentityOverridesTheUserHeader() throws Exception {
        var service = mock(PlatformService.class);
        var filter = new WorkspaceFilter(new ObjectMapper(), "{\"2\":\"test-secret\"}");
        var mvc = MockMvcBuilders.standaloneSetup(new DatasetController(service)).addFilters(filter).build();
        mvc.perform(get("/api/datasets").header("X-User-Id", "1")).andExpect(status().isUnauthorized());
        String auth = "Basic " + java.util.Base64.getEncoder().encodeToString("2:test-secret".getBytes());
        mvc.perform(get("/api/datasets").header("Authorization", auth).header("X-User-Id", "1"))
            .andExpect(status().isOk());
        verify(service).requireUser(2L);
        verify(service,never()).requireUser(1L);
    }
}
