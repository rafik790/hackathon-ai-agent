package com.hackathon.agent.ai.investigate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.hackathon.agent.ai.investigate.service.AgentInvestigationRunner;
import com.hackathon.agent.ai.investigate.service.AgentInvestigationService;
import com.hackathon.agent.ai.investigate.service.AgentInvestigationWorker;
import com.hackathon.agent.kubernetes.AgentKubernetesReader;
import com.hackathon.agent.tool.ToolGuard;
import com.hackathon.agent.tool.kubernetes.ClusterTools;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * By default the feature does not exist, even with AI analysis enabled, and its API says so.
 */
@SpringBootTest(properties = {"ai.enabled=true", "ai.provider=mock", "ai.analysis.initial-delay-ms=86400000"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AgentInvestigationDisabledTest {

    @Autowired
    ApplicationContext context;

    @Autowired
    MockMvc mvc;

    @Test
    void nothingOfTheAgentExists() {
        assertThat(context.getBeansOfType(AgentInvestigationService.class)).isEmpty();
        assertThat(context.getBeansOfType(AgentInvestigationWorker.class)).isEmpty();
        assertThat(context.getBeansOfType(AgentInvestigationRunner.class)).isEmpty();
        assertThat(context.getBeansOfType(ToolGuard.class)).isEmpty();
        assertThat(context.getBeansOfType(ToolCallbackProvider.class)).isEmpty();
        assertThat(context.getBeansOfType(ClusterTools.class)).isEmpty();
        assertThat(context.getBeansOfType(AgentKubernetesReader.class)).isEmpty();
    }

    @Test
    void apiExplainsThatTheFeatureIsDisabled() throws Exception {
        String message = "Agent investigation is disabled; set AGENT_INVESTIGATION_ENABLED=true to use it";
        mvc.perform(post("/api/v1/agent-investigations").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taskRunName\": \"x\", \"namespace\": \"ci\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value(message));
        mvc.perform(get("/api/v1/agent-investigations")).andExpect(status().isConflict()).andExpect(jsonPath("$.message").value(message));
        mvc.perform(get("/api/v1/agent-investigations/1")).andExpect(status().isConflict());
    }

    @Test
    void existingAnalysisApiIsUnaffected() throws Exception {
        mvc.perform(get("/api/v1/failure-analyses")).andExpect(status().isOk());
    }
}
