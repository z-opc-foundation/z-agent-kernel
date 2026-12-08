package com.zifang.z.agent.kernel.llm.provider;

import com.zifang.z.agent.kernel.llm.ChatCompletionsResponse;
import com.zifang.z.agent.kernel.types.TokenUsage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 缓存 token 解析契约：OpenAI 系（prompt_tokens_details.cached_tokens）、
 * Anthropic（cache_read/cache_creation 两列）、Gemini（cachedContentTokenCount）。
 *
 * <p>统一口径：TokenUsage.promptTokens 一律<b>含</b>缓存部分（cacheRead/Write 是其子集），
 * 计费方按子集拆分计价，不需要分 vendor 判断"缓存算不算进 prompt"。
 */
class ProviderCacheTokenParseTest {

    private final OpenAIProvider openai = new OpenAIProvider("sk-test-not-a-secret", "http://127.0.0.1:1");
    private final AnthropicProvider anthropic = new AnthropicProvider("sk-test-not-a-secret", "http://127.0.0.1:1");
    private final GeminiProvider gemini = new GeminiProvider("sk-test-not-a-secret", "http://127.0.0.1:1");

    @Test
    @DisplayName("OpenAI: prompt_tokens_details.cached_tokens → cacheRead, promptTokens 含缓存")
    void openAiCachedTokensAreReadAndInclusive() {
        ChatCompletionsResponse resp = openai.parseResponse("{\"id\":\"c1\",\"model\":\"gpt-4o\","
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"hi\"},"
                + "\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":10,\"total_tokens\":110,"
                + "\"prompt_tokens_details\":{\"cached_tokens\":64}}}");

        TokenUsage usage = resp.getUsage();
        assertEquals(100L, usage.getPromptTokens());
        assertEquals(64L, usage.getCacheReadTokens());
        assertEquals(0L, usage.getCacheWriteTokens());
    }

    @Test
    @DisplayName("OpenAI: 无 prompt_tokens_details 时缓存两列恒 0")
    void openAiMissingDetailsYieldZero() {
        ChatCompletionsResponse resp = openai.parseResponse("{\"id\":\"c2\",\"model\":\"gpt-4o\","
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"hi\"}}],"
                + "\"usage\":{\"prompt_tokens\":50,\"completion_tokens\":5,\"total_tokens\":55}}");

        assertEquals(0L, resp.getUsage().getCacheReadTokens());
        assertEquals(0L, resp.getUsage().getCacheWriteTokens());
    }

    @Test
    @DisplayName("Anthropic: cache_read/cache_creation 两列并入 prompt 口径（input 不含缓存）")
    void anthropicCacheColumnsAreSplitIntoPrompt() {
        ChatCompletionsResponse resp = anthropic.parseResponse("{\"id\":\"m1\",\"model\":\"claude-3-5-sonnet\","
                + "\"content\":[{\"type\":\"text\",\"text\":\"hi\"}],"
                + "\"usage\":{\"input_tokens\":30,\"output_tokens\":8,"
                + "\"cache_read_input_tokens\":200,\"cache_creation_input_tokens\":50}}");

        TokenUsage usage = resp.getUsage();
        assertEquals(280L, usage.getPromptTokens());
        assertEquals(200L, usage.getCacheReadTokens());
        assertEquals(50L, usage.getCacheWriteTokens());
        assertEquals(288L, usage.getTotalTokens());
    }

    @Test
    @DisplayName("Anthropic SSE message_start: 缓存两列同样解析")
    void anthropicStreamStartCarriesCache() {
        ChatCompletionsResponse resp = anthropic.parseAnthropicEvent("message_start",
                "{\"type\":\"message_start\",\"message\":{\"id\":\"m2\",\"model\":\"claude-3-5-sonnet\","
                        + "\"usage\":{\"input_tokens\":12,\"output_tokens\":1,"
                        + "\"cache_read_input_tokens\":88,\"cache_creation_input_tokens\":0}}}");

        TokenUsage usage = resp.getUsage();
        assertEquals(100L, usage.getPromptTokens());
        assertEquals(88L, usage.getCacheReadTokens());
    }

    @Test
    @DisplayName("Gemini: usageMetadata.cachedContentTokenCount → cacheRead")
    void geminiCachedContentIsRead() {
        ChatCompletionsResponse resp = gemini.parseResponse("{\"modelVersion\":\"gemini-2.0\","
                + "\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"hi\"}],\"role\":\"model\"}}],"
                + "\"usageMetadata\":{\"promptTokenCount\":70,\"candidatesTokenCount\":6,"
                + "\"totalTokenCount\":76,\"cachedContentTokenCount\":40}}");

        assertEquals(40L, resp.getUsage().getCacheReadTokens());
        assertEquals(70L, resp.getUsage().getPromptTokens());
    }

    @Test
    @DisplayName("旧构造器语义不变：缓存两列默认 0")
    void legacyConstructorKeepsZeroCache() {
        TokenUsage usage = new TokenUsage(3L, 4L, 7L);
        assertEquals(0L, usage.getCacheReadTokens());
        assertEquals(0L, usage.getCacheWriteTokens());
        TokenUsage clamped = new TokenUsage(1L, 1L, 2L, -5L, -1L);
        assertEquals(0L, clamped.getCacheReadTokens());
        assertEquals(0L, clamped.getCacheWriteTokens());
    }
}
