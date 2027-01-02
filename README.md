# z-agent-kernel

> Agent 框架基座 —— 27 个 jar 模块的 SPI + 轻量默认实现：纯 POJO、不带 Spring、不建库表、不起服务。

它解决的是"上层各写一套 agent 抽象"的问题。`z-llm-gateway` / `z-mcp` / `z-skill` / `z-bot` / `z-agent` /
`z-agent-proxy` / `z-opc` 需要的不是同一个 agent 运行时，而是同一套**消息、工具、记忆、provider、
会话**契约。本仓把这些契约连同可复用的默认实现（工具注册表、迭代预算、多 key 凭据池、7 个 LLM
provider、stdio MCP 传输）一次性收口，上层只声明自己用到的那几个坐标。

本仓**不是应用**：全仓无 `src/main/resources`、无 `application*.yml`、无端口，
`@RequestMapping` / `@RestController` / `@SpringBootApplication` 实测 **0 命中**
（复算：`rg --no-ignore -c '@RequestMapping|@RestController|@GetMapping|@PostMapping|@SpringBootApplication' --glob '*.java' .`）。

---

## 📋 基本信息

| 字段 | 值 |
|------|-----|
| **仓库** | `z-agent-kernel`（`packaging=pom` 聚合根 + 27 个 `jar` 子模块） |
| **Maven 坐标** | `io.github.yuku123:z-agent-kernel:${revision}` |
| **当前版本** | `0.2.6`（根 POM `<revision>`，CI-friendly + flatten-maven-plugin 1.7.3，`flattenMode=oss`） |
| **父项目** | `io.github.yuku123:z-boot-parent:1.2.6`（`<relativePath/>` 留空，parent 在 repo1 不在磁盘；2026-10-30 Java17/SB3 火车，实测 200） |
| **父链下发** | `z-boot-parent:1.2.6` 的自身 parent 是 `z-boot:1.0.19`；**1.2.0 已不再 import `z-boot-fleet` / `z-boot-dependencies`**（那两个仓已退役），版本表直接由 parent 自身属性下发：`<z-agent-kernel.version>=0.2.1`、`<java.version>=17`、`<maven.compiler.source/target>=17`、`<spring-boot.version>=3.3.13`、`<jackson.version>=2.18.6`、`<okhttp.version>=4.12.0` |
| **Maven Central** | **`0.2.3` 已发布**：2026-10-20 逐个实测 26 个坐标（聚合根 + 25 模块）的 `maven-metadata.xml`，**每一个**都列出 `0.1.0` / `0.1.1` / `0.2.1` / `0.2.2` / `0.2.3`；**`0.2.0` 从未发布**（全坐标实测 404）。**`0.2.6` 为本地领先版（新增 `asr` 与 `engine` 坐标，共 28 个；含 OpenAI provider 多模态 content 分片序列化及 `z-agent-engine` 整体迁入），尚未发布** |
| **默认端口** | 无（库仓，不启动进程） |
| **运行口径** | Java 17（`java.version=17`、`maven.compiler.source/target=17` 由父链下发）· Spring Boot **未使用**（`org.springframework` 命中 **0 个文件**） |
| **最近更新** | 2027-01-02（`z-agent-engine` 全部源码与测试迁入 `z-agent-kernel-engine`，统一包名 `com.zifang.z.agent.kernel.engine.*`；本仓共 27 个子模块） |

---

## 🎯 能力清单（每条都对应到类）

| 能力 | 所在模块 / 类 | 实测说明 |
|------|---------------|----------|
| 工具注册与生命周期 | `tool`：`ToolRegistry` | owner 所有权校验、`deregisterByToolset` 整组注销、`generation()` 计数器、可用性探测 TTL + 时间窗宽限、`maxResultChars()` 单工具结果上限、`LinkedHashMap` 保序（schema 前缀可逐字节重放） |
| 工具 schema 与入参规范化 | `tool`：`ToolSchemaBuilder` / `ToolArguments` / `ToolDescriptor` / `ToolsetDistributions` | 输出 OpenAI function-calling 格式 Map；`ToolArguments.of(Map)` 把 `"300"` 之类字符串规范化回整型/布尔 |
| 多 provider LLM 调用 | `llm`：`LlmProvider` + `OpenAI/Anthropic/DeepSeek/Qwen/DashScope/Gemini/Ollama Provider` | **7** 个 provider 类，`chat()` 同步 + `streamChat()` SSE 流式；`DeepSeekProvider` / `QwenProvider` / `OllamaProvider` 直接继承 `OpenAIProvider` 复用兼容协议；默认 base URL 分别是 `api.openai.com/v1`、`api.anthropic.com`、`api.deepseek.com/v1`、`dashscope.aliyuncs.com/compatible-mode/v1`、`dashscope.aliyuncs.com/api/v1`、`generativelanguage.googleapis.com`、`localhost:11434/v1`（Ollama） |
| agent 运行契约 | `agent`：`Agent`(`run`/`streamRun`/`reset`) / `AgentRequest` / `AgentResponse.Step` | `AgentResponse` 带 `steps` 轨迹、累计 `TokenUsage`、`finishedReason` |
| 群聊编排（0.2.3 新增） | `agent/group`：`GroupChatRunner` / `Participant` / `GroupMessage` / `GroupChatContext` / `GroupChatResult` / `GroupTranscript` + `ResponsePolicy`（`BroadcastPolicy` / `MentionPolicy`） | `GroupChatRunner(roster, agents, policy).run(trigger)` 按 `ResponsePolicy` 选出应答者，产出 `GroupChatResult` 与 `history()`；`Participant.Kind` 区分 `HUMAN` / agent |
| 预算 / 中断 / 插话 / 委派 | `agent`：`IterationBudget` / `InterruptFlag` / `SteerQueue` / `DelegateSpec` / `AgentContext.newChild` | 迭代与 token 双上限 + grace 次收尾调用；软中断只在迭代/工具边界 `checkpoint()` 生效；子代理预算按 fraction 裁剪、深度 +1 |
| 上下文压缩 | `agent`：`ContextEngine`（含内嵌 `Summarizer`） | 只有契约，压缩策略由上层实现/整体替换 |
| 会话与状态快照 | `state`：`SessionStore` / `InMemorySessionStore` / `State` / `StateManager` / `StateSnapshot` | 内存版 `search` 为朴素 `contains`；带 WAL+FTS5 的生产实现不在本仓 |
| 记忆存储与编排 | `memory`：`MemoryStore` / `InMemoryMemoryStore` / `TextMemoryItem` / `MemoryProvider` | Provider 管时机（turn 前 `prefetch`、turn 后 `sync`、主动 `save`），Store 只管存取 |
| 事件分发 | `event`：`EventBus` + `SyncEventBus` / `AsyncEventBus` | 同步版调用线程内派发；异步版默认 4 线程池，type-prefix 订阅，`close()` 后拒绝 publish |
| 调用链拦截 | `middleware`：`Middleware` / `MiddlewareChain` | `before` 按 order 正序、`after` 逆序，任一 `before` 返回 false 即断链 |
| SKILL.md 装载 | `skill`：`MarkdownSkillLoader` / `SkillDocument` / `SkillLoader` | 零三方依赖 frontmatter 解析，递归扫 `<root>/<category>/<skill>/SKILL.md` 两层 |
| MCP stdio 客户端 | `mcp`：`StdioMcpTransport` / `McpTransport` / `McpClient` | `ProcessBuilder` 拉起 server 子进程，newline-delimited JSON-RPC，`protocolVersion=2024-11-05` 握手，stderr 由守护线程丢弃 |
| 凭据轮换 | `credential`：`CredentialPool` / `CredentialStore` | 池只做"多把 key 按健康度挑选 + 失败计数 + 冷却"；SPI 实现方是 z-mist |
| 默认 LLM agent 实现（0.2.3 新增） | `app`：`LlmAgent` | `implements Agent`，构造时绑 `LlmProvider` + `model` + `systemPrompt` + `List<Tool>`；`of(name, provider, model)` 便捷构造；`DEFAULT_MAX_TOKENS=128000` |
| 语音链路契约（0.2.4 新增） | `asr`：`Asr` / `realtime`：`Realtime` / `tts`：`Tts` / `types`：`AudioFormat` | 流式识别 `AsrSession.sendAudio`/`endTurn`，结果分 `AsrEvent.PARTIAL`/`FINAL`；实时会话 `RealtimeSession.endTurn`/`interrupt`，事件带 `partial` 与 `audioFormat`；语音合成 `synthesizeStream`（一段文本出流）与 `openStream`（增量喂文本，电话级延迟的关键） |
| 多厂商故障切换组合（0.2.4 新增） | `llm`：`FailoverLlmProvider` / `asr`：`FailoverAsr` / `tts`：`FailoverTts` | 链式 provider：**未产出内容才切**（LLM 未吐字 / TTS 未吐音频），已产出则直接报错（避免两家的半句话拼在一起）；连续失败 2 次熔断 30 秒、成功一次即清零；`entry(name, provider, model)` 可按家覆盖 model id |
| 零模型规则应答（0.2.4 新增） | `llm`：`RuleBasedLlmProvider` | **不调任何大模型**：关键词命中即给预设话术，都不命中给 fallback；流式按**中文句读**切块逐块吐（半角+全角标点都切），让语音回路在"没有模型"时也能被完整验证 |
| 音频字节工具（0.2.4 新增） | `types`：`AudioBytes` / `AudioFormat` | 裸 PCM16 → 16bit WAV 容器（头字段逐个对齐）、音频 → `data:{MIME};base64,` data URL（小米 MiMo 要的形状）、纯 base64、UTF-8 文本 |
| 运行时引擎（engine，2027-01-02 迁入） | `engine`：`ReactAgent` / `LlmReactEngine` / `AgentUnit` / `CompactionExtension` / `SkillsExtension` / `AgentTracer` / `OpenAiCompletionsStreamProvider` / `ZAgentLlmService` | ReAct 多轮工具环、上下文压缩与会话归档、技能目录扩展、in-memory 可观测 trace/span（`AgentTracer` / `AgentMetrics`）、OpenAI 兼容 SSE 流式 provider 与 `ZAgentLlmService` 网关接口；原 `z-agent-engine` 全量迁入，包名统一为 `com.zifang.z.agent.kernel.engine.*` |

