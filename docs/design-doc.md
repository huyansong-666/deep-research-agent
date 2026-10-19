# 基于 Spring AI Alibaba 的多 Agent 深度研究系统 —— 设计文档

> 版本：v0.2（工程深化版：DAG 并发调度 / 动作指纹 / Token 熔断 / 双路召回 / 压测量化 / 幂等）
> 代码仓库：`deep-research-agent/`

## 1. 项目背景与目标

### 1.1 背景

通用大模型直接回答复杂研究问题时存在三个缺陷：知识截止、无法主动检索、单次回答难以覆盖多维度。深度研究（Deep Research）类系统通过"规划-检索-验证-撰写"的多步推理解决，但现有开源实现多为 Python 生态（LangChain/LangGraph），Java 侧缺少可参考的生产级范式。

### 1.2 目标

基于 Spring AI Alibaba Graph 构建 Java 版多 Agent 深度研究系统，指标：

- 任务完成率 ≥ 90%（50 条评测集）
- 引用有效率 ≥ 80%
- 检索 Hit@3 ≥ 85%（双路融合后，实测对比融合前）
- 单任务 token 成本 ≤ ¥0.5（双重 Token 熔断兜底）
- P95 端到端延迟 ≤ 60s（DAG 并发调度前后对比）

## 2. 总体架构

```
┌──────────────────────────────────────────────────────────┐
│ 接入层   ResearchController (/run 同步, /stream SSE)        │
│          IdempotencyService：Redis SETNX 幂等 / 409 / 回放   │
├──────────────────────────────────────────────────────────┤
│ 编排层   StateGraph: plan→search→critic⇄refine→writer      │
│          OverAllState + KeyStrategy(Replace/Append)        │
│          条件路由：critic 裁决 / token 熔断 / max-iter 保护   │
│          Checkpoint(MemorySaver→Postgres 预留)             │
├──────────────────────────────────────────────────────────┤
│ Agent 层  Planner / Searcher / Critic / Writer             │
│          各持独立 ChatClient + 独立 system prompt            │
├──────────────────────────────────────────────────────────┤
│ 调度层   DagScheduler：拓扑分层 + 环检测 + 层内虚拟线程并发    │
├──────────────────────────────────────────────────────────┤
│ 治理层   ActionFingerprintGuard（工具死循环拦截）            │
│          TokenBudgetGuard（请求级+会话级双重熔断）            │
├──────────────────────────────────────────────────────────┤
│ 检索层   HybridRetriever = Lucene BM25 + Qdrant 向量        │
│          RRF(k=60) 融合；HybridRetriever.index() 双写       │
├──────────────────────────────────────────────────────────┤
│ 工具层   MCP(Tavily 搜索) / SourceDeduplicationTool        │
├──────────────────────────────────────────────────────────┤
│ 观测层   Micrometer → /actuator/prometheus                 │
│          BenchRunner + MockChatModel（框架压测隔离模型波动）   │
├──────────────────────────────────────────────────────────┤
│ 模型层   DashScope (qwen-max + text-embedding-v3)           │
└──────────────────────────────────────────────────────────┘
```

## 3. 技术选型对比

| 框架 | 优势 | 劣势 | 结论 |
|---|---|---|---|
| LangChain4j | 生态最大、示例多 | 多 Agent 编排需手搓，无原生 Graph | 不选 |
| Spring AI | Spring 官方、Advisor 优雅 | 无 Graph/多 Agent 编排能力 | 作底座 |
| Spring AI Alibaba | Graph 编排 + Checkpoint + MCP 集成，阿里维护 | 版本迭代快、文档滞后 | **选用** |
| AgentScope-Java | Agentic 理念先进 | 社区较新、生产案例少 | 不选 |

选型理由：需要的不只是 LLM 调用封装，而是**带状态管理、条件路由、持久化的多 Agent 编排内核**，Spring AI Alibaba Graph 是目前 Java 生态唯一覆盖这四项的。

**与"Kafka 事件驱动微服务拆分"路线的对比**：Graph 进程内状态机编排是框架原生模型，状态一致性由框架保证；拆 Kafka 微服务需要自研事件契约与状态一致性方案，对本规模属于过度设计。两者是路线差异而非能力缺失。

## 4. 核心机制源码解析

（详见 `docs/source-code-notes.md`，此处摘要）

- **Advisor 拦截链**：RAG/记忆/日志均为 AOP 拦截器，织入 ChatClient 调用链
- **状态合并策略**：evidence 用 Append（多轮回环证据累积）、plan/verdict 用 Replace（只认最新）
- **条件路由三分支**：`token 熔断 → writer（降级）` 优先于 `verdict==pass || iteration>=3 → writer` 优先于 `refine 回环`
- **Checkpoint**：节点级快照，threadId 隔离，支持中断续跑

