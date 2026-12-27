# InsightOps

> [Windows 图形执行器](scripts/Start-Desktop-Executor.cmd) · [连接设备、执行与回传](docs/manual/remote-executor.md) · 需要 V65 及以上工作台。

> 2026-12-26 · [桌面远程工程执行器](docs/manual/remote-executor.md) 可主动领取工作台的单项任务，在本机断网容器中执行 Maven、pytest 或 CTest。支持限定源码范围的 DeepSeek Pro 试改，复核后回传结果和补丁。Windows 可运行 [启动脚本](scripts/Start-Remote-Executor.cmd)。

> **2026-12-13 · 第一阶段内部候选**　日常开发只用 `D:\AGENT-JUNDAO\1-Agent-LJW` 的 `develop`。从 [开发、运行和恢复手册](docs/operations/phase1.md) 开始。原 20410 环境保持独立，旧章节的固定端口、里程碑和部署记录仅供追溯。
>
> 源码项目可分批导入并进入系统决策或升级评估。工程验证覆盖多模块 Maven、Gradle 证据对照和隔离的 Maven、Python、C/C++ 试改。可预览补丁、写入指定 Git 分支并回滚，也可另行确认写入已关联的本地目录。本机阶段验收改用 DeepSeek Pro。已实跑分析、评估、研究问答与 Python 补丁续跑。当前不调用 OpenAI，保留接入实现。发布状态见本机 Phase1 验收材料。

**面向已有业务系统的升级与改造工作台。** 第一阶段聚焦维护 Java / Spring 系统的工程师、技术负责人和软件维护团队。现有版本可以建立系统档案、发起评估、查看报告采用的资料和仍缺的证据，并在系统决策报告下记录实际验证与人工决定。

首次使用可从工作台选择内部工程问题或框架升级。在系统档案中选择本机模块并预览工程包。新报告支持逐条核对建议与冻结依据。本机执行支持单模块 Maven、多个授权文件和新增回归用例的前后对照。

下一步用一项真实升级核对影响清单、试改或关键验证、实际结果及交接成本。产品范围、尚待验证的市场假设和新功能准入统一见[现行产品定位与范围](docs/product/current-product-scope.md)。各项交付与验收状态见[项目进度](AGENT项目与进度.md)。

2026-11-09 产品优化：事件可直接进入升级评估，研究执行状态与资料完整性分开；聊天可直接保存/下载报告，刷新后保留准确运行关联。常用导航收敛，新增 `/getting-started` 使用指南与自愿试用记录。实现范围、迁移及真实用户验证安排见 [本轮优化与验收](docs/manual/product-optimization-2026-11-09.md)。以下章节保留各阶段实现背景，实际部署能力以当前配置与验证结果为准。

