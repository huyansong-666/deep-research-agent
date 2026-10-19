# Deep Research Agent

基于 Spring AI Alibaba 的多 Agent 深度研究系统。Plan → Search → Critic → Refine → Write 闭环，含 DAG 并发调度、工具死循环拦截、Token 双重熔断、双路召回融合、幂等回放等工程治理能力。

## 使用方式

起来之后直接打开 **<http://localhost:8080/>** —— 内置了一个研究控制台页面，
输入问题回车即可，页面会展示摘要、章节、引用来源、耗时、token 消耗和幂等回放标记。

也可以直接调 REST 接口：

```bash
curl -X POST http://localhost:8080/api/research/run \
  -H "Content-Type: application/json" \
  -d '{"question":"Java 21 虚拟线程的落地实践与踩坑"}'
```

> 注意：真实模型需要 DashScope 账户有余额。若返回 `{"code":"Arrearage"}`，说明账户欠费，去阿里云百炼控制台充值即可（不是代码问题）。想先看流程而不消耗额度：用 `-Profile bench` 起（Mock 模型，链路完整但不检索真实网页）。

### 实测结果（真实模型 + 真实检索，2026-10-16）

| 指标 | 实测 |
|---|---|
| HTTP / 耗时 | **200** / **201.1 s**（5 层 DAG，真实 qwen-max + Tavily） |
| 产出 | **5 个章节** + **16 条真实引用**，`degraded: false` |
| Token / 成本 | 11943 tokens / 估算 5.62 |
| 幂等回放 | 同问题重发 → 200 + `X-Idempotent-Replay: true`，**0.08 s** |
| 双路召回 | `bm25 10 条 + vector 10 条 → RRF 融合 14 条` |

框架压测（`bench` profile，Mock 隔离外部依赖）：1000 任务 / 100 并发 → **162.1 tasks/s，P99 2.0 s，零失败**。
详见 [技术文档](docs/PROJECT-GUIDE.md)。

## 快速开始

> 需要 **JDK 21**（用了虚拟线程，17 编译不过）。依赖服务都不是必需的，起不来会自动降级。

### 一键启动（推荐）

```powershell
.\scripts\start-all.ps1              # 起 Docker daemon → Qdrant 容器 → Redis → 应用（前台看日志）
.\scripts\start-all.ps1 -Background  # 应用也放后台
.\scripts\start-all.ps1 -SkipApp     # 只起依赖
.\scripts\bench.ps1                  # 跑压测（默认 500 任务 / 50 并发）
.\scripts\stop-all.ps1               # 全停（数据保留）
```

脚本是**幂等**的：已经在跑的组件会跳过，可以反复执行。

### 手动启动

```bash
# 1. 配置密钥（不要提交到仓库）
cp config/application-local.yml.example config/application-local.yml
# 然后填入 DASHSCOPE_API_KEY / TAVILY_API_KEY
#   —— Spring Boot 会自动加载工作目录下的 ./config/application-{profile}.yml，
#      所以这个文件既不会被打进 jar，也已经写进 .gitignore

# 2. 起依赖（Docker + Qdrant + Redis）
docker run -d --name qdrant -p 6333:6333 -p 6334:6334 -v qdrant_storage:/qdrant/storage qdrant/qdrant:latest
C:\tools\start-redis.bat

# 3. 编译运行
mvn -DskipTests package
java -jar target/deep-research-agent-1.0.0.jar --spring.profiles.active=local

# 4. 调用
curl -X POST http://localhost:8080/api/research/run \
  -H "Content-Type: application/json" \
  -d '{"question":"Java 21 虚拟线程的落地实践与踩坑"}'

# 5. 验证
curl http://localhost:8080/actuator/health      # 期望 {"status":"UP"}
curl http://localhost:6333/readyz               # 期望 all shards are ready
```

也可以直接用环境变量：`export DASHSCOPE_API_KEY=...` / `export TAVILY_API_KEY=...`。

可选依赖（不起也能跑，自动降级）：

