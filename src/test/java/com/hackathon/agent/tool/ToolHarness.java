package com.hackathon.agent.tool;

import com.hackathon.agent.config.MonitoringProperties;
import com.hackathon.agent.evidence.sanitizer.LogSanitizer;
import jakarta.validation.Validator;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.support.BeanDefinitionBuilder;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.validation.beanvalidation.MethodValidationPostProcessor;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs tool objects the way the agents do, without the application: the objects become Spring beans behind method
 * validation (as in the application, where they are {@code @Validated} components), their {@code @Tool} methods
 * become Spring AI callbacks, and calls go through {@link ToolGuard} and Spring AI's tool calling manager.
 */
public final class ToolHarness implements AutoCloseable {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** No annotation processing: the components' @Conditional (the application's switches) does not apply here. */
    private final GenericApplicationContext context = new GenericApplicationContext();
    private final ToolGuard guard;

    /** @param tools tool objects, each registered under its class */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public ToolHarness(MonitoringProperties monitoring, Object... tools) {
        // A plain singleton: the validated configuration record itself is not proxied.
        context.getBeanFactory().registerSingleton("monitoringProperties", monitoring);
        context.registerBean("validator", LocalValidatorFactoryBean.class);
        context.registerBean(MethodValidationPostProcessor.class, () -> {
            MethodValidationPostProcessor processor = new MethodValidationPostProcessor();
            processor.setValidatorProvider(context.getBeanProvider(Validator.class));
            processor.setProxyTargetClass(true);
            return processor;
        });
        for (Object tool : tools) {
            context.registerBeanDefinition(tool.getClass().getName(),
                    BeanDefinitionBuilder.genericBeanDefinition((Class) tool.getClass(), () -> tool).getBeanDefinition());
        }
        context.refresh();
        Object[] proxies = Arrays.stream(tools).map(tool -> context.getBean(tool.getClass())).toArray();
        guard = new ToolGuard(List.of(MethodToolCallbackProvider.builder().toolObjects(proxies).build()), monitoring,
                new LogSanitizer());
    }

    public ToolGuard guard() {
        return guard;
    }

    /** A run that allows {@code maxToolCalls} calls and records them in {@code records}. */
    public static ToolRun run(List<String> approved, int maxToolCalls, int maxResultChars, List<ToolCallRecord> records) {
        return new ToolRun(approved, maxToolCalls, Instant.now().plusSeconds(600), Clock.systemUTC(), maxResultChars,
                "the budget is used up", call -> {
                    records.add(call);
                    return call.modelText();
                });
    }

    /** Calls one approved tool once, in a fresh run. */
    public ToolCallRecord call(String tool, Map<String, ?> arguments) {
        return call(tool, arguments, 6000);
    }

    public ToolCallRecord call(String tool, Map<String, ?> arguments, int maxResultChars) {
        List<ToolCallRecord> records = new ArrayList<>();
        execute(guard.approved(List.of(tool)), run(List.of(tool), 10, maxResultChars, records), Map.of(),
                toolCall("1", tool, arguments));
        return records.getFirst();
    }

    /** Runs the tool calls of one model turn; @return the conversation afterwards */
    public List<Message> execute(List<ToolCallback> approved, ToolRun run, Map<String, Object> toolContext, ToolCall... calls) {
        AssistantMessage turn = AssistantMessage.builder().content("").toolCalls(List.of(calls)).build();
        return guard.execute(List.of(new UserMessage("question")), turn, approved, run, toolContext);
    }

    public static ToolCall toolCall(String id, String name, Map<String, ?> arguments) {
        return new ToolCall(id, "function", name, JSON.writeValueAsString(arguments));
    }

    @Override
    public void close() {
        context.close();
    }
}
