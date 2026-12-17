package com.zifang.z.agent.kernel.app.agent;

import com.zifang.z.agent.kernel.agent.AgentRequest;
import com.zifang.z.agent.kernel.agent.AgentResponse;
import com.zifang.z.agent.kernel.agent.InterruptFlag;
import com.zifang.z.agent.kernel.llm.ChatCompletionsRequest;
import com.zifang.z.agent.kernel.llm.ChatCompletionsResponse;
import com.zifang.z.agent.kernel.llm.LlmProvider;
import com.zifang.z.agent.kernel.llm.Model;
import com.zifang.z.agent.kernel.message.Msg;
import com.zifang.z.agent.kernel.message.ToolCall;
import com.zifang.z.agent.kernel.tool.BaseTool;
import com.zifang.z.agent.kernel.tool.Tool;
import com.zifang.z.agent.kernel.tool.ToolResult;
import com.zifang.z.agent.kernel.types.MessageRole;
import com.zifang.z.agent.kernel.types.TokenUsage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link StreamingLlmAgent} 行为锁定：工具执行 → 结果回灌 → 模型收尾，以及思考/正文分通道与取消。
 */
class StreamingLlmAgentTest {

    @Test
    @DisplayName("模型要工具 → 真执行 → 结果回灌 → 模型收尾")
    void toolCallIsExecutedAndFedBack() {
        ScriptedProvider provider = new ScriptedProvider();
        provider.enqueueToolCall("echo", "{\"x\":\"a.txt\"}", "call_1");
        provider.enqueueText("已读到内容");

        AtomicInteger executed = new AtomicInteger();
        StreamingLlmAgent agent = new StreamingLlmAgent("local", provider, "test-model", "你是助手",
                Collections.<Tool>singletonList(echoTool(executed)), 8);
        AgentResponse response = agent.run(new AgentRequest(Msg.user("读 a.txt"), null, null, null, null));

        assertEquals("已读到内容", response.getOutput().getContent());
        assertEquals(1, executed.get(), "工具必须真执行一次");
        assertEquals(2, provider.seen.size(), "模型应被调用两轮");
        // 第二轮模型看到的最后一条是 tool 消息（带 tool_call_id）
        List<Msg> second = provider.seen.get(1);
        Msg last = second.get(second.size() - 1);
        assertEquals(MessageRole.TOOL, last.getRole());
        assertEquals("call_1", last.getToolCallId(), "工具结果必须带 tool_call_id 才能对上调用");
        assertTrue(last.getContent().contains("a.txt"), "工具结果要回灌给模型：" + last.getContent());
    }

    @Test
    @DisplayName("流式事件：正文 / 思考 / 工具 / 用量 逐个抛给监听方")
    void streamEventsAreDelivered() {
        ScriptedProvider provider = new ScriptedProvider();
        provider.enqueueReasoning("先想一下");
        provider.enqueueToolCall("echo", "{\"x\":1}", "call_1");
        provider.enqueueText("好了");

        AtomicInteger executed = new AtomicInteger();
        List<String> texts = new ArrayList<String>();
        List<String> reasonings = new ArrayList<String>();
        List<String> toolCalls = new ArrayList<String>();
        List<String> toolResults = new ArrayList<String>();
        final long[] usage = {0L, 0L};

        StreamingLlmAgent agent = new StreamingLlmAgent("local", provider, "test-model", null,
                Collections.<Tool>singletonList(echoTool(executed)), 8);
        agent.streamRun(new AgentRequest(Msg.user("干活"), null, null, null, null),
                new StreamingLlmAgent.Listener() {
                    @Override
                    public void onText(String delta) {
                        texts.add(delta);
                    }

                    @Override
                    public void onReasoning(String delta) {
                        reasonings.add(delta);
                    }

                    @Override
                    public void onToolCall(String id, String name, String argumentsJson) {
                        toolCalls.add(name);
                    }

                    @Override
                    public void onToolResult(String id, String name, String content, boolean failed) {
                        toolResults.add(content);
                    }

                    @Override
                    public void onUsage(long inputTokens, long outputTokens) {
                        usage[0] = inputTokens;
                        usage[1] = outputTokens;
                    }
                },
                response -> {
                },
                error -> {
                    throw new AssertionError("不该出错: " + error);
                });

        assertEquals(Collections.singletonList("先想一下"), reasonings, "思考走独立通道");
        assertEquals(Collections.singletonList("echo"), toolCalls);
        assertEquals(1, toolResults.size());
        assertTrue(texts.contains("好了"), "正文增量要抛出来：" + texts);
        assertEquals(14L, usage[0], "用量要跨轮累计上报（两轮各 7）");
        assertEquals(6L, usage[1], "输出用量跨轮累计（两轮各 3）");
    }

