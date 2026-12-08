package com.zifang.z.agent.kernel.mcp;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 用 JDK 内置 HttpServer 假装一个 Streamable HTTP MCP server（z-mcp 原生面同形状）：
 * POST initialize 回会话头 + result，notifications/initialized 回 202，
 * tools/list 回 JSON；可切换 SSE 帧、404（会话失效）与鉴权拒绝。
 */
public class HttpMcpTransportTest {

    private HttpServer server;
    /** 每个 POST 记录 (path, body, 请求头)，供用例断言。 */
    private final java.util.List<String[]> posts =
            java.util.Collections.synchronizedList(new java.util.ArrayList<String[]>());
    /** initialize 之后 POST 是否回 404（模拟会话失效）。 */
    private volatile boolean expireAfterInitialize;
    /** 404 后是否恢复（重握手成功）。 */
    private volatile boolean recoverAfterExpire = true;
    /** 要求的 bearer 令牌；null 表示不校验。 */
    private volatile String requiredBearer;
    /** 响应改走 SSE 帧（text/event-stream）。 */
    private volatile boolean sseResponses;
    private final AtomicInteger initializeCount = new AtomicInteger();

    @Before
    public void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                byte[] raw = readAll(ex.getRequestBody());
                String body = new String(raw, StandardCharsets.UTF_8);
                String auth = ex.getRequestHeaders().getFirst("Authorization");
                posts.add(new String[]{ex.getRequestMethod(), body, auth == null ? "" : auth});

