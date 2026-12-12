# InsightOps 第一阶段维护手册

2026-12-13。唯一开发目录为 D:/AGENT-JUNDAO/1-Agent-LJW。工作区根 AGENTS.md 指定当前只调用 DeepSeek，默认 modelChoice 为 deepseek-v4-pro。保留 OpenAI 接入，暂停调用。按记录分别报告请求与实际标识。当前仅内部候选，验收材料在相邻 local-validation/InsightOps/Phase1。运行前先核对提交、Git 状态和端口。

## 架构与持久化

Vue 3 / TypeScript 通过同源 /api/v1 访问 Spring Boot Server。Server 管理登录、知识与源码、报告、持久化任务、研究工具和本机工程执行。Worker 处理采集、分析与投递等独立后台工作。两者依赖 Infrastructure 的 JPA、JDBC、Flyway 和模型适配器，领域规则在 Core。PostgreSQL 18 + vector 保存状态。上传原件、工作区 Git 对象、运行原件和 Maven 缓存另存。V62 增加非 Maven 运行快照与项目决策系统关联。

原 20410 是 Caddy + Web、PostgreSQL、Worker 容器和主机 20416 Java 服务，数据库映射 20516。原启动器仍引用 IO-09/10 及 JeeWMS 验收资产。新开发脚本直接运行本仓库制品，主机仅监听回环，Web 使用 Vite preview 代理到 Server。它不会替换旧入口，默认关闭外发、定时分析和采集。部署到公网仍使用原生产流程。

## 从零开发与自动化门禁

安装 Java 21、Git、Node 24、Python 3.12+ 与 psutil、Docker Desktop Linux 引擎和 Compose v2。Wrapper 取 Maven 3.9.15。使用独立测试库，切勿把 DB_URL 指向业务库。以下命令在 PowerShell 执行，每一步检查退出码，测试库名和容器名须空闲。

```powershell
python -m pip install psutil
$env:POSTGRES_PASSWORD = [guid]::NewGuid().ToString('N')
docker run -d --name io-dev-gate -p 127.0.0.1:25434:5432 -e POSTGRES_USER=insightops -e POSTGRES_PASSWORD pgvector/pgvector:0.8.5-pg18
docker exec io-dev-gate pg_isready -U insightops
# 就绪后再执行
docker exec io-dev-gate psql -U insightops -c 'CREATE EXTENSION vector WITH SCHEMA public'
$env:INSIGHTOPS_CHAIN_GATE='true'
$env:DB_USERNAME='insightops'
$env:DB_PASSWORD=$env:POSTGRES_PASSWORD
$env:DB_URL='jdbc:postgresql://127.0.0.1:25434/insightops'
.\mvnw.cmd --batch-mode --no-transfer-progress verify
python -m unittest discover -s scripts/tests -v
Push-Location insightops-web
npm.cmd ci
npm.cmd run lint
npm.cmd test
npm.cmd run build
Pop-Location
docker stop io-dev-gate
```

核对各模块 Surefire XML 和 14 个数据库门禁类。外部答案评测使用 -Dupgrade.report.answers 指向真实独立输入。两项显式 IT 需要额外样例库和缓存，见 Phase1/scripts/verify.py 的环境变量及报告 05。CI 镜像分别执行 docker build -f insightops-模块名/Dockerfile .，模块为 server、worker、web。需要 Docker Hub、Maven 和 npm 可用。

## 本机部署与桌面启停

在新 PowerShell 中为**空白开发环境**准备独立库。先检查 infra/compose.yaml 固定容器 insightops-postgres 和卷 insightops-postgres-data 均未被使用。已有实例使用其他唯一名称的独立库。设置 POSTGRES_PASSWORD 后执行 docker compose -f infra/compose.yaml up -d --wait，默认 55432。不要复用门禁库。首次启动由 Flyway 迁移。

将 scripts/local.example.json 复制为仅当前用户可读目录内的 local.json。填写同一数据库口令、独立的身份与投递加密密钥 IDENTITY_ENCRYPTION_KEY 和 DELIVERY_ENCRYPTION_KEY。仅新库首次设置 AUTH_BOOTSTRAP_ENABLED 为字符串 true，设置账号和高强度密码，首次登录改密后关闭并移除初始密码。恢复库沿用原加密密钥和账户。所有 env 值均为字符串。模型凭据在私有配置或进程环境提供。请勿在仓库、命令行参数和测试日志写入密钥。

```powershell
.\scripts\local-stack.cmd start D:\private\io
# 浏览 http://127.0.0.1:25410/login ，后端 25416，Worker 25417
.\scripts\local-stack.cmd stop D:\private\io
```

桌面快捷方式可直接使用上面两个命令的绝对路径。三个端口可改。启动器检查就绪状态、PID、创建时间和命令行，日志保存在私有目录。停止前等运行结束，停止命令只处理登记的进程，数据库单独管理。技术调试也可使用原 README 的热更新入口。

本地执行默认关闭。配置见 .env.example 的 INSIGHTOPS_LOCAL_EXECUTION_*，三个目录使用互不嵌套的绝对路径。在仓库根目录配置项 WORKSPACES_ROOT 下按 工作区UUID/仓库标识 登记独立 Git 副本。Maven 离线依赖须匹配具体工程和 JDK。工具链可用 docker build -t io-tools -f infra/local-execution/Dockerfile . 构建并记录不可变镜像 ID。只对一次性仓库做写入验收。分支须未被检出，回滚后比对 tree。原目录写入须重新预览，单独备份暂存区和无关修改。

