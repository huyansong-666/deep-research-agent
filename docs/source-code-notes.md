# 源码精读笔记：Spring AI Alibaba 核心机制

> 用途：设计文档第 4 章的素材来源。
> 阅读范围：只读核心链路，不贪多。

---

## 1. ChatClient 与 Advisor 拦截链

### 1.1 调用链全貌

一次 `chatClient.prompt().user(x).call()` 的实际执行顺序：

```
用户 prompt
  → Advisors（按 order 排序，逐个 aroundCall）
      → MessageChatMemoryAdvisor（读/写对话记忆）
      → QuestionAnswerAdvisor（RAG：检索向量库，把结果拼进 prompt）
      → 自定义 Advisor（日志、限流、审计）
  → ChatModel.call()（真正发 HTTP 到模型）
  → 响应沿 Advisor 链反向返回
```

### 1.2 关键结论

- Advisor 本质是 **AOP 拦截器**，和 Spring Web 的 HandlerInterceptor 思想一致
- RAG 不是"特殊功能"，只是一个把检索结果注入 user prompt 的 Advisor
- 多轮记忆 = 每次调用前从 ChatMemory 读历史 → 拼进 messages → 调用后写回
- **流式调用时 Advisor 同样生效**，只是响应包装成 Flux

### 1.3 对应本项目的点

四个 Agent（Planner/Searcher/Critic/Writer）各自用独立 `ChatClient.Builder` 注入不同 system prompt——这就是为什么 `ChatModelConfig` 里暴露的是 `ChatClient.Builder` 而不是单例 ChatClient：每个 Agent 需要独立的 system prompt 和工具集。

---

## 2. Graph 编排内核（本项目核心）

### 2.1 三个核心抽象

| 抽象 | 作用 | 本项目对应 |
|---|---|---|
| `StateGraph` | 定义节点+边+状态策略的图 | `ResearchGraphBuilder` |
| `OverAllState` | 全局状态容器，各节点读写共享数据 | plan/evidence/report 等 key |
| `KeyStrategy` | 节点返回数据合并进全局状态的策略 | Replace / Append |

### 2.2 状态合并策略

节点返回 `Map<String, Object>` 后，框架按 key 的注册策略合并：

- **ReplaceStrategy**：新值直接覆盖旧值。适用：plan、iteration、report（后一个节点的输出完全替代前一个）
- **AppendStrategy**：把新值追加到 List。适用：evidence（多轮搜索的证据要累积，不能覆盖）

**本项目的选择理由（写进设计文档）**：
- `evidence` 用 Append：refine 回环后第二轮搜索的证据必须和第一轮共存，否则 Critic 看到的信息不完整
- `plan` 用 Replace：refine 产出的是完整新计划，不是增量
- `criticVerdict` 用 Replace：只认最新一轮的评判结果

### 2.3 条件路由

```java
graph.addConditionalEdges("critic", state -> 路由逻辑, Map.of("writer","writer","refine","refine"));
```

- 路由函数读取当前 state，返回目标节点名
- 本项目的路由逻辑带**最大轮次保护**：`verdict==pass || iteration>=3 → writer`，这是防止 Critic 无限打回的死循环防护

### 2.4 Checkpoint 持久化

- `CompileConfig.checkpointer(...)` 指定持久化实现
- 每次节点执行完，OverAllState 快照按 threadId 存一份
- 价值：**长任务中断续跑**（进程重启后从最近 checkpoint 恢复）、**Human-in-the-Loop**（暂停在指定节点等人工输入）
- 本项目默认 `MemorySaver`（graph-core 1.1.x 里内存版的名字，旧的 `checkpoint.InMemorySaver` 已移除），设计文档写明生产替换为 PostgresSaver 的路径

---

## 3. ReAct 循环与终止防护

Spring AI Alibaba 的 Agent 本质是 ReAct（think-act-observe）循环：

```
LLM 输出 → 含 tool_call? → 是：执行工具 → 结果回填 → 再调 LLM
                         → 否：输出最终回答，循环结束
```