    @Test
    @DisplayName("未知工具 ⇒ 错误回灌，模型有机会改口")
    void unknownToolIsFedBack() {
        ScriptedProvider provider = new ScriptedProvider();
        provider.enqueueToolCall("no_such_tool", "{}", "call_x");
        provider.enqueueText("换个方式回答");

        StreamingLlmAgent agent = new StreamingLlmAgent("local", provider, "test-model", null,
                Collections.<Tool>emptyList(), 8);
        AgentResponse response = agent.run(new AgentRequest(Msg.user("hi"), null, null, null, null));

        assertEquals("换个方式回答", response.getOutput().getContent());
        List<Msg> second = provider.seen.get(1);
        Msg last = second.get(second.size() - 1);
        assertTrue(last.getContent().contains("未知工具"), "未知工具要回灌可读错误：" + last.getContent());
    }

    @Test
    @DisplayName("取消 ⇒ STOPPED_TEXT，不再执行工具")
    void cancelStopsLoop() {
        ScriptedProvider provider = new ScriptedProvider();
        provider.enqueueToolCall("echo", "{\"x\":1}", "call_1");

        AtomicInteger executed = new AtomicInteger();
        final AtomicInteger stopped = new AtomicInteger();
        InterruptFlag interrupt = new InterruptFlag();
        interrupt.request("user pressed stop");

        StreamingLlmAgent agent = new StreamingLlmAgent("local", provider, "test-model", null,
                Collections.<Tool>singletonList(echoTool(executed)), 8,
                StreamingLlmAgent.DEFAULT_MAX_TOKENS, interrupt, 30L);
        final AgentResponse[] holder = new AgentResponse[1];
        agent.streamRun(new AgentRequest(Msg.user("hi"), null, null, null, null),
                new StreamingLlmAgent.Listener() {
                    @Override
                    public void onStopped() {
                        stopped.incrementAndGet();
                    }
                },
                response -> holder[0] = response,
                error -> {
                    throw new AssertionError("不该出错: " + error);
                });

        assertEquals(StreamingLlmAgent.STOPPED_TEXT, holder[0].getOutput().getContent());
        assertEquals(1, stopped.get());
        assertEquals(0, executed.get(), "取消后不得再执行工具");
    }

    @Test
    @DisplayName("运行中插话 ⇒ 工具调用间隙注入消息流并回调 onSteerApplied")
    void steerIsInjectedBetweenToolCalls() {
        final StreamingLlmAgent[] holder = new StreamingLlmAgent[1];
        ScriptedProvider provider = new ScriptedProvider();
        provider.enqueueToolCall("echo", "{\"x\":1}", "call_1");
        provider.enqueueText("已按插话调整");

        AtomicInteger executed = new AtomicInteger();
        StreamingLlmAgent agent = new StreamingLlmAgent("local", provider, "test-model", null,
                Collections.<Tool>singletonList(new BaseTool("echo", "回声") {
                    @Override
                    protected ToolResult doExecute(Map<String, Object> arguments) {
                        executed.incrementAndGet();
                        // 工具执行过程中用户插话
                        holder[0].steer("顺便看看 b.txt");
                        return ToolResult.text("ok");
                    }
                }), 8);
        holder[0] = agent;
        AgentResponse response = agent.run(new AgentRequest(Msg.user("读 a.txt"), null, null, null, null));

        assertEquals("已按插话调整", response.getOutput().getContent());
        assertEquals(1, executed.get());
        assertEquals(2, provider.seen.size());
        List<Msg> second = provider.seen.get(1);
        Msg last = second.get(second.size() - 1);
        assertEquals(MessageRole.USER, last.getRole(), "插话必须以 user 消息注入");
        assertEquals("顺便看看 b.txt", last.getContent());
    }

    @Test
    @DisplayName("流式监听方收到 onSteerApplied 计数")
    void steerCallbackIsDelivered() {
        final StreamingLlmAgent[] holder = new StreamingLlmAgent[1];
        ScriptedProvider provider = new ScriptedProvider();
        provider.enqueueToolCall("echo", "{\"x\":1}", "call_1");
        provider.enqueueText("done");
        final AtomicInteger steered = new AtomicInteger();
        StreamingLlmAgent agent = new StreamingLlmAgent("local", provider, "test-model", null,
                Collections.<Tool>singletonList(new BaseTool("echo", "回声") {
                    @Override
                    protected ToolResult doExecute(Map<String, Object> arguments) {
                        holder[0].steer("改一下");
                        return ToolResult.text("ok");
                    }
                }), 8);
        holder[0] = agent;
        agent.streamRun(new AgentRequest(Msg.user("hi"), null, null, null, null),
                new StreamingLlmAgent.Listener() {
                    @Override
                    public void onSteerApplied(int count) {
                        steered.addAndGet(count);
                    }
                }, null, null);
        assertEquals(1, steered.get());
    }