### 关于凭据（只写名字，不写值）

- 本仓**不读任何环境变量**：`System.getenv` 实测 **0 命中**。API key 一律由调用方从外部（消费仓的
  yml / 环境变量 / 密钥服务）取出后经**构造器参数**传入，例如 `new OpenAIProvider(apiKey, apiBase)`。
- `CredentialStore` 的契约键名写在 javadoc 里，形如 `openai.api_key` / `anthropic.api_key`；
  `get(key)` 返回明文，`list()` 只返回 key 不返回值，`isEncrypted()` 表示是否加密落盘。
- 鉴权头形态（读代码可知，不含任何值）：OpenAI 兼容协议走 `Authorization: Bearer <apiKey>`，
  Anthropic 走 `x-api-key`。**任何 key 值都不得写进本仓文件、README 或镜像层。**

---

## 🏗️ 项目结构

`<modules>` 共 **27** 条，与磁盘目录**逐字一致**（复算：
`diff <(rg -o '<module>[^<]+</module>' pom.xml | sed 's/.*<module>//;s/<.*//' | sort) <(ls -d z-agent-kernel-* | sort)` ⇒ 空）。

```
z-agent-kernel/
├── pom.xml                    # 聚合根：27 个 <module> + 28 条 reactor 自钉 DM + central profile
├── z-agent-kernel-types/      # MessageRole（5 值）· TokenUsage · AudioFormat —— 全仓共享基础类型
├── z-agent-kernel-exception/  # 仅 package-info，0 类型（各模块异常实际是自己的内嵌类）
├── z-agent-kernel-classifier/ # 仅 package-info，0 类型
├── z-agent-kernel-message/    # Msg · ToolCall · MessageType —— 内部统一消息
├── z-agent-kernel-tool/       # Tool · BaseTool · ToolRegistry · ToolSchemaBuilder · ToolArguments
│                              #   · ToolDescriptor · ToolsetDistributions · ToolResult
├── z-agent-kernel-llm/        # LlmProvider · Model(Capability) · ChatCompletions{Request,Response}
│   └── .../provider/, .../support/   # 7 provider + LlmHttp(okhttp+SSE) + LlmException
├── z-agent-kernel-memory/     # MemoryStore · MemoryItem · TextMemoryItem · InMemoryMemoryStore · MemoryProvider
├── z-agent-kernel-agent/      # Agent · AgentRequest/Response · AgentContext · ContextEngine
│                              #   · IterationBudget · InterruptFlag · SteerQueue · DelegateSpec
│                              #   · group/(GroupChatRunner · Participant · GroupMessage · ResponsePolicy …)（0.2.3 新增）
├── z-agent-kernel-event/      # Event · EventEnvelope · EventBus · SyncEventBus · AsyncEventBus
├── z-agent-kernel-middleware/ # Middleware · MiddlewareChain(+MiddlewareAbortedException)
├── z-agent-kernel-state/      # State · StateManager · StateSnapshot · SessionStore · InMemorySessionStore
├── z-agent-kernel-pipeline/   # Pipeline · PipelineStep —— 只有接口，0 实现（多步/多 agent 编排序列）
├── z-agent-kernel-workspace/  # Workspace(read/write/list/exists/exec + ExecResult) —— 只有接口
├── z-agent-kernel-formatter/  # Formatter<T>(Direction 枚举) —— 只有接口
├── z-agent-kernel-embedding/  # Embedding SPI（实现方 z-vector）
├── z-agent-kernel-rag/        # RagPipeline(retrieve/buildContext) + Document（实现方 z-kb）
├── z-agent-kernel-tts/        # Tts + TtsOptions + TtsStream（synthesize/synthesizeStream/openStream）
├── z-agent-kernel-realtime/   # Realtime + RealtimeSession（含 endTurn）+ RealtimeEvent（含 partial/audioFormat）
├── z-agent-kernel-asr/        # Asr + AsrSession + AsrEvent —— 流式语音识别(SSR)契约（0.2.4 新增）
├── z-agent-kernel-skill/      # Skill · SkillLoader · SkillDocument · MarkdownSkillLoader（有实现）
├── z-agent-kernel-mcp/        # McpClient · McpTransport · StdioMcpTransport（有实现：子进程 stdio）
├── z-agent-kernel-credential/ # CredentialStore SPI · CredentialPool（有实现：轮换/冷却）
├── z-agent-kernel-permission/ # PermissionCheck SPI + PermissionDeniedException（实现方 z-ctc）
├── z-agent-kernel-console/    # 仅 package-info，0 类型
├── z-agent-kernel-tui/        # 仅 package-info，0 类型
├── z-agent-kernel-app/        # LlmAgent（implements Agent，0.2.3 新增）+ package-info
└── z-agent-kernel-engine/     # 运行时引擎（原 z-agent-engine 迁入）：ReactAgent / LlmReactEngine / AgentUnit /
                               #   Compaction / Skills / AgentTracer / gateway / SSE streaming provider
```