## 5. 核心设计详解

### 5.1 Agent 职责矩阵

| Agent | 输入 | 输出 | 关键设计 |
|---|---|---|---|
| Planner | 研究问题 | 3-7 个子问题（含 dependsOn 依赖） | 结构化 JSON 输出，refine 时基于 Critic 反馈增量补充 |
| Searcher | 子问题（按 DAG 分层） | EvidenceItem[] | 层内并发检索；动作指纹防重；token 记账；证据双写 |
| Critic | 证据×计划 | pass/fail + 反馈 | **自研节点**，四维度评审（充分性/多样性/时效性/可验证性） |
| Writer | 全部证据 + 召回补充 | 结构化报告 | 双路召回增强；[N] 引用标注；支持降级报告 |

### 5.2 DAG 依赖调度与并发执行（核心难点一）

Planner 输出的子问题带 `dependsOn` 依赖声明，`DagScheduler` 执行：

- **拓扑分层**：Kahn 算法，入度为 0 的入同一层；层间按依赖顺序串行，层内无依赖并发
- **环检测**：分层后仍有入度 > 0 的节点即成环，抛出携带环节点的异常；Searcher 捕获后**降级为串行**保证流程可用
- **并发控制**：层内 `CompletableFuture` + 虚拟线程（Java 21 特性，I/O 密集的 LLM 调用零成本并发），信号量限制最大并行度（默认 4）防打爆搜索配额
- **容错**：无效依赖 id（LLM 幻觉编造）容忍忽略；自依赖忽略

收益：7 个子问题若分 3 层，检索延迟从 7×T 降到约 3×T（实测数据见第 6 章）。

### 5.3 工具循环调用拦截（核心难点二）

**问题**：LLM 在检索结果不满意时，会用相同参数反复调搜索工具陷入死循环，烧 token 且无进展。

`ActionFingerprintGuard` 方案：

- **动作指纹**：调用参数 JSON 规范化（key 字典序、小写、空白归一）→ SHA-256，语义等价的参数得到同一指纹
- **滑动窗口**：按会话维护最近 N=8 次指纹，窗口内同一指纹出现 ≥2 次 → 拦截
- **三级决策**：ALLOW（放行）→ REDIRECT（拦截执行，向 prompt 注入"换检索词/换信息源"引导）→ TRUNCATE（重定向超 3 次仍复发，强制截断该子问题）
- **防泄漏**：会话结束清理窗口

### 5.4 双重 Token 熔断（核心难点三）

- **请求级**：单次 LLM 调用估算 token 超上限 → 告警
- **会话级**：一次研究累计 token 超上限（默认 8 万）→ 熔断
- **熔断产物**：不是报错退出，而是 Graph 条件路由直达 Writer，基于已采集证据生成**降级报告**——摘要标注降级产物、证据不足章节标注【信息缺口】、禁止编造
- **估算口径**：中英文混合约 2 字符 ≈ 1 token，偏保守（熔断宁早勿晚）

### 5.5 双路召回 + RRF 融合（检索质量工程）

单路 Tavily 关键词检索对措辞差异敏感。证据入库双写后，Writer 写作前双路召回：

- **关键词路**：Lucene 内存索引（默认 BM25Similarity 即 BM25），sessionId 过滤隔离会话
- **向量路**：Qdrant（REST 直连，免 gRPC client 依赖），DashScope text-embedding-v3 1024 维 Cosine；Qdrant 未启动时整路自动降级
- **融合**：RRF（k=60），只用两路排名不用原始分数——BM25 分与余弦分不可直接比较；**双路同中的文档 RRF 分累加**，是质量信号最强的证据
- **效果**：Hit@3 融合前后对比实测见第 6 章

### 5.6 幂等与并发冲突拦截

- 相同研究问题（规范化后同哈希）重复提交：Redis SETNX 抢锁
- 执行中重复 → HTTP 409；已完成的 → 幂等回放（`X-Idempotent-Replay: true`）
- key 带 1h TTL 防泄漏；Redis 不可用降级本地 Caffeine（单实例有效）

### 5.7 可观测与框架压测

- **指标**：`research.requests.total` / `research.e2e.seconds`（P50/P95/P99）/ `research.tokens.total` / `research.budget.circuit.total` / `research.guard.intercepts.total{decision}`，暴露 `/actuator/prometheus`
- **框架压测**：bench profile 启用 MockChatModel（按角色关键词返回固定 JSON + 固定延迟 50ms），隔离模型与网络波动，压的是 Graph 调度框架本身；BenchRunner 并发提交 N 请求输出吞吐与延迟分布

### 5.8 Critic 质量门与证据去重（首版保留）

