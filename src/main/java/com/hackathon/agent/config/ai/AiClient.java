package com.hackathon.agent.config.ai;

import com.anthropic.core.JsonValue;
import com.anthropic.errors.AnthropicException;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.PermissionDeniedException;
import com.anthropic.errors.RateLimitException;
import com.anthropic.errors.UnauthorizedException;
import com.anthropic.models.messages.JsonOutputFormat;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.ToolChoice;
import com.anthropic.models.messages.ToolChoiceAuto;
import com.anthropic.models.messages.ToolChoiceNone;
import com.hackathon.agent.config.ai.AiProviderException.Category;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientAttributes;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.tool.ToolCallback;

/**
 * The only way the application asks the configured model, through Spring AI's {@link ChatClient}. Used by all AI
 * capabilities; each keeps its own prompts, limits and persistence.
 * <p>
 * The caller owns retries, quota and tool execution: the client never retries, and tools passed to
 * {@link #converse} are only offered to the model. Spring AI's automatic tool execution is switched off, so the
 * caller can validate, bound and record every tool call before it runs. Every failure is an
 * {@link AiProviderException} whose message contains neither the API key, nor prompt or response content.
 */
public class AiClient {

    public static final String ANTHROPIC = "anthropic";
    public static final String MOCK = "mock";

    /** Properties of thinking blocks, which Spring AI returns as generations of their own. */
    private static final List<String> THINKING_PROPERTIES = List.of("signature", "data");

    private final ChatClient chatClient;
    private final String provider;
    private final String model;
    private final AnthropicProperties anthropic;

    /**
     * @param provider {@link #ANTHROPIC} or {@link #MOCK}
     */
    public AiClient(ChatModel chatModel, String provider, AnthropicProperties anthropic) {
        this.chatClient = ChatClient.create(chatModel);
        this.provider = provider;
        this.model = MOCK.equals(provider) ? MockChatModel.MODEL : Objects.requireNonNullElse(anthropic.model(), "").trim();
        this.anthropic = anthropic;
    }

    /** Provider name as used in the configuration. */
    public String name() {
        return provider;
    }

    /** Configured model. */
    public String model() {
        return model;
    }

    /** Whether invocations cost money and therefore count towards the daily quota. */
    public boolean consumesQuota() {
        return !MOCK.equals(provider);
    }

    /**
     * Asks one question; the answer follows the request's JSON schema.
     *
     * @throws AiProviderException if no complete answer was produced
     */
    public AiResponse generate(AiRequest request) {
        AnthropicChatOptions.Builder options = options(request.responseSchema());
        // Messages, not system(text)/user(text): prompts contain braces that must not be read as template variables.
        return call(chatClient.prompt()
                .messages(new SystemMessage(request.systemPrompt()), new UserMessage(request.userPrompt()))
                .options(options), false);
    }

    /**
     * One turn of a conversation with native tool calling: the model answers or asks for tools, which are never run
     * here. A final turn ({@code toolsAllowed} false) keeps the tool definitions, which earlier turns refer to, but
     * forbids calling them.
     *
     * @param messages user, assistant and tool response messages so far
     * @throws AiProviderException if no usable turn was produced
     */
    public AiResponse converse(String systemPrompt, List<Message> messages, List<ToolCallback> tools, boolean toolsAllowed) {
        return converse(systemPrompt, messages, tools, toolsAllowed, false);
    }

    /**
     * @param oneToolPerTurn the model may ask for at most one tool per turn (Anthropic's disable_parallel_tool_use)
     */
    public AiResponse converse(String systemPrompt, List<Message> messages, List<ToolCallback> tools, boolean toolsAllowed,
                               boolean oneToolPerTurn) {
        AnthropicChatOptions.Builder options = options(null);
        if (!tools.isEmpty()) {
            options.toolCallbacks(tools);
            options.toolChoice(toolsAllowed ? ToolChoice.ofAuto(ToolChoiceAuto.builder().build())
                    : ToolChoice.ofNone(ToolChoiceNone.builder().build()));
            if (oneToolPerTurn) {
                options.disableParallelToolUse(true);
            }
        }
        List<Message> all = new ArrayList<>(messages.size() + 1);
        all.add(new SystemMessage(systemPrompt));
        all.addAll(messages);
        return call(chatClient.prompt()
                .messages(all)
                .options(options)
                .advisors(advisor -> advisor.param(ChatClientAttributes.TOOL_CALLING_ADVISOR_AUTO_REGISTER.getKey(), false)), true);
    }

    private AnthropicChatOptions.Builder options(Map<String, Object> responseSchema) {
        AnthropicChatOptions.Builder options = AnthropicChatOptions.builder();
        options.model(model);
        options.maxTokens(anthropic.maxTokens());
        options.timeout(Duration.ofMillis(anthropic.timeoutMs()));
        options.maxRetries(0);
        boolean hasEffort = anthropic.effort() != null && !anthropic.effort().isBlank();
        boolean hasSchema = responseSchema != null && !responseSchema.isEmpty();
        if (hasEffort || hasSchema) {
            OutputConfig.Builder output = OutputConfig.builder();
            if (hasEffort) {
                output.effort(OutputConfig.Effort.of(anthropic.effort().trim().toLowerCase(Locale.ROOT)));
            }
            if (hasSchema) {
                JsonOutputFormat.Schema.Builder schema = JsonOutputFormat.Schema.builder();
                responseSchema.forEach((key, value) -> schema.putAdditionalProperty(key, JsonValue.from(value)));
                output.format(JsonOutputFormat.builder().schema(schema.build()).build());
            }
            options.outputConfig(output.build());
        }
        return options;
    }

