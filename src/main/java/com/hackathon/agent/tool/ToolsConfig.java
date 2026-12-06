package com.hackathon.agent.tool;

import com.hackathon.agent.config.KubernetesProperties;
import com.hackathon.agent.config.MonitoringProperties;
import com.hackathon.agent.kubernetes.KubernetesResourceReader;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import com.hackathon.agent.tool.kubernetes.ClusterTools;
import com.hackathon.agent.tool.kubernetes.KubernetesResourceTools;
import com.hackathon.agent.tool.kubernetes.LogTools;
import com.hackathon.agent.tool.kubernetes.PipelineRunTools;
import com.hackathon.agent.tool.kubernetes.TaskRunTools;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.time.Clock;
import java.util.List;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * Registers the shared read-only Kubernetes and Tekton tools with Spring AI and creates the {@link ToolGuard}, which
 * collects every {@link ToolCallbackProvider}. Exists while an agent that uses tools is enabled.
 */
@Configuration(proxyBeanMethods = false)
@Conditional(AgentToolsCondition.class)
public class ToolsConfig {

    @Bean
    KubernetesResourceReader kubernetesResourceReader(KubernetesClient client, KubernetesProperties kubernetes) {
        return new KubernetesResourceReader(client, kubernetes);
    }

    @Bean
    KubernetesResourceTools kubernetesResourceTools(KubernetesResourceReader reader, MonitoringProperties monitoring, Clock clock) {
        return new KubernetesResourceTools(reader, monitoring, clock);
    }

    /** The shared tools as Spring AI tool callbacks, generated from their @Tool methods. */
    @Bean
    ToolCallbackProvider kubernetesTools(PipelineRunTools pipelineRuns, TaskRunTools taskRuns, LogTools logs, ClusterTools cluster,
                                         KubernetesResourceTools resources) {
        return MethodToolCallbackProvider.builder().toolObjects(pipelineRuns, taskRuns, logs, cluster, resources).build();
    }

    @Bean
    ToolGuard toolGuard(ObjectProvider<ToolCallbackProvider> providers, MonitoringProperties monitoring, LogSanitizer sanitizer) {
        List<ToolCallbackProvider> all = providers.orderedStream().toList();
        return new ToolGuard(all, monitoring, sanitizer);
    }
}
