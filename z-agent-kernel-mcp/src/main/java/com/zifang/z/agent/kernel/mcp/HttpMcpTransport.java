package com.zifang.z.agent.kernel.mcp;

import com.zifang.util.json.JsonUtil;
import com.zifang.util.core.lang.StringUtil;
import com.zifang.util.json.model.JsonObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Streamable HTTP 传输 — 对齐 MCP 标准协议（spec §Transports / Streamable HTTP，
 * 也是 z-mcp server 原生面 {@code ${z.mcp.base-path}/mcp} 的对外形状）。
 *
 * <p>协议要点（与 z-mcp 的 JsonRpcController / McpRemoteClient 逐条对表）：
 * <ul>
 *   <li>POST 一个 JSON-RPC 消息；请求回 {@code application/json} 单对象，
 *       也可能回 {@code text/event-stream}（SSE 帧里装 JSON-RPC 响应），两种都要吃</li>
 *   <li>Accept 必须同时列 {@code application/json} 与 {@code text/event-stream}，
 *       否则 z-mcp 按 2025-06-18 修订回 406</li>
 *   <li>{@code open()} 发 {@code initialize} 握手：从响应头收 {@code Mcp-Session-Id} 并原样带回；
 *       协商出的版本记下来，之后每个请求都带 {@code MCP-Protocol-Version} 头</li>
 *   <li>握手后必须发 {@code notifications/initialized} 通知（期待 202 空体，不能当错误）</li>
 *   <li>后续请求回 404 表示会话失效 ⇒ 重新 initialize 一次再重放（只重试一次）</li>
 *   <li>{@code close()} 发 DELETE 终止会话（server 未开会话时跳过）</li>
 * </ul>
 *
 * <p>可配 headers（如 {@code Authorization: Bearer <token>}，z-mcp 的
 * TransportSecurityGuard 认 bearer）与连接/读超时。与 {@link StdioMcpTransport}
 * 的分工一致：Transport 只管"发请求拿响应"的字节搬运与 HTTP 会话头，
 * 协议方法层（tools/list / tools/call）在 {@link HttpMcpClient}。
 *
 * <p>HTTP 栈用 JDK 自带的 {@link HttpURLConnection} —— 本模块零第三方 HTTP 依赖，
 * 与 z-mcp 自家的 HttpJsonRpcExchange 同一选择。
 */
public final class HttpMcpTransport implements McpTransport {

    /** 单个请求的默认读超时（毫秒）。 */
    private static final long DEFAULT_REQUEST_TIMEOUT_MS = 30_000L;

    /** 响应体上限，防异常 server 拖爆内存。 */
    private static final int MAX_BODY_BYTES = 8 * 1024 * 1024;

    /** 握手时广告的协议版本：spec 2025-06-18 修订，z-mcp 支持表内。 */
    private static final String REQUESTED_PROTOCOL_VERSION = "2025-06-18";

    /** Streamable HTTP 会话头（z-mcp 侧 McpSchema.H_SESSION 同名）。 */
    static final String HEADER_SESSION = "Mcp-Session-Id";

    /** initialize 之后每个请求都要带的协议版本头。 */
    static final String HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version";

    private final String endpoint;
    /** 配置态静态头（如 Authorization），每次请求都带。 */
    private final Map<String, String> headers;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final AtomicLong nextId = new AtomicLong();

    /** 会话 id：initialize 响应头里来，404 时清空重握手。 */
    private volatile String sessionId;
    /** 协商出的协议版本（initialize result 的 protocolVersion）。 */
    private volatile String protocolVersion;
    /** initialize 结果里的 serverInfo（原样保留，供上层展示）。 */
    private volatile JsonObject serverInfo;
    /** 握手成功即置位；HTTP 无子进程可探活，以"会话还认不认"为准（404 由 request 内自愈）。 */
    private volatile boolean opened;

    public HttpMcpTransport(String endpoint, Map<String, String> headers,
                            long connectTimeoutMs, long readTimeoutMs) {
        if (endpoint == null || endpoint.trim().isEmpty()) {
            throw new IllegalArgumentException("mcp http endpoint is empty");
        }
        this.endpoint = endpoint.trim();
        this.headers = headers == null ? new LinkedHashMap<String, String>() : headers;
        long connect = connectTimeoutMs > 0 ? connectTimeoutMs : DEFAULT_REQUEST_TIMEOUT_MS;
        long read = readTimeoutMs > 0 ? readTimeoutMs : DEFAULT_REQUEST_TIMEOUT_MS;
        this.connectTimeoutMs = (int) Math.min(connect, Integer.MAX_VALUE);
        this.readTimeoutMs = (int) Math.min(read, Integer.MAX_VALUE);
    }