规模实测：main `183` 个 `.java`（= 26 `package-info` + 40 `interface` + 114 `class` + 3 `enum`）共
**13902** 行；test 侧 **2027-01-02 快照**：`32` 个 `.java` 共 **6685** 行（不含本仓 README 自守卫）。**没有任何模块设 `maven.deploy.skip`**（实测 grep 0 命中），
所以 28 个坐标全部可发布 —— 这点与 z-ctc 的"演示应用永不上传"模型不同。

### 运行时契约：代码真正支持的 vs 只写了接口的

`agent` 模块仍然只给契约（`Agent` / `AgentRequest` / `AgentResponse`），**不含** ReAct / Plan 那类主循环；
但 0.2.3 新增的 `app` 模块给了 `LlmAgent` —— 本仓唯一内建主循环的实现（`drive()` 里做工具调用轮转）。
消费仓里 `pipeline → tool → memory/rag → llm` 的完整串联仍发生在消费仓。
main 代码里的跨模块 `import` 边只有这些（逐文件实测）：

```
agent      -> message(6)  tool(1)  types(2)
app        -> agent(10)  llm(6)  message(6)  tool(4)  types(4)
asr        -> types(2)
engine     -> llm(1)  tool(10)
llm        -> message(12) tool(1)  types(12)
memory     -> message(3)
message    -> types(1)
realtime   -> types(1)
tts        -> types(1)
```

`pipeline` / `rag` / `state` / `workspace` / `formatter` / `mcp` / `credential` 之间**零跨模块引用**：
它们各自定义契约，不认识彼此。真正的组装证据在仓外——组织内 `implements Agent|Pipeline|LlmProvider|
MemoryStore|SessionStore|McpClient|CredentialStore|Skill|Tool` 的类分布为
`z-bot-core` 35 处、`z-team` 多处（原 `z-agent-engine` 迁入 `z-agent-kernel-engine` 后统一走 kernel 坐标）、
`z-agent` 多处、`z-agent-kernel` 自身多处、`z-llm-gateway-core` 2 处、`z-opc` 2 处。

### 哪些"面"是有名字没东西的

1. **4 个模块只有 `package-info.java`**：`classifier` / `console` / `exception` / `tui`。
   其中 `exception` 的自述是"所有 kernel 子模块异常的根"——但本仓没有任何异常基类，异常是各模块的
   内嵌类（`LlmException`、`CredentialStore.CredentialNotFoundException`、
   `PermissionCheck.PermissionDeniedException`、`MiddlewareChain.MiddlewareAbortedException`、
   `InterruptFlag.AgentInterruptedException`）。
   （`app` 已不再是空壳：0.2.3 起有 `LlmAgent` 实现 `Agent`。）
2. **210 支 `@Test` 只落在 13 个模块**：`llm` 55 / `tool` 28 / `engine` 20 / `agent` 19 / `tts` 18 / `app` 17 /
   `asr` 12 / `mcp` 21 / `types` 8 / `skill` 4 / `realtime` 4 / `credential` 2 / `state` 2；其余 **14 个模块零测试**（`classifier` / `console` / `embedding` / `event` /
   `exception` / `formatter` / `memory` / `message` / `middleware` / `permission` / `pipeline` /
   `rag` / `tui` / `workspace`）—— `llm` 那 52 支测的是**协议层与组合层**（故障切换 / 零模型规则应答），
   7 个 provider 实现本身仍一支没测。
   复算（口径排除本仓 README 自守卫 `ReadmeClaimsTest.java`，否则 `tool` 会被自己数进去）：
   `for m in z-agent-kernel-*; do printf "%-14s %s\n" "${m#z-agent-kernel-}" "$(rg --no-ignore -c '@Test' -g '!ReadmeClaimsTest.java' "$m" 2>/dev/null | awk -F: '{s+=$2} END {print s+0}')"; done`
3. **9 个模块在 foundation 内除版本表外没有任何消费者 pom 引用**：
   `app` / `classifier` / `console` / `exception` / `permission` / `pipeline` /
   `rag` / `state` / `tui`。（语音三件 `asr` / `realtime` / `tts` 自 0.2.4 起由仓外 `z-voice-demo` 消费；
   `embedding` 由 `z-agent` 根 POM DM 钉版，但只作为 z-code-core / z-memory 的传递依赖，`z-agent` 源码无直接 import。）
   复算（foundation 根跑，必须同时排掉本仓与 `z-boot/z-boot-parent` 的版本表，否则 27 个全被算成"被引用"）：
   `rg --no-ignore -l --glob 'pom.xml' '<artifactId>z-agent-kernel-<mod></artifactId>' . | grep -v '^\./z-agent-kernel/' | grep -v '^\./z-boot/z-boot-parent/'`

### 谁在用哪一块（实测，排除本仓与 `z-boot-parent` 的版本表）

| 被引用的 kernel 模块 | 引用它的仓 |
|---|---|
| `tool` | z-agent · z-bot · z-llm-gateway · z-opc · z-skill |
| `types` / `message` | z-agent · z-agent-proxy · z-bot · z-llm-gateway · z-skill |
| `llm` | z-agent · z-bot · z-llm-gateway · z-voice-demo |
| `agent` | z-agent · z-agent-proxy · z-bot |
| `memory` / `event` / `middleware` | 仅 z-bot |
| `embedding` | z-agent（仅根 POM DM 钉版；由 z-code-core / z-memory 传递，无直接 import） |
| `credential` / `formatter` / `mcp` / `workspace` | 仅 z-bot |
| `engine` | z-agent · z-team |
| `skill` | 仅 z-skill |
| `asr` / `realtime` / `tts` | 仅 z-voice-demo |

消费侧版本：`z-agent` 与 `z-team` 已切到 `0.2.6`（含 `z-agent-kernel-engine`，需本地 `mvn install` 新坐标）；`z-bot` 钉 `0.2.1`、`z-opc` 钉 `0.2.5`，`z-skill` / `z-llm-gateway` 还钉 `0.1.0`；
`z-voice-demo` 钉 `0.2.4`（本地领先版，Central 上尚未发布，demo 需 `mvn install` 后才能引到 `asr` 坐标）。

---

## 🔧 技术栈