    // ── helpers ──

    /** 回声工具：把入参原样吐出来 */
    private static BaseTool echoTool(AtomicInteger counter) {
        return new BaseTool("echo", "回声") {
            @Override
            protected ToolResult doExecute(Map<String, Object> arguments) {
                counter.incrementAndGet();
                Map<String, Object> payload = new LinkedHashMap<String, Object>();
                payload.put("ok", true);
                payload.put("echo", String.valueOf(arguments.get("x")));
                return ToolResult.text(String.valueOf(payload));
            }
        };
    }

    /**
     * 脚本化 provider：按队列依次返回「工具调用」或「纯文本」，并遵守 kernel 的聚合块约定。
     */
    private static final class ScriptedProvider implements LlmProvider {

        private final List<Object> turns = new ArrayList<Object>();
        final List<List<Msg>> seen = new ArrayList<List<Msg>>();
        private String pendingReasoning;

        void enqueueToolCall(String name, String args, String id) {
            turns.add(new ToolCall(id, name, args));
        }

        void enqueueText(String text) {
            turns.add(text);
        }

        /** 思考增量：挂到<b>下一轮</b>（与工具调用同一轮） */
        void enqueueReasoning(String reasoning) {
            pendingReasoning = reasoning;
        }

        @Override
        public String name() {
            return "scripted";
        }

        @Override
        public List<Model> listModels() {
            return Collections.emptyList();
        }

        @Override
        public boolean supportsModel(String modelId) {
            return true;
        }

        @Override
        public ChatCompletionsResponse chat(ChatCompletionsRequest request) {
            seen.add(new ArrayList<Msg>(request.getMessages()));
            Object turn = turns.remove(0);
            if (turn instanceof ToolCall) {
                ToolCall call = (ToolCall) turn;
                return new ChatCompletionsResponse("id", request.getModel(),
                        Collections.singletonList(new ChatCompletionsResponse.Choice(0, "",
                                Collections.singletonList(call), "tool_calls")),
                        new TokenUsage(7L, 3L, 10L), "tool_calls",
                        Collections.<String, Object>emptyMap());
            }
            String text = turn instanceof String[] ? "" : (String) turn;
            return new ChatCompletionsResponse("id", request.getModel(),
                    Collections.singletonList(new ChatCompletionsResponse.Choice(0, text,
                            Collections.<ToolCall>emptyList(), "stop")),
                    new TokenUsage(7L, 3L, 10L), "stop",
                    Collections.<String, Object>emptyMap());
        }

        @Override
        public void streamChat(ChatCompletionsRequest request,
                               Consumer<ChatCompletionsResponse> onChunk,
                               Consumer<Throwable> onError) {
            streamChat(request, onChunk, onError, null);
        }

        @Override
        public void streamChat(ChatCompletionsRequest request,
                               Consumer<ChatCompletionsResponse> onChunk,
                               Consumer<Throwable> onError, Runnable onComplete) {
            seen.add(new ArrayList<Msg>(request.getMessages()));
            Object turn = turns.remove(0);
            if (pendingReasoning != null) {
                String reasoning = pendingReasoning;
                pendingReasoning = null;
                onChunk.accept(new ChatCompletionsResponse("id", request.getModel(),
                        Collections.singletonList(new ChatCompletionsResponse.Choice(0, "", reasoning,
                                Collections.<ToolCall>emptyList(), null)),
                        TokenUsage.empty(), null,
                        Collections.<String, Object>emptyMap()));
            }
            if (turn instanceof ToolCall) {
                ToolCall call = (ToolCall) turn;
                // 聚合块：providerMetadata.aggregate=true ⇒ 工具调用是整轮完整的
                onChunk.accept(new ChatCompletionsResponse("id", request.getModel(),
                        Collections.singletonList(new ChatCompletionsResponse.Choice(0, "",
                                Collections.singletonList(call), "tool_calls")),
                        new TokenUsage(7L, 3L, 10L), "tool_calls",
                        Collections.<String, Object>singletonMap(
                                ChatCompletionsResponse.METADATA_AGGREGATE, Boolean.TRUE)));
            } else {
                onChunk.accept(new ChatCompletionsResponse("id", request.getModel(),
                        Collections.singletonList(new ChatCompletionsResponse.Choice(0, (String) turn,
                                Collections.<ToolCall>emptyList(), null)),
                        new TokenUsage(7L, 3L, 10L), "stop",
                        Collections.<String, Object>emptyMap()));
            }
            if (onComplete != null) {
                onComplete.run();
            }
        }
    }
}
