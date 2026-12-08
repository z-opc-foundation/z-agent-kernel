/**
 * mcp — MCP client SPI 与传输实现.
 *
 * <p>SPI：{@link com.zifang.z.agent.kernel.mcp.McpClient}（协议生命周期） +
 * {@link com.zifang.z.agent.kernel.mcp.McpTransport}（字节搬运）。
 * 传输实现：stdio 子进程（{@link com.zifang.z.agent.kernel.mcp.StdioMcpTransport}）、
 * Streamable HTTP（{@link com.zifang.z.agent.kernel.mcp.HttpMcpTransport}，MCP 标准协议，
 * 与 z-mcp server 原生面对齐）。HTTP 协议方法层在
 * {@link com.zifang.z.agent.kernel.mcp.HttpMcpClient}。
 *
 * @author yuku123
 */
package com.zifang.z.agent.kernel.mcp;
