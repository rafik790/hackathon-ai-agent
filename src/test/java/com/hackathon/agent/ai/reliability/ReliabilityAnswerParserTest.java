package com.hackathon.agent.ai.reliability;

import static org.assertj.core.api.Assertions.assertThat;

import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.ai.reliability.agent.ReliabilityAnswerParser;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.ReferenceType;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.ReliabilityAnswer;
import com.hackathon.agent.ai.reliability.model.ReliabilityModel.RunReference;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The final answer only states as facts what successful tool calls returned. */
class ReliabilityAnswerParserTest {

    final ReliabilityAnswerParser parser = new ReliabilityAnswerParser(new LogSanitizer());
    static final RunReference RUN = new RunReference(ReferenceType.PIPELINE_RUN, 3L, "build-x", "ci");

    @Test
    void factsMustCiteASuccessfulToolCallOtherwiseTheyAreUnverifiedConclusions() {
        ReliabilityAnswer answer = parser.parse("""
                Here is my answer:
                ```json
                {"answer": "RBAC denied the deploy.",
                 "facts": [{"statement": "deploy was forbidden", "toolCalls": [1, 9]},
                           {"statement": "the role grants nothing", "toolCalls": [2]},
                           "not an object"],
                 "conclusions": ["The service account lacks create on deployments"],
                 "recommendations": ["Grant create on deployments in ci", "kubectl delete pod --all -n ci"],
                 "missingEvidence": ["Logs of the rollout task"]}
                ```""", Set.of(1), List.of(RUN, RUN));

        assertThat(answer.answer()).isEqualTo("RBAC denied the deploy.");
        assertThat(answer.facts()).singleElement().satisfies(f -> {
            assertThat(f.statement()).isEqualTo("deploy was forbidden");
            assertThat(f.toolCalls()).containsExactly(1);
        });
        assertThat(answer.conclusions()).containsExactly(
                "Unverified (not backed by a successful tool call): the role grants nothing",
                "Unverified (not backed by a successful tool call): not an object",
                "The service account lacks create on deployments");
        assertThat(answer.recommendations()).containsExactly("Grant create on deployments in ci");
        assertThat(answer.missingEvidence()).containsExactly("Logs of the rollout task");
        assertThat(answer.references()).containsExactly(RUN);
    }

    @Test
    void withoutSuccessfulToolCallsTheAnswerSaysItIsNotBackedByEvidence() {
        ReliabilityAnswer answer = parser.parse("{\"answer\": \"Probably the network.\"}", Set.of(), List.of());

        assertThat(answer.facts()).isEmpty();
        assertThat(answer.missingEvidence()).anyMatch(m -> m.contains("No tool returned data"));
    }

    @Test
    void anUnstructuredAnswerIsKeptRedactedAndMarked() {
        ReliabilityAnswer answer = parser.parse("It failed because password=hunter2secret was wrong.", Set.of(1), List.of(RUN));

        assertThat(answer.answer()).doesNotContain("hunter2secret").startsWith("It failed because");
        assertThat(answer.facts()).isEmpty();
        assertThat(answer.missingEvidence()).anyMatch(m -> m.contains("not in the expected structure"));
        assertThat(answer.references()).containsExactly(RUN);
    }
}