- Critic：四维度评审 + refine 回环 + max-iterations=3 硬上限 + 自身 JSON 解析失败默认 pass
- 去重：URL 规范化（去跟踪参数/www/尾斜杠）+ 标题归一化前缀比对 + 同 URL 合并 quotes

### 5.9 关键难点与方案汇总

| 难点 | 方案 |
|---|---|
| LLM 输出 JSON 格式抖动 | 括号提取 + Jackson 解析 + 失败降级，不向上抛 |
| Critic-Planner 死循环 | max-iterations 硬上限 + Token 熔断双保险 |
| LLM 重复调用搜索工具 | 动作指纹 + 滑动窗口 + 三级决策（5.3） |
| 检索延迟随子问题数线性增长 | DAG 分层 + 虚拟线程并发（5.2） |
| 成本失控 | 双重 Token 熔断 + 降级报告（5.4） |
| 单路检索措辞敏感 | BM25+向量双路 + RRF 融合（5.5） |
| 重复提交浪费算力 | Redis 幂等 + 409 + 结果回放（5.6） |
| 多轮证据覆盖丢失 | evidence 注册 AppendStrategy |
| 任务中断 | Checkpoint 按 threadId 持久化，预留 Postgres 切换 |
| Qdrant/Redis 单点依赖 | 全部优雅降级，主流程零强依赖 |

## 6. 评测与量化

### 6.1 效果指标（50 条评测集）

**状态：未跑**。`eval/run_eval.py` 与 `eval/eval-set.json`（50 条：15 easy / 25 medium / 10 hard）都已就绪，
但还没有产出结果文件（`eval/results/` 为空）。跑法：

```bash
python eval/run_eval.py        # 需要应用已在跑（真实模型 + 账户有余额）
```

> ⚠️ 下表的"基线组 vs 完整组"对照实验**尚未做**——这需要改配置跑三组（关 Critic / 开 Critic / 再开双路召回）。
> 在拿到真实数据前，这张表里的数值只能视为目标值，不要对外引用。

| 指标 | 基线组(无Critic) | 完整组 | 完整+双路召回组 |
|---|---|---|---|
| 任务完成率 | 未跑 | 未跑 | 未跑 |
| 引用有效率 | 未跑 | 未跑 | 未跑 |
| 检索 Hit@3 | — | 未跑(单路) | 未跑(融合) |
| 平均规划轮次 | 未跑 | 未跑 | 未跑 |
| 单任务成本(¥) | 未跑 | 未跑 | 未跑 |

### 6.2 性能指标（bench profile，Mock 模型隔离外部依赖）

**已实测**（JDK 21 / 本机 Windows / 原始日志在 `bench-results/`）。

> 注意：这里**没有**"DAG 并发前 vs 并发后"的对照组（那需要额外做一版串行基线）。
> 下表是**并发度递增**的实测数据，反映的是框架的横向扩展能力。

| 任务/并发 | 成功/失败 | 框架吞吐 | P50 | P95 | P99 |
|---|---|---|---|---|---|
| 200 / 20 | 200 / 0 | 39.2 tasks/s | 388 ms | 1523 ms | 1525 ms |
| 500 / 50 | 500 / 0 | 91.6 tasks/s | 388 ms | 1661 ms | 1715 ms |
| 1000 / 100 | 1000 / 0 | 162.1 tasks/s | 405 ms | 1910 ms | 2000 ms |
| 500 / 50（切 Docker 版 Qdrant） | 500 / 0 | 81.6 tasks/s | 401 ms | 2105 ms | 2158 ms |

**真实端到端（非 Mock）**：单次研究 **201.1 s** → 5 章节 / 16 条真实引用 / 11943 tokens。

压测命令：

```bash
java -jar target/deep-research-agent-1.0.0.jar \
  --spring.profiles.active=bench,local --spring.ai.mcp.client.enabled=false \
  --server.port=8081 --bench.total=1000 --bench.concurrency=100 --bench.exit=true
```

> ⚠️ 压测必须**同时**替换 `ChatModel` 和 `EmbeddingModel`。只换前者会让向量路真打
> DashScope embedding 接口（1000 任务 ≈ 2000+ 次调用）触发 429 限流，数据不可信。

## 7. 总结

- 验证了 Java 生态下用 Graph 编排构建多 Agent 系统的完整路径
- 五个工程深化点（DAG 并发调度 / 动作指纹 / Token 熔断 / 双路召回 / 幂等）均可单测、可量化、可复现
- 设计原则：**增强不加锁**——所有外部依赖（Qdrant/Redis/MCP）都可降级，主流程永远可用
- 能力映射：多 Agent 编排 / DAG 调度 / LLM 治理（防循环+成本熔断）/ 检索工程（BM25+向量+RRF）/ 分布式幂等 / 性能压测方法论
