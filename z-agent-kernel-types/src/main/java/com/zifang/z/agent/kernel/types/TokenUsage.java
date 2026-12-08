package com.zifang.z.agent.kernel.types;

/**
 * 共享 POJO: LLM token 用量统计. kernel.llm.ChatCompletionsResponse 内嵌此对象, 也供 observability 层使用.
 *
 * <p>缓存两列: cacheReadTokens = 命中缓存的部分 (OpenAI {@code prompt_tokens_details.cached_tokens} /
 * Anthropic {@code cache_read_input_tokens} / Gemini {@code cachedContentTokenCount}),
 * cacheWriteTokens = 写入缓存的部分 (Anthropic {@code cache_creation_input_tokens}; OpenAI 系自动缓存不单列, 恒 0)。
 * 两列都是 promptTokens 的子集; 上游不报时恒 0 — 计费方按 "未报 = 全按普通输入价" 处理。
 */
public final class TokenUsage {

    private final long promptTokens;
    private final long completionTokens;
    private final long totalTokens;
    private final long cacheReadTokens;
    private final long cacheWriteTokens;

    public TokenUsage(long promptTokens, long completionTokens, long totalTokens) {
        this(promptTokens, completionTokens, totalTokens, 0L, 0L);
    }

    public TokenUsage(long promptTokens, long completionTokens, long totalTokens,
                      long cacheReadTokens, long cacheWriteTokens) {
        this.promptTokens = promptTokens;
        this.completionTokens = completionTokens;
        this.totalTokens = totalTokens;
        this.cacheReadTokens = Math.max(0L, cacheReadTokens);
        this.cacheWriteTokens = Math.max(0L, cacheWriteTokens);
    }

    public long getPromptTokens() {
        return promptTokens;
    }

    public long getCompletionTokens() {
        return completionTokens;
    }

    public long getTotalTokens() {
        return totalTokens;
    }

    public long getCacheReadTokens() {
        return cacheReadTokens;
    }

    public long getCacheWriteTokens() {
        return cacheWriteTokens;
    }

    public static TokenUsage empty() {
        return new TokenUsage(0L, 0L, 0L);
    }

    @Override
    public String toString() {
        return "TokenUsage{prompt=" + promptTokens + ", completion=" + completionTokens
                + ", total=" + totalTokens + ", cacheRead=" + cacheReadTokens
                + ", cacheWrite=" + cacheWriteTokens + '}';
    }
}
