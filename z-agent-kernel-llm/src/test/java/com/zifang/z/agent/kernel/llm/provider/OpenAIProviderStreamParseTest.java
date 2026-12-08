package com.zifang.z.agent.kernel.llm.provider;

import com.zifang.z.agent.kernel.llm.ChatCompletionsResponse;
import com.zifang.z.agent.kernel.llm.support.LlmException;
import com.zifang.z.agent.kernel.message.ToolCall;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenAI 兼容 provider 的<b>流式协议面</b>锁定：tool_calls 分片归并、思考通道、错误帧。
 *
 * <p>不联网：直接驱动 {@code parseStreamChunk}。
 */
class OpenAIProviderStreamParseTest {

    private final OpenAIProvider provider = new OpenAIProvider("sk-test-not-a-secret", "http://127.0.0.1:1");

    @Test
    @DisplayName("tool_calls 分片按 index 归并：同一次调用的 arguments 跨 chunk 拼齐")
    void toolCallFragmentsMergeByIndex() {
        OpenAIProvider.ToolCallAccumulator acc = new OpenAIProvider.ToolCallAccumulator();

        provider.parseStreamChunk("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                + "\"id\":\"call_1\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{\\\"path\\\":\"}}]}}]}",
                acc);
        provider.parseStreamChunk("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                + "\"function\":{\"arguments\":\"\\\"a.txt\\\"}\"}}]}}]}",
                acc);

        List<ToolCall> calls = acc.toList();
        assertEquals(1, calls.size(), "同一 index 的分片必须合并成一次调用");
        assertEquals("call_1", calls.get(0).getId());
        assertEquals("read_file", calls.get(0).getName());
        assertEquals("{\"path\":\"a.txt\"}", calls.get(0).getArgumentsJson());
    }

    @Test
    @DisplayName("并行多个工具调用：按 index 分组，arguments 不串味")
    void parallelToolCallsDoNotCross() {
        OpenAIProvider.ToolCallAccumulator acc = new OpenAIProvider.ToolCallAccumulator();

        provider.parseStreamChunk("{\"choices\":[{\"delta\":{\"tool_calls\":["
                + "{\"index\":0,\"id\":\"c0\",\"function\":{\"name\":\"a\",\"arguments\":\"{\\\"x\\\":\"}},"
                + "{\"index\":1,\"id\":\"c1\",\"function\":{\"name\":\"b\",\"arguments\":\"{\\\"y\\\":\"}}]}}]}",
                acc);
        provider.parseStreamChunk("{\"choices\":[{\"delta\":{\"tool_calls\":["
                + "{\"index\":1,\"function\":{\"arguments\":\"2}\"}},"
                + "{\"index\":0,\"function\":{\"arguments\":\"1}\"}}]}}]}",
                acc);

        List<ToolCall> calls = acc.toList();
        assertEquals(2, calls.size());
        assertEquals("a", calls.get(0).getName());
        assertEquals("{\"x\":1}", calls.get(0).getArgumentsJson());
        assertEquals("b", calls.get(1).getName());
        assertEquals("{\"y\":2}", calls.get(1).getArgumentsJson());
    }

    @Test
    @DisplayName("reasoning_content ⇒ 思考通道（与正文分开）")
    void reasoningContentIsSeparateChannel() {
        ChatCompletionsResponse chunk = provider.parseStreamChunk(
                "{\"choices\":[{\"delta\":{\"content\":\"答案\",\"reasoning_content\":\"先想一下\"}}]}");

        ChatCompletionsResponse.Choice choice = chunk.getChoices().get(0);
        assertEquals("答案", choice.getContent());
        assertEquals("先想一下", choice.getReasoning());
    }

    @Test
    @DisplayName("网关错误帧 ⇒ 抛 LlmException（不当成正常 chunk）")
    void errorFrameRaises() {
        LlmException error = assertThrows(LlmException.class, () -> provider.parseStreamChunk(
                "{\"error\":{\"message\":\"boom\",\"type\":\"invalid_request\"}}"));
        assertTrue(error.getMessage().contains("boom"), error.getMessage());
    }

    @Test
    @DisplayName("不传归并器时逐行原样返回 tool_calls（保持纯解析语义）")
    void plainParseKeepsRawToolCalls() {
        ChatCompletionsResponse chunk = provider.parseStreamChunk(
                "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\","
                        + "\"function\":{\"name\":\"read_file\",\"arguments\":\"{}\"}}]}}]}");

        List<ToolCall> calls = chunk.getChoices().get(0).getToolCalls();
        assertEquals(1, calls.size());
        assertEquals("read_file", calls.get(0).getName());
    }
}
