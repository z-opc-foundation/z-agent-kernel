package com.zifang.z.agent.kernel.app.agent;

import com.zifang.util.json.JsonUtil;
import com.zifang.util.core.lang.StringUtil;
import com.zifang.z.agent.kernel.agent.Agent;
import com.zifang.z.agent.kernel.agent.AgentRequest;
import com.zifang.z.agent.kernel.agent.AgentResponse;
import com.zifang.z.agent.kernel.agent.InterruptFlag;
import com.zifang.z.agent.kernel.agent.IterationBudget;
import com.zifang.z.agent.kernel.agent.SteerQueue;
import com.zifang.z.agent.kernel.llm.ChatCompletionsRequest;
import com.zifang.z.agent.kernel.llm.ChatCompletionsResponse;
import com.zifang.z.agent.kernel.llm.LlmProvider;
import com.zifang.z.agent.kernel.message.MessageType;
import com.zifang.z.agent.kernel.message.Msg;
import com.zifang.z.agent.kernel.message.ToolCall;
import com.zifang.z.agent.kernel.tool.Tool;
import com.zifang.z.agent.kernel.tool.ToolResult;
import com.zifang.z.agent.kernel.types.MessageRole;
import com.zifang.z.agent.kernel.types.TokenUsage;

import java.util.ArrayList;
import java.util.Collections;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * kernel 的<b>流式</b> LLM agent —— 带工具调用循环，且把过程<b>逐事件</b>抛给上层。
 *
 * <p>与 {@link LlmAgent} 的分工：
 * <ul>
 *   <li>{@link LlmAgent}：<b>同步</b>版，一次 {@code provider.chat} 一轮，最后给一条结果；</li>
 *   <li>本类：<b>流式</b>版，逐 token 吐正文、逐段吐思考、逐个吐工具调用/结果、给用量；
 *       上层可以把这些事件直接映射成 SSE 帧或 UI 卡片。</li>
 * </ul>
 *
 * <p><b>为什么需要它</b>：工具调用是<b>协议能力</b>（模型回 {@code tool_calls} → 执行 → 结果回灌 → 再问模型），
 * 这套语义必须只有一份实现。协议解析归 {@code kernel-llm}（provider），
 * 循环与事件语义归本类；业务侧只负责<b>装配工具</b>与<b>把事件翻译成自己的形态</b>。
 *
 * <p><b>循环形状</b>（受 {@link IterationBudget} 约束，不会无限调模型）：
 * <pre>
 *   msgs = [system?] + request.history + [request.input]
 *   while budget.canCall():
 *       中断标记命中 ⇒ 收尾（onStopped）
 *       resp = provider.streamChat(model, msgs, tools)
 *       没有 toolCalls → 收工, 本轮正文就是 output
 *       有 toolCalls   → 回灌 assistant 消息 + 每个调用的 toolResult, 继续下一轮
 * </pre>
 *
 * <p><b>取消</b>：协作式（{@link InterruptFlag}），在<b>轮次边界</b>与<b>工具执行前</b>检查，
 * 不强杀线程 —— 与 kernel 其它中断语义一致（见 {@code InterruptFlag} 的说明）。
 *
 * <p><b>错误处理</b>：未知工具 / 入参非法 / 工具抛异常 ⇒ 折成错误文本<b>回灌给模型</b>让它自纠，
 * 而不是打断整轮（抛出去整轮就废了，模型没有机会换路）。
 */
public class StreamingLlmAgent implements Agent {

    /** 回合被取消时的收尾文本 */
    public static final String STOPPED_TEXT = "已停止生成";

    /** 默认 token 上限（与 {@link LlmAgent} 同口径） */
    public static final long DEFAULT_MAX_TOKENS = LlmAgent.DEFAULT_MAX_TOKENS;

    /** 单轮模型调用等待上限（秒）：SSE 卡死时的兜底 */
    private static final long DEFAULT_TURN_TIMEOUT_SECONDS = 300L;

