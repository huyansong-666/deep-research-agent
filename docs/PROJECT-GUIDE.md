# 多 Agent 深度研究系统 · 技术文档

> 项目路径：`deep-research-agent/`
> 本文档基于实际跑通之后的代码编写，版本号、文件路径、压测数字均来自本机实测。
> 配套文档：[设计文档](design-doc.md)、[源码笔记](source-code-notes.md)、[评测方案](evaluation-plan.md)

---

## 目录

1. [这是什么](#1-这是什么)
2. [技术栈](#2-技术栈)
3. [架构与运行流程](#3-架构与运行流程)
4. [核心机制详解](#4-核心机制详解)
5. [HTTP 接口](#5-http-接口)
6. [本地运行手册](#6-本地运行手册)
7. [压测方法与结果](#7-压测方法与结果)
8. [深挖坑：真实踩过的 14 个问题](#8-深挖坑真实踩过的-14-个问题)
9. [已知不足与改进路线](#9-已知不足与改进路线)

---

## 1. 这是什么

一句话：**输入一个开放研究问题，系统自动拆解 → 检索 → 自评审 → 补检 → 成文，输出一份带引用的结构化研究报告。**

它不是"调一次大模型然后返回"，而是一个**带控制回路的 Agent 系统**：

```
问题 ──► Planner 拆成 3-7 个带依赖的子问题
          │
          ▼
       Searcher 按 DAG 分层并发检索（Tavily 搜索 + 证据抽取）
          │
          ▼
       Critic 四维度评审证据是否够了 ──不够──► Refine 补子问题 ──┐
          │                                                      │
          │够了 / 轮次到 / Token 熔断                              │
          ▼                                                      │
       Writer 双路召回增强 + 生成结构化报告                       │
          │                                                      │
          ▼                                                      │
        结束 ◄───────────────────────────────────────────────────┘
```

**和"官方 DeepResearch 直通流程"的区别**：官方流程是 `plan → search → write` 直线，证据不足也照写。本项目在中间加了 **Critic 质量门 + Refine 回环**，并为此配了一整套工程治理（死循环拦截、Token 熔断、幂等、降级）。

---

## 2. 技术栈

| 层次 | 技术 | 版本 | 说明 |
|---|---|---|---|
| 语言 | Java | **21** | 用了虚拟线程，17 编译不过（见坑 #1） |
| 框架 | Spring Boot | 3.3.4 | |
| AI 框架 | Spring AI Alibaba | **1.1.2.0** | Graph 编排 + DashScope 接入 |
| | Spring AI | **1.1.2** | 必须显式导入 BOM，否则 MCP starter 无版本（见坑 #2） |
| 模型 | 通义千问 qwen-max | DashScope 原生协议 | 注意是**原生协议**不是 OpenAI 兼容模式（见坑 #4） |
| 工具协议 | MCP (Model Context Protocol) | mcp-core 0.14.0 | stdio 方式起 `tavily-mcp` |
| 检索 | Lucene | 9.11.1 | `ByteBuffersDirectory` 内存索引，BM25 |
| 向量库 | Qdrant | 1.19.2 | REST 直连，Cosine，1024 维 |
| 缓存/幂等 | Redis + Caffeine | Redis 5.0.9 | Redis 挂了降级 Caffeine |
| 可观测 | Micrometer + Prometheus | Boot actuator | `/actuator/prometheus` |
| 构建 | Maven | 3.9.4 | |

**依赖关系里最容易踩的两个点**：
1. `spring-ai-alibaba-bom:1.1.2.0` **不管理** `spring-ai-alibaba-starter-dashscope`，必须显式写版本。
2. `org.springframework.ai:*` 的所有 artifact **都不在** alibaba BOM 里，必须自己 `import` `spring-ai-bom`。

---

## 3. 架构与运行流程

### 3.1 四个 Agent 的职责与输入输出

| Agent | 文件 | 读 state | 写 state | 关键实现 |
|---|---|---|---|---|
| **Planner** | [`PlannerAgent.java`](../src/main/java/com/example/research/agent/PlannerAgent.java) | `question` | `plan`、`iteration=0` | 用 `extractJson()` 抠出首个 `{` 到末个 `}` 再交给 Jackson；`refine()` 按 id 合并新旧子问题 |
| **Searcher** | [`SearcherAgent.java`](../src/main/java/com/example/research/agent/SearcherAgent.java) | `plan`、`sessionId` | `evidence`（**只写本轮新增**）、`tokenBudgetExhausted`、`tokensUsed` | DAG 分层 → 层内虚拟线程并发 + Semaphore 限流 → 去重 → 双写索引 |
| **Critic** | [`CriticAgent.java`](../src/main/java/com/example/research/agent/CriticAgent.java) | `plan`、`evidence`、`iteration` | `criticVerdict`、`criticFeedback`、`insufficientIds` | 四维度评审；证据只传 id/title/score 摘要，避免标题里的引号破坏 prompt；**解析失败默认 pass**（宁可放过不可卡死） |
| **Writer** | [`WriterAgent.java`](../src/main/java/com/example/research/agent/WriterAgent.java) | `plan`、`evidence`、`iteration`、`tokenBudgetExhausted` | `report`、`iteration` | 先做双路召回增强，再生成报告；熔断时 prompt 里追加"必须标注【信息缺口】、禁止编造" |

### 3.2 Graph 编排

在 [`ResearchGraphBuilder.java`](../src/main/java/com/example/research/graph/ResearchGraphBuilder.java) 里用 `StateGraph` 组装：

- **节点**：`plan`、`search`、`critic`、`refine`、`writer`（都用 `node_async()` 包成异步节点）
- **固定边**：`START → plan → search → critic`，`refine → search`（回环），`writer → END`
- **条件路由**（`addConditionalEdges("critic", ...)`），判定**有优先级**：
  1. `tokenBudgetExhausted == true` → 直接去 `writer`（跳过 refine，生成降级报告）
  2. `criticVerdict == "pass"` **或** `iteration >= maxIterations`（默认 3）→ `writer`
  3. 否则 → `refine`
- **终止条件**：Critic 通过 / 轮次到 / Token 熔断

> `iteration` 只在 `plan`（置 0）和 `refine`（+1）里变，所以 `search` 最多跑 `maxIterations + 1 = 4` 轮。

### 3.3 状态合并策略（这里最容易翻倍）

`KeyStrategyFactory` 给每个 key 指定合并策略：

| key | 策略 | 为什么 |
|---|---|---|
| `evidence` | **APPEND** | 多轮回环要累积证据，不能覆盖 |
| `question` / `plan` / `iteration` / `criticVerdict` / `criticFeedback` / `insufficientIds` / `report` / `tokenBudgetExhausted` / `tokensUsed` | REPLACE | 只保留最新值 |

**关键约定**：`SearcherAgent.search()` 只返回**本轮新增**的证据，历史累积交给框架的 `AppendStrategy` 完成。如果节点内部再手动合并一次旧证据，证据就会**翻倍**——这是这套设计里最反直觉的一点，代码注释里专门写了警告。

> 补充：输入 Map 里的 `sessionId` **没有注册策略**，但它仍然能到达各节点。原因是 `CompiledGraph.stateCreate()` 走 `OverAllStateBuilder.withData(inputs)` 直接 `putAll`，不按策略过滤；未注册 key 的节点输出则退回默认 REPLACE 语义。

### 3.4 一次请求的完整时序（真实日志）

```
>>> plan 节点                     ← Planner 调 qwen-max，约 7s
>>> search 节点
子问题调度分层：5 层，共 5 个子问题   ← DAG 分层结果
第 1 层完成，本轮新增证据 10 条
... （逐层）
>>> critic 节点
>>> writer 节点
召回融合：bm25 0 条 + vector 2 条 → 融合 2 条   ← 双路召回
```

---

## 4. 核心机制详解

### 4.1 DAG 分层调度（`graph/DagScheduler.java`）

**问题**：子问题是 LLM 运行时才生成的，带任意依赖关系，写死并发结构没法扩展。

**方案**：Kahn 拓扑排序 + 分层。

1. 建 `id → 子问题` 索引，建入度表和反向邻接表
2. **只统计指向已知节点的依赖**：未知 id 记 warn 后忽略；自依赖忽略；重复依赖去重
3. 入度 0 的入队
4. **逐层弹出**：先取 `ready.size()` 快照，只处理这一批；这一批产生的新 0 入度节点进下一层
5. 环检测：`processed < 总数` 就认为成环，把所有入度 > 0 的节点作为 `cycleNodes` 抛出

**层内并发在 Searcher 里做**（DagScheduler 本身不并发）：每层 `new Semaphore(maxParallel)`，每个子问题一个 `CompletableFuture.supplyAsync(..., 虚拟线程池)`，最后**按层内顺序** `join()` 收集，保证结果顺序确定。

**降级**：抛 `DagCycleException` 时，Searcher 捕获后改成"每个子问题一层"串行执行，保证流程可用。

**复杂度**：O(V+E)。

### 4.2 工具死循环拦截（`tool/ActionFingerprintGuard.java`）

**问题**：LLM Agent 在工具结果不满意时会用**完全相同的参数**反复调同一个工具，无限烧 Token 且没有进展。

**方案**：动作指纹 + 滑动窗口 + 三级决策。

- **指纹生成**：参数 key 用 `TreeMap` 字典序排序 → 值 `toLowerCase()` + `\s+` 折叠单空格 + `trim()` → 拼成 `toolName|k=v;` → **SHA-256 取前 8 字节**（16 个 hex 字符，够区分又短）
- **滑动窗口**：每会话一个 `ArrayDeque<String>` + `Map<String,AtomicInteger> counts`；`size > windowSize(8)` 时 `pollFirst` 并把该指纹计数 -1，减到 ≤0 就移除
- **三级决策**：
  - `hits < duplicateThreshold(2)` → **ALLOW**
  - 否则累计 `redirectCount`，`> maxRedirects(3)` → **TRUNCATE**（不执行工具，直接返回拦截说明）
  - 否则 → **REDIRECT**（**照常执行**工具，但在结果前拼一段"必须换检索策略"的提示）

**两个生效点**：① 工具级 `GuardedToolCallback` 包住每个 MCP 工具回调（`sessionId` 通过 `ToolContext` 传进来）；② 子问题级在 `SearcherAgent.searchOne()` 入口，防 refine 回环产出等价子问题。

**已知取舍**：
- `redirectCount` 是**会话级**的，不是指纹级 → 累计 3 次 REDIRECT 后，**任何新指纹**第 2 次重复都会被直接 TRUNCATE，可能误杀正常检索。
- `check()` 整个方法是 `synchronized` → 所有会话的工具检查串行化。方案正确但并发度吃亏，且用 `synchronized` 在虚拟线程下会 **pin 住载体线程**。

### 4.3 Token 双重熔断（`guard/TokenBudgetGuard.java`）

- **估算**：`ceil(字符数 / 2)`（中英混合经验值）
- **请求级**（默认 20000）：单次调用超限**只打 warn，不拦截**（字符估算太粗，做硬拦截会误伤）
- **会话级**（默认 80000）：累计超限返回 `true` → Searcher 在**每层结束时**复查，为 true 就 `break` 跳出剩余层，并把 `tokenBudgetExhausted` 写进 state → 条件路由直达 Writer 生成降级报告
- **成本**：prompt / completion 分开计价（默认 0.0003 / 0.0006 元每 token），`isOverCostBudget` 与 `per-task-budget-yuan=0.5` 比较，超预算只打日志

**要主动承认的口径问题**：只统计 **user prompt + 回复文本**，而 **system prompt、工具 JSON schema、MCP 工具返回的检索原文全都不计**。所以实际是**偏小**的，和类注释里"偏保守、估算偏大"相反。真实项目要用模型返回的 `usage` 字段。

### 4.4 双路召回 + RRF 融合（`retrieval/`）

- **BM25 路**（`LuceneBm25Store`）：`ByteBuffersDirectory` 纯内存索引；每条证据存 `sessionId`（`StringField` 用于 filter）+ url/title/subQuestionId（`StoredField`）+ `title+content`（`TextField`）；查询用 `BooleanQuery(sessionId FILTER + content MUST)`，`QueryParser.escape` 防注入
- **向量路**（`QdrantVectorStore`）：JDK `HttpClient` 直连 Qdrant REST；point id = `UUID.nameUUIDFromBytes(sessionId + url)`，天然幂等；集合 1024 维 Cosine
- **融合**（`HybridRetriever.fuse`）：`score = Σ 1/(60 + rank)`，rank 从 1 开始；以 **url 为去重键**，双路同中则累加并标记 `sources=["bm25","vector"]`；按分数降序取 topK（默认 5）

**为什么用 RRF 而不是加权求和**：BM25 分数无上界，余弦相似度在 [-1,1]，**量纲不可比**，归一化又依赖分布。RRF 只用**排名**，天然免疫量纲问题。k=60 是原论文经验值，作用是压低头部排名的绝对优势。

**降级链**：`available() = enabled && embeddingModel != null`；索引/检索任何一步抛异常都 catch + warn 后返回空，主流程不受影响（实测 Qdrant 被限流时整条链路仍然跑完，只是向量路没数据）。

### 4.5 幂等（`api/IdempotencyService.java`）

- key：`research:idem:<sha256(归一化问题)>`，结果 key：`research:result:<sha256(...)>`
- 归一化：`toLowerCase` + `\s+` 折叠 + `trim` → 所以 `"Java  虚拟线程 "` 和 `"java 虚拟线程"` 是同一个 key
- `acquire` 用 `SETNX`（`setIfAbsent`）抢执行权，TTL 默认 1 小时
- **完成时先写结果 key 再写 DONE** —— 避免回放方看到 DONE 但结果还没就绪的竞态窗口
- HTTP 语义在 controller：抢不到 → 查 `isDone` → 是就回放（带 `X-Idempotent-Replay: true`），否则 **409**
- **失败必须 `release`**，否则 IN_FLIGHT 标记会挂到 TTL 过期，期间同题全被误判 409
- **降级**：任何 Redis 异常 catch + warn 后走本地 Caffeine

### 4.6 可观测（`metrics/ResearchMetrics.java`）

| 指标 | 类型 | 含义 |
|---|---|---|
| `research_requests_total` | Counter | 请求数 |
| `research_e2e_seconds` | Timer（P50/P95/P99） | 端到端耗时 |
| `research_tokens_total` | Counter | 估算 Token |
| `research_budget_circuit_total` | Counter | 熔断次数 |
| `research_guard_intercepts_total{decision}` | Counter | 拦截次数（REDIRECT/TRUNCATE） |

端点：`http://localhost:8080/actuator/prometheus`

> 注意：**失败的请求不计入 `research_e2e_seconds`**（`recordE2e` 在异常 rethrow 之前就跳过了），所以 P95/P99 只反映成功样本，对外报数会偏乐观。

---

## 5. HTTP 接口

### `POST /api/research/run`

```bash
curl -X POST http://localhost:8080/api/research/run \
  -H "Content-Type: application/json" \
  -d '{"question":"Java 21 虚拟线程的落地实践与踩坑"}'
```

响应：

```json
{
  "threadId": "<UUID>",
  "report": { "summary": "...", "sections": [...], "citations": [...], "totalTokens": 4567 },
  "iteration": 1,
  "tokensUsed": 4567,
  "degraded": false
}
```

| 条件 | 状态码 | 说明 |
|---|---|---|
| 首次请求 | 200 | 正常返回 |
| 同问题已完成 | 200 | 回放缓存结果，响应头 `X-Idempotent-Replay: true` |
| 同问题执行中 | **409** | `{"error":"相同问题的研究请求正在执行中","status":409}` |
| Graph 抛异常 | 500 | Spring 默认错误体 |

### `POST /api/research/stream`

SSE，成功帧 `event: complete` + JSON 报告，失败帧 `event: error`。
**不走幂等、不计指标、不做成本检查**，且执行体是裸 `new Thread()`（不受 Spring 生命周期管理）。

### 5.1 实测验证结果（本项目当前状态）

用 `bench` profile 起一个实例（`--server.port=8081 --bench.exit=false`，Mock LLM + Mock Embedding，服务常驻）实测：

| 用例 | 请求 | 实测结果 |
|---|---|---|
| 正常调用 | `POST /api/research/run` 新问题 | **HTTP 200**，返回完整 JSON：`threadId` / `report.sections[].citations` / `totalTokens` / `tokensUsed` / `degraded:false` |
| 幂等回放 | 同问题再发一次 | **HTTP 200** + 响应头 **`X-Idempotent-Replay: true`**，且 `threadId` 与首次完全一致 |
| 执行中冲突 | **5 个并发**相同问题 | **`{"200":1,"409":4}`** —— 恰好 1 个抢到执行权，其余 4 个按设计返回 409 |

> 这三条正好覆盖了幂等设计的三个分支，是有力证据：说明 `acquire` 的 SETNX 语义、完成后的结果写入与回放、
> 以及 IN_FLIGHT 冲突判定都按预期工作。
> 注意：`bench` profile 下 LLM 是 Mock，所以验证的是**服务端链路与状态机**，不是模型质量。

---

## 6. 本地运行手册

### 6.1 依赖服务

| 服务 | 端口 | 必需？ | 本机安装位置 |
|---|---|---|---|
| Qdrant | 6333 / 6334 | 可选（关掉降级单路） | `C:\tools\qdrant\qdrant.exe`，双击 `start-qdrant.bat` |
| Redis | 6379 | 可选（关掉降级 Caffeine） | `C:\tools\start-redis.bat` |
| Tavily MCP | - | 可选（没有就没有检索工具） | 由 `npx` 拉起，无需手动装 |

### 6.2 配置密钥（重要）

密钥**不在** `application.yml` 里。`application.yml` 用的是环境变量占位符：

```yaml
spring.ai.dashscope.api-key: ${DASHSCOPE_API_KEY:}
spring.ai.mcp.client.stdio.connections.tavily.env.TAVILY_API_KEY: ${TAVILY_API_KEY:}
```

本地开发把真实密钥写在 **`config/application-local.yml`**（已在 `.gitignore` 里）。这个文件放在工作目录的 `config/` 下，Spring Boot 默认会加载 `./config/application-{profile}.yml`，所以**不会被打进 jar**。

```bash
cp config/application-local.yml.example config/application-local.yml
# 然后填入自己的 key
```

### 6.3 启动

```bash
mvn -DskipTests package
java -jar target/deep-research-agent-1.0.0.jar --spring.profiles.active=local
```

> 本机的 JDK：必须用 **21**（`C:\Users\hys06\.jdks\ms-21.0.12.1`）。系统默认的 `java` 是 24，虽然没有 `--release` 问题但和 Boot 3.3.4 不是官方支持组合。

验证：

```bash
curl http://localhost:8080/actuator/health          # 期望 {"status":"UP"}
curl http://localhost:6333/collections              # 期望看到 evidence 集合
curl http://localhost:8080/actuator/prometheus | findstr research_
```

### 6.4 用 bench profile 做压测

```bash
java -jar target/deep-research-agent-1.0.0.jar \
  --spring.profiles.active=bench,local \
  --spring.ai.mcp.client.enabled=false \
  --server.port=8081 \
  --bench.total=1000 --bench.concurrency=100 --bench.exit=true
```

### 6.5 Docker 现状：已装好，Qdrant 已跑在容器里 ✅

**结论：Docker Desktop + WSL2 + Qdrant 容器，全程没有用管理员权限就装完了。**

关键发现：**Docker Desktop 4.x 起支持 per-user 安装模式（`--user`），完全不需要管理员**；
而 WSL 从 Microsoft Store 装（MSIX 包）也是 per-user 的。

| 组件 | 版本 | 安装位置 | 是否要管理员 |
|---|---|---|---|
| Docker Desktop（per-user 模式） | 29.8.2 | `%LOCALAPPDATA%\Programs\DockerDesktop` | **不需要** |
| docker compose | v5.6.0 | 同上 | 不需要 |
| WSL | 3.0.1.0（内核 6.18.40.1，默认版本 2） | Microsoft Store 包 `MicrosoftCorporationII.WindowsSubsystemForLinux` | **不需要** |
| Qdrant 容器 | 1.19.2 | `docker run` 的 `qdrant` 容器，端口 6333/6334 | 不需要 |

> **为什么不在 `C:\tools`**：`--installation-dir` 只在 **all-users 模式**下有效，而 all-users 模式需要管理员。
> per-user 模式的位置是固定的 `%LOCALAPPDATA%\Programs\DockerDesktop`，无法自定义。
> 这是"不用管理员"换来的代价，二者不可兼得。

**关键前置条件**：`VirtualMachinePlatform` 其实**早就启用了** —— 判断依据是
`HypervisorPresent = True` 且 `vmcompute` / `HvHost` / `hns` 三个服务都是 Running。
所以 WSL2 装完就能直接用，**不需要重启**。

**安装过程（可复现）**：

```powershell
# 1) 装 WSL（per-user，无需管理员）—— 从 Microsoft Store 装
winget install --source msstore --id 9P9TQF7MRM4R --accept-package-agreements --accept-source-agreements
# 或者用 Docker 官方安装包的 per-user 模式：
#   "Docker Desktop Installer.exe" install --user --accept-license --quiet

# 2) 验证
wsl --version          # WSL 3.0.1.0，内核 6.18.40.1
wsl --status           # 默认版本 2

# 3) 启动 Docker Desktop，等 daemon 就绪
Start-Process "$env:LOCALAPPDATA\Programs\DockerDesktop\Docker Desktop.exe"
docker info            # ServerVersion=29.8.2 Driver=overlayfs
```

**Qdrant 镜像怎么来的**：这一步是先做的（当时 Docker 还没装），用
[`pull-qdrant-image.js`](../../../tools/docker-installer/pull-qdrant-image.js) 直接按 Registry V2 协议
从镜像源 `docker.m.daocloud.io` 拉的，每个 blob 都重算 sha256 校验过，打包成 docker-save tar。
Docker 装好后：

```bash
docker load -i "C:\tools\docker-installer\qdrant-image.tar"   # → Loaded image: qdrant/qdrant:latest
docker run -d --name qdrant -p 6333:6333 -p 6334:6334 -v qdrant_storage:/qdrant/storage qdrant/qdrant:latest

docker ps     #  qdrant   qdrant/qdrant:latest   Up   0.0.0.0:6333-6334->6333-6334/tcp
curl http://localhost:6333/readyz   # → all shards are ready
```

> `docker load` 能成功加载，反过来证明了手写的 docker-save tar 结构是对的
> （manifest.json + config + 各 layer 目录/`layer.tar`）。

**镜像源**：`~/.docker/daemon.json` 里配了 `docker.m.daocloud.io` 和 `docker.1panel.live`。
大陆网络下 Docker Hub 官方 registry 不可用（`registry-1.docker.io` DNS 被污染、`desktop.docker.com` 直连超时）。

**注意事项**：

- 原生版 Qdrant（`C:\tools\qdrant`）与容器版**不能同时跑**，都占 6333/6334。
  现在跑的是**容器版**；要用原生版就先 `docker stop qdrant`。
- Docker Desktop 需要保持运行（托盘里的鲸鱼图标）；它没起来时 `docker` 命令会连不上 daemon。
- `docker pull qdrant/qdrant` 也可以（走已配好的镜像源），但没必要——镜像已经在本地了。

#### 附：当时 Docker 还没装时踩到的坑（现在已不是阻塞）

| 前置条件 | 当时状态 | 后来怎么解决的 |
|---|---|---|
| 管理员权限 | ❌ 非管理员 | Docker `--user` 模式 + Store WSL，**都不需要管理员** |
| WSL2 | ❌ 未安装 | `winget install --source msstore --id 9P9TQF7MRM4R` |
| 系统版本 | Windows 11 **家庭版** 10.0.26200 | 家庭版没有 Hyper-V，但 WSL2 后端可用 ✅ |
| 虚拟化平台 | 未知（DISMIN 需管理员） | 用 `HypervisorPresent` + `vmcompute/HvHost/hns` 服务状态间接确认**已启用**，无需重启 |

> 这条经验值得记：**"需要管理员"的结论不要凭印象下**。
> 一开始我以为装 Docker 必须 UAC + 重启，实际查了官方文档才发现有 per-user 模式。
> 判断"能否安装"前，先确认官方是否提供了无需提权的路径。

> ⚠️ 本机 `C:\tools\qdrant` 已经跑了一个原生 Qdrant 占着 6333/6334。要用 Docker 版就先停掉原生版（关掉 `start-qdrant.bat` 的窗口），否则端口冲突。
>
> ⚠️ 大陆网络下 **Docker Hub 官方 registry 不可用**：`registry-1.docker.io` 的 DNS 被污染成无关 IP、`desktop.docker.com` 直连超时。镜像源实测可用的是 `docker.m.daocloud.io`（401 = 需要 token，正常）和 `docker.1panel.live`。

---

## 7. 压测方法与结果

### 7.1 方法：为什么这样压

`bench` profile 下：

- `ChatModel` → **MockChatModel**：固定 50ms 延迟，按 prompt 里的角色词（"规划员"/"评审员"/"撰写员"）返回固定的 JSON
- `EmbeddingModel` → **MockEmbeddingModel**：确定性伪随机向量（同一文本永远同一向量）+ L2 归一化

**为什么必须两个都打桩**：这是本轮压测踩出来的坑——最初只替换了 `ChatModel`，结果向量召回路仍然真打 DashScope 的 embedding 接口，1000 个任务产生 **2000+ 次 embedding 调用**，直接撞 `Throttling.RateQuota (HTTP 429)`，日志被刷爆，压出来的"框架吞吐"其实是被外部 API 限流拖出来的。

**所以这个压测压的是**：节点编排 + 状态合并 + DAG 分层并发 + 守卫检查 + 检索索引/融合 的框架开销，**不含**真实模型和搜索的网络耗时。

### 7.2 结果

| 任务数 | 并发 | 成功/失败 | 吞吐 | avg | P50 | P95 | P99 | 总耗时 |
|---|---|---|---|---|---|---|---|---|
| 200 | 20 | 200 / 0 | 39.2 tasks/s | 506 ms | 388 ms | 1523 ms | 1525 ms | 5.10 s |
| 500 | 50 | 500 / 0 | 91.6 tasks/s | 530 ms | 388 ms | 1661 ms | 1715 ms | 5.46 s |
| 1000 | 100 | 1000 / 0 | 162.1 tasks/s | 592 ms | 405 ms | 1910 ms | 2000 ms | 6.17 s |
| **500** | **50** | **500 / 0** | **81.6 tasks/s** | 588 ms | 401 ms | 2105 ms | 2158 ms | 6.12 s |

> 最后一行是**换成 Docker 容器版 Qdrant 之后**重跑的：吞吐从 91.6 降到 81.6 tasks/s、P99 从 1715ms 升到 2158ms。
> 差异来自容器网络的端口映射与 overlayfs 写放大——**这是真实可观测的容器化开销**，
> 也说明这份压测对基础设施变化是敏感的（不是"跑什么数都一样"）。
> 佐证向量路真的写进了容器：压完后容器内 `evidence` 集合有 **902 个 1024 维向量**，`status: green`。

原始日志：`bench-results/bench-{total}-{concurrency}.log` 与 `bench-results/bench-docker-qdrant-500-50.log`

**怎么解读**：

- 并发 20 → 100，吞吐近乎线性（39 → 92 → 162），说明**没有出现锁竞争导致的吞吐塌陷**
- P50 几乎不动（388 → 405ms），只有尾部变长（P99 1.53s → 2.00s），符合"排队延迟随并发上升"的预期
- **零失败**
- 佐证向量路真的在跑：压完之后 Qdrant 里 `evidence` 集合有 **2000 个点**（1000 任务 × 2 条证据），1024 维 Cosine，`status: green`

**这个压测的局限（要主动说）**：Mock 数据下 BM25 和向量两路**没有交集**（查询是 `bench-question-N`，证据文本是 "mock 证据 A"，字面无重叠），所以日志里 `召回融合：bm25 0 条 + vector 2 条` —— RRF 的"双路同中"路径在压测数据下没有被覆盖到，只有单元测试覆盖了。

---

## 8. 深挖坑：真实踩过的 14 个问题

> 以下记录开发过程中实际遇到并修复的问题，附文件与原因。这部分对理解代码结构和排障思路比较有帮助。

### 阻断级（不修就跑不起来）

**坑 1 · `pom.xml` 写 Java 17，代码用了 Java 21 API → 编译失败**

- 现象：`找不到符号: 方法 newVirtualThreadPerTaskExecutor()`
- 位置：`pom.xml` 的 `<java.version>17</java.version>`；`SearcherAgent.java`、`BenchRunner.java` 用虚拟线程
- 原因：`spring-boot-starter-parent` 把 `java.version` 映射成 `maven.compiler.release`，所以以 `--release 17` 编译，而虚拟线程工厂是 Java 21 API
- 修复：改成 `<java.version>21</java.version>`
- **坑点价值**：README 和设计文档都写着"Java 21 虚拟线程"，只有 pom 写着 17 —— 文档与构建配置不一致是高频事故。

**坑 2 · 依赖缺版本管理 → 无法构建**

- 现象：`'dependencies.dependency.version' for ... is missing`
- 原因有两个，都真实存在：
  1. `spring-ai-alibaba-bom:1.1.2.0` **不管理** `spring-ai-alibaba-starter-dashscope`（BOM 里只有 graph-core、studio、sandbox 等），必须显式写版本
  2. `org.springframework.ai:*` 完全不在 alibaba BOM 里，必须自己 `import org.springframework.ai:spring-ai-bom:1.1.2`
- 修复：加 `spring-ai-bom` 导入 + 给 dashscope starter 显式版本
- **坑点价值**：BOM 只管它列出的 artifact，"导入了 BOM 就万事大吉"是错的。

**坑 3 · 坐标改名：`spring-ai-mcp-client-spring-boot-starter` 在 1.0.0 GA 后改叫 `spring-ai-starter-mcp-client`**

- 旧坐标只存在到 `1.0.0-M6`，在 1.1.2 下 404
- 修复：改成新坐标

**坑 4 · 源码写的 API 和 pom 声明的 graph-core 版本对不上 → 一堆"找不到符号"**

这是最耗时的一个坑，**四处 API 全变了**：

| 源码里写的（旧 API） | 1.1.2.0 里的真实位置 |
|---|---|
| `import com.alibaba.cloud.ai.graph.node.NodeAction` | `com.alibaba.cloud.ai.graph.action.NodeAction` |
| `new KeyStrategy.ReplaceStrategy()` / `AppendStrategy()` | `KeyStrategy.REPLACE` / `KeyStrategy.APPEND`（接口常量，没有嵌套类） |
| `com.alibaba.cloud.ai.graph.checkpoint.InMemorySaver` | `com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver` |
| `CompileConfig.builder().checkpointSaver(saver)` | `.saverConfig(SaverConfig.builder().register(saver).build())` |
| `OverAllState.get("report")` | `OverAllState.value("report")`（返回 `Optional`） |

- **怎么定位**：`javap -cp <jar> <类名>` 直接看真实签名，比翻文档快且准。
- **坑点价值**：说明这份代码**从来没有编译成功过**（`target/classes` 里 0 个 `.class` 文件就是证据）。遇到"看起来像但跑不起来"的项目，第一件事是确认它到底有没有构建过。

**坑 5 · 两个 public 构造器都没有 `@Autowired` → Spring 启动失败**

- 现象：`Failed to instantiate [TokenBudgetGuard]: No default constructor found`
- 位置：`TokenBudgetGuard`（6 参 `@Value` 构造器 + 2 参"测试用"构造器）、`ActionFingerprintGuard`（同样）
- 原因：**Spring 只在构造器本身上找 `@Autowired`**；参数级的 `@Autowired(required=false)` **不参与构造器选择**。有多个构造器且都没标注时，Spring 回退去找无参构造 → 没有 → 失败
- 修复：在主构造器上加 `@Autowired`
- **坑点价值**：参数级 `@Autowired` 和构造器级是两码事，这个点很多人答不上来。

**坑 6 · MCP 配置属性名写错 → 静默失效，Searcher 变成"没有工具的大模型"**

- 位置：`application.yml` 写的是 `spring.ai.mcp.client.stdio.**servers**`
- 真相：`McpStdioClientProperties` 的 `@ConfigurationProperties` 前缀是 `spring.ai.mcp.client.stdio`，但字段只有 **`connections`**（`javap -v` 看到 `ConfigurationPrefix("spring.ai.mcp.client.stdio")` + `getConnections()`）
- 后果：属性被**静默忽略**（Spring Boot 不报未知属性错），MCP server 不启动，`ToolCallbackProvider` 为空，启动日志只有一行 warn。Searcher 表面能跑，实际没有任何检索能力，而下游 Critic/Writer 会把模型"编"的内容当证据
- 修复：改成 `connections`
- **坑点价值**：**静默失效比报错更危险**。这类"配置看起来生效了其实没有"的问题，只能靠启动日志断言 + 集成测试兜住。

**坑 7 · Windows 上 `npx` 不能直接作为命令执行**

- `npx` 在 Windows 是 `npx.cmd`（批处理），`ProcessBuilder` 无法直接执行
- 修复：`command: cmd.exe` + `args: ["/c","npx","-y","tavily-mcp@latest"]`

**坑 8 · MCP 初始化 20s 超时 vs npx 首次冷启动**

- 现象：`Client failed to initialize by explicit API call`，根因 `TimeoutException: Did not observe any item or terminal signal within 20000ms`
- 原因：首次 `npx -y tavily-mcp@latest` 要下载包，超过默认 20s
- 修复：`spring.ai.mcp.client.request-timeout: 90s`（同时预热 npx 缓存）
- **坑点价值**：把外部进程纳入启动关键路径时，超时必须按"最坏情况"设，不能按稳态设。

**坑 9 · DashScope base-url 写成了 OpenAI 兼容模式 → 全部 404**

- 现象：`NonTransientAiException: HTTP 404`，发生在 `DashScopeApi.chatCompletionEntity`
- 原因：**spring-ai-alibaba 的 `DashScopeApi` 走的是 DashScope 原生协议**，它自己在 base-url 后面拼 `/api/v1/services/aigc/...`。如果 base-url 写成 `https://dashscope.aliyuncs.com/compatible-mode/v1`，最终 URL 就变成 `.../compatible-mode/v1/api/v1/services/...` → 404
- 修复：base-url 必须是**根域名** `https://dashscope.aliyuncs.com`
- **坑点价值**："OpenAI 兼容模式"和"原生协议"是两套东西，混用就是这种 404。另外原来配的 `ws-xxxx.maas.aliyunc.com` 域名已经 **DNS 解析不了**（ENOTFOUND）。

**坑 10 · 密钥硬编码在 `application.yml`，而 README 让你用环境变量**

- 位置：`application.yml` 里明文写着 DashScope key 和 Tavily key；README 却让 `export DASHSCOPE_API_KEY`
- 风险：仓库一公开 = 密钥泄露，被人刷额度是真金白银的损失
- 修复：
  - `application.yml` 改成 `${DASHSCOPE_API_KEY:}` / `${TAVILY_API_KEY:}` 占位符
  - 真实密钥移到 `config/application-local.yml`，加进 `.gitignore`
  - 加 `.gitignore`（原本**根本没有**这个文件）
- **坑点价值**：**改配置不等于密钥安全**——已经提交过的密钥必须去控制台轮换，因为 git 历史里还有。

### 功能性缺陷（跑起来了但不对）

**坑 11 · `/stream` 返回的报告是对象引用**

- 位置：`ResearchController` 里 `"data: " + report`，而 `ResearchReport` **没有重写 `toString()`**
- 后果：客户端收到 `com.example.research.domain.ResearchReport@1a2b3c`，拿不到任何内容
- 修复：`objectMapper.writeValueAsString(report)`；顺便把错误信息里的换行压平（否则会破坏 SSE 分帧）

**坑 12 · 幂等 Redis/本地双路径状态分裂 → 完成后仍然 409 一小时**

- 场景：`acquire` 用 Redis 写成功 `IN_FLIGHT`，但 `complete` 时 Redis 写失败 → 落到本地 Caffeine 写 `DONE`
- 后果：Redis 里那条 `IN_FLIGHT` 还在。之后再问同一问题：`acquire` 返回 IN_FLIGHT → `isDone` 读 Redis 得到 `"IN_FLIGHT"` ≠ DONE → 返回 false → **持续 409 直到 TTL（默认 1 小时）过期**，尽管结果已经在本地
- 修复：`isDone` / `lookupResult` 在 Redis 未命中时**继续查本地**；`release` 两条路径都清
- **坑点价值**：这是典型的"降级路径没有和主路径对齐状态"的 bug。**降级不是写个 catch 就完事，两套存储的一致性必须显式设计。**

**坑 13 · 单个子问题失败炸掉整个请求 + 遗留无法回收的会话计数**

- 位置：`SearcherAgent` 里 `f.join()` 没有 try/catch
- 后果：任何一个子问题的模型/网络异常都会以 `CompletionException` 冒泡 → 整个请求 500。更隐蔽的是：**同层其它 future 不会被取消**，它们继续跑并调用 `tokenBudgetGuard.recordUsage()`，而 controller 的 `finally` 已经 `clearSession()` 了 → 孤儿任务把条目**重新写回** map，该 session 再也不会被清理 = **真正的内存泄漏路径**
- 修复：`join()` 包 try/catch，单个子问题失败按"无证据"处理，缺口交给 Critic 判定
- **坑点价值**：异常处理 + 资源清理 + 异步取消，三者是连在一起的。`clearSession` 在 `finally` 里不等于清理干净了。

**坑 14 · 压测本身被外部依赖污染（最有意思的一个）**

- 现象：第一次跑 bench，日志被 `HTTP 429 Throttling.RateQuota` 刷屏
- 原因：`bench` profile 只把 `ChatModel` 换成了 Mock，**`EmbeddingModel` 还是真的 DashScope**。开了 Qdrant 之后，每个子问题的每条证据都要 embedding → 1000 任务 ≈ **2000+ 次外部调用** → 触发限流
- 后果：压出来的吞吐/P95 反映的是**外部 API 被限流**，不是框架能力
- 修复：加 `MockEmbeddingModel`（`@Primary`，确定性伪随机向量 + L2 归一化，维度对齐 Qdrant 的 1024）
- 结果：429 归零，得到干净数字；同时**意外验证了向量路真的在工作**（Qdrant 里 2000 个点）
- **坑点价值**：**"压测要先问清楚你压的到底是什么"**。隔离不彻底 = 数据不可信。而且降级逻辑会把错误吞掉（429 被 catch 后降级），让你以为"跑成功了"，实际上向量路一条数据都没写进去。

### 第 15 个问题：真实 LLM 调用超时 —— 根因是【账户欠费】+ 一个真实的超时配置缺陷

**状态：代码已修好，充值后已完整跑通全链路（201s / 5 章节 / 16 引用）**

> 📌 **后续**：用户给账户充值后立即完全恢复。上表那次跑通后中断，是因为当时余额耗尽；
> 充值完成后重新验证 —— HTTP 200、201.1s、5 个章节、16 条真实引用、`degraded: false`。
> 所以这一节的最终结论是：**代码没有阻塞性问题，当时的"超时"是外部依赖欠费导致的**。

#### 现象
真实调用 `/api/research/run` 时，LLM 调用随机以
`ResourceAccessException: I/O error on POST ... timeout` → `SocketTimeoutException: timeout`
（`okhttp3 Http2Stream$StreamTimeout`）失败。

#### 排查过程（这里面的教训比结论更值钱）

我一度把它归因为"MCP 工具回环导致 HTTP/2 超时"，并写了修复建议。**那个结论是错的。**
真实原因要分两层：

| 层 | 问题 | 证据 |
|---|---|---|
| 表层 | **DashScope 账户欠费** | `HTTP 400 {"code":"Arrearage","message":"Access denied... overdue-payment"}` |
| 深层 | `spring.ai.dashscope.read-timeout` 是**无效配置** | `javap` 看 `DashScopeApi$Builder`，**根本没有 readTimeout 方法** |

**为什么之前诊断会跑偏**：欠费前账户还有额度，Planner 能成功（7s）；额度耗尽后，
DashScope 的表现变成"有时返回 400、有时干脆把连接挂住"，于是表现为超时。
**症状的病因在排查过程中变了**——我一直在追一个移动的目标。
这是个很真实的教训：**先确认外部依赖的健康状态，再怀疑自己的代码。**

排查中做过的实验（方法论可复用）：

| 假设 | 实验 | 结论 |
|---|---|---|
| DashScope 慢/挂 | Node 直连原生接口 | 1.1–1.7s ✅ |
| JVM 网络有问题 | JVM `java.net.http` HTTP/2 与 HTTP/1.1 对比 | 都是 1.7s ✅ |
| OkHttp 有问题 | 单独跑 OkHttp（h2 / 强制 h1.1） | 1.4–2.1s ✅ |
| 系统代理干扰 | 打印 `ProxySelector.select(...)` | `[DIRECT]`，无关 |
| 并发太高 | `--research.searcher.max-parallel=1` | 无关 |
| IPv6 优先 | `-Djava.net.preferIPv4Stack=true` | 无关 |
| **请求体越大越慢** | OkHttp 打不同体积的 body | **113 字符 → 2.2s；14.6 KB → 18.2s** ← 有意义的发现 |

#### 修复（已提交，是真问题）

1. **新增 `config/HttpTimeoutConfig.java`**：用 `RestClientCustomizer` 接管底层 OkHttp 超时
   （connect 30s / read 5min / write 2min / call 6min）。
   `DashScopeApi` 会用容器里的 `RestClient.Builder` 构造 RestClient，所以这条路能生效。
2. **删掉误导性的 `spring.ai.dashscope.read-timeout` 配置**（它没有任何作用）。

**修复效果**：请求从"10 秒被掐断"变成能完整跑完 3 轮迭代（见下）。

#### 跑通的全链路（修复后的实测日志）

```
22:12:33  >>> plan 节点                              Planner 成功（6s，真实 qwen-max）
22:12:39  >>> search 节点
          子问题调度分层：2 层，共 5 个子问题          DAG 分层
22:13:03  第 1 层完成，本轮新增证据 6 条             真实 Tavily 检索
22:13:44  第 2 层完成，本轮新增证据 15 条
22:13:46  >>> critic 节点                            四维评审
22:13:50  >>> refine 节点（补充子问题）              ★ 判定证据不足，触发回环
22:13:58  >>> search 节点（第 2 轮，7 个子问题）
22:14:18  第 1 层完成，本轮新增证据 9 条
22:14:55  第 2 层完成，本轮新增证据 23 条
22:14:57  >>> critic 节点 → refine → search（第 3 轮，9 个子问题）
```

**四 Agent 闭环 + Critic 质量门 + Refine 回环全部真实工作**，证据累积到 23 条，
并写进了 Qdrant（`evidence` 集合 **1014 个向量**）。随后因账户欠费中断。

#### 排查过程
这题的价值在于**一开始的诊断方向是错的**，过程大致如下：
> 现象是 LLM 调用超时。我先怀疑 MCP 工具回环、并发、IPv6、系统代理，做了一轮对照实验全部排除；
> 后来发现请求体大小和耗时强相关（14KB → 18s），补上了客户端超时配置。
> 但最后真正的根因是 **API 账户欠费**——欠费状态下服务端不是稳定报错，而是偶尔挂住连接，
> 表现成超时。教训是：**排查外部依赖问题时，先确认对方是否健康，而不是先改自己的代码**；
> 另外 `read-timeout` 配了不生效这种情况，必须 `javap` 看真实 API 而不是相信配置项名字。

> ⚠️ **运行前必查**：`curl -X POST https://dashscope.aliyuncs.com/api/v1/services/aigc/text-generation/generation ...`
> 若返回 `Arrearage`，先去阿里云百炼控制台充值。

---

## 9. 已知不足与改进路线

以下按影响程度排列，**主动承认 + 给出改进方案**：

| 不足 | 影响 | 改进 |
|---|---|---|
| ~~DashScope 账户欠费~~ | **已解决**：充值后完整跑通（201s / 5 章节 / 16 引用） | 运行前用 `curl` 探一下，返回 `Arrearage` 就先充值 |
| 单次真实研究约 3 分钟 | 无法做交互式快答 | 减少子问题数、调小 `research.graph.max-iterations`，或检索阶段改流式 |
| Checkpoint 永不清理 | 长跑内存增长 | 换 `PostgresSaver`，按 threadId 加 TTL 清理 |
| 全局并发无上限 | 多请求叠加会打爆下游配额 | 全局信号量 / 令牌桶，按下游配额设 |
| `ActionFingerprintGuard.check()` 是 `synchronized` | 工具调用路径串行化 + 虚拟线程 pinning | 换 `ReentrantLock` 或按 session 分锁 |
| `redirectCount` 是会话级不是指纹级 | 累计 3 次后误杀新指纹 | 改成 per-fingerprint 计数 |
| Token 统计漏算 system prompt / 工具 schema / 工具返回 | 实际消耗被低估，成本口径不可信 | 改用模型返回的 `usage` 字段 |
| Prompt 输出格式靠正则抠 JSON | 模型抖动就解析失败 | 结构化输出（JSON Schema / function calling）+ 统一降级策略 |
| Planner 解析失败直接抛异常 | 整个请求 500 | 与其它 Agent 对齐，降级为单子问题计划 |
| `/stream` 裸 `new Thread()`、无幂等、无指标 | 不受生命周期管理，观测盲区 | 用虚拟线程 + 纳入指标与幂等 |
| 幂等 key 无用户维度 | 多用户同题会互相回放（越权） | key 加 user/tenant |
| Lucene/Qdrant 每次 index 都新建 writer/reader | 有额外开销 | 复用 writer/reader，或改批量提交 |
| `eval/` 脚本未产出结果 | README 声称的评测完成率无据 | 跑一次 `python eval/run_eval.py` 落盘 |

---

## 附：本机环境速查

| 项 | 值 |
|---|---|
| 项目路径 | `C:\Users\hys06\OneDrive\Desktop\deep-research-agent\deep-research-agent` |
| JDK | `C:\Users\hys06\.jdks\ms-21.0.12.1`（系统默认 java 是 24，别用错） |
| Maven | `C:\Users\hys06\maven\apache-maven-3.9.4`（本地仓库 `mvn_repo`） |
| Qdrant | `C:\tools\qdrant\qdrant.exe` + `start-qdrant.bat`（:6333） |
| Redis | `C:\tools\start-redis.bat`（:6379） |
| Docker 安装包 | `C:\tools\docker-installer\`（含一键脚本与镜像源配置） |
| 压测日志 | `bench-results/bench-{200-20,500-50,1000-100}.log` |
| 本地密钥 | `config/application-local.yml`（已 gitignore） |

> ⚠️ **网络提醒**：本机是大陆网络。`registry-1.docker.io`、`desktop.docker.com`、`github.com` 直连不通，需要走代理或镜像源；Maven 要走 aliyun 镜像；DashScope / Tavily 官方 API 可直连。
