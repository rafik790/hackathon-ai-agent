package com.hackathon.agent.ai.reliability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.hackathon.agent.kubernetes.AgentKubernetesReader;
import com.hackathon.agent.tool.ToolGuard;
import com.hackathon.agent.tool.kubernetes.ClusterTools;
import org.springframework.ai.tool.ToolCallbackProvider;
import com.hackathon.agent.ai.reliability.service.ReliabilityAgentRunner;
import com.hackathon.agent.ai.reliability.service.ReliabilityAgentService;
import com.hackathon.agent.ai.reliability.service.ReliabilityAgentWorker;
import com.hackathon.agent.ai.reliability.tool.ReliabilityDataTools;
import com.hackathon.agent.ai.reliability.tool.ReliabilityTools;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * By default the feature does not exist, even with AI analysis enabled; its API says so and existing APIs keep
 * working.
 */
@SpringBootTest(properties = {"ai.enabled=true", "ai.provider=mock", "ai.analysis.initial-delay-ms=86400000"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ReliabilityAgentDisabledTest {

    static final String MESSAGE = "The interactive reliability agent is disabled; set INTERACTIVE_RELIABILITY_AGENT_ENABLED=true to use it";

    @Autowired
    ApplicationContext context;

    @Autowired
    MockMvc mvc;

    @Test
    void nothingOfTheAgentExists() {
        assertThat(context.getBeansOfType(ReliabilityAgentService.class)).isEmpty();
        assertThat(context.getBeansOfType(ReliabilityAgentWorker.class)).isEmpty();
        assertThat(context.getBeansOfType(ReliabilityAgentRunner.class)).isEmpty();
        assertThat(context.getBeansOfType(ReliabilityTools.class)).isEmpty();
        assertThat(context.getBeansOfType(ReliabilityDataTools.class)).isEmpty();
        // The shared Kubernetes tools and the guard are not created for it either.
        assertThat(context.getBeansOfType(ToolGuard.class)).isEmpty();
        assertThat(context.getBeansOfType(ToolCallbackProvider.class)).isEmpty();
        assertThat(context.getBeansOfType(ClusterTools.class)).isEmpty();
        assertThat(context.getBeansOfType(AgentKubernetesReader.class)).isEmpty();
    }

    @Test
    void statusSaysDisabledAndEveryOtherEndpointAnswersConflict() throws Exception {
        mvc.perform(get("/api/v1/reliability-agent/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.reason").value(MESSAGE));
        mvc.perform(post("/api/v1/reliability-agent/conversations").contentType(MediaType.APPLICATION_JSON).content("{\"question\": \"Why?\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value(MESSAGE));
        mvc.perform(get("/api/v1/reliability-agent/conversations")).andExpect(status().isConflict());
        mvc.perform(get("/api/v1/reliability-agent/conversations/1")).andExpect(status().isConflict());
        mvc.perform(get("/api/v1/reliability-agent/conversations/1/tool-calls")).andExpect(status().isConflict());
    }

    @Test
    void existingApisAreUnaffected() throws Exception {
        mvc.perform(get("/api/v1/failure-analyses")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/agent-investigations")).andExpect(status().isConflict());
        mvc.perform(get("/api/v1/failure-pattern-analyses")).andExpect(status().isConflict());
    }
}