```bash
# 向量召回路（不起则降级为 Lucene 单路召回）
#   方式一（当前使用）：Docker 容器
docker run -d --name qdrant -p 6333:6333 -p 6334:6334 -v qdrant_storage:/qdrant/storage qdrant/qdrant:latest
#     镜像已在本地（docker images 可见 qdrant/qdrant:latest）；
#     若是新机器：docker pull qdrant/qdrant  或  docker load -i "C:\tools\docker-installer\qdrant-image.tar"
#   方式二：本机原生版（无需 Docker）
C:\tools\qdrant\start-qdrant.bat
# 注意：两种方式都占用 6333/6334，二选一

# 分布式幂等（不起则降级本地 Caffeine）
C:\tools\start-redis.bat
```

## 架构

四 Agent 协作 + Graph 编排：

- **Planner**：把研究问题拆成 3-7 个带依赖关系的子问题
- **Searcher**：DAG 分层并发检索（虚拟线程 + 信号量限流）
- **Critic**（自研）：四维度评审证据，不足则回环 refine
- **Writer**：双路召回增强 + 结构化报告 + 降级报告支持

链路：`plan → search → critic → [pass: writer | fail: refine | 熔断: writer(降级)]`

## 工程亮点

| 亮点 | 说明 |
|---|---|
| DAG 依赖调度 | Kahn 拓扑分层 + 环检测降级 + 层内虚拟线程并发（`graph/DagScheduler.java`） |
| 工具死循环拦截 | 参数规范化哈希生成动作指纹，滑动窗口检测重复，REDIRECT→TRUNCATE 三级决策（`tool/ActionFingerprintGuard.java`） |
| Token 双重熔断 | 请求级+会话级阈值，熔断后直达 Writer 生成标注信息缺口的降级报告（`guard/TokenBudgetGuard.java`） |
| 双路召回 + RRF | Lucene BM25 + Qdrant 向量，RRF(k=60) 融合，双路同中为最强质量信号（`retrieval/HybridRetriever.java`） |
| 幂等回放 | Redis SETNX + TTL，执行中 409 / 已完成幂等回放，断网降级 Caffeine（`api/IdempotencyService.java`） |
| 框架压测 | bench profile + MockChatModel 隔离模型波动，实测吞吐与 P95/P99（`bench/BenchRunner.java`） |
| Critic 质量门 | 官方 DeepResearch 直通流程没有的证据质量校验环节 |
| 状态合并策略 | evidence Append 累积 / plan Replace，多轮回环不丢证据 |

## 压测

```bash
# Mock LLM + Mock Embedding（固定 50ms 延迟），隔离外部 API 波动，压调度框架本身
java -jar target/deep-research-agent-1.0.0.jar \
  --spring.profiles.active=bench,local \
  --spring.ai.mcp.client.enabled=false \
  --server.port=8081 --bench.total=1000 --bench.concurrency=100 --bench.exit=true
```

实测结果（JDK 21，本机 Windows，原始日志见 `bench-results/`）：

| 任务数 | 并发 | 成功/失败 | 吞吐 | P50 | P95 | P99 |
|---|---|---|---|---|---|---|
| 200 | 20 | 200 / 0 | 39.2 tasks/s | 388 ms | 1523 ms | 1525 ms |
| 500 | 50 | 500 / 0 | 91.6 tasks/s | 388 ms | 1661 ms | 1715 ms |
| 1000 | 100 | 1000 / 0 | 162.1 tasks/s | 405 ms | 1910 ms | 2000 ms |

> 注意：这是**隔离外部依赖后的框架吞吐**，不含真实模型与搜索的网络耗时。
> 压测必须同时替换 `ChatModel` **和** `EmbeddingModel` —— 只换前者会让向量路真打
> DashScope embedding 接口（1000 任务 ≈ 2000+ 次调用），直接触发 429 限流，压出来的数据不可信。

## 观测

- 指标端点：`http://localhost:8080/actuator/prometheus`
- 核心指标：`research.e2e.seconds`(P95/P99) / `research.tokens.total` / `research.budget.circuit.total` / `research.guard.intercepts.total`

## 评测

```bash
python eval/run_eval.py   # 50 条评测集，输出完成率与 P95 到 eval/results/
```

## 文档

- 技术文档：`docs/PROJECT-GUIDE.md` —— 项目概览 / 技术栈 / 运行流程 / 核心机制 / 接口 / 压测 / 踩坑记录
- 设计文档：`docs/design-doc.md`
- 源码精读笔记：`docs/source-code-notes.md`
- 评测方案：`docs/evaluation-plan.md`