### 并行实例和历史查阅（IQA-04、05）

一套 Windows 本地服务独占一个已构建检出及其中的 insightops-web/node_modules。第二套须使用独立检出、依赖、私有配置、日志、端口、数据库、上传目录与工程目录，不能只换端口。启动器先检查本项目 Vite preview 的活动锁，Vite 仍会执行自身并发检查。使用以下只读命令定位，不删除锁或绕过检查。

```powershell
Get-ChildItem insightops-web/node_modules/.vite/lock -Filter '*.json' | ForEach-Object {
    $info = Get-Content -LiteralPath $_.FullName -Raw | ConvertFrom-Json
    $info | Select-Object command,root,pid
    Get-Process -Id $info.pid -ErrorAction SilentlyContinue | Select-Object Id,ProcessName,StartTime
}
```

只使用原实例私有目录和对应检出的停止命令，避免停止他人的进程。并发启动仍有竞态，后启动的一套可能在 Vite 检查后清理自身进程并退出。

开启工程执行需要已配置的规划模型网关。缺模型时将 INSIGHTOPS_LOCAL_EXECUTION_ENABLED 和 DEEPSEEK_ENABLED 设为字符串 false，两个供应商的密钥均置空，SPRING_AI_MODEL_CHAT 设为 none，使用原身份密钥查阅已有报告。此模式关闭本地执行 API，包括工程历史补丁下载。需要复核工程补丁时，按下节配置模型后启用执行。读取历史不需要发起新模型任务。当前本机不启用 OpenAI。

## 当前本机模型配置与验收

私有 local.json 的 env 中将 OPENAI_API_KEY 设为空字符串，配置 DEEPSEEK_API_KEY，DEEPSEEK_BASE_URL 指向 https://api.deepseek.com，DEEPSEEK_ENABLED 和 RAG_ENABLED 设为字符串 true。DEEPSEEK_CHAT_MODEL 填 deepseek-v4-pro，SPRING_AI_MODEL_CHAT 填 openai 以使用 Spring AI 的兼容协议适配器。检查 /api/v1/research-models 只列出 DeepSeek。原 20410 部署不随验收配置改变。

续跑 POST /continue 使用 requestId、instruction 及可选 modelChoice。未传模型时沿用父轮，跨模型续跑须明确选择当前可用的模型，原补丁哈希、写入范围、源码提交和测试方案不变。已保存的父记录保持原值。研究聊天 SSE 与事件补读使用相同字段映射，实测需要核对 runId、sequence、delta 正文及 completed。记录详见本机 Phase1/10-DeepSeek补验.md。

## 数据库维护、备份和回退

先停写并确认队列空闲。同步保存 Git bundle --all HEAD、索引与工作区二进制差异、未跟踪源码、私有配置、镜像、JAR、上传、运行目录和登记 Git 仓库。数据库可用 pg_dump -Fc，物理卷仅在正常停机后只读归档。用 SHA-256 核对，将凭据、数据和日志限制为当前用户与 SYSTEM。离机副本另行加密。

使用同版 pgvector 新容器和空库，通过 docker cp 传入 dump 后执行 pg_restore --exit-on-error --no-owner --no-privileges -U insightops -d insightops 备份文件路径。不要在现有库执行 clean。核对每表行数、flyway_schema_history 的版本、checksum 与 success，再用配套上传和运行副本启动，复核历史报告与补丁哈希。新增迁移从 V63 顺序追加，禁止改旧校验值。恢复的原目录关联可能指向真实路径，在测试环境隔离这些映射。

回退时停新实例并另存切换后新增数据。核实上版镜像、JAR、配套配置和对应时点的库及原件，在新端口验收，确认差异处理方案后再授权切换。详见 Phase1/02 和 07。候选未切换时只需停止独立实例。

### 成功上传必须逐行可恢复（IQA-06）

备份文件清单只覆盖已经收集的文件。封存前从同一时点的独立恢复库反查每一条成功上传的存储键、字节数和 SHA-256，再对照另建的恢复目录。执行以下命令，容器名和目录换成自己的隔离副本，预期条数取自来源快照。

```powershell
python scripts/verify_uploads.py <恢复库容器> <恢复后的上传目录> --expect 10
```

仅用于本机 Docker 中的 insightops 数据库。缺失、大小不同、摘要不同或数量不符均须停止放行，先保留原包，另制增量并重新执行。当前历史快照含十份成功上传。原 Phase1 主机与卷各只有八份，需配套使用 IQA-06 的独立增量包，按本机协作目录阶段 1 第 01 轮交接复原。恢复时先建空目录，按清单校验增量，缺失文件独占新建，禁止覆盖。核验后分身份下载并检查报告和工程补丁。不要向正式库或在用上传目录写入。

## Git 与发布

develop 是日常基线。feature/*、fix/* 从 develop 切出，小步提交，说明范围、原因和测试。release/* 固定候选，标签记录提交与 tree，使用独立检出执行门禁和验收。全部放行后才能更新 main。本机 main 仍为 33bdde5。禁止强推和重写历史。组件版本保留 Maven 0.1.0-SNAPSHOT 与 Web 0.1.0，交付按 Git 标签、SHA、tree 和制品哈希定位。新会话先看本手册、进度第 15 节、Phase1/00、08、09。不要从 tmp 的历史副本继续开发。