    @Override
    public synchronized void open() throws Exception {
        if (isOpen()) {
            return;
        }
        long id = nextId.incrementAndGet();
        String init = "{\"jsonrpc\":\"2.0\",\"id\":" + id
                + ",\"method\":\"initialize\",\"params\":{"
                + "\"protocolVersion\":\"" + REQUESTED_PROTOCOL_VERSION + "\","
                + "\"capabilities\":{},"
                + "\"clientInfo\":{\"name\":\"z-agent-kernel\",\"version\":\"0.2.0\"}}}";

        Response resp = post(init);
        if (resp.status == 401 || resp.status == 403) {
            throw new IOException("mcp http server refused handshake with HTTP " + resp.status
                    + " — 检查配置的 headers（如 Authorization Bearer）: " + endpoint);
        }
        if (resp.status < 200 || resp.status >= 300) {
            throw new IOException("mcp http server answered HTTP " + resp.status + " to initialize");
        }
        JsonObject envelope = parseEnvelope(resp);
        if (envelope == null) {
            throw new IOException("mcp http server sent no JSON-RPC envelope for initialize");
        }
        Object errorNode = envelope.get("error");
        if (errorNode instanceof JsonObject) {
            String message = ((JsonObject) errorNode).getString("message");
            throw new IOException("mcp http initialize failed: "
                    + (message != null ? message : JsonUtil.toJson(errorNode)));
        }
        JsonObject result = envelope.getJsonObject("result");
        if (result == null) {
            result = new JsonObject();
        }
        String negotiated = result.getString("protocolVersion");
        this.protocolVersion = negotiated != null ? negotiated : REQUESTED_PROTOCOL_VERSION;
        Object info = result.get("serverInfo");
        this.serverInfo = info instanceof JsonObject ? (JsonObject) info : null;
        adoptSession(resp);

        this.opened = true;
        // notifications/initialized：多数真实 server 没等到这条会以 "server not initialized"
        // 拒掉后续请求，所以是必须步骤而不是礼貌性的。202 空体（部分实现回 200）都算成功。
        notifyInitialized();
    }

