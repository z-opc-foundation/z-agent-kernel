package com.zifang.z.agent.kernel.llm.provider;

import com.zifang.util.json.JsonCursor;
import com.zifang.util.json.JsonUtil;
import com.zifang.z.agent.kernel.llm.ChatCompletionsRequest;
import com.zifang.z.agent.kernel.llm.ChatCompletionsResponse;
import com.zifang.z.agent.kernel.llm.LlmProvider;
import com.zifang.z.agent.kernel.llm.Model;
import com.zifang.z.agent.kernel.llm.support.LlmException;
import com.zifang.z.agent.kernel.llm.support.LlmHttp;
import com.zifang.z.agent.kernel.llm.support.ThinkingTagSplitter;
import com.zifang.z.agent.kernel.message.Msg;
import com.zifang.z.agent.kernel.message.ToolCall;
import com.zifang.z.agent.kernel.types.MessageRole;
import com.zifang.z.agent.kernel.types.TokenUsage;
import okhttp3.Headers;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * OpenAI Chat Completions provider. 也作为 DeepSeek / Qwen 等 OpenAI 兼容协议的基类参考.
 *
 * <p>默认 base URL: https://api.openai.com/v1
 */
public class OpenAIProvider implements LlmProvider {

    public static final String DEFAULT_BASE_URL = "https://api.openai.com/v1";

    private final String apiKey;
    private final String apiBase;
    private final LlmHttp http;

    public OpenAIProvider(String apiKey) {
        this(apiKey, DEFAULT_BASE_URL);
    }

    public OpenAIProvider(String apiKey, String apiBase) {
        this.apiKey = apiKey;
        this.apiBase = apiBase == null || apiBase.isEmpty() ? DEFAULT_BASE_URL : apiBase;
        this.http = new LlmHttp();
    }

    @Override
    public String name() {
        return "openai";
    }

    @Override
    public List<Model> listModels() {
        List<Model> out = new ArrayList<>();
        out.add(new Model("gpt-4o", "GPT-4o", "openai",
                Arrays.asList(Model.Capability.CHAT, Model.Capability.STREAM, Model.Capability.TOOLS, Model.Capability.VISION, Model.Capability.JSON_MODE),
                128000L, 16384L));
        out.add(new Model("gpt-4o-mini", "GPT-4o mini", "openai",
                Arrays.asList(Model.Capability.CHAT, Model.Capability.STREAM, Model.Capability.TOOLS, Model.Capability.VISION, Model.Capability.JSON_MODE),
                128000L, 16384L));
        out.add(new Model("o1", "o1", "openai",
                Arrays.asList(Model.Capability.CHAT, Model.Capability.STREAM, Model.Capability.TOOLS),
                200000L, 100000L));
        out.add(new Model("o1-mini", "o1-mini", "openai",
                Arrays.asList(Model.Capability.CHAT, Model.Capability.STREAM, Model.Capability.TOOLS),
                128000L, 65536L));
        out.add(new Model("o3-mini", "o3-mini", "openai",
                Arrays.asList(Model.Capability.CHAT, Model.Capability.STREAM, Model.Capability.TOOLS),
                200000L, 100000L));
        out.add(new Model("gpt-4-turbo", "GPT-4 Turbo", "openai",
                Arrays.asList(Model.Capability.CHAT, Model.Capability.STREAM, Model.Capability.TOOLS, Model.Capability.VISION),
                128000L, 4096L));
        return out;
    }

    @Override
    public boolean supportsModel(String modelId) {
        if (modelId == null) return false;
        String m = modelId.toLowerCase();
        return m.startsWith("gpt-") || m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4") || m.startsWith("chatgpt-");
    }

    @Override
    public ChatCompletionsResponse chat(ChatCompletionsRequest request) {
        Map<String, Object> body = buildRequestBody(request, false);
        String raw = http.postJson(apiBase + "/chat/completions", authHeaders(), body);
        return parseResponse(raw);
    }

    @Override
    public void streamChat(ChatCompletionsRequest request, Consumer<ChatCompletionsResponse> onChunk, Consumer<Throwable> onError) {
        streamChat(request, onChunk, onError, () -> { });
    }

    @Override
    public void streamChat(ChatCompletionsRequest request, Consumer<ChatCompletionsResponse> onChunk,
                           Consumer<Throwable> onError, Runnable onComplete) {
        Map<String, Object> body = buildRequestBody(request, true);
        streamWithFallback(body, onChunk, onError, onComplete, true);
    }

