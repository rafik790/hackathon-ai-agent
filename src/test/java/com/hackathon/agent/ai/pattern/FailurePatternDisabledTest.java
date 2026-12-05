package com.hackathon.agent.ai.pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.hackathon.agent.ai.pattern.data.FailureHistoryRepository;
import com.hackathon.agent.ai.pattern.service.FailurePatternRunner;
import com.hackathon.agent.ai.pattern.service.FailurePatternService;
import com.hackathon.agent.ai.pattern.service.FailurePatternWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/** By default the feature does not exist, even with AI analysis enabled, and its API says so. */
@SpringBootTest(properties = {"ai.enabled=true", "ai.provider=mock", "ai.analysis.initial-delay-ms=86400000"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FailurePatternDisabledTest {

    @Autowired
    ApplicationContext context;

    @Autowired
    MockMvc mvc;

    @Test
    void nothingOfThePatternAnalysisExists() {
        assertThat(context.getBeansOfType(FailurePatternService.class)).isEmpty();
        assertThat(context.getBeansOfType(FailurePatternWorker.class)).isEmpty();
        assertThat(context.getBeansOfType(FailurePatternRunner.class)).isEmpty();
        assertThat(context.getBeansOfType(FailureHistoryRepository.class)).isEmpty();
    }

    @Test
    void apiExplainsThatTheFeatureIsDisabled() throws Exception {
        String message = "Failure pattern analysis is disabled; set AGENT_PATTERNS_ENABLED=true to use it";
        mvc.perform(post("/api/v1/failure-pattern-analyses").contentType(MediaType.APPLICATION_JSON).content("{\"period\": \"LAST_7_DAYS\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value(message));
        mvc.perform(get("/api/v1/failure-pattern-analyses")).andExpect(status().isConflict());
        mvc.perform(get("/api/v1/failure-pattern-analyses/1")).andExpect(status().isConflict());
    }
}
