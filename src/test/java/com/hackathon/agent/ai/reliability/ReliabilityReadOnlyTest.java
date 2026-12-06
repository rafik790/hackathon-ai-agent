package com.hackathon.agent.ai.reliability;

import static org.assertj.core.api.Assertions.assertThat;

import com.hackathon.agent.kubernetes.AgentKubernetesReader;
import com.hackathon.agent.ai.reliability.api.ReliabilityAgentController;
import com.hackathon.agent.ai.reliability.tool.ReliabilityQueries;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;

/**
 * No write operation is reachable by the agent: its tools are a fixed read-only set, the Kubernetes reader they use
 * only gets and lists, the queries only select, and the API only creates conversations.
 */
class ReliabilityReadOnlyTest {

    /** The reliability agent's allowlist; the Kubernetes tools are the shared ones, under their shared names. */
    static final Set<String> TOOLS = Set.of("search_pipeline_runs", "search_failed_task_runs", "get_pipelinerun_details",
            "get_taskrun_details", "get_taskrun_logs", "get_failure_analysis", "get_failure_patterns", "get_resolution_history",
            "compare_pipeline_runs", "get_serviceaccount_details", "get_deployment_status", "get_pod_events",
            "inspect_kubernetes_resources");
    static final List<String> WRITE_VERBS = List.of("create", "update", "patch", "delete", "replace", "apply", "edit", "scale",
            "restart", "rerun", "trigger", "exec", "start", "set", "put", "save", "remove", "modify", "write", "evict", "drain");

    @Test
    void theToolNamesAreTheFixedReadOnlySet() {
        assertThat(TOOLS).allMatch(name -> name.startsWith("get_") || name.startsWith("search_") || name.startsWith("inspect_")
                || name.startsWith("compare_"));
        assertThat(TOOLS).noneMatch(name -> WRITE_VERBS.stream().anyMatch(verb -> List.of(name.split("_")).contains(verb)));
    }

    @Test
    void theKubernetesReaderOffersNoWriteMethod() {
        List<String> methods = publicMethods(AgentKubernetesReader.class);

        assertThat(methods).isNotEmpty();
        assertThat(methods).noneMatch(ReliabilityReadOnlyTest::isWrite);
    }

    @Test
    void theResourceReaderOnlyLists() {
        assertThat(publicMethods(com.hackathon.agent.kubernetes.KubernetesResourceReader.class)).containsExactly("list");
        assertThat(com.hackathon.agent.kubernetes.KubernetesResourceType.plurals()).doesNotContain("secrets", "configmaps");
    }

    @Test
    void theQueriesOnlySelect() {
        assertThat(publicMethods(ReliabilityQueries.class)).noneMatch(ReliabilityReadOnlyTest::isWrite);
    }

    @Test
    void theApiOnlyAcceptsQuestions() {
        for (Method method : ReliabilityAgentController.class.getDeclaredMethods()) {
            assertThat(method.getAnnotation(PutMapping.class)).isNull();
            assertThat(method.getAnnotation(PatchMapping.class)).isNull();
            assertThat(method.getAnnotation(DeleteMapping.class)).isNull();
            PostMapping post = method.getAnnotation(PostMapping.class);
            if (post != null) {
                assertThat(Arrays.stream(post.value())).allMatch(path -> path.equals("/conversations")
                        || path.equals("/conversations/{conversationId}/messages"));
            }
        }
    }

    private static List<String> publicMethods(Class<?> type) {
        return Arrays.stream(type.getDeclaredMethods()).filter(m -> Modifier.isPublic(m.getModifiers())).map(Method::getName).toList();
    }

    private static boolean isWrite(String method) {
        String name = method.toLowerCase(Locale.ROOT);
        return WRITE_VERBS.stream().anyMatch(name::startsWith);
    }
}
