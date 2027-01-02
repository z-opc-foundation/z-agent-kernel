package com.zifang.z.agent.kernel.engine.llm.infrastructure.events;

import java.util.List;

/**
 * A single message in the conversation history.
 * Extends AgentMessage with additional convenience methods.
 */
public class Message extends AgentMessage {

    private List<ToolCallData> toolCalls;

    public Message(String role, String content) {
        super(role, content);
    }

    private Message(String role, String content, String toolCallId) {
        super(role, content, null, toolCallId);
    }

    public static Message user(String content) {
        return new Message("user", content != null ? content : "");
    }

    public static Message system(String content) {
        return new Message("system", content != null ? content : "");
    }

    public static Message assistant(String content) {
        return new Message("assistant", content != null ? content : "");
    }

    /**
     * 工具结果消息（role=tool）—— <b>必须带 tool_call_id</b>，
     * 否则模型无法把结果对上它自己那次调用（OpenAI 协议硬要求）。
     */
    public static Message tool(String content, String toolCallId) {
        return new Message("tool", content != null ? content : "", toolCallId);
    }

    /**
     * 携带工具调用的 assistant 消息（本轮模型要调工具时的那条）。
     */
    public static Message assistantWithToolCalls(String content, List<ToolCallData> toolCalls) {
        Message message = new Message("assistant", content != null ? content : "");
        message.setToolCalls(toolCalls);
        return message;
    }

    /**
     * Returns the text content of this message — used when Message is used
     * as an AgentMessage and needs to expose text for LLM context building.
     */
    public String getTextContent() {
        return getContent();
    }

    public List<ToolCallData> getToolCalls() {
        return toolCalls;
    }

    public void setToolCalls(List<ToolCallData> toolCalls) {
        this.toolCalls = toolCalls;
    }

    @Override
    public String toString() {
        return "Message{role='" + getRole() + "', content='" + (getContent() != null && getContent().length() > 80 ? getContent().substring(0, 80) + "..." : getContent()) + "'}";
    }
}