| 层级 | 技术（全部来自 pom 实测） |
|------|---------------------------|
| 语言 / 运行时 | Java 17（2026-10-30 火车；口径由 `z-boot-parent:1.2.6` 下发，本仓不重复声明） |
| 构建 | Maven · CI-friendly `${revision}` + `flatten-maven-plugin:1.7.3`（`updatePomFile=true`, `oss`） |
| HTTP / 流式 | `com.squareup.okhttp3:okhttp` + `okhttp-sse` 4.12.0 —— **`llm` / `engine` 模块使用** |
| JSON | 走 `z-util-parser-json`（`llm` / `engine` 模块声明）—— **全仓零 Jackson 坐标**：没有任何 pom 声明该坐标，源码零 `com.fasterxml` import；只有根 pom 与 `llm/pom.xml` 的注释里提过版本号 |
| Kotlin 兜底 | 根 DM 把 `kotlin-stdlib{,-common,-jdk7,-jdk8}` 钉 `1.9.21`，拒绝父链 `spring-boot-dependencies:2.7.18` 带来的 1.6.21 静默降级 |
| 测试 | JUnit 4（`org.junit.Test`）为主、JUnit 5（`org.junit.jupiter.api.Test`）并存 —— 根 POM 全局 test 依赖带 `junit-jupiter` + `junit-vintage-engine`，全模块可用；`TemporaryFolder` 规则 **1** 处（`skill/MarkdownSkillLoaderTest`） |
| 未使用 | Spring / Spring Boot、MyBatis、JDBC —— `java.sql|jdbc|DataSource|sqlite` 命中 **0 文件**；日志仅 `engine` 声明 `log4j-api`（无日志实现绑定） |

---

## 🚀 快速开始

### 编译与测试

```bash
mvn clean install -DskipTests   # 全 reactor：聚合根 + 27 模块
mvn test                        # 210 支测试（复算口径排除本仓 README 自守卫），纯 JVM
```

解析顺序要求能拿到 `io.github.yuku123:z-boot-parent:1.2.6`（实测 repo1 200）。模块 POM 的
`<dependency>` 一律不写字面版本：兄弟模块由根 DM 的 28 条 `${project.version}` 自钉，第三方由父链下发。

### 作为依赖消费

`0.2.3` 已在 Maven Central（`0.2.4` 是本地领先版、尚未发布），下游**不需要**本机 `mvn install`：

```xml
<dependency>
    <groupId>io.github.yuku123</groupId>
    <artifactId>z-agent-kernel-tool</artifactId>
    <!-- 版本可不写：继承 z-boot-parent 即由 parent 属性下发 0.2.1 -->
</dependency>
```

### 最小可用样例（不需要网络即可跑通的部分）

```java
ToolRegistry registry = new ToolRegistry();
registry.register(myTool, "file");                      // toolset 分组
Map<String, Object> schema = new ToolSchemaBuilder()
        .string("path", "文件路径")
        .integer("limit", "行数上限", false)
        .build();                                       // OpenAI function 格式
MemoryStore<TextMemoryItem> mem = new InMemoryMemoryStore("session-42");
InMemorySessionStore sessions = new InMemorySessionStore();
CredentialPool pool = new CredentialPool(keysFromStore); // 多把 key 轮换 + 失败冷却
LlmProvider provider = new OpenAIProvider(apiKeyFromStore, apiBase);  // key 只经参数进来
```

只有 `z-agent-kernel-llm` 的 provider 与 `z-agent-kernel-mcp` 的 stdio 传输会触达外部：
前者向 provider base URL 发 HTTPS 请求（需要调用方自备 key），后者 `ProcessBuilder` 拉起子进程。

---

## 🔌 对外接口面

本仓**没有 HTTP API**（0 个 Controller，实测见首节）。"接口"是 Java SPI，消费方按需实现：

| SPI | 模块 | 实测方法签名 | javadoc 指定的实现方 |
|-----|------|--------------|----------------------|
| `Agent` | agent | `getName` / `run(AgentRequest)` / `streamRun(req, onStep, onComplete, onError)` / `reset` | z-agent、z-bot |
| `ContextEngine` | agent | `onSessionStart` / `update(inputTokens, outputTokens)` / `shouldCompress` / `compress(history, Summarizer)` | 上层可插拔替换 |
| `LlmProvider` | llm | `name` / `listModels` / `supportsModel` / `chat` / `streamChat` / `providerParams` | 本仓已给 7 个 |
| `Tool` | tool | `getName` / `getDescription` / `getSchema` / `execute(Map)` → `ToolResult` | 业务侧 |
| `MemoryStore` / `MemoryProvider` | memory | `getScope` / `save` / `load(id)`→`Optional` / `search(query, limit)` / `delete` / `listRecentMessages`；Provider 侧 `name`/`prefetch`/`sync`/`save` | 本仓给内存版 |
| `SessionStore` | state | `createSession` / `appendMessage` / `messages` / `updateSession` / `session` / `listSessions` / `search(query, limit)` / `deleteSession` / `close` | z-bot（SQLite+WAL） |
| `State` / `StateManager` | state | `getScope`/`get`/`set`/`delete`/`snapshot()`；`newState(scope)`/`snapshot(State)`/`restore(StateSnapshot)` | 上层 |
| `Pipeline` / `PipelineStep` | pipeline | `execute(PipelineContext)` → `PipelineResult`(含 `StepTrace`)；`PipelineStep.execute` → `StepResult(Status, output, nextStepName)` | 上层编排 |
| `Workspace` | workspace | `getScope` / `read` / `write` / `append` / `exists` / `list` / `delete` / `exec(cmd, args, timeoutMs)` → `ExecResult` | sandbox 侧 |
| `RagPipeline` / `Embedding` | rag / embedding | `retrieve(query, topK)` → `List<Document>` / `buildContext(docs)`；`embed`/`embedBatch`/`dim`/`model` | z-kb / z-vector |
| `McpClient` / `McpTransport` | mcp | `connect` / `listTools` / `call` / `disconnect` / `isConnected`；传输层 `open` / `request(json)` / `close` / `isOpen` | 本仓给 `HttpMcpClient` / `HttpMcpTransport` / `StdioMcpTransport`（协议面对齐 z-mcp `/mcp`，但 z-mcp 不实现本 SPI）；消费者 z-team / z-llm-bot |
| `CredentialStore` | credential | `get(key)` / `list()` / `isEncrypted()` | z-mist |
| `PermissionCheck` | permission | `isAllowed(subject, action, target)` / `permissionsOf(subject)` + `PermissionDeniedException` | z-ctc |
| `Skill` / `SkillLoader` | skill | `name` / `description` / `tools()` → `Map<String, ? extends Tool>` / `version` / `trigger`；`load` SKILL.md | z-skill |
| `Formatter` | formatter | `getProtocol` / `getDirection` / `format(T)` / `parse(String)`，`Direction ∈ {REQUEST, RESPONSE, BIDIRECTIONAL}` | 上层；当前实际协议转换写在 llm provider 内部 |
| `Tts` / `Realtime` / `Asr` | tts / realtime / asr | `synthesize(text, voice, options)` → `InputStream` / `defaultVoice` / `synthesizeStream(text, voice, options, onChunk, onError, onComplete)` / `openStream(voice, options, onChunk, onError, onComplete)` → `TtsStream`(`speak`/`finish`/`stop`/`close`)；`open(onEvent, onError)` → `RealtimeSession`(`sendAudio`/`sendText`/`endTurn`/`interrupt`/`close`)；`open(onEvent, onError)` → `AsrSession`(`sendAudio`/`endTurn`/`close`) | 语音服务侧（⚠️ 原写 z-msg 是错的：z-msg 的 Realtime 是消息推送） |
| `FailoverLlmProvider` / `RuleBasedLlmProvider` | llm | `entry(name, provider, model)` / `names()` / `skippedNow()` / `chat(request)` / `streamChat(...)`；`rule(reply, keywords...)` / `keyword(keyword, reply)` / `match(messages)` / `reply(messages)` / `chat(request)` / `streamChat(...)` | 本仓给的**组合层**，厂商协议适配留给实现方 |
| `FailoverAsr` | asr | `entry(name, asr, enabled)` / `names()` / `activeName()` / `open(onEvent, onError)` / `close(session)` / `inputFormat()` | 本仓给的**组合层** |
| `FailoverTts` | tts | `entry(name, tts, enabled)` / `names()` / `defaultVoice()` / `synthesize(text, voice, options)` / `openStream(voice, options, onChunk, onError, onComplete)` / `synthesizeStream(text, voice, options, onChunk, onError, onComplete)` | 本仓给的**组合层** |
| `AudioBytes` | types | `pcm16ToWav(pcm, sampleRate, channels)` / `pcm16ToWav(pcm, format)` / `toDataUrl(audio, mimeType)` / `toBase64(audio)` / `utf8(text)` | 本仓给的字节工具 |
| `EventBus` | event | `publish(envelope)` / `publish(source, event)` / `subscribe(typePattern, handler)` → `Subscription.cancel()` / `close` | 本仓给 sync + async 两版 |

