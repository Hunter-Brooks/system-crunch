package com.lwe.backend;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class HealthAndOriginTest {

    @Autowired
    private MockMvc mvc;

    @Test
    void healthReportsUpWithoutDetails() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components").doesNotExist());
    }

    @Test
    void allowListedOriginIsAccepted() throws Exception {
        mvc.perform(get("/actuator/health").header("Origin", "http://localhost:5173"))
                .andExpect(status().isOk());
    }

    @Test
    void unknownOriginIsRejected() throws Exception {
        mvc.perform(get("/actuator/health").header("Origin", "https://evil.example"))
                .andExpect(status().isForbidden());
    }

    @Test
    void nullOriginIsRejected() throws Exception {
        mvc.perform(get("/actuator/health").header("Origin", "null"))
                .andExpect(status().isForbidden());
    }

    @Test
    void requestWithoutOriginIsAccepted() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }
}
