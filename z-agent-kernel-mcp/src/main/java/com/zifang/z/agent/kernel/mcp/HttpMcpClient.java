package com.zifang.z.agent.kernel.mcp;

import com.zifang.util.json.JsonUtil;
import com.zifang.util.json.model.JsonArray;
import com.zifang.util.json.model.JsonObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Streamable HTTP 版 MCP 客户端 — {@link McpClient} SPI 的标准协议实现。
 *
 * <p>对端形状以 z-mcp server 的原生面为准（{@code ${z.mcp.base-path}/mcp}，
 * MCP 标准协议 Streamable HTTP，非自研桥），握手/会话/翻页细节都在
 * {@link HttpMcpTransport}；本类只做方法层：{@code initialize}（在 transport.open
 * 里完成）/ {@code tools/list}（带 nextCursor 翻页）/ {@code tools/call}。
 *
 * <p>结果映射：
 * <ul>
 *   <li>{@code tools/call} 的 result 信封（content / structuredContent / isError）
 *       原样作为 {@link McpResult#content} 交回 —— 上层要拍平还是要结构化自己挑，
 *       这里不丢信息</li>
 *   <li>server 侧工具失败（result.isError=true）按 {@link McpResult#error(String)}
 *       交回，errorMessage 是 content 文本块拍平的说明（协议规定工具失败不是
 *       JSON-RPC error，走 isError + content）</li>
 *   <li>JSON-RPC error / HTTP 拒绝 / 超时抛 {@link IOException}，与传输失败同路</li>
 * </ul>
 */
public final class HttpMcpClient implements McpClient {

    /** 翻页硬上限：对端 nextCursor 自指时不能把注册流程挂死。 */
    static final int MAX_PAGES = 100;

    private final String name;
    private final HttpMcpTransport transport;
    private final AtomicLong ids = new AtomicLong(1);

    public HttpMcpClient(String name, String endpoint, Map<String, String> headers,
                         long connectTimeoutMs, long readTimeoutMs) {
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalArgumentException("mcp http client name is empty");
        }
        this.name = name;
        this.transport = new HttpMcpTransport(endpoint, headers, connectTimeoutMs, readTimeoutMs);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public void connect() throws Exception {
        transport.open();
    }

    @Override
    public void disconnect() {
        transport.close();
    }

    @Override
    public boolean isConnected() {
        return transport.isOpen();
    }

    /** 握手拿到的 serverInfo（未握手为 null）。 */
    public JsonObject serverInfo() {
        return transport.serverInfo();
    }

    /** 握手协商出的协议版本（未握手为 null）。 */
    public String protocolVersion() {
        return transport.protocolVersion();
    }

    @Override
    public List<McpTool> listTools() throws Exception {
        if (!isConnected()) {
            throw new IllegalStateException("mcp http client not connected: " + name);
        }
        List<McpTool> out = new ArrayList<McpTool>();
        String cursor = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            JsonObject params = new JsonObject();
            if (cursor != null && !cursor.isEmpty()) {
                params.put("cursor", cursor);
            }
            JsonObject result = rpc("tools/list", params);
            Object toolsNode = result.get("tools");
            JsonArray tools = toolsNode instanceof JsonArray ? (JsonArray) toolsNode : null;
            if (tools != null) {
                for (int i = 0; i < tools.size(); i++) {
                    JsonObject t = tools.getJsonObject(i);
                    if (t == null || t.getString("name") == null || t.getString("name").isEmpty()) {
                        continue; // 没名字的工具没法挂注册表，跳过而不是顶掉整张表
                    }
                    out.add(toTool(t));
                }
            }
            String next = result.getString("nextCursor");
            if (next == null || next.isEmpty()) {
                return out;
            }
            cursor = next;
        }
        throw new IOException("mcp server " + name + " still returned nextCursor after "
                + MAX_PAGES + " pages of tools/list");
    }

    @Override
    public McpResult call(String toolName, Map<String, Object> arguments) throws Exception {
        if (!isConnected()) {
            throw new IllegalStateException("mcp http client not connected: " + name);
        }
        JsonObject params = new JsonObject();
        params.put("name", toolName);
        params.put("arguments", arguments == null
                ? new JsonObject() : JsonUtil.parseObject(JsonUtil.toJson(arguments)));
        JsonObject result = rpc("tools/call", params);
        if (Boolean.TRUE.equals(result.getBoolean("isError"))) {
            return McpResult.error(flattenText(result));
        }
        return McpResult.ok(result);
    }

    // ──────────── JSON-RPC ────────────

    /** 发一个方法请求并回 result 信封；JSON-RPC error 与传输失败都抛 IOException。 */
    private JsonObject rpc(String method, JsonObject params) throws IOException {
        JsonObject request = new JsonObject();
        request.put("jsonrpc", "2.0");
        request.put("id", ids.getAndIncrement());
        request.put("method", method);
        if (params != null) {
            request.put("params", params);
        }
        String responseJson;
        try {
            responseJson = transport.request(JsonUtil.toJson(request));
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            // 传输层的受检异常（超时/断连）统一按 IO 失败交回，调用方与 stdio 同路处理
            throw new IOException("mcp " + method + " transport failure on " + name
                    + ": " + e.getMessage(), e);
        }
        JsonObject envelope = JsonUtil.parseObjectQuietly(responseJson);
        if (envelope == null) {
            throw new IOException("mcp http server sent unparseable response to " + method);
        }
        Object error = envelope.get("error");
        if (error instanceof JsonObject) {
            String message = ((JsonObject) error).getString("message");
            throw new IOException("mcp " + method + " on " + name + ": "
                    + (message != null ? message : JsonUtil.toJson(error)));
        }
        Object resultNode = envelope.get("result");
        return resultNode instanceof JsonObject ? (JsonObject) resultNode : new JsonObject();
    }

    private static McpTool toTool(JsonObject t) {
        Map<String, Object> schemaMap = plainMapOf(t.get("inputSchema"));
        String description = t.getString("description");
        return new McpTool(t.getString("name"), description, schemaMap);
    }

    /** schema 节点 → 裸 Map（JsonObject / Map 都接；缺失或形状不对回空表，不顶掉整张工具表）。 */
    private static Map<String, Object> plainMapOf(Object node) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        if (node instanceof JsonObject) {
            for (Map.Entry<String, Object> e : ((JsonObject) node).getAllKeyValue()) {
                out.put(e.getKey(), JsonUtil.toPlainValue(e.getValue()));
            }
        } else if (node instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) node).entrySet()) {
                out.put(String.valueOf(e.getKey()), JsonUtil.toPlainValue(e.getValue()));
            }
        }
        return out;
    }

    /** result 信封 → 人读文本：text 块拼接，缺省落 structuredContent / 整个信封。 */
    static String flattenText(JsonObject result) {
        Object contentNode = result.get("content");
        JsonArray content = contentNode instanceof JsonArray ? (JsonArray) contentNode : null;
        StringBuilder sb = new StringBuilder();
        if (content != null) {
            for (int i = 0; i < content.size(); i++) {
                Object itemNode = content.get(i);
                JsonObject item = itemNode instanceof JsonObject ? (JsonObject) itemNode : null;
                if (item == null) {
                    continue;
                }
                if ("text".equals(item.getString("type"))) {
                    if (sb.length() > 0) {
                        sb.append('\n');
                    }
                    sb.append(item.getString("text"));
                }
            }
        }
        if (sb.length() > 0) {
            return sb.toString();
        }
        Object structured = result.get("structuredContent");
        if (structured instanceof JsonObject) {
            return JsonUtil.toJson(structured);
        }
        return JsonUtil.toJson(result);
    }
}