必须有的防护（本项目实现）：
1. **max iterations**：Graph 层 `research.graph.max-iterations=3` 控制 Critic 回环次数
2. **解析失败降级**：Critic/Writer 的 JSON 解析失败不抛异常中断，Critic 默认 pass、Writer 返回占位报告——避免单点 LLM 输出格式抖动搞挂整个任务
3. **工具失败容忍**：Searcher 单个子问题解析失败返回空列表，继续下一个子问题

---

## 4. MCP 工具接入

### 4.1 接入链路

```
application.yml 声明 MCP server（stdio: connections.tavily，command=cmd.exe /c %APPDATA%\npm\tavily-mcp.cmd）
  → spring-ai-mcp-client 启动子进程
  → 握手获取 tools/list（每个工具的 name/description/JSON Schema）
  → 包装成 ToolCallbackProvider bean 注入 Spring 容器
  → SearcherAgent 构造时通过 ObjectProvider<ToolCallbackProvider> 取出并逐个包装 GuardedToolCallback
  → LLM 输出 tool_call → 框架路由到对应 MCP server 执行 → 结果回填
```

> ⚠️ 两个容易踩的点（本项目都踩过）：
> 1. 属性名是 `spring.ai.mcp.client.stdio.**connections**`，写成 `servers` 会被**静默忽略**，
>    结果是 `ToolCallbackProvider` 为空、Searcher 完全没有检索工具。
> 2. 必须注入 `ObjectProvider<ToolCallbackProvider>`，**直接注入 `ToolCallback[]` 只会拿到空数组**
>    （MCP starter 注册的是 provider bean，不是 callback bean）。
> 3. Windows 上 `npx` 是 `.cmd` 批处理，`ProcessBuilder` 执行不了，必须走 `cmd.exe /c`。

### 4.2 关键结论

- Java 侧不写任何 HTTP 调用代码，工具能力完全由 MCP server 声明
- 加新工具 = yml 里加一段 server 配置，Agent 代码零改动
- 工具的 description 写得好坏直接决定 LLM 选对工具的概率（评测指标"工具调用准确率"主要受这个影响）

---

## 5. 两张图（设计文档用）

### 图1：一次研究任务的完整时序

```
用户问题
  │ POST /api/research/run
  ▼
[plan]   Planner: 问题 → 3-7 个子问题(JSON)
  │
  ▼
[search] Searcher: 每个子问题 → Tavily 检索 → EvidenceItem[]
  │
  ▼
[critic] Critic: 证据×子问题对齐校验
  │        ├─ pass ──────────────┐
  │        └─ fail(且 iter<3)     │
  ▼                            ▼
[refine] 补充子问题 → 回 search   [writer] 证据+计划 → 结构化报告
                                     │
                                     ▼
                                ResearchReport (summary/sections/citations)
```

### 图2：Graph 状态合并示意

```
初始 state: { question }

plan 节点返回 { plan, iteration:0 }
  → Replace → state: { question, plan, iteration:0 }

search 节点返回 { evidence:[e1,e2] }
  → Append → state: { ..., evidence:[e1,e2] }

critic 返回 { criticVerdict:"fail" } → Replace
refine 返回 { plan'(新), iteration:1 } → Replace
search#2 返回 { evidence:[e3] }
  → Append → evidence:[e1,e2,e3]   ← 关键：证据累积而非覆盖
critic#2 返回 { criticVerdict:"pass" }
writer 返回 { report } → Replace → END
```

---

## 6. 与官方实现的差异（二开点速查）

| 维度 | 官方 DeepResearch | 本项目 | 价值 |
|---|---|---|---|
| 质量门 | 无，Plan→Search→Write 直通 | 加 Critic 节点，证据不足回环 | 报告事实性提升 |
| 证据合并 | 单轮覆盖 | Append 累积 + 去重工具 | 多轮检索信息不丢 |
| 死循环防护 | 固定流程无回环 | max-iterations + 解析失败降级 | 生产可用性 |
| 持久化 | 内存 | MemorySaver（预留 Postgres 切换） | 中断续跑能力 |