    /**
     * 回合事件监听 —— 上层把这里的事件翻译成自己的形态（SSE 帧 / UI 卡片 / 埋点）。
     */
    public interface Listener {
        default void onText(String delta) {
        }

        default void onReasoning(String delta) {
        }

        /** 工具开始执行（入参已收集齐） */
        default void onToolCall(String id, String name, String argumentsJson) {
        }

        /** 工具执行完毕（content 为回灌模型的正文） */
        default void onToolResult(String id, String name, String content, boolean failed) {
        }

        /** 本轮累计 token 用量（工具环多轮调用求和，回合收尾时给一次） */
        default void onUsage(long inputTokens, long outputTokens) {
        }

        /** 回合被用户停止（不再回灌、也不再执行后续工具） */
        default void onStopped() {
        }

        /** 用户插话已注入消息流（count 为本批注入条数） */
        default void onSteerApplied(int count) {
        }
    }

    private final String name;
    private final LlmProvider provider;
    private final String model;
    private final String systemPrompt;
    private final List<Tool> tools;
    private final int maxSteps;
    private final long maxTokens;
    private final InterruptFlag interrupt;
    private final long turnTimeoutSeconds;
    /** 采样温度（可空 = 用上游默认）；业务侧按需设置 */
    private volatile Double temperature;
    /** 运行中插话队列：工具调用间隙注入，不打断当前回合 */
    private final SteerQueue steer = new SteerQueue();

    public StreamingLlmAgent(String name, LlmProvider provider, String model, String systemPrompt,
                             List<Tool> tools, int maxSteps) {
        this(name, provider, model, systemPrompt, tools, maxSteps, DEFAULT_MAX_TOKENS, null,
                DEFAULT_TURN_TIMEOUT_SECONDS);
    }