    private AiResponse call(ChatClient.ChatClientRequestSpec request, boolean conversation) {
        ChatResponse response;
        try {
            response = request.call().chatResponse();
        } catch (RuntimeException e) {
            throw classify(e);
        }
        return toResponse(response, conversation);
    }

    private AiResponse toResponse(ChatResponse response, boolean conversation) {
        AiUsage usage;
        String answeringModel;
        AssistantMessage answer = null;
        String stopReason = "";
        try {
            Usage tokens = response.getMetadata().getUsage();
            usage = new AiUsage(tokens(tokens.getPromptTokens()), tokens(tokens.getCompletionTokens()));
            answeringModel = response.getMetadata().getModel();
            for (Generation generation : response.getResults()) {
                if (THINKING_PROPERTIES.stream().noneMatch(generation.getOutput().getMetadata()::containsKey)) {
                    answer = generation.getOutput();
                    stopReason = String.valueOf(generation.getMetadata().getFinishReason()).toLowerCase(Locale.ROOT);
                }
            }
        } catch (RuntimeException e) {
            throw new AiProviderException(Category.INVALID_RESPONSE, providerLabel() + " returned an unexpected response", e);
        }
        String text = answer == null || answer.getText() == null ? "" : answer.getText();
        switch (stopReason) {
            case "refusal" -> throw new AiProviderException(Category.REFUSED,
                    conversation ? "The model declined to answer" : "The model declined to analyse this failure", null, usage, null);
            case "max_tokens" -> throw new AiProviderException(Category.TRUNCATED,
                    "The answer exceeded the output limit of %d tokens (ANTHROPIC_MAX_TOKENS)".formatted(anthropic.maxTokens()),
                    null, usage, null);
            case "model_context_window_exceeded" -> throw new AiProviderException(Category.TRUNCATED,
                    conversation ? "The conversation exceeded the context window of the model"
                            : "The analysis exceeded the context window of the model", null, usage, null);
            default -> {
            }
        }
        boolean hasToolCalls = answer != null && answer.hasToolCalls();
        if (text.isBlank() && !(conversation && hasToolCalls)) {
            throw new AiProviderException(Category.INVALID_RESPONSE, conversation
                    ? providerLabel() + " returned neither text nor a tool call" : providerLabel() + " returned no text", null, usage, null);
        }
        return new AiResponse(answer, text, provider, answeringModel, usage);
    }

    /**
     * Classifies a failed request; the message never contains the key, the prompt or a response body. Errors that
     * are not provider errors are returned unchanged, so callers report them as unexpected.
     */
    private RuntimeException classify(RuntimeException error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            switch (cause) {
                case AiProviderException e -> {
                    return e;
                }
                case UnauthorizedException e -> {
                    return failure(Category.AUTHENTICATION, e, null);
                }
                case PermissionDeniedException e -> {
                    return failure(Category.AUTHENTICATION, e, null);
                }
                // A spend limit also answers 429 but tells clients not to retry.
                case RateLimitException e -> {
                    return failure(isRetryForbidden(e) ? Category.QUOTA_EXCEEDED : Category.RATE_LIMITED, e, retryAfter(e));
                }
                case AnthropicServiceException e -> {
                    return failure(categoryOf(e.statusCode()), e, retryAfter(e));
                }
                case AnthropicIoException e -> {
                    boolean timeout = hasCause(e, InterruptedIOException.class);
                    return new AiProviderException(timeout ? Category.TIMEOUT : Category.UNAVAILABLE,
                            timeout ? "Anthropic request timed out" : "Anthropic could not be reached", e);
                }
                case AnthropicException e -> {
                    return new AiProviderException(Category.INVALID_RESPONSE, "Anthropic returned an unreadable response", e);
                }
                default -> {
                }
            }
        }
        return error;
    }

    private static Category categoryOf(int status) {
        if (status == 402) {
            return Category.QUOTA_EXCEEDED;
        }
        if (status == 408) {
            return Category.TIMEOUT;
        }
        if (status >= 500) {
            return Category.UNAVAILABLE;
        }
        return Category.INVALID_REQUEST;
    }

    private static AiProviderException failure(Category category, AnthropicServiceException e, Duration retryAfter) {
        return new AiProviderException(category, "Anthropic request failed: HTTP " + e.statusCode() + errorType(e), e,
                AiUsage.NONE, retryAfter);
    }

    /** The error type of the response body, e.g. " (overloaded_error)"; never its message, which may quote the prompt. */
    private static String errorType(AnthropicServiceException e) {
        return e.errorType().map(type -> " (" + type.asString() + ")").orElse("");
    }

    private static boolean isRetryForbidden(AnthropicServiceException e) {
        return e.headers().values("x-should-retry").stream().anyMatch("false"::equalsIgnoreCase);
    }

    private static Duration retryAfter(AnthropicServiceException e) {
        return e.headers().values("retry-after").stream().findFirst().map(value -> {
            try {
                return Duration.ofSeconds(Math.max(0, Long.parseLong(value.trim())));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }).orElse(null);
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }

    private String providerLabel() {
        return MOCK.equals(provider) ? "The mock provider" : "Anthropic";
    }

    private static int tokens(Integer value) {
        return value == null ? 0 : Math.clamp(value, 0, Integer.MAX_VALUE);
    }
}