---

## 🧪 测试

```bash
mvn -o test                     # 210 支（复算口径排除本仓 README 自守卫）；Java 17 编译产物，不起端口
```

- 分布（复算口径排除本仓 README 自守卫 `ReadmeClaimsTest.java`）：`llm` 55 / `tool` 28 / `engine` 20 / `agent` 19 / `tts` 18 / `app` 17 / `asr` 12 / `mcp` 21 / `types` 8 / `skill` 4 / `realtime` 4 / `credential` 2 / `state` 2，合计 210 支。
- **唯一碰操作系统的是 `mcp` 模块那 9 支**（`StdioMcpTransportTest` 3 支 + `StdioMcpTransportTimeoutTest` 6 支）：
  它们拿 `/bin/cat` 当"回声 MCP server"起子进程（`new StdioMcpTransport(Arrays.asList("/bin/cat"))`）。
  ⇒ 这 9 支在无 POSIX shell 的环境下会红，不是网络红；`llm` 的 7 个 provider 完全不进测试，因此本仓测试**不会发出任何外网请求**。
  另有 HTTP 传输的 12 支（`HttpMcpTransportTest` 8 支 + `HttpMcpClientTest` 4 支）只绑本机回环端口、不起子进程，合计 `mcp` 21 支。
- **14** 个模块零测试（含 `pipeline` / `rag` / `permission` / `embedding` 等纯接口模块，接口无逻辑可测）；完整名单见上方「哪些"面"是有名字没东西的」第 2 条。

---

## 📦 发布

无 `Dockerfile` / `docker-compose*.yml` / `deploy/` / `k8s/` / `Makefile`（实测目录树为空），
本仓唯一产物是上传 Maven Central 的 jar。发布走根 POM 的 `central` profile：

```bash
mvn -P central deploy           # source jar + javadoc jar + gpg 签名 + central-publishing-maven-plugin 0.8.0
```

该 profile 把 `maven-deploy-plugin` 显式 `skip=true`，实际上传交给
`org.sonatype.central:central-publishing-maven-plugin`（`autoPublish=true`、`waitUntil=uploaded`）。
签名口令、`CENTRAL_USERNAME` / `CENTRAL_TOKEN` 等一律由发布机的环境变量/密钥环提供，**不得出现在仓内文件**。

---

## 🐞 已知未收口的缺陷（读过代码确认在，不是测出来的红）

- `StdioMcpTransport.request()` 的响应配对仍用 `trimmed.contains("\"id\":" + id)`（`trimmed = line.trim()`，`:107`），
  server 回**非紧凑 JSON**（`"id": 7` 带空格）就永不命中 —— 读线程会一直跳过那一行。
  复算：`sed -n '92,137p' z-agent-kernel-mcp/src/main/java/com/zifang/z/agent/kernel/mcp/StdioMcpTransport.java`
- 旧缺陷里的"超时管不住、会永久挂住"那一半**已修复**：读 stdout 已搬到独立 daemon 线程，
  主线程用 `BlockingQueue.poll(剩余时间)` 真等（`:96` / `:125`），server 不回话时 30s 超时抛
  `TimeoutException`（`:127`），不再卡死；该模块也补了 `StdioMcpTransportTimeoutTest`（6 支）覆盖这条。
- 同文件 `:66` 的 `initialize` 握手把 `clientInfo.version` 写死 `"0.2.0"`，而本仓 `<revision>` 已是
  `0.2.6`（Central 上已发布的最新仍是 `0.2.3`；HTTP 侧 `HttpMcpTransport` 的握手同样写死 `"0.2.0"`）。复算：`grep -n 'clientInfo' .../StdioMcpTransport.java`
- 上述 `clientInfo` 那条不被该模块 21 支测试覆盖。
- 根 POM `<description>` 的"1:1 对齐 agentScope"没有任何机器检查，别当验收结论。
- **语音三契约（`asr` / `realtime` / `tts`）在本仓仍只有契约没有实现**：0.2.4 之前它们是零测试、零消费者的死面，现在契约补齐并有 34 支契约测试（`asr` 12 / `tts` 18 / `realtime` 4），但**仓内仍无实现方** —— 唯一实现是仓外的 `z-voice-demo`。
  ⇒ 下游要接语音，仍需自己实现这三个契约，或直接依赖 demo。
- **`FailoverAsr` 只在"建连阶段"挑一家**：ASR 是**有状态**的（音频要连续喂给同一家），中途换厂商等于放弃已积累的上下文，
  ⇒ 契约**不做"谁先出结果就用谁"的竞速**，只做"按可用性选一家"。
- **`FailoverLlmProvider` / `FailoverTts` 的熔断计数是进程内的**（内存里的 `consecutiveFailures`），多副本部署时各副本各算各的。
  ⇒ 需要全局熔断/全局额度感知的话，得在消费侧（网关层）实现，本仓只保证**单进程内**不反复撞同一家。
- **`FailoverTts` 的"换家"是文本重放，不是音频续接**：换过去后新的一家**从零合成**已喂过的文本 ⇒ 音色/语速与前一家可能不同（但用户一个字的没听到，听不出来）；已经吐过音频则**不换**。
- **`RuleBasedLlmProvider` 的匹配是朴素 `contains`**：没有同义词、没有意图、没有多轮上下文 ⇒ 只能当第一档兜底 / FAQ，不能替代大模型。
- `Asr` 的 `endTurn()` 与"服务端自带 VAD 断句"**没有仲裁机制**：百炼 `paraformer-realtime` 自带 VAD，会在静音后自行断句，与上层按静音时长调用的 `endTurn()` 可能重复触发同一句。  ⇒ 实现方需自行去重（本仓契约不替实现方做这个决定）。
- `Tts.openStream(...)` 的**默认实现是整段缓冲到 `finish()` 再合成**（语义对、首字延迟高）；真增量要实现方覆写它。⇒ 延迟敏感的场景不能只用默认实现。
- `TtsOptions.pitch` 曾经是 `Float` 且默认 `1.0f` —— MiniMax `t2a_v2` 的 `voice_setting.pitch` **只接受整数**，
  传浮点一律被拒成 `2013 invalid params, invalid message format`（2026-10-23 真实链路实测：浮点 `0.0`/`1.0`/`2.0` 全被拒，整型 `0`/`1`/`2` 全通过）。
  ⇒ 0.2.4 已把 `pitch` 改成 **`int` 半音偏移、默认 0**，从**类型上**杜绝实现方把它序列化成浮点。