    public StreamingLlmAgent(String name, LlmProvider provider, String model, String systemPrompt,
                             List<Tool> tools, int maxSteps, long maxTokens,
                             InterruptFlag interrupt, long turnTimeoutSeconds) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("agent name must not be empty");
        }
        if (provider == null) {
            throw new IllegalArgumentException("llm provider must not be null");
        }
        if (model == null || model.isEmpty()) {
            throw new IllegalArgumentException("model must not be empty");
        }
        if (maxTokens <= 0) {
            throw new IllegalArgumentException("maxTokens must be positive (0 means budget already exhausted)");
        }
        this.name = name;
        this.provider = provider;
        this.model = model;
        this.systemPrompt = systemPrompt;
        this.tools = tools == null ? Collections.<Tool>emptyList()
                : Collections.unmodifiableList(new ArrayList<Tool>(tools));
        this.maxSteps = maxSteps <= 0 ? 4 : maxSteps;
        this.maxTokens = maxTokens;
        this.interrupt = interrupt;
        this.turnTimeoutSeconds = turnTimeoutSeconds <= 0 ? DEFAULT_TURN_TIMEOUT_SECONDS : turnTimeoutSeconds;
    }

    @Override
    public String getName() {
        return name;
    }

    public List<Tool> getTools() {
        return tools;
    }

    /** 运行中插话：文本入队，下一次工具调用返回后以 user 消息注入消息流。 */
    public void steer(String text) {
        steer.add(text);
    }

    /** 设置采样温度（null = 用上游默认）；须在 run/streamRun 之前设置 */
    public void setTemperature(Double temperature) {
        this.temperature = temperature;
    }

    public String getModel() {
        return model;
    }

    public String getSystemPrompt() {
        return systemPrompt;
    }

    @Override
    public AgentResponse run(AgentRequest request) {
        return drive(request, null, new TurnSource() {
            @Override
            public Turn next(List<Msg> msgs, Listener l) {
                return callModelSync(msgs, l);
            }
        });
    }

    @Override
    public void streamRun(AgentRequest request, Consumer<AgentResponse.Step> onStep,
                          Consumer<AgentResponse> onComplete, Consumer<Throwable> onError) {
        streamRun(request, new Listener() {
            @Override
            public void onToolCall(String id, String toolName, String argumentsJson) {
                // 步骤级视图：工具调用即一个 step 的 action
                if (onStep != null) {
                    onStep.accept(new AgentResponse.Step(0, "tool",
                            Msg.assistant(toolName + "(" + argumentsJson + ")"), null, null, 0L));
                }
            }
        }, onComplete, onError);
    }

    /**
     * 流式执行 —— 逐事件抛给 {@code listener}。
     */
    public void streamRun(AgentRequest request, Listener listener,
                          Consumer<AgentResponse> onComplete, Consumer<Throwable> onError) {
        try {
            AgentResponse response = drive(request, listener, new TurnSource() {
                @Override
                public Turn next(List<Msg> msgs, Listener l) {
                    return callModelStreaming(msgs, l);
                }
            });
            if (onComplete != null) {
                onComplete.accept(response);
            }
        } catch (RuntimeException e) {
            if (onError != null) {
                onError.accept(e);
            } else {
                throw e;
            }
        }
    }

    /** 一轮模型调用的取数方式（同步 chat / 流式 chat） */
    private interface TurnSource {
        Turn next(List<Msg> msgs, Listener l);
    }

    private AgentResponse drive(AgentRequest request, Listener listener, TurnSource source) {
        Listener l = listener != null ? listener : new Listener() {
        };
        IterationBudget budget = new IterationBudget(maxSteps, maxTokens);
        List<Msg> msgs = seed(request);
        List<AgentResponse.Step> steps = new ArrayList<AgentResponse.Step>();
        long prompt = 0L;
        long completion = 0L;
        String finishReason = "max_steps";
        Msg output = null;

        while (budget.canCall()) {
            if (interrupted()) {
                l.onStopped();
                finishReason = "stopped";
                output = Msg.assistant(STOPPED_TEXT);
                break;
            }
            budget.onCall();
            Turn turn = source.next(msgs, l);
            prompt += turn.promptTokens;
            completion += turn.completionTokens;
            budget.recordTokens(turn.promptTokens, turn.completionTokens);
            if (turn.error != null) {
                throw turn.error instanceof RuntimeException
                        ? (RuntimeException) turn.error
                        : new IllegalStateException(turn.error.getMessage(), turn.error);
            }
            if (turn.toolCalls.isEmpty()) {
                output = Msg.assistant(turn.text.toString());
                finishReason = "completed";
                break;
            }

            msgs.add(new Msg(MessageRole.ASSISTANT, null, turn.text.toString(), MessageType.TOOL_CALL,
                    null, turn.toolCalls, Collections.<String, Object>emptyMap()));

            List<String> observations = new ArrayList<String>();
            boolean stopped = false;
            for (ToolCall call : turn.toolCalls) {
                if (interrupted()) {
                    l.onStopped();
                    stopped = true;
                    break;
                }
                l.onToolCall(call.getId(), call.getName(), call.getArgumentsJson());
                Executed executed = invoke(call);
                l.onToolResult(call.getId(), call.getName(), executed.content, executed.failed);
                msgs.add(Msg.toolResult(call.getId(), executed.content));
                observations.add(executed.content);
            }
            if (stopped) {
                finishReason = "stopped";
                output = Msg.assistant(STOPPED_TEXT);
                break;
            }
            List<String> steered = steer.drain();
            if (!steered.isEmpty()) {
                for (String text : steered) {
                    msgs.add(Msg.user(text));
                }
                l.onSteerApplied(steered.size());
            }
            AgentResponse.Step step = new AgentResponse.Step(steps.size(), "tool",
                    Msg.assistant(turn.text.toString()), null, Msg.user(join(observations)), 0L);
            steps.add(step);
        }

        if (output == null) {
            output = Msg.assistant("");
        }
        l.onUsage(prompt, completion);
        return new AgentResponse(output, steps,
                new TokenUsage(prompt, completion, prompt + completion), finishReason, null, null);
    }

    /**
     * 一轮模型调用（同步）：{@code provider.chat} 一次拿整轮结果。
     */
    private Turn callModelSync(List<Msg> msgs, Listener l) {
        Turn turn = new Turn();
        ChatCompletionsResponse response = provider.chat(
                new ChatCompletionsRequest(model, msgs, tools, temperature, null, null, false, null));
        TokenUsage usage = response.getUsage();
        if (usage != null) {
            turn.promptTokens = usage.getPromptTokens();
            turn.completionTokens = usage.getCompletionTokens();
        }
        for (ChatCompletionsResponse.Choice c : response.getChoices()) {
            if (c.getContent() != null && !c.getContent().isEmpty()) {
                turn.text.append(c.getContent());
                l.onText(c.getContent());
            }
            if (c.getReasoning() != null && !c.getReasoning().isEmpty()) {
                l.onReasoning(c.getReasoning());
            }
            if (!c.getToolCalls().isEmpty()) {
                turn.toolCalls = c.getToolCalls();
            }
        }
        return turn;
    }

    /**
     * 一轮模型调用（流式）：流式消费，阻塞到本轮结束（provider 的 SSE 在别的线程吐 chunk）。
     */
    private Turn callModelStreaming(List<Msg> msgs, Listener l) {
        final Turn turn = new Turn();
        final CountDownLatch done = new CountDownLatch(1);
        provider.streamChat(new ChatCompletionsRequest(model, msgs, tools, temperature, null, null, true, null),
                chunk -> {
                    TokenUsage usage = chunk.getUsage();
                    if (usage != null && (usage.getPromptTokens() > 0 || usage.getCompletionTokens() > 0)) {
                        turn.promptTokens = usage.getPromptTokens();
                        turn.completionTokens = usage.getCompletionTokens();
                    }
                    for (ChatCompletionsResponse.Choice c : chunk.getChoices()) {
                        if (c.getContent() != null && !c.getContent().isEmpty()) {
                            turn.text.append(c.getContent());
                            l.onText(c.getContent());
                        }
                        if (c.getReasoning() != null && !c.getReasoning().isEmpty()) {
                            l.onReasoning(c.getReasoning());
                        }
                        if (isAggregate(chunk) && !c.getToolCalls().isEmpty()) {
                            turn.toolCalls = c.getToolCalls();
                        }
                    }
                },
                error -> {
                    turn.error = error;
                    done.countDown();
                },
                done::countDown);
        try {
            if (!done.await(turnTimeoutSeconds, TimeUnit.SECONDS)) {
                turn.error = new IllegalStateException("LLM turn timed out after " + turnTimeoutSeconds + "s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            turn.error = new IllegalStateException("LLM turn interrupted", e);
        }
        return turn;
    }

    /**
     * 聚合块判定：provider 在流末补发的那块（{@code providerMetadata.aggregate=true}），
     * 其 {@code toolCalls} 是整轮完整调用；增量块里的只是分片，不能拿去执行。
     */
    private static boolean isAggregate(ChatCompletionsResponse chunk) {
        Map<String, Object> metadata = chunk.getProviderMetadata();
        return metadata != null && Boolean.TRUE.equals(metadata.get(ChatCompletionsResponse.METADATA_AGGREGATE));
    }

    private boolean interrupted() {
        return interrupt != null && interrupt.isInterrupted();
    }

    private List<Msg> seed(AgentRequest request) {
        List<Msg> msgs = new ArrayList<Msg>();
        String system = request.getSystemPrompt() != null ? request.getSystemPrompt() : systemPrompt;
        if (system != null && !system.isEmpty()) {
            msgs.add(Msg.system(system));
        }
        if (request.getHistory() != null) {
            msgs.addAll(request.getHistory());
        }
        if (request.getInput() != null) {
            msgs.add(request.getInput());
        }
        return mergeLeadingSystem(msgs);
    }

    /**
     * 把开头连续的 system 消息合并成一条。
     *
     * <p>部分 OpenAI 兼容上游（如 vLLM 系）只容忍「最前一条 system」，
     * 见到第二条 system 直接 400 "System message must be at the beginning."
     * 业务仓习惯把主提示/任务清单/工作目录等拆成多条 system，这里统一压平成一条，
     * 用空行分隔，语义不变。非开头的 system（罕见）不动，交上游裁决。
     */
    private static List<Msg> mergeLeadingSystem(List<Msg> msgs) {
        int leading = 0;
        while (leading < msgs.size() && msgs.get(leading).getRole() == MessageRole.SYSTEM) {
            leading++;
        }
        if (leading <= 1) {
            return msgs;
        }
        StringBuilder merged = new StringBuilder();
        for (int i = 0; i < leading; i++) {
            String content = msgs.get(i).getContent();
            if (content == null || content.isEmpty()) {
                continue;
            }
            if (merged.length() > 0) {
                merged.append("\n\n");
            }
            merged.append(content);
        }
        List<Msg> out = new ArrayList<Msg>(msgs.size());
        out.add(Msg.system(merged.toString()));
        out.addAll(msgs.subList(leading, msgs.size()));
        return out;
    }

    /**
     * 执行一次工具调用。
     *
     * <p>成功 ⇒ 回灌<b>工具原始输出</b>；失败（未知工具 / 入参非法 / 抛异常）⇒ 回灌可读错误文本，
     * 让模型有机会改口重选。
     */
    private Executed invoke(ToolCall call) {
        Tool tool = findTool(call.getName());
        if (tool == null) {
            return new Executed("未知工具: " + call.getName()
                    + "。可用工具以本轮 tools 清单为准，不要自行编造。", true);
        }
        Map<String, Object> args;
        String raw = call.getArgumentsJson();
        String trimmed = StringUtil.trimToEmpty(raw);
        if (trimmed.isEmpty()) {
            args = Collections.emptyMap();
        } else if (!trimmed.startsWith("{")) {
            return new Executed("工具入参不是 JSON 对象: " + raw, true);
        } else {
            try {
                Map<String, Object> parsed = JsonUtil.parseToMap(trimmed);
                if (parsed == null || parsed.isEmpty()) {
                    return new Executed("工具入参不是 JSON 对象: " + raw, true);
                }
                args = parsed;
            } catch (RuntimeException e) {
                return new Executed("工具入参 JSON 解析失败: " + e.getMessage() + "；原始入参=" + raw, true);
            }
        }
        try {
            ToolResult result = tool.execute(args);
            String content = result.getContent() == null ? "" : result.getContent();
            return new Executed(content, result.isError());
        } catch (RuntimeException e) {
            return new Executed("工具执行异常: " + e.getMessage(), true);
        }
    }

    private Tool findTool(String toolName) {
        for (Tool tool : tools) {
            if (tool.getName().equals(toolName)) {
                return tool;
            }
        }
        return null;
    }

    private static String join(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (sb.length() > 0) {
                sb.append("\n");
            }
            sb.append(part);
        }
        return sb.toString();
    }

    @Override
    public void reset() {
        // 无会话状态: 每次执行的上下文都在方法局部, 天然干净
    }

    /** 一轮模型调用的聚合结果 */
    private static final class Turn {
        private final StringBuilder text = new StringBuilder();
        private List<ToolCall> toolCalls = Collections.emptyList();
        private Throwable error;
        private long promptTokens;
        private long completionTokens;
    }

    /** 单次工具执行的结果 */
    private static final class Executed {
        private final String content;
        private final boolean failed;

        private Executed(String content, boolean failed) {
            this.content = content;
            this.failed = failed;
        }
    }
}