[![CI](https://github.com/Canghaior/insightops-agent/actions/workflows/ci.yml/badge.svg)](https://github.com/Canghaior/insightops-agent/actions/workflows/ci.yml)

## 生产化部署（P1.5 方案二）

封闭 Alpha 采用单台 4 核 16 GB Linux 云服务器部署。生产编排、Caddy 自动 HTTPS、内网隔离、Prometheus/Grafana、数据库备份恢复、镜像 CI 和健康失败回滚已经配置；服务器购买、域名 DNS 和首次上线步骤见 [云服务器与 HTTPS 操作指南](docs/operations/cloud-server-and-https.md)，日常处理见 [生产运维手册](docs/operations/production-runbook.md)。真实密钥只写入服务器未提交的 `.env.prod`。

Alpha/P1 阶段面向持续跟踪 AI 开源项目的技术团队，已实现登录和 Workspace 隔离、会话与长期记忆、更新采集、资料上传、情报分析、报告和本地混合检索。现有知识库、采集与研究能力可为业务系统评估提供资料。

## 工程结构

```text
insightops-core            纯 Java 领域规则与状态机
insightops-infrastructure  JPA、JdbcClient、Flyway、DeepSeek 配置
insightops-server          REST/SSE API 入口（本地端口 18080）
insightops-worker          采集和异步任务进程（本地端口 18081）
insightops-web             Vue 3 + TypeScript 工作台（本地端口 15173）
infra                      PostgreSQL 18 + pgvector Compose
docs                       产品、架构、评测与测试文档
```

依赖方向是 `server/worker -> infrastructure -> core`，`core` 不依赖 Spring、JPA 或模型 SDK。

## 本地启动

要求：Java 21、Maven 3.9+、Node 24、Docker Compose。

### 一键启动（Windows）

1. 创建本地配置：

   ```powershell
   Copy-Item .env.example .env
   ```

2. 在 `.env` 中填写本机配置。以下账号会在启动时创建或提升为首个 `SYSTEM_ADMIN + OWNER`（密码不得提交）：

   ```properties
   AUTH_BOOTSTRAP_ENABLED=true
   AUTH_BOOTSTRAP_USERNAME=alpha-owner
   AUTH_BOOTSTRAP_DISPLAY_NAME=Alpha Owner
   AUTH_BOOTSTRAP_PASSWORD=请设置10到72位且含大小写字母和数字的密码
   ```

   然后一键启动数据库、后端和前端：

   ```powershell
   .\scripts\start-dev.ps1
   ```

3. 访问 `http://127.0.0.1:15173`。停止全部本地服务：

   ```powershell
   .\scripts\stop-dev.ps1
   ```

运行日志保存在未提交的 `.runtime/`。只停止后端和前端、保留数据库：

```powershell
.\scripts\stop-dev.ps1 -KeepDatabase
```

### 手动启动

1. 启动数据库：

   ```powershell
   docker compose --env-file .env -f infra/compose.yaml up -d
   ```

2. 构建并分别启动 Server 与 Worker。不要在 Maven 聚合根项目执行 `spring-boot:run`：

   ```powershell
   mvn -pl insightops-server,insightops-worker -am package -DskipTests
   java -jar .\insightops-server\target\insightops-server-0.1.0-SNAPSHOT.jar
   ```

   再新开一个终端：

   ```powershell
   java -jar .\insightops-worker\target\insightops-worker-0.1.0-SNAPSHOT.jar
   ```

3. 再新开一个终端启动前端：

   ```powershell
   Set-Location insightops-web
   npm ci
   npm run dev
   ```

访问 `http://127.0.0.1:15173` 并使用 `.env` 中的本地账号登录。Server 和 Worker 健康检查分别为 `http://127.0.0.1:18080/actuator/health`、`http://127.0.0.1:18081/actuator/health`。前端、两个 Java 进程和 PostgreSQL 默认只绑定 `127.0.0.1`。启动脚本会同时运行 Worker；它首次启动后立即采集已关注项目，之后默认每 6 小时增量同步 GitHub Releases，失败时按原因退避重试。

系统采用封闭邀请制，不提供公开注册接口。`SYSTEM_ADMIN` 可在“用户管理”中创建系统管理员、Owner 或 Member；工作区 `OWNER` 只能创建和管理普通 Member；`MEMBER` 只能使用业务功能。管理员创建用户时设置临时密码，新用户首次登录只能进入“账号设置”修改密码，完成后旧会话立即失效。普通用户和管理员使用同一套工作台，管理菜单按权限显示，不维护两套重复前端。

本机可为已登记的单模块 Maven 仓库开启工程试改。启用条件与任务入口见[本地工程执行](docs/manual/io-11-local-engineering-execution.md)。

研究问答页面已接通 DeepSeek SSE：回答会增量显示，用户可以停止生成，完成后显示模型、Token、首 Token 时间、总耗时、RunId 和 TraceId。同一浏览器会话会复用最近 12 条用户/助手消息，支持“这个版本”等指代型追问；页面按时间连续展示问答，刷新后从 PostgreSQL 恢复最近 100 条消息。会话、用户消息、成功的 AI 消息以及成功/取消/失败 Run 会保存到 PostgreSQL。`/runs` 页面支持分页和状态筛选，Run 详情展示 Step、Tool Call、请求/结果 JSON、来源、失败原因和最终回答。

成功 Run 会按带生效日期的 DeepSeek 单价快照和可配置美元兑人民币规划汇率保存估算费用。该数值用于 Alpha 预算观察，不作为供应商账单。

流式接口：

```text
POST /api/v1/chat/streams
POST /api/v1/chat/streams/{runId}/cancel
POST /api/v1/auth/login
GET  /api/v1/auth/me
POST /api/v1/auth/logout
POST /api/v1/auth/password
GET  /api/v1/admin/users
POST /api/v1/admin/users
PATCH /api/v1/admin/users/{userId}/status
PATCH /api/v1/admin/users/{userId}/role
POST /api/v1/admin/users/{userId}/reset-password
GET  /api/v1/admin/audit?limit=100
GET  /api/v1/chat/sessions?includeArchived=true
PATCH /api/v1/chat/sessions/{sessionId}
DELETE /api/v1/chat/sessions/{sessionId}
GET  /api/v1/chat/sessions/{sessionId}/messages?limit=100
GET/POST/PUT/DELETE /api/v1/memories
GET  /api/v1/projects
PATCH /api/v1/projects/{projectId}/watch
GET  /api/v1/updates?page=0&size=20&projectId=&unreadOnly=false
GET  /api/v1/updates/unread-count
POST /api/v1/updates/{eventId}/read
POST /api/v1/updates/read-all
GET  /api/v1/admin/collection
POST /api/v1/admin/collection/{projectId}/sync
GET  /api/v1/intelligence?page=0&size=20&projectId=&riskLevel=
GET  /api/v1/intelligence/{analysisId}
GET  /api/v1/digests?page=0&size=20
POST /api/v1/digests/{digestId}/read
GET  /api/v1/digests/preference
PUT  /api/v1/digests/preference
GET  /api/v1/notifications?page=0&size=20&unreadOnly=false
GET  /api/v1/notifications/unread-count
POST /api/v1/notifications/{notificationId}/read
GET  /api/v1/admin/intelligence
POST /api/v1/admin/intelligence/events/{eventId}/analyze
GET  /api/v1/admin/knowledge/sources
POST /api/v1/admin/knowledge/sources/{sourceId}/sync
GET  /api/v1/admin/knowledge/embeddings
POST /api/v1/admin/knowledge/embeddings/retry
GET  /api/v1/admin/knowledge/evaluations/latest
POST /api/v1/admin/knowledge/evaluations
POST /api/v1/knowledge/search
GET  /api/v1/runs?page=0&size=20&status=SUCCEEDED
GET  /api/v1/runs/{runId}
GET/POST /api/v1/reports
GET  /api/v1/reports/{reportId}/export.md
GET  /api/v1/reports/{reportId}/export.pdf
GET/POST /api/v1/delivery-channels
POST /api/v1/reports/{reportId}/deliveries
GET  /api/v1/report-deliveries
POST /api/v1/report-deliveries/{deliveryId}/retry
GET  /api/v1/knowledge/uploads
POST /api/v1/knowledge/uploads
POST /api/v1/knowledge/uploads/{uploadId}/retry
DELETE /api/v1/knowledge/uploads/{uploadId}
GET  /api/v1/knowledge/uploads/{uploadId}/content
```

首次请求不传 `sessionId`，服务端创建当前登录用户的会话并在 `started` 事件返回该 ID；后续请求传回该 `sessionId` 即可继续同一会话。会话列表来自 PostgreSQL，可跨标签页和设备恢复，并支持改名、归档、恢复和删除。删除会话时保留 Agent Run 审计记录。长期记忆由用户显式新增、启停、修改和删除，只用于个性化表达，不作为版本事实证据。

当问题涉及当前 Workspace 已启用项目的版本、升级或近期变化时，Agent 会按数据库项目别名执行只读 GitHub 工具，并联合本地 `knowledge_vector_search` 检索官方文档、RSS、Roadmap 和当前用户有权查看的上传资料。Release、Issue、PR、Security、Roadmap/RSS 与知识切片都保存 Agent Step、Tool Call 和来源，再由 DeepSeek 基于证据生成回答；模型不能指定未登记仓库或绕过上传资料可见性。

项目更新中心只展示当前工作区已关注项目的 Release。采集证据全局去重保存，已读状态按用户隔离；点击“基于本次更新研究”会把带项目和版本的研究问题预填到问答页。`SYSTEM_ADMIN` 可在用户管理页查看每个项目的采集状态、错误和下次执行时间，并请求立即同步。设计细节见 [P1 项目更新中心](docs/architecture/p1-project-update-center.md)。

聊天入口已启用最小 Guardrail：统一限制输入长度和控制字符，把用户、历史、Release 与官方文档内容标记为不可信数据，禁止泄露系统提示词或密钥，并在模型调用前校验引用必须来自登记的官方 HTTPS 来源。前端同时使用安全 Markdown 子集渲染回答。完整边界见 [P0 聊天 Guardrail](docs/architecture/p0-chat-guardrail.md)。

## P1.3 技术情报分析

新采集的官方 GitHub Release 会进入受每日额度限制的 DeepSeek 结构化分析队列；V11 上线前已有 Release 默认不自动分析，只有系统管理员显式请求时才会产生模型调用。结果包括风险等级、建议、Java 影响、升级价值、行动项、官方证据 URL、Token 和估算成本，并通过站内通知和可配置的日/周摘要展示。摘要本身不再调用模型。设计边界见 [P1.3 技术情报分析](docs/architecture/p1-intelligence-analysis.md)。

## P1.4-A 官方文档知识库基础

系统管理员可在“知识库采集”页面查看并触发 Spring AI、LangChain4j 和 Dify 官方文档采集。Worker 严格限制官方 HTTPS 域名和路径，执行 robots.txt、DNS、重定向、页数、深度、大小、超时与频率检查，并将规范 URL、原文修订和标题感知切片去重保存到 PostgreSQL。运行中任务每个页面都会上报已发现/已访问/有效页面、当前 URL 和心跳，续租使用 job fencing token，锁过期后旧 Worker 不能覆盖新任务。该能力默认关闭且首次必须手动触发；本阶段不生成向量、不执行 RAG，也不调用 DeepSeek。设计边界见 [P1.4-A 官方文档知识库基础](docs/architecture/p1-official-document-knowledge-base.md) 与 [采集进度和安全租约](docs/architecture/p1-knowledge-collection-progress-leases.md)。

## P1.4-B 本地向量检索

系统通过 Spring AI 调用本机 Ollama `bge-m3`，将当前官方文档切片批量写入 PostgreSQL pgvector。Worker 支持租约、防重复、失败重试和模型版本隔离；系统管理员可以查看总体/分来源进度并重试失败任务。所有登录用户可调用工作区隔离的语义检索 API，每次检索都会写入 `retrieval_trace`。当前 6,135 个切片已全部向量化，三个项目的质量查询均命中对应官方文档。设计和验收结果见 [P1.4-B 本地 Embedding 与向量检索](docs/architecture/p1-vector-embedding-retrieval.md)。

## P1.4-C 可追溯 RAG 研究问答

研究问答会先用本地 `bge-m3` 召回官方文档候选，再按文档去重、单文档配额和 12,000 字符上下文预算选择最多 6 条证据，最后交给 DeepSeek 流式生成带 `[S#]` 和官方 URL 的回答。检索与生成共享同一个 Run；`retrieval_trace`、Agent Step、Tool Call、引用和助手消息全部保存到 PostgreSQL，刷新页面仍可恢复来源。Ollama 暂时不可用时会记录失败并安全降级，不阻断普通聊天。实现边界见 [P1.4-C 可追溯 RAG 研究问答](docs/architecture/p1-rag-research-chat.md)，真实验收见 [P1.4-C RAG 验收结果](docs/testing/results/p1-rag-e2e-2026-08-17.md)。

## P1.4-D 混合检索与引用质量门禁

检索现已同时执行本地 `bge-m3` 语义召回和 PostgreSQL 全文召回，再以加权 RRF 做确定性融合，并继续应用项目提示、文档去重和上下文预算。每条 `[S#]` 证据以结构化 JSONB 保存标签、项目、标题、章节、官方 URL、来源类型与融合得分；聊天刷新和 Run 详情均能恢复为可点击引用卡片。仓库内新增 12 条、三个项目各 4 条的离线评测集及自动化结构门禁。设计见 [P1.4-D 混合 RAG 质量工程](docs/architecture/p1-hybrid-rag-quality.md)，真实验收见 [P1.4-D 验收结果](docs/testing/results/p1-hybrid-rag-e2e-2026-08-17.md)。

## P1.4-E RAG 自动化质量评测

系统管理员可在“知识库采集”页面一键运行固定的 15 题质量集：12 道覆盖 Spring AI、LangChain4j、Dify 的可回答题和 3 道越界拒答题。每次必跑本地混合检索指标，并默认从三个项目各抽一题调用 DeepSeek 检查引用准确率、引用覆盖率和回答忠实度。汇总指标、门禁结果和每题明细保存到 PostgreSQL，可重复运行并查看最近结果；越界问题会被强制判为“当前官方证据不足”。设计见 [P1.4-E RAG 自动化质量评测](docs/architecture/p1-rag-evaluation-quality-gate.md)，真实验收见 [P1.4-E 验收结果](docs/testing/results/p1-rag-evaluation-e2e-2026-08-17.md)。

## P1.9 多来源、用户资料与稳定性

系统预置 10 个真实项目，并通过统一租约管线持续采集 Spring 官方博客 RSS 和 Spring AI GitHub Milestone。用户可在“我的资料”上传 Markdown、文本或 PDF，选择项目以及私有/Workspace 可见性；文件完成解析和 Embedding 后可直接进入 RAG，引用通过登录接口下载并保留 PDF 页码。上传卷和数据库采用一致备份，Prometheus 规则覆盖服务不可用、采集租约、Embedding 积压、上传失败和 5xx。设计边界见 [P1.9 多来源、用户资料与生产稳定性](docs/architecture/p1-9-sources-uploads-stability.md)。

## 交互研究使用的模型

研究对话、版本升级评估、系统决策评估和工作流启动表单都提供模型选择。运行详情显示选择的模型和服务商实际返回的型号，失败节点重试继续使用原选择。服务端从本地忽略提交的 `.env` 读取密钥，网页只接收模型名称。

配置 `OPENAI_API_KEY` 即可启用 OpenAI 研究模型。可选的 `OPENAI_RESEARCH_MODELS` 是逗号分隔的模型 ID，例如 `gpt-6.2-sol,gpt-6.1-terra`。留空会列出应用支持的六个 GPT 型号，实际访问取决于 OpenAI 项目权限。仅使用 OpenAI 时保留 `SPRING_AI_MODEL_CHAT=none`。同时配置 DeepSeek 时，原有默认研究入口继续使用 DeepSeek。

使用受限的 OpenAI 项目密钥时，请为 Responses 和 Chat Completions 两个接口开启请求权限。研究对话通过 Responses 规划工具调用，通过 Chat Completions 流式生成最终回答。

## DeepSeek API Key

只在未提交的根目录 `.env` 中填写：

```properties
DEEPSEEK_API_KEY=你的Key
DEEPSEEK_ENABLED=true
SPRING_AI_MODEL_CHAT=openai
```

这里的 `SPRING_AI_MODEL_CHAT=openai` 为原有 DeepSeek 服务启用 Spring AI 协议适配器。交互研究可选 DeepSeek Flash、Pro 以及各自的思考模式。OpenAI 的请求使用独立的客户端和项目密钥。

不要把真实 Key 写进 `.env.example`、YAML、Java 源码、提交记录或聊天消息。在线 Smoke 入口默认关闭，只在显式设置 `DEEPSEEK_SMOKE_TEST_ENABLED=true` 的本地进程中出现。

## 验证

```powershell
.\mvnw.cmd test
Set-Location insightops-web
npm run lint
npm test
npm run build
```

普通自动测试不调用在线模型；真实 DeepSeek 验证结果记录在 `docs/testing/results/`。

完整数据库门禁需要本地 PostgreSQL，使用随机隔离 Schema，结束后自动删除；它同时覆盖 P0 Agent 链路、P1 账号管理与项目更新去重/已读隔离：

```powershell
$env:INSIGHTOPS_CHAIN_GATE='true'
.\mvnw.cmd verify
```

GitHub Actions 的 backend job 已自动启动 PostgreSQL 并执行该门禁；模型和 GitHub 均使用固定假数据，不消耗在线额度。

现行产品范围见[定位与范围说明](docs/product/current-product-scope.md)。可另查[官方来源登记](docs/product/official-sources.md)、[跟踪项目清单](docs/product/tracked-projects.yaml)和[架构决策](docs/architecture/)。
