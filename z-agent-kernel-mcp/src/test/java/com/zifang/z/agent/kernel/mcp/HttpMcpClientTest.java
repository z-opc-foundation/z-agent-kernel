package com.zifang.z.agent.kernel.mcp;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.zifang.util.json.JsonUtil;
import com.zifang.util.json.model.JsonObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link HttpMcpClient} 方法层用例：假 server 回握手 + tools/list（含翻页与坏行）+
 * tools/call（成功 / isError / JSON-RPC error）。
 */
public class HttpMcpClientTest {

    private HttpServer server;
    private volatile boolean listTruncated;
    private final AtomicInteger listCalls = new AtomicInteger();
    private final AtomicReference<String> callBody = new AtomicReference<String>();

    @Before
    public void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                byte[] raw = readAll(ex.getRequestBody());
                String body = new String(raw, StandardCharsets.UTF_8);
                // JsonUtil.toJson 是 pretty 输出，不能按紧凑串找 method
                com.zifang.util.json.model.JsonObject parsed =
                        com.zifang.util.json.JsonUtil.parseObjectQuietly(body);
                String method = parsed == null ? null : parsed.getString("method");
                if (method != null && method.startsWith("notifications/")) {
                    respond(ex, 202, "");
                    return;
                }
                if ("initialize".equals(method)) {
                    respond(ex, 200,
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2025-06-18\","
                                    + "\"serverInfo\":{\"name\":\"fake-http\",\"version\":\"0.1.0\"}}}",
                            "sess-1");
                    return;
                }
                if ("tools/list".equals(method)) {
                    int page = listCalls.incrementAndGet();
                    if (listTruncated && page == 1) {
                        respond(ex, 200,
                                "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":["
                                        + "{\"name\":\"a\",\"description\":\"tool a\",\"inputSchema\":{\"type\":\"object\",\"properties\":{}}}"
                                        + "],\"nextCursor\":\"p2\"}}");
                        return;
                    }
                    respond(ex, 200,
                            "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":["
                                    + "{\"name\":\"b\"},"
                                    + "{\"description\":\"no name\"},"
                                    + "{\"name\":\"c\",\"description\":\"tool c\",\"inputSchema\":{\"type\":\"object\","
                                    + "\"properties\":{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"]}}"
                                    + "]}}");
                    return;
                }
                if ("tools/call".equals(method)) {
                    callBody.set(body);
                    String toolName = parsed.getJsonObject("params").getString("name");
                    if ("boom".equals(toolName)) {
                        respond(ex, 200,
                                "{\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"boom happened\"}],\"isError\":true}}");
                        return;
                    }
                    if ("missing".equals(toolName)) {
                        respond(ex, 200,
                                "{\"jsonrpc\":\"2.0\",\"id\":3,\"error\":{\"code\":-32602,\"message\":\"unknown tool\"}}");
                        return;
                    }
                    respond(ex, 200,
                            "{\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"echo:hi\"}],\"isError\":false}}");
                    return;
                }
                respond(ex, 200, "{\"jsonrpc\":\"2.0\",\"id\":0,\"result\":{}}");
            }
        });
        server.start();
    }

    @After
    public void tearDown() {
        server.stop(0);
    }

    private static void respond(HttpExchange ex, int status, String body, String... session)
            throws IOException {
        ex.getResponseHeaders().add("Content-Type", "application/json");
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

    private HttpMcpClient newClient() {
        return new HttpMcpClient("fake-http",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp",
                null, 2000, 5000);
    }

    @Test
    public void listToolsFetchesPagesAndSkipsNameless() throws Exception {
        HttpMcpClient c = newClient();
        assertFalse(c.isConnected());
        c.connect();
        assertTrue(c.isConnected());
        assertEquals("fake-http", c.serverInfo().getString("name"));

        listTruncated = true;
        List<McpClient.McpTool> tools = c.listTools();
        assertEquals(2, listCalls.get()); // nextCursor 翻了一页
        assertEquals(3, tools.size());    // a + 第二页的 b/c；无名字的被跳过
        assertEquals("a", tools.get(0).name);
        assertEquals("c", tools.get(2).name);
        @SuppressWarnings("unchecked")
        Map<String, Object> schema = (Map<String, Object>) tools.get(2).inputSchema;
        assertTrue(schema.containsKey("properties"));
        assertEquals(Arrays.asList("text"), schema.get("required"));

        c.disconnect();
        assertFalse(c.isConnected());
    }

    @Test
    public void callMapsSuccessAndToolFailure() throws Exception {
        HttpMcpClient c = newClient();
        c.connect();

        McpClient.McpResult ok = c.call("echo", new HashMap<String, Object>());
        assertFalse(ok.isError);
        JsonObject envelope = (JsonObject) ok.content;
        assertEquals("echo:hi", envelope.getJsonArray("content").getJsonObject(0).getString("text"));
        // 入参信封：name + arguments 两个键都在
        JsonObject sent = JsonUtil.parseObjectQuietly(callBody.get());
        assertEquals("echo", sent.getJsonObject("params").getString("name"));

        McpClient.McpResult failed = c.call("boom", null);
        assertTrue(failed.isError);
        assertEquals("boom happened", failed.errorMessage);
        c.disconnect();
    }

    @Test
    public void jsonRpcErrorSurfacesAsIOException() throws Exception {
        HttpMcpClient c = newClient();
        c.connect();
        try {
            c.call("missing", null);
            org.junit.Assert.fail("should throw");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("unknown tool"));
        }
        c.disconnect();
    }

    @Test
    public void callBeforeConnectFails() {
        HttpMcpClient c = newClient();
        try {
            c.call("echo", null);
            org.junit.Assert.fail("should throw");
        } catch (Exception e) {
            assertTrue(e.getMessage().contains("not connected"));
        }
    }
}
