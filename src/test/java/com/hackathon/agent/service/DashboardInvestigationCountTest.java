package com.hackathon.agent.service;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The summary counts agent investigations completed within the window, filtered like the other metrics; the existing
 * fields are unchanged. Investigations are counted from the table, so the agent need not be enabled.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DashboardInvestigationCountTest {

    static final Instant START = Instant.parse("2026-11-20T00:00:00Z");

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        cleanUp();
        investigation("ci", "COMPLETED", START.plusSeconds(3600));
        investigation("ci", "COMPLETED", START.plusSeconds(7200));
        investigation("staging", "COMPLETED", START.plusSeconds(3600));
        investigation("ci", "FAILED", START.plusSeconds(3600));
        investigation("ci", "COMPLETED", START.minusSeconds(3600));
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from agent_investigation");
    }

    @Test
    void completedInvestigationsOfTheWindowAreCountedPerNamespace() throws Exception {
        String from = START.toString();
        String to = START.plusSeconds(86_400).toString();
        mvc.perform(get("/api/v1/dashboard/summary").param("from", from).param("to", to))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.aiInvestigationsCompleted").value(3))
                .andExpect(jsonPath("$.totalExecutions").value(0))
                .andExpect(jsonPath("$.failedTaskRunsByResolution.OPEN").value(0));
        mvc.perform(get("/api/v1/dashboard/summary").param("from", from).param("to", to).param("namespace", "ci"))
                .andExpect(jsonPath("$.aiInvestigationsCompleted").value(2));
    }

    private void investigation(String namespace, String status, Instant completedAt) {
        Timestamp at = Timestamp.from(completedAt);
        jdbc.update("""
                insert into agent_investigation (target_type, target_name, namespace, status, created_at, updated_at, started_at, completed_at)
                values ('TASK_RUN', 'build-x-deploy', ?, ?, ?, ?, ?, ?)
                """, namespace, status, at, at, at, at);
    }
}