    /**
     * 发流式请求；若上游不认 {@code stream_options}（4xx 且报文提到它），
     * 去掉该参数重发一次（宁可丢 usage，也不能整轮失败）。
     */
    private void streamWithFallback(Map<String, Object> body,
                                    Consumer<ChatCompletionsResponse> onChunk,
                                    Consumer<Throwable> onError,
                                    Runnable onComplete,
                                    boolean allowFallback) {
        StreamState state = new StreamState();
        boolean[] failed = {false};
        http.postJsonStream(apiBase + "/chat/completions", authHeaders(), body,
                line -> {
                    if ("[DONE]".equals(line)) return;
                    ChatCompletionsResponse chunk = parseStreamChunk(line, state.calls);
                    if (chunk == null) return;
                    state.id = chunk.getId() != null ? chunk.getId() : state.id;
                    state.model = chunk.getModel() != null ? chunk.getModel() : state.model;
                    TokenUsage usage = chunk.getUsage();
                    if (usage != null && (usage.getPromptTokens() > 0 || usage.getCompletionTokens() > 0)) {
                        state.promptTokens = usage.getPromptTokens();
                        state.completionTokens = usage.getCompletionTokens();
                        state.cacheReadTokens = usage.getCacheReadTokens();
                    }
                    for (ChatCompletionsResponse.Choice c : chunk.getChoices()) {
                        if (c.getFinishReason() != null && !c.getFinishReason().isEmpty()) {
                            state.finishReason = c.getFinishReason();
                        }
                        // 正文里可能混着裸思考标签 ⇒ 分流走思考通道，正文流恒为纯正文
                        ThinkingTagSplitter.Split split = state.splitter.split(c.getContent());
                        if (split.hasText()) {
                            emit(onChunk, state, split.getText(), "", Collections.<ToolCall>emptyList(), null);
                        }
                        if (split.hasReasoning()) {
                            emit(onChunk, state, "", split.getReasoning(), Collections.<ToolCall>emptyList(), null);
                        }
                        if (c.getReasoning() != null && !c.getReasoning().isEmpty()) {
                            emit(onChunk, state, "", c.getReasoning(), Collections.<ToolCall>emptyList(), null);
                        }
                    }
                },
                err -> {
                    // 上游不认 stream_options → 去掉重发一次；其余错误直接上报
                    if (allowFallback && body.containsKey("stream_options")
                            && mentionsStreamOptions(err)) {
                        Map<String, Object> retryBody = new LinkedHashMap<>(body);
                        retryBody.remove("stream_options");
                        streamWithFallback(retryBody, onChunk, onError, onComplete, false);
                        return;
                    }
                    onError.accept(err);
                },
                () -> {
                    // 流末收尾：切分器残片归位 + 补一个「聚合块」
                    ThinkingTagSplitter.Split tail = state.splitter.flush();
                    if (tail.hasText()) {
                        emit(onChunk, state, tail.getText(), "", Collections.<ToolCall>emptyList(), null);
                    }
                    if (tail.hasReasoning()) {
                        emit(onChunk, state, "", tail.getReasoning(), Collections.<ToolCall>emptyList(), null);
                    }
                    List<ToolCall> calls = state.calls.toList();
                    String reason = calls.isEmpty()
                            ? (state.finishReason == null || state.finishReason.isEmpty() ? "stop" : state.finishReason)
                            : "tool_calls";
                    ChatCompletionsResponse aggregate = new ChatCompletionsResponse(
                            state.id, state.model,
                            Collections.singletonList(new ChatCompletionsResponse.Choice(0, "", "", calls, reason)),
                            new TokenUsage(state.promptTokens, state.completionTokens,
                                    state.promptTokens + state.completionTokens,
                                    state.cacheReadTokens, 0L),
                            reason,
                            Collections.<String, Object>singletonMap(ChatCompletionsResponse.METADATA_AGGREGATE, Boolean.TRUE));
                    onChunk.accept(aggregate);
                    if (onComplete != null) {
                        onComplete.run();
                    }
                });
    }