- 根 POM 注释（`pom.xml:143-146`）仍写"`z-boot-fleet` 里 kernel 槽位钉的是 0.1.1（0.2.0/0.2.1 实测 404）"（该注释已陈旧：fleet 文件夹随 2026-10-08 火车制拓扑退役，槽位并进了 `z-boot-parent`），
  已过期两重：`z-boot-fleet` 仓已退役（版本表并进 `z-boot-parent:1.2.6`，该格现钉 `0.2.1`），
  且 `0.2.1` / `0.2.2` / `0.2.3` 现在都在 repo1 上（`maven-metadata.xml` 实测）。

---

## 文档目录

本项目文档统一收口在 `_doc/` 下（八类固定编号表，桶按需存在）:

- [`_doc/001_arch/`](_doc/001_arch/) — 架构、接口、DB schema、协议、路线图
- [`_doc/003_script/`](_doc/003_script/) — 构建与发布脚本（GPG passphrase 注入器）

---

## 📄 License

MIT，见仓库根 [`LICENSE`](LICENSE)（`Copyright (c) 2026 z-opc-foundation`），根 POM `<licenses>` 同声明。

_Maintained by the z-opc-foundation organization._

---

<!-- z-opc-foundation-sibling-registry:v1 -->
## 🔗 兄弟仓全景（z-opc-foundation 组织）