    /** initialize 之后的那条通知；失败只代表链路坏了，会话仍在，交给后续请求暴露。 */
    private void notifyInitialized() throws IOException {
        String note = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}";
        Response resp = post(note);
        if (resp.status >= 400) {
            opened = false;
            throw new IOException("notifications/initialized failed with HTTP " + resp.status);
        }
        adoptSession(resp);
    }

    /**
     * 发一个 JSON-RPC 请求并等响应。
     *
     * <p>会话失效（404）时自愈：清会话 → 重新 initialize → 原请求只重放一次，
     * 仍 404 就当真失败抛出（避免与僵死 server 无限拉扯）。
     */
    @Override
    public synchronized String request(String requestJson) throws Exception {
        if (!isOpen()) {
            throw new IllegalStateException("transport not open");
        }
        Response resp = post(requestJson);
        if (resp.status == 404 && sessionId != null) {
            // 协议：server 不再认识该会话 id ⇒ 重新 initialize
            sessionId = null;
            opened = false;
            serverInfo = null;
            open();
            resp = post(requestJson);
        }
        if (resp.status == 401 || resp.status == 403) {
            throw new IOException("mcp http server refused request with HTTP " + resp.status
                    + " — 凭证被拒，检查配置的 headers");
        }
        if (resp.status < 200 || resp.status >= 300) {
            throw new IOException("mcp http server answered HTTP " + resp.status + " to request");
        }
        JsonObject envelope = parseEnvelope(resp);
        if (envelope == null) {
            throw new IOException("mcp http server sent no JSON-RPC envelope (HTTP "
                    + resp.status + ")");
        }
        return JsonUtil.toJson(envelope);
    }

    @Override
    public synchronized void close() {
        if (sessionId != null) {
            try {
                post("DELETE", null);
            } catch (IOException ignored) {
                // 对端已关属正常
            }
        }
        sessionId = null;
        protocolVersion = null;
        serverInfo = null;
        opened = false;
    }

    @Override
    public boolean isOpen() {
        return opened;
    }

    /** initialize 协商出的协议版本（未握手为 null）。 */
    public String protocolVersion() {
        return protocolVersion;
    }

    /** initialize 结果里的 serverInfo（未握手为 null）。 */
    public JsonObject serverInfo() {
        return serverInfo;
    }

    /** 会话 id（server 未开会话/未握手为 null）。 */
    public String sessionId() {
        return sessionId;
    }

    // ──────────── HTTP 往返 ────────────

    private Response post(String body) throws IOException {
        return post("POST", body);
    }

    private Response post(String method, String body) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
        try {
            conn.setRequestMethod(method);
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            for (Map.Entry<String, String> h : headers.entrySet()) {
                if (h.getKey() != null && h.getValue() != null) {
                    conn.setRequestProperty(h.getKey(), h.getValue());
                }
            }
            if (sessionId != null) {
                conn.setRequestProperty(HEADER_SESSION, sessionId);
            }
            if (protocolVersion != null) {
                conn.setRequestProperty(HEADER_PROTOCOL_VERSION, protocolVersion);
            }
            if (body != null) {
                conn.setDoOutput(true);
                // 协议 MUST：Accept 两类都列、Content-Type 为 application/json
                conn.setRequestProperty("Accept", "application/json, text/event-stream");
                conn.setRequestProperty("Content-Type", "application/json");
                byte[] payload = body.getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(payload.length);
                OutputStream out = conn.getOutputStream();
                try {
                    out.write(payload);
                } finally {
                    out.close();
                }
            }
            int status = conn.getResponseCode();
            InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String text = in == null ? "" : readCapped(in);
            String contentType = conn.getContentType();
            String session = conn.getHeaderField(HEADER_SESSION);
            return new Response(status, contentType, text, session);
        } finally {
            conn.disconnect();
        }
    }

    private void adoptSession(Response resp) {
        if (resp.sessionId != null && !resp.sessionId.trim().isEmpty()) {
            this.sessionId = resp.sessionId.trim();
        }
    }

    private static String readCapped(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int read;
        long total = 0;
        while ((read = in.read(chunk)) >= 0) {
            total += read;
            if (total > MAX_BODY_BYTES) {
                in.close();
                throw new IOException("mcp http response exceeds " + MAX_BODY_BYTES + " bytes");
            }
            buf.write(chunk, 0, read);
        }
        in.close();
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    // ──────────── 响应解包 ────────────

    /**
     * 响应体 → JSON-RPC 信封：直接 JSON，或 SSE 帧里带 result/error 的那一帧。
     * 202/空体回 null，由调用方判断是否可接受。
     */
    static JsonObject parseEnvelope(Response resp) throws IOException {
        String body = StringUtil.trimToEmpty(resp.body);
        if (body.isEmpty()) {
            return null;
        }
        String contentType = resp.contentType == null ? "" : resp.contentType.toLowerCase();
        if (contentType.contains("text/event-stream")) {
            for (String payload : sseDataFrames(body)) {
                JsonObject node = parseObjectQuietly(payload);
                if (node != null && (node.containsKey("result") || node.containsKey("error"))) {
                    return node;
                }
            }
            return null;
        }
        return parseObjectQuietly(body);
    }

    /** 把 SSE 文本里的 {@code data:} 字段还原成 JSON 文本（多行 data 按规范拼接，注释帧忽略）。 */
    static java.util.List<String> sseDataFrames(String text) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        StringBuilder data = new StringBuilder();
        for (String line : text.split("\r?\n")) {
            if (line.startsWith(":")) {
                continue;
            }
            if (line.startsWith("data:")) {
                if (data.length() > 0) {
                    data.append('\n');
                }
                String value = line.substring(5);
                data.append(value.startsWith(" ") ? value.substring(1) : value);
                continue;
            }
            if (line.trim().isEmpty() && data.length() > 0) {
                out.add(data.toString());
                data.setLength(0);
            }
        }
        if (data.length() > 0) {
            out.add(data.toString());
        }
        return out;
    }

    private static JsonObject parseObjectQuietly(String raw) {
        try {
            Object node = JsonUtil.parseObjectQuietly(raw);
            return node instanceof JsonObject ? (JsonObject) node : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 一次 HTTP 往返的落点。 */
    static final class Response {
        final int status;
        final String contentType;
        final String body;
        final String sessionId;

        Response(int status, String contentType, String body, String sessionId) {
            this.status = status;
            this.contentType = contentType;
            this.body = body;
            this.sessionId = sessionId;
        }
    }
}