    /** 错误报文是否指向 stream_options（说明上游不认这个参数） */
    private static boolean mentionsStreamOptions(Throwable err) {
        Throwable cur = err;
        while (cur != null) {
            String msg = cur.getMessage();
            if (msg != null && msg.contains("stream_options")) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static void emit(Consumer<ChatCompletionsResponse> onChunk, StreamState state,                              String content, String reasoning, List<ToolCall> toolCalls, String finishReason) {
        onChunk.accept(new ChatCompletionsResponse(state.id, state.model,
                Collections.singletonList(new ChatCompletionsResponse.Choice(0, content, reasoning, toolCalls, finishReason)),
                TokenUsage.empty(), finishReason, Collections.<String, Object>emptyMap()));
    }

    /**
     * 单条流的累积状态（tool_calls 分片按 index 归并 + 思考切分器）。
     *
     * <p>⚠ 每条流一个实例：切分器与分片归并都是有状态的。
     */
    static final class StreamState {
        final ThinkingTagSplitter splitter = new ThinkingTagSplitter();
        final ToolCallAccumulator calls = new ToolCallAccumulator();
        String id;
        String model;
        String finishReason;
        long promptTokens;
        long completionTokens;
        long cacheReadTokens;
    }

    /**
     * tool_calls 分片归并：OpenAI 协议里同一次调用的 name/arguments 会分多个 chunk 到达，
     * 用 {@code index} 归并（并行多个调用时 arguments 会交错，只按顺序拼会串味）。
     */
    static final class ToolCallAccumulator {
        private final java.util.TreeMap<Integer, StringBuilder> arguments =
                new java.util.TreeMap<Integer, StringBuilder>();
        private final java.util.TreeMap<Integer, String> ids = new java.util.TreeMap<Integer, String>();
        private final java.util.TreeMap<Integer, String> names = new java.util.TreeMap<Integer, String>();

        void accept(int index, String id, String name, String args) {
            if (id != null && !id.isEmpty()) {
                ids.put(index, id);
            }
            if (name != null && !name.isEmpty()) {
                String prev = names.get(index);
                names.put(index, prev == null || prev.isEmpty() ? name : prev + name);
            }
            if (args != null && !args.isEmpty()) {
                StringBuilder buf = arguments.get(index);
                if (buf == null) {
                    buf = new StringBuilder();
                    arguments.put(index, buf);
                }
                buf.append(args);
            }
        }

        List<ToolCall> toList() {
            List<ToolCall> out = new java.util.ArrayList<ToolCall>();
            int seq = 0;
            for (java.util.Map.Entry<Integer, StringBuilder> entry : arguments.entrySet()) {
                int index = entry.getKey();
                String name = names.get(index);
                if (name == null || name.isEmpty()) {
                    continue;
                }
                String id = ids.get(index);
                out.add(new ToolCall(id == null || id.isEmpty() ? "call_" + (seq++) : id,
                        name, entry.getValue().toString()));
            }
            return out;
        }
    }

    /**
     * 解析 OpenAI 兼容协议的单条 SSE 数据行. 返回的 ChatCompletionsResponse 表示这一个增量 chunk.
     * <p>OpenAI 格式: data: {"id":..., "choices":[{"delta":{"role":..., "content":..., "reasoning_content":..., "tool_calls":[...]}}]}
     *
     * @param calls 分片归并器（可为 null ⇒ 不归并，逐行原样返回 tool_calls）
     */
    protected ChatCompletionsResponse parseStreamChunk(String line) {
        return parseStreamChunk(line, null);
    }

    protected ChatCompletionsResponse parseStreamChunk(String line, ToolCallAccumulator calls) {
        try {
            JsonCursor root = JsonCursor.of(JsonUtil.parse(line));
            String error = errorFrameText(root);
            if (error != null) {
                throw new LlmException(name(), "provider error frame: " + error);
            }
            String id = textOrNull(root, "id");
            String model = textOrNull(root, "model");
            JsonCursor arr = root.path("choices");
            List<ChatCompletionsResponse.Choice> choices = new ArrayList<>();
            String finish = null;
            TokenUsage usage = TokenUsage.empty();
            JsonCursor usageNode = root.path("usage");
            if (usageNode.isObject() && usageNode.size() > 0) {
                JsonCursor details = usageNode.path("prompt_tokens_details");
                usage = new TokenUsage(
                        usageNode.path("prompt_tokens").asLong(0L),
                        usageNode.path("completion_tokens").asLong(0L),
                        usageNode.path("total_tokens").asLong(0L),
                        details.isObject() ? details.path("cached_tokens").asLong(0L) : 0L,
                        0L);
            }
            for (int i = 0; i < arr.size(); i++) {
                JsonCursor c = arr.at(i);
                JsonCursor delta = c.path("delta");
                StringBuilder contentBuf = new StringBuilder();
                if (delta.has("content") && !delta.path("content").isNull()) {
                    contentBuf.append(delta.path("content").asText());
                }
                String reasoning = textOrNull(delta, "reasoning_content");
                List<ToolCall> tcs = new ArrayList<>();
                JsonCursor tcArr = delta.path("tool_calls");
                if (tcArr.isArray()) {
                    int seq = 0;
                    for (JsonCursor t : tcArr.elements()) {
                        JsonCursor fn = t.path("function");
                        String args = textOrNull(fn, "arguments");
                        String callId = textOrNull(t, "id");
                        String callName = textOrNull(fn, "name");
                        if (calls != null) {
                            int index = (int) t.path("index").asLong(seq);
                            calls.accept(index, callId, callName, args);
                        } else {
                            tcs.add(new ToolCall(callId, callName, args == null ? "{}" : args));
                        }
                        seq++;
                    }
                }
                String fr = textOrNull(c, "finish_reason");
                if (fr != null) finish = fr;
                choices.add(new ChatCompletionsResponse.Choice(i, contentBuf.toString(), reasoning, tcs, fr));
            }
            return new ChatCompletionsResponse(id, model, choices, usage, finish, java.util.Collections.emptyMap());
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw new LlmException(name(), "parseStreamChunk failed: " + line, e);
        }
    }

    /**
     * 网关错误帧 {@code {"error":{...}}} 的可读文案（无错误帧返回 null）。
     */
    protected static String errorFrameText(JsonCursor root) {
        JsonCursor error = root.path("error");
        if (error.isMissing() || error.isNull()) {
            return null;
        }
        if (error.isObject()) {
            String message = textOrNull(error, "message");
            if (message != null && !message.isEmpty()) {
                return message;
            }
            String type = textOrNull(error, "type");
            return type != null && !type.isEmpty() ? type : "上游返回错误帧";
        }
        String text = error.isScalar() ? error.asText() : null;
        return text != null && !text.isEmpty() ? text : "上游返回错误帧";
    }

    // ---- 内部 helper ----

    protected Headers authHeaders() {
        return new Headers.Builder()
                .add("Authorization", "Bearer " + apiKey)
                .add("Content-Type", "application/json")
                .build();
    }

    protected Map<String, Object> buildRequestBody(ChatCompletionsRequest request, boolean stream) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", request.getModel());
        body.put("messages", toOpenAIMessages(request.getMessages()));
        if (request.getTools() != null && !request.getTools().isEmpty()) {
            body.put("tools", toOpenAITools(request.getTools()));
        }
        if (request.getTemperature() != null) body.put("temperature", request.getTemperature());
        if (request.getTopP() != null) body.put("top_p", request.getTopP());
        if (request.getMaxTokens() != null) body.put("max_tokens", request.getMaxTokens());
        if (stream) {
            body.put("stream", true);
            // 流式要拿到 usage：OpenAI 兼容上游（vLLM 系）默认不在流里回 usage，
            // 需显式 stream_options.include_usage=true，否则末帧无 usage 字段。
            // 用 providerParams 兜底覆盖（若调用方自己传了 stream_options 则不覆盖）。
            if (!body.containsKey("stream_options")) {
                Map<String, Object> streamOptions = new LinkedHashMap<>();
                streamOptions.put("include_usage", true);
                body.put("stream_options", streamOptions);
            }
        }
        if (request.getProviderParams() != null && !request.getProviderParams().isEmpty()) {
            body.putAll(request.getProviderParams());
        }
        return body;
    }

    protected List<Map<String, Object>> toOpenAIMessages(List<Msg> msgs) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Msg m : msgs) {
            Map<String, Object> om = new LinkedHashMap<>();
            om.put("role", toOpenAIRole(m.getRole()));
            if (m.getName() != null) om.put("name", m.getName());
            if (m.getRole() == MessageRole.TOOL) {
                Map<String, Object> tc = new LinkedHashMap<>();
                tc.put("tool_call_id", m.getToolCallId() == null ? "" : m.getToolCallId());
                tc.put("content", m.getContent() == null ? "" : m.getContent());
                om.putAll(tc);
            } else if (!m.getToolCalls().isEmpty()) {
                List<Map<String, Object>> tcs = new ArrayList<>();
                for (ToolCall tc : m.getToolCalls()) {
                    Map<String, Object> tcm = new LinkedHashMap<>();
                    tcm.put("id", tc.getId());
                    tcm.put("type", "function");
                    Map<String, Object> fn = new LinkedHashMap<>();
                    fn.put("name", tc.getName());
                    fn.put("arguments", tc.getArgumentsJson() == null ? "{}" : tc.getArgumentsJson());
                    tcm.put("function", fn);
                    tcs.add(tcm);
                }
                om.put("tool_calls", tcs);
                if (m.getContent() != null && !m.getContent().isEmpty()) {
                    om.put("content", m.getContent());
                }
            } else if (hasMultimodalContent(m)) {
                om.put("content", toOpenAIContentParts(m));
            } else {
                om.put("content", m.getContent() == null ? "" : m.getContent());
            }
            out.add(om);
        }
        return out;
    }

    /**
     * 是否携带多模态内容（Msg metadata 约定：{@code urls} 图片地址列表 /
     * {@code image_url} 单个图片地址 / {@code parts} 内容分片列表）。
     */
    static boolean hasMultimodalContent(Msg m) {
        if (m == null) {
            return false;
        }
        Map<String, Object> md = m.getMetadata();
        if (md == null || md.isEmpty()) {
            return false;
        }
        Object urls = md.get("urls");
        if (urls instanceof Iterable && ((Iterable<?>) urls).iterator().hasNext()) {
            return true;
        }
        Object imageUrl = md.get("image_url");
        if (imageUrl instanceof CharSequence && ((CharSequence) imageUrl).length() > 0) {
            return true;
        }
        Object parts = md.get("parts");
        return parts instanceof Iterable && ((Iterable<?>) parts).iterator().hasNext();
    }

    /**
     * Msg 多模态内容 → OpenAI content 分片数组（text / image_url）。
     * 文本保持为 text 分片，图片地址转 image_url 分片；纯图片时省略空文本分片。
     */
    static List<Map<String, Object>> toOpenAIContentParts(Msg m) {
        List<Map<String, Object>> parts = new ArrayList<>();
        Map<String, Object> md = m.getMetadata();
        Object rawParts = md == null ? null : md.get("parts");
        if (rawParts instanceof Iterable) {
            for (Object raw : (Iterable<?>) rawParts) {
                Map<String, Object> part = normalizeContentPart(raw);
                if (part != null) {
                    parts.add(part);
                }
            }
            if (!parts.isEmpty()) {
                return parts;
            }
        }
        String text = m.getContent() == null ? "" : m.getContent();
        if (!text.isEmpty()) {
            parts.add(textPart(text));
        }
        if (md != null) {
            Object urls = md.get("urls");
            if (urls instanceof Iterable) {
                for (Object url : (Iterable<?>) urls) {
                    if (url instanceof CharSequence && ((CharSequence) url).length() > 0) {
                        parts.add(imagePart(url.toString()));
                    }
                }
            } else if (urls instanceof CharSequence && ((CharSequence) urls).length() > 0) {
                parts.add(imagePart(urls.toString()));
            }
            Object imageUrl = md.get("image_url");
            if (imageUrl instanceof CharSequence && ((CharSequence) imageUrl).length() > 0) {
                parts.add(imagePart(imageUrl.toString()));
            }
        }
        return parts;
    }

    private static Map<String, Object> normalizeContentPart(Object raw) {
        if (raw instanceof CharSequence) {
            String text = raw.toString();
            return text.isEmpty() ? null : textPart(text);
        }
        if (!(raw instanceof Map)) {
            return null;
        }
        Map<?, ?> map = (Map<?, ?>) raw;
        Object typeObj = map.get("type");
        String type = typeObj instanceof CharSequence
                ? typeObj.toString().trim().toLowerCase(java.util.Locale.ROOT) : "";
        if ("image_url".equals(type) || "image".equals(type) || "input_image".equals(type)) {
            Object imageUrl = map.get("image_url");
            if (imageUrl == null) {
                imageUrl = map.get("url");
            }
            if (imageUrl instanceof Map) {
                Object nested = ((Map<?, ?>) imageUrl).get("url");
                if (nested instanceof CharSequence && ((CharSequence) nested).length() > 0) {
                    return imagePart(nested.toString());
                }
            } else if (imageUrl instanceof CharSequence && ((CharSequence) imageUrl).length() > 0) {
                return imagePart(imageUrl.toString());
            }
            return null;
        }
        if ("text".equals(type) || "input_text".equals(type) || "output_text".equals(type)) {
            Object text = map.get("text");
            if (text instanceof CharSequence) {
                return textPart(text.toString());
            }
            return null;
        }
        if (map.get("image_url") != null) {
            return normalizeContentPart(map.get("image_url"));
        }
        Object text = map.get("text");
        if (text instanceof CharSequence) {
            return textPart(text.toString());
        }
        return null;
    }

    private static Map<String, Object> textPart(String text) {
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("type", "text");
        part.put("text", text);
        return part;
    }

    private static Map<String, Object> imagePart(String url) {
        Map<String, Object> imageUrl = new LinkedHashMap<>();
        imageUrl.put("url", url);
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("type", "image_url");
        part.put("image_url", imageUrl);
        return part;
    }

    protected String toOpenAIRole(MessageRole role) {
        switch (role) {
            case SYSTEM: return "system";
            case USER: return "user";
            case ASSISTANT: return "assistant";
            case TOOL: return "tool";
            case FUNCTION: return "function";
            default: return "user";
        }
    }

    protected List<Map<String, Object>> toOpenAITools(List<com.zifang.z.agent.kernel.tool.Tool> tools) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (com.zifang.z.agent.kernel.tool.Tool t : tools) {
            Map<String, Object> fn = new LinkedHashMap<>();
            fn.put("name", t.getName());
            fn.put("description", t.getDescription() == null ? "" : t.getDescription());
            if (t.getSchema() != null) {
                fn.put("parameters", t.getSchema());
            } else {
                Map<String, Object> empty = new LinkedHashMap<>();
                empty.put("type", "object");
                empty.put("properties", Collections.emptyMap());
                fn.put("parameters", empty);
            }
            Map<String, Object> wrap = new LinkedHashMap<>();
            wrap.put("type", "function");
            wrap.put("function", fn);
            out.add(wrap);
        }
        return out;
    }

    protected ChatCompletionsResponse parseResponse(String raw) {
        try {
            JsonCursor root = JsonCursor.of(JsonUtil.parse(raw));
            String id = textOrNull(root, "id");
            String model = textOrNull(root, "model");
            String finish = textOrNull(root.path("choices").at(0), "finish_reason");
            List<ChatCompletionsResponse.Choice> choices = new ArrayList<>();
            JsonCursor arr = root.path("choices");
            for (int i = 0; i < arr.size(); i++) {
                JsonCursor c = arr.at(i);
                int idx = c.path("index").asInt(i);
                JsonCursor msg = c.path("message");
                String content = textOrNull(msg, "content");
                List<ToolCall> tcs = new ArrayList<>();
                JsonCursor tcArr = msg.path("tool_calls");
                if (tcArr.isArray()) {
                    for (JsonCursor t : tcArr.elements()) {
                        JsonCursor fn = t.path("function");
                        tcs.add(new ToolCall(textOrNull(t, "id"), textOrNull(fn, "name"), textOrNull(fn, "arguments")));
                    }
                }
                choices.add(new ChatCompletionsResponse.Choice(idx, content, tcs, textOrNull(c, "finish_reason")));
            }
            JsonCursor u = root.path("usage");
            JsonCursor details = u.path("prompt_tokens_details");
            TokenUsage usage = new TokenUsage(
                    u.path("prompt_tokens").asLong(0L),
                    u.path("completion_tokens").asLong(0L),
                    u.path("total_tokens").asLong(0L),
                    details.isObject() ? details.path("cached_tokens").asLong(0L) : 0L,
                    0L);
            return new ChatCompletionsResponse(id, model, choices, usage, finish, Collections.emptyMap());
        } catch (Exception e) {
            throw new LlmException(name(), "parseResponse failed: " + raw, e);
        }
    }

    protected static String textOrNull(JsonCursor node, String field) {
        JsonCursor n = node.path(field);
        return n.isMissing() || n.isNull() ? null : n.asText();
    }
}