                if (requiredBearer != null && !("Bearer " + requiredBearer).equals(auth)) {
                    ex.getResponseHeaders().add("WWW-Authenticate", "Bearer realm=\"mcp\"");
                    respond(ex, 401, "application/json",
                            "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32001,\"message\":\"unauthorized\"}}");
                    return;
                }
                String method = methodOf(body);
                boolean isInitialize = "initialize".equals(method);
                boolean isNotification = method != null && method.startsWith("notifications/");
                if (isNotification) {
                    respond(ex, 202, null, "");
                    return;
                }
                if (isInitialize) {
                    initializeCount.incrementAndGet();
                    respond(ex, 200, "application/json",
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2025-06-18\","
                                    + "\"capabilities\":{\"tools\":{}},"
                                    + "\"serverInfo\":{\"name\":\"fake-http\",\"version\":\"0.1.0\"}}}",
                            "sess-001");
                    return;
                }
                if (expireAfterInitialize) {
                    if (recoverAfterExpire) {
                        // 第一次业务请求回 404；重握手后的重放恢复正常
                        if (initializeCount.get() <= 1) {
                            respond(ex, 404, "application/json", "{\"error\":\"unknown session\"}");
                            return;
                        }
                    } else {
                        respond(ex, 404, "application/json", "{\"error\":\"unknown session\"}");
                        return;
                    }
                }
                String json = "{\"jsonrpc\":\"2.0\",\"id\":9,\"result\":{\"tools\":[]}}";
                if (sseResponses) {
                    respond(ex, 200, "text/event-stream",
                            ": keep-alive\n\ndata: " + json + "\n\n");
                } else {
                    respond(ex, 200, "application/json", json, null);
                }
            }
        });
        server.start();
    }

    @After
    public void tearDown() {
        server.stop(0);
    }

    private String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
    }

    /** 请求体里的 method 字段（JsonUtil.toJson 是 pretty 输出，不能按串找）。 */
    private static String methodOf(String body) {
        com.zifang.util.json.model.JsonObject node = com.zifang.util.json.JsonUtil.parseObjectQuietly(body);
        return node == null ? null : node.getString("method");
    }

    private static void respond(HttpExchange ex, int status, String contentType,
                                String body, String... session) throws IOException {
        if (contentType != null) {
            ex.getResponseHeaders().add("Content-Type", contentType);
        }
        if (session != null && session.length > 0 && session[0] != null) {
            ex.getResponseHeaders().add("Mcp-Session-Id", session[0]);
        }
        byte[] payload = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, payload.length == 0 ? -1 : payload.length);
        if (payload.length > 0) {
            OutputStream out = ex.getResponseBody();
            try {
                out.write(payload);
            } finally {
                out.close();
            }
        } else {
            ex.close();
        }
    }

    private static byte[] readAll(java.io.InputStream in) throws IOException {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[2048];
        int n;
        while ((n = in.read(chunk)) > 0) {
            buf.write(chunk, 0, n);
        }
        return buf.toByteArray();
    }

    private HttpMcpTransport newTransport(Map<String, String> headers) {
        return new HttpMcpTransport(endpoint(), headers, 2000, 5000);
    }

    @Test
    public void openHandshakeAdoptsSessionAndSendsHeaders() throws Exception {
        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("Authorization", "Bearer tok-123");
        HttpMcpTransport t = newTransport(headers);
        assertFalse(t.isOpen());
        t.open();
        assertTrue(t.isOpen());
        assertEquals("sess-001", t.sessionId());
        assertEquals("2025-06-18", t.protocolVersion());
        assertEquals("fake-http", t.serverInfo().getString("name"));

        // 之后每个请求都要带会话头 + 协议版本头 + 配置头
        t.request("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/list\",\"params\":{}}");
        String[] last = posts.get(posts.size() - 1);
        assertEquals("POST", last[0]);
        assertEquals("Bearer tok-123", last[2]);

        t.close();
        assertFalse(t.isOpen());
        // close 发 DELETE 终止会话
        assertEquals("DELETE", posts.get(posts.size() - 1)[0]);
        assertNull(t.sessionId());
    }

    @Test
    public void requestRejectsBeforeOpen() {
        HttpMcpTransport t = newTransport(null);
        try {
            t.request("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");
            org.junit.Assert.fail("should throw");
        } catch (Exception e) {
            assertTrue(e.getMessage().contains("not open"));
        }
    }

    @Test
    public void sseFramedResponseIsUnwrapped() throws Exception {
        sseResponses = true;
        HttpMcpTransport t = newTransport(null);
        t.open();
        String resp = t.request("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/list\",\"params\":{}}");
        // SSE 帧里的 data 载荷被还原成 JSON-RPC 信封（JsonUtil.toJson 是 pretty 输出，按字段断言）
        com.zifang.util.json.model.JsonObject envelope =
                com.zifang.util.json.JsonUtil.parseObjectQuietly(resp);
        assertTrue(envelope != null && envelope.containsKey("result"));
        assertEquals(Integer.valueOf(9), envelope.getInt("id"));
        t.close();
    }

    @Test
    public void sessionExpiryReinitializesOnce() throws Exception {
        expireAfterInitialize = true;
        recoverAfterExpire = true;
        HttpMcpTransport t = newTransport(null);
        t.open();
        assertEquals(1, initializeCount.get());
        String resp = t.request("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/list\",\"params\":{}}");
        assertTrue(resp.contains("\"result\""));
        // 404 触发了一次重握手
        assertEquals(2, initializeCount.get());
        t.close();
    }

    @Test
    public void sessionExpiryWithoutRecoveryFails() throws Exception {
        expireAfterInitialize = true;
        recoverAfterExpire = false;
        HttpMcpTransport t = newTransport(null);
        t.open();
        try {
            t.request("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/list\",\"params\":{}}");
            org.junit.Assert.fail("should throw");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("404"));
        }
        t.close();
    }

    @Test
    public void unauthorizedCarriesHint() throws Exception {
        requiredBearer = "secret";
        HttpMcpTransport t = newTransport(null);
        try {
            t.open();
            org.junit.Assert.fail("should throw");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("401"));
            assertTrue(e.getMessage().contains("headers"));
        }
        assertFalse(t.isOpen());
    }

    @Test
    public void emptyEndpointRejected() {
        try {
            new HttpMcpTransport("  ", null, 0, 0);
            org.junit.Assert.fail("should throw");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("empty"));
        }
    }

    @Test
    public void sseDataFramesParserJoinsMultilineData() {
        java.util.List<String> frames = HttpMcpTransport.sseDataFrames(
                ": comment\ndata: {\"a\"\ndata: :1}\n\ndata: {\"b\":2}\n");
        assertEquals(2, frames.size());
        assertEquals("{\"a\"\n:1}", frames.get(0));
        assertEquals("{\"b\":2}", frames.get(1));
    }
}
