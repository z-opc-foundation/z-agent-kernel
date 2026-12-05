package com.zifang.z.agent.kernel.llm.provider;

import com.sun.net.httpserver.HttpServer;
import com.zifang.z.agent.kernel.llm.ChatCompletionsRequest;
import com.zifang.z.agent.kernel.llm.ChatCompletionsResponse;
import com.zifang.z.agent.kernel.message.Msg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AnthropicProvider 流式 SSE 解析的契约测试（本地 HttpServer 喂真实 SSE 字节）。
 *
 * <p>先钉住「该解析出什么」再换实现：这处循环此前零测试覆盖，而 Anthropic 的帧是
 * {@code event:} + {@code data:} 成对的，最容易在换实现时丢事件名或丢帧。
 */
class AnthropicProviderSseContractTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String serve(String sse) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            byte[] body = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** 跑一遍流，返回各 chunk 的文本内容（按到达顺序）。 */
    private List<String> textChunks(String sse, int expectedTextChunks) throws Exception {
        String base = serve(sse);
        List<ChatCompletionsResponse> chunks = new CopyOnWriteArrayList<>();
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        CountDownLatch latch = new CountDownLatch(expectedTextChunks);

        new AnthropicProvider("test-key", base).streamChat(
                new ChatCompletionsRequest("claude-test", Collections.singletonList(Msg.user("hi"))),
                chunk -> {
                    chunks.add(chunk);
                    if (chunk.getChoices() != null && !chunk.getChoices().isEmpty()
                            && chunk.getChoices().get(0).getContent() != null
                            && !chunk.getChoices().get(0).getContent().isEmpty()) {
                        latch.countDown();
                    }
                },
                errors::add);

        assertTrue(latch.await(10, TimeUnit.SECONDS),
                "应在 10s 内收到 " + expectedTextChunks + " 个文本 chunk，实际收到 " + chunks.size() + " 个 chunk");
        assertTrue(errors.isEmpty(), "不应有错误回调: " + errors);

        List<String> texts = new ArrayList<>();
        for (ChatCompletionsResponse chunk : chunks) {
            if (chunk.getChoices() != null && !chunk.getChoices().isEmpty()) {
                String content = chunk.getChoices().get(0).getContent();
                if (content != null && !content.isEmpty()) {
                    texts.add(content);
                }
            }
        }
        return texts;
    }

    private static String standardFrames() {
        return "event: message_start\n"
                + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"model\":\"claude-test\"}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"你好\"}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"世界\"}}\n\n"
                + "event: message_stop\n"
                + "data: {\"type\":\"message_stop\"}\n\n";
    }

    @Test
    void parsesEventAndDataFrames() throws Exception {
        assertEquals(java.util.Arrays.asList("你好", "世界"), textChunks(standardFrames(), 2));
    }

    /**
     * 冒号后没有空格的 {@code data:{...}}：手写 {@code startsWith("data: ")} 会整帧丢掉，
     * 规范实现必须照收。
     */
    @Test
    void parsesDataWithoutSpaceAfterColon() throws Exception {
        String sse = "event: message_start\n"
                + "data:{\"type\":\"message_start\",\"message\":{\"id\":\"msg_2\",\"model\":\"claude-test\"}}\n\n"
                + "event: content_block_delta\n"
                + "data:{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"无空格\"}}\n\n"
                + "event: message_stop\n"
                + "data:{\"type\":\"message_stop\"}\n\n";
        assertEquals(Collections.singletonList("无空格"), textChunks(sse, 1));
    }

    /** 注释行（心跳）与多行 data 不得破坏帧。 */
    @Test
    void toleratesCommentsAndMultiLineData() throws Exception {
        String sse = ": keep-alive\n\n"
                + "event: message_start\n"
                + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_3\",\"model\":\"claude-test\"}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\n"
                + "data: \"delta\":{\"type\":\"text_delta\",\"text\":\"多行\"}}\n\n"
                + "event: message_stop\n"
                + "data: {\"type\":\"message_stop\"}\n\n";
        assertEquals(Collections.singletonList("多行"), textChunks(sse, 1));
    }
}