本仓隶属于 [z-opc-foundation](https://github.com/orgs/z-opc-foundation/repositories) 组织——一人公司基座的全部自研件（现存 93 仓，含私有仓；口径 2026-12-30 实读 lead 兄弟仓清单）。
> 产品成线后迁出本组织的仓（z-biz-erp / z-biz-rpa 迁入 [z-biz](https://github.com/orgs/z-biz) 组织）不在本清单内；已退役仓（z-agent-proxy / z-kb / z-ontology）迁至 [z-trash](https://github.com/z-trash) 组织 archived 只读。总清单权威持有处在 [z-opc-foundation-lead](https://github.com/z-opc-foundation/z-opc-foundation-lead) `008_组织规范/005_兄弟仓清单.md`。

| 仓 | 一句话说明 |
|---|---|
| [z-agent](https://github.com/z-opc-foundation/z-agent) | 云端 Agent 平台的库与 starter——ReAct/Plan 实现 + 注册中心 + REST 网关 + 只读控制面 |
| [z-agent-kernel](https://github.com/z-opc-foundation/z-agent-kernel) | Agent 框架基座——消息/工具/记忆/provider/会话 SPI + 轻量默认实现（纯 POJO 无 Spring） **（本仓）** |
| [z-arthas](https://github.com/z-opc-foundation/z-arthas) | 纯 z-util 生态的 Java 在线诊断工具（对标 Arthas；原名 arthas，2026-12-24 正名）——attach 运行中 JVM，watch/trace/stack/monitor/tt/jad/dump/redefine/mc/ext；1.5.0 纯反射接入 z-jvm guest VM |
| [z-asset](https://github.com/z-opc-foundation/z-asset) | 企业资产台账——实物设备全生命周期 + 域名/证书/许可到期提醒 |
| [z-beat](https://github.com/z-opc-foundation/z-beat) | 轻量服务端日志采集代理（Z-BEAT）——按 z-observer 帧协议采集上报，配 z-observer / z-olap 消费 |
| [z-biz](https://github.com/z-opc-foundation/z-biz) | 商务外壳域——客户/合同/票据/对账四聚合 |
| [z-boot](https://github.com/z-opc-foundation/z-boot) | Spring Boot Starter 聚合仓 + 版本权威（火车制）——唯一消费入口 z-boot-parent |
| [z-bot](https://github.com/z-opc-foundation/z-bot) | 本地 agent 应用——终端 CLI + HTTP/SSE web 控制台 + 多通道 gateway（飞书/钉钉/webhook） |
| [z-cache](https://github.com/z-opc-foundation/z-cache) | RESP2 协议兼容的分布式内存缓存——Java 8 + Netty，Redis 客户端零修改直连 |
| [z-camuda](https://github.com/z-opc-foundation/z-camuda) | 【已退役·归档】基于 Camunda 的工作流封装层（原 z-wf 改名，与现行 z-wf 无共同历史） |
| [z-chaos](https://github.com/z-opc-foundation/z-chaos) | 纯 z-util 生态的 Java 混沌工程/故障注入工具（对标 ChaosBlade 的 JVM 方法级注入面）——attach 运行中 JVM，不改代码不重启，对指定类/方法注入延迟/异常/返回空值/比例抽样故障，destroy/reset 秒级回滚字节码 |
| [z-cognition](https://github.com/z-opc-foundation/z-cognition) | 业务认知域/认知舱——术语/概念/证据链 + memory/kb/ontology 渐进式模块 |
| [z-community](https://github.com/z-opc-foundation/z-community) | 社区线——技术社区/学习专栏/市场资源（自 z-team-org-community 独立成仓） |
| [z-config](https://github.com/z-opc-foundation/z-config) | 分布式配置中心 + 服务注册中心（类 Nacos）——Netty 长连接推送 + React 控制台 |
| [z-coord](https://github.com/z-opc-foundation/z-coord) | 分布式协调基础层（Raft 共识 + MVCC KV + Lease + Watch + Txn + 选主/锁/服务注册 recipe）——对标 etcd/ZooKeeper 内核，z-opcs/z-rpc 已依赖 |
| [z-crm](https://github.com/z-opc-foundation/z-crm) | 客户关系管理（CRM）——客户/联系人/商机/跟进/线索/合同/回款/任务/工单 9 表 + 总览统计，一个依赖拿到全套 `/api/crm/**` 与 `/z-crm/*` 前端面 |
| [z-ctc](https://github.com/z-opc-foundation/z-ctc) | 4A 中心——认证/授权/账户/审计，多租户 JWT + SSO 跨子域 |
| [z-db](https://github.com/z-opc-foundation/z-db) | 自研 Java 17 嵌入式关系型数据库——SQL/索引/事务/WAL+快照持久化 + JDBC 驱动 |
| [z-depot](https://github.com/z-opc-foundation/z-depot) | 自研制品仓库——Maven/npm/OCI 镜像与通用制品托管，替代外部 Nexus（2026-12-30 建仓并推送骨架） |
| [z-dms](https://github.com/z-opc-foundation/z-dms) | 数据源管控底座——统一登记、统一建池、统一探活、变更统一推送 |
| [z-docdb](https://github.com/z-opc-foundation/z-docdb) | 轻量嵌入式文档数据库（JSON 文档 + 过滤器 + 更新算子 + 二级索引 + 聚合）——存储引擎复用 z-util-kv，零第三方运行时依赖 |
| [z-env](https://github.com/z-opc-foundation/z-env) | 本地中间件与基础设施环境——31 个 docker-compose 场景 + make 一键运维 |
| [z-erp](https://github.com/z-opc-foundation/z-erp) | 进销存（ERP）全栈独立仓——物料/供应商/仓库/库存/采购/销售/退货/调拨/盘点 17 表 + 总览，出入库校验库存走事务回滚（⚠ 2026-11-18 旧 z-erp 迁入 z-biz 更名 z-biz-erp；本仓为 2026-12-19 同名重建新仓，与旧仓无共同历史） |
| [z-etl](https://github.com/z-opc-foundation/z-etl) | ETL 引擎——DataX 式线性作业 + Flink 式 DAG 流管道（键控状态/水位/窗口） |
| [z-ext](https://github.com/z-opc-foundation/z-ext) | Java 扩展点框架——@ExtPoint/@ExtImpl 运行期选实现，五档侵入方式 |
| [z-fms](https://github.com/z-opc-foundation/z-fms) | 新制造财务管理系统（FMS）——总账/凭证/科目/账簿/结账/应收应付/往来/资金/费用/成本/固定资产/工资/预算/发票税务/报表/分析/驾驶舱 16 域 + z-meta 元数据仓，`/api/fms/**` 与 `/z-fms/*` |
| [z-frontend-chart](https://github.com/z-opc-foundation/z-frontend-chart) | 平台共享图表包 @yuku123/z-frontend-chart——自研零依赖 Canvas 2D 引擎（16 类图型）+ ECharts 适配层 + ChartOption 契约（2026-12-19 自 z-frontend-render 隔离；0.3.0 图型大扩展） |
| [z-frontend-common](https://github.com/z-opc-foundation/z-frontend-common) | 全仓共享前端基座——AppLayout/LoginPage 等前端规范的唯一承载 |
| [z-frontend-markdown](https://github.com/z-opc-foundation/z-frontend-markdown) | Markdown 通用共享组件包（npm）——MarkdownLiveEditor/NoteMarkdown/MermaidBlock 单一真源 |
| [z-frontend-render](https://github.com/z-opc-foundation/z-frontend-render) | 平台共享前端渲染引擎——后端 schema 是唯一事实源，报表与低代码共用 |
| [z-graph](https://github.com/z-opc-foundation/z-graph) | 独立图数据库——MVCC 版本链存储 + OpenCypher 子集 + Bolt 风格协议 + React 控制台 |
| [z-gw](https://github.com/z-opc-foundation/z-gw) | 自研高性能 API 网关——Netty 手写运行时，Route/Predicate/Filter 模型可嵌 Spring Boot |
| [z-indexer](https://github.com/z-opc-foundation/z-indexer) | 【已抛弃·不克隆】代码索引服务——仓库注册表 + 定时重建索引 + 符号/调用链查询（CEO 2026-12-16 口径已抛弃，能力归 z-cognition 承接） |
| [z-introduce](https://github.com/z-opc-foundation/z-introduce) | 组织仓库展示站——全仓实测元数据汇总成可搜索静态站点 |
| [z-jvm](https://github.com/z-opc-foundation/z-jvm) | 用 Java 写的迷你 JVM——自研类加载 + 字节码解释器 + 宿主互操作；1.1.0 带 guest 诊断桥（可被 z-arthas attach 观测与热替换） |
| [z-kv](https://github.com/z-opc-foundation/z-kv) | 自研 Java 17 嵌入式有序 KV 引擎——LSM-Tree/WAL/SSTable/Bloom 过滤/快照/写批/分级压缩，零第三方运行时依赖（2026-12-30 建仓并推送；此前本地无 .git） |
| [z-laya](https://github.com/z-opc-foundation/z-laya) | 本地决策模型服务与语料/训练管理台——Jev 兼容的结构化判定（choice/score/noul 带概率），自养语料与模型（2026-12-30 建仓并推送；此前本地无 .git） |
| [z-lc](https://github.com/z-opc-foundation/z-lc) | 低代码平台——DB 驱动通用 CRUD 引擎 + 报表/模型设计框架 |
| [z-llm-agent](https://github.com/z-opc-foundation/z-llm-agent) | CLI Agent 服务化——把本机 CLI agent（CC/Hermes/Qoder 等）暴露成 OpenAI 兼容对话 API |
| [z-llm-gateway](https://github.com/z-opc-foundation/z-llm-gateway) | LLM 网关——OpenAI/Anthropic 双协议面 + 多 vendor 凭据池、限流与 token 记账 |
| [z-llm-msghub](https://github.com/z-opc-foundation/z-llm-msghub) | msgHub 中心消息路由——WebSocket 中心枢纽 + Agent 侧客户端 SDK |
| [z-mcp](https://github.com/z-opc-foundation/z-mcp) | MCP 服务端 + 上游聚合网关——Java 8 手写协议层，Spring Boot 自动装配 |
| [z-meta](https://github.com/z-opc-foundation/z-meta) | 元数据管理平台——租户/应用/接口清单登记 + @BizModel 业务模型采集 |
| [z-mill](https://github.com/z-opc-foundation/z-mill) | 资料磨坊——全格式文档转 Markdown/JSON/纯文本/HTML（对标 MinerU） |
| [z-mist](https://github.com/z-opc-foundation/z-mist) | KMS 分布式密钥/秘密管理平台——集中加密存储 + Netty 协议 + starter 嵌入 |
| [z-mq](https://github.com/z-opc-foundation/z-mq) | 自研分布式消息队列——NameServer+Broker+Store，形状对标 RocketMQ、自有 Netty 协议 |
| [z-msg](https://github.com/z-opc-foundation/z-msg) | 多通道消息 + WebSocket 实时下发基础设施——短信/邮件/站内信/Webhook/IM 平台 |
| [z-observer](https://github.com/z-opc-foundation/z-observer) | 可观测性域——指标/日志/链路 + 告警引擎 |
| [z-olap](https://github.com/z-opc-foundation/z-olap) | 自研 Java 17 嵌入式列式分析与日志数仓——时间分区/WAL/列式压缩段 + SQL 分析查询 + 保留与压缩 |
| [z-opc](https://github.com/z-opc-foundation/z-opc) | 一人公司统一后端+统一前端——单 JVM all-in-one 承载协作/Agent/RPA/交易/资产等业务域与自研中间件 |
| [z-opc-foundation-lead](https://github.com/z-opc-foundation/z-opc-foundation-lead) | 组织治理大脑——事实表、强制规范、跨仓工具集、新机器恢复钥匙（本清单权威持有处） |
| [z-opcs](https://github.com/z-opc-foundation/z-opcs) | 任务撮合/服务市场——用户付费发布诉求，持有者接单完成，金额自动瓜分 |
| [z-ops](https://github.com/z-opc-foundation/z-ops) | 个人公司运维平台——部署单元/镜像构建/WebShell/K8s 巡检 + Ops Agent 执行器 |
| [z-oss](https://github.com/z-opc-foundation/z-oss) | 对象存储服务——自持 local 后端 + aliyun/s3 对接层，starter 注入 OssTemplate |
| [z-product](https://github.com/z-opc-foundation/z-product) | 产品设计信息汇总仓（开发域 PM 工件） |
| [z-qa](https://github.com/z-opc-foundation/z-qa) | 步骤式 API 链路测试平台——用例/计划/执行/报告/质量看板（对标 TestRail·MeterSphere） |
| [z-rpc](https://github.com/z-opc-foundation/z-rpc) | Java 8 + Netty RPC 框架——微内核 + SPI 插件化，形状参照 Dubbo/gRPC |
| [z-rtc](https://github.com/z-opc-foundation/z-rtc) | 生产级实时音视频基础层（WebRTC 信令 + SDP/ICE 协商 + SFU 房间转发 + 媒体轨道模型）——对标 LiveKit/Janus 传输面，JDK 17 + Netty，与 z-voice-demo（ASR/TTS 对话）分工不重叠 |
| [z-schedule](https://github.com/z-opc-foundation/z-schedule) | 分布式任务调度中枢（对标 XXL-Job）——选主 + 时间环排期，starter 嵌入宿主 |
| [z-script](https://github.com/z-opc-foundation/z-script) | 多 DSL 脚本平台 + Mock 平台——沙箱执行/版本灰度/可注册 MCP Tool，starter 内嵌 |
| [z-search](https://github.com/z-opc-foundation/z-search) | 自研 Java 17 全文检索与分析引擎——ES 风格 REST API + 控制台 |
| [z-security](https://github.com/z-opc-foundation/z-security) | 安全线缝合层（原名 z-biz-security，2026-12-15 正名）——场景化策略注册 + 四段流水线缝合与拦截判定 |
| [z-security-audit](https://github.com/z-opc-foundation/z-security-audit) | 审计与合规留痕（数据安全线留痕段）——事件模型 + 哈希链 + 事件出口 SPI + 留存期策略（原 z-audit，2026-12-21 核实 org 内已更名） |
| [z-security-baseline](https://github.com/z-opc-foundation/z-security-baseline) | 终端基线合规引擎（终端安全线预防面）——规则库 + 只读探针 + 判定 + 评分 + 报告 + CLI |
| [z-security-cloud](https://github.com/z-opc-foundation/z-security-cloud) | 云安全态势与权限治理工作台（安全线云原生面）——CSPM 配置检查 + CIEM 权限治理 + 暴露路径 |
| [z-security-compliance](https://github.com/z-opc-foundation/z-security-compliance) | 安全合规与治理工作台（安全线编排系统）——等保2.0/ISO27001 控制项 → 跨仓证据 → 四态评估 + 差距分析 |
| [z-security-detect](https://github.com/z-opc-foundation/z-security-detect) | 端点检测引擎（终端安全线判别面）——规则库 + 条件求值 + 窗口阈值 + 告警抑制 |
| [z-security-forensics](https://github.com/z-opc-foundation/z-security-forensics) | 终端取证引擎（终端安全线复盘面）——证据链 + 时间线 + 可核验取证包 |
| [z-security-llm](https://github.com/z-opc-foundation/z-security-llm) | LLM 应用安全守卫与评测工作台（安全线 AI 攻击面）——四点位护栏 + 工具分级策略 + 红队评测 |
| [z-security-mask](https://github.com/z-opc-foundation/z-security-mask) | 脱敏与遮蔽引擎（数据安全线脱敏段）——按敏感命中位置遮蔽，策略即数据（原 z-mask，2026-12-21 核实已更名） |
| [z-security-network](https://github.com/z-opc-foundation/z-security-network) | 网络安全策略审计台（安全线网络面）——规则表审计 + 遮蔽/冗余 + 推断暴露面 + 分段合规 |
| [z-security-redteam](https://github.com/z-opc-foundation/z-security-redteam) | 紫队与检测覆盖度工作台（安全线红队侧）——威胁画像 + 假设 + 覆盖度 + 检测工程待办 |
| [z-security-response](https://github.com/z-opc-foundation/z-security-response) | 响应处置引擎（终端安全线动手面）——剧本 + 审批闸 + 执行器 + 回滚 |
| [z-security-secret](https://github.com/z-opc-foundation/z-security-secret) | 凭据泄露检测台（安全线 secret 扫描面）——规则 + 掩码指纹 + 白名单 + 准入闸（不存原文不验活） |
| [z-security-sense](https://github.com/z-opc-foundation/z-security-sense) | 敏感识别与分类分级引擎（数据安全线底座）——规则目录 + 可插拔识别器 + 分类分级（原 z-sense，2026-12-21 核实已更名） |
| [z-security-supplychain](https://github.com/z-opc-foundation/z-security-supplychain) | 软件供应链安全与准入工作台（安全线供应链面）——SBOM + 依赖漏洞 + 许可证 + 制品验签 + 准入闸 |
| [z-security-telemetry](https://github.com/z-opc-foundation/z-security-telemetry) | 终端采集与遥测引擎（终端安全线事实来源）——事件模型 + 5 类探测器 + 编排 + 去重 + NDJSON 导出 |
| [z-security-threatintel](https://github.com/z-opc-foundation/z-security-threatintel) | 威胁情报与狩猎工作台（终端安全线情报面）——IOC 库 + 导入校验 + 指标比对 + 狩猎 |
| [z-security-threatmodel](https://github.com/z-opc-foundation/z-security-threatmodel) | 威胁建模与风险评估工作台（安全线设计期）——DFD + STRIDE + 攻击树 + DREAD + 覆盖矩阵 |
| [z-security-vuln](https://github.com/z-opc-foundation/z-security-vuln) | 脆弱性管理工作台（安全线处置闭环）——漏洞/资产目录 + 状态机 + SLA + 例外到期 + 逾期复测 |
| [z-security-watermark](https://github.com/z-opc-foundation/z-security-watermark) | 水印引擎（数据安全线水印段）——显式文字/图片隐写/盲水印，三种技术成对「打+验」（原 z-watermark，2026-12-21 核实已更名） |
| [z-skill](https://github.com/z-opc-foundation/z-skill) | Skill 平台聚合器——归一化各家 Skill 形状，再按各家 API 形状发回 |
| [z-surl](https://github.com/z-opc-foundation/z-surl) | 短网址服务——短码生成/解析/命中统计，starter 一行集成 |
| [z-task](https://github.com/z-opc-foundation/z-task) | 任务协作平台——项目空间/看板/任务卡片（看板范式，对标 Trello·Teambition） |
| [z-team](https://github.com/z-opc-foundation/z-team) | 数字员工协同域——全栈独立仓，自 z-opc 毕业 |
| [z-trade](https://github.com/z-opc-foundation/z-trade) | 交易域独立仓——自 z-opc reactor 迁出 |
| [z-training](https://github.com/z-opc-foundation/z-training) | 培训线——课程/路径/考试/素材/视频/积分（自 z-team-org-learning 独立成仓并更名 training） |
| [z-tsdb](https://github.com/z-opc-foundation/z-tsdb) | 自研 Java 17 嵌入式时序数据库——标签索引/时间分区/WAL/列式压缩段 + 降采样聚合 |
| [z-util](https://github.com/z-opc-foundation/z-util) | 底层 Java 工具库——89 个模块 POM，Java 8/17 口径，按需引用按需升级 |
| [z-vector](https://github.com/z-opc-foundation/z-vector) | 自研 Java 向量数据库——嵌入式+可独立部署，ANN+Payload 过滤，兼容 Qdrant REST |
| [z-voice-demo](https://github.com/z-opc-foundation/z-voice-demo) | 语音链路 demo——流式识别→kernel LLM→流式 TTS→可打断 的契约验证实现 |
| [z-webide](https://github.com/z-opc-foundation/z-webide) | 企业级 WebIDE 后端——Git 仓/共享目录秒变 code-server 实例，全生命周期管理 |
| [z-wf](https://github.com/z-opc-foundation/z-wf) | 自研流程引擎——不依赖 Camunda/Flowable，定义层与运行时全自研 |
