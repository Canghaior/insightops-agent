# InsightOps 桌面工程执行器

## Windows 桌面版

运行 `InsightOps-Setup.exe` 安装到当前用户目录，或直接运行便携版 `InsightOps.exe`。客户端自带 Python 和图形界面。执行工程需要另外安装 Git、Docker Desktop 和下文的工具链。安装时可选登录 Windows 后启动到托盘，默认关闭。程序没有代码签名。卸载前请从托盘退出，卸载保留用户目录内的运行记录和项目分支。

### 不登录工作台也可以试改

1. 选择「免登录 · Agent 编程」，填写需求、Git 仓库根目录和工具链。例如为购物车运费增加 60 元上限。
2. 可改文件填 `shop/cart.py;service/orders.py`，新建文件填 `shop/rates.py`，只读文件填 `tests/test_shop.py`。路径基于当前提交。只允许明确的文件名，新文件必须全部生成。不得改已有测试，不会自动推送。
3. 如需修复已经失败的业务用例，勾选「修复已有失败用例」，并指定只读测试。该模式和「生成隔离回归用例」二选一。本机任务还可以尝试修复明确定位到可改文件的语法、类型和符号错误。原版编译或测试收集失败时，候选必须实际执行测试且通过，记录会注明无法逐项对照。依赖缺失、版本冲突、无效报告或授权冲突会停止。诊断只反馈错误类别、授权源码位置、已选用例名和失败计数，不上传完整构建日志。
4. 确认提交与授权后开始。免登录试改仍会访问 DeepSeek Pro 并计费。EXE 优先使用 DEEPSEEK_API_KEY 环境变量，也可以选择自己信任的 InsightOps 安装目录里的 .env 或在弹窗临时输入密钥。不会将密钥打入安装包。仅运行本机测试时无需密钥。
5. 复核补丁和用例后，可点「创建本机分支」。程序写入 `insightops/<任务版本>`，不会切换当前工作目录。历史记录默认位于 `~/.insightops/local-runs`。记录包含私有源代码片段、模型结果及构建日志，仅在可信设备上保存。

### 托盘、暂停和恢复

点「收至托盘」后，执行中的任务和已开启的监控会继续。双击托盘图标恢复窗口。站点监控只在明确选择后启动，输入 HTTPS 根地址或本机回环地址。每分钟检查一次，连续两次失败后发出本机提醒，恢复时再提醒一次。托盘不会自动领取未经确认的云端任务。关机时任务不运行。

「暂停任务」会在下一个安全步骤暂停，不会中途终止已经发出的模型请求或正在运行的容器。打开「任务历史与续跑」查看本机 Agent 记录，连接工作台后显示该账号工作区的工程记录。选中未完成任务并核对授权后继续。提交、镜像或任务内容不符时停止。复用已落盘的模型回复和完整测试证据，未完成的构建重新执行。若请求已发出而回复尚未落盘，手动确认重发可能重复计费。云端会话过期需要重新登录，设备失联后最长等待 90 秒再重新领取。

### 前端项目

使用 `docker pull node:24-bookworm-slim` 准备运行环境。选择 `frontend`，点击「准备前端依赖」。以 Git 根为项目根，有依赖时只提交一种锁文件。支持 npm 锁 v2/v3、pnpm 10 的 v9 锁、Yarn Classic v1 和 Yarn 4 的 v8 锁。准备时联网，执行测试时断网。锁文件或依赖声明变更后请重新准备。无依赖的项目可直接使用 Node 内置测试。

npm 扁平安装、pnpm 和 Yarn 4 支持 `apps/*`、`packages/*`，合计最多 32 个子包。pnpm-workspace.yaml 只写 packages 列表，每行一个通配目录。pnpm 与 Yarn 4 支持已声明的同仓包通过 `workspace:*`、`workspace:^`、`workspace:~` 互相引用。Yarn 4 使用 node-modules 模式。禁用安装脚本，不读取个人源配置。需要私有源、任意本地链接、补丁协议、PnP 或自定义插件的项目暂不支持。

安装了 Vitest 时使用 Vitest，否则用 node --test。存在根目录 index.html 和 Vite 时，在用例成功后再执行 Vite 构建。支持 Vue 单文件组件、React JSX/TSX 和 JS/TS 源码。

### 检测与修复

打开「环境检测与修复」查看 Git、Docker 引擎、三套基础镜像、Maven 缓存和磁盘。「一键准备缺失镜像」可构建 Python/C++ 工具链，下载 Maven 和 Node。Git、Docker Desktop 需通过安装入口自行安装。Maven 依赖由项目维护者准备。浏览器镜像与项目依赖单独准备。

### 本机 Java 工程

Gradle 项目先运行 `python -m scripts.remote_executor doctor --repair gradle`。在本机选择 gradle，以 Gradle 8.11.1、JDK 21 断网执行根目录 test，收集各模块标准 build/test-results/test/TEST-*.xml。不使用工程 Wrapper 获取新版本。可将「构建缓存」指定为只含所需 modules-2 的独立缓存父目录，或使用工程内的本地 jar。请勿选择含认证信息的目录。

旧 Java 工程可先运行 `python -m scripts.remote_executor doctor --repair maven8`，在本机选择 `maven8` 和独立的离线依赖缓存，使用 JDK 8、Maven 3.9.11 和项目自己的测试。自动生成回归时使用 JUnit 4。默认 `maven` 仍使用 JDK 21。两个版本都不会自动更改 POM 或下载工程依赖。

### 浏览器验收

选择 Git 根目录含 index.html 的静态项目或 Vite 单项目，选 `browser` 后点击「准备前端依赖」。首次会下载 Playwright 和 Chromium。提交以下示例为根目录的 `insightops.browser.json`，将选择器和期望值换成自己的测试条件。

```json
{
  "path": "/",
  "steps": [
    {"action": "fill", "selector": "#units", "value": "21"},
    {"action": "click", "selector": "#calc"},
    {"action": "text", "selector": "#total", "value": "60"}
  ]
}
```

支持 1 至 24 步，另有 check、select、press、visible。必须有 text 或 visible 断言。未提供步骤时只检查首页可见内容与页面异常。页面在断网容器中由本地文件提供，无法访问线上接口、登录态或用户浏览器。分别检查 1280×800 和 390×844 两个视口，在测试目录保存 desktop.png、mobile.png 和报告包。试改时授权相应源码，勾选「修复已有失败用例」，保持页面步骤只读。截图和日志可能包含页面数据，请妥善保存。

### 前后端联合验收

在同一个浏览器计划中增加 `"backend": "node"` 和 `"requests": [{"method":"POST","path":"/api/orders","status":201}]`。提交根目录 server.cjs，使用 process.env.HOST 和 process.env.PORT 监听容器回环地址，GET /health 需返回 2xx。每个视口独立启动服务端，前端通过同源 /api/ 请求该服务。测试会按顺序核对接口方法、路径及状态码，还需用 text 或 visible 验证页面结果。支持 value、enabled、hidden 与 uncheck 处理动态表单。计划不得指定外部站点或启动命令。正式账号、外部网络和宿主机服务均不参与。

### Spring Boot、Vue 和数据库联合验收

参考[事务回滚示例](../../scripts/tests/fixtures/spring-vue)。把示例作为独立 Git 项目提交，选择 `browser` 和「准备前端依赖」。计划使用 `"backend": "spring"` 和上述请求断言。前端放在根目录，后端使用 `backend/pom.xml`，打包生成一个可执行 Spring Boot JAR。需要运行时 H2 驱动和 `GET /health`。仅对已审查的示例在副本中执行 `mvn -f backend/pom.xml -Dmaven.repo.local=D:/Temp/orders-cache -DskipTests package`，把专用缓存路径填入「构建缓存」。不要把个人仓库、凭据或真实数据放入缓存。

执行时在断网容器使用 JDK 21 离线构建，跳过 Maven 单元测试，单元测试可另选 Maven 运行。每个视口启动独立 JVM，使用 insightops 配置和不同的 H2 内存库，初始化 schema.sql。示例先读到 0 条，成功写入后读到 1 条，超限写入触发 HTTP 409 后再次读到 1 条。检查的是本机交易逻辑，其他数据库的 SQL 兼容性需要单独验证。

### 大工程和批量任务

在本机测试或本机 Agent 选择仓库，点击「工程分析」查看已提交目录和工程清单。输入关键词可列出源码路径和行号，仅读取本机 Git 对象。跳过常见生成目录，检索至多 5 万份源码、累计 256 MiB、单文件 512 KiB。结果各显示前 100 项。

「构建范围」留空构建完整仓库。可填 `shop;service;tests;pyproject.toml` 限定本机快照，路径相对仓库根，需包含测试、依赖模块和必要配置。仍在仓库根执行，每次最多 32 条路径、6,000 文件和 96 MiB。授权给模型的文件仍需单列，最多 12 份共 64 KB。局部通过只说明所选范围通过。

点「依赖与测试」可根据可改文件或检索词查看 Python、Java、JS/TS、Vue 与 C/C++ 源文件的静态引用，双向追踪调用方和关联测试。也可运行 `python -m scripts.remote_executor impact --repo . --target shop/cart.py --depth 4`。结果按文件推断，动态加载、别名、同名包或依赖注入可能遗漏或误报。填入表单后请核对只读文件和构建范围，尤其是配置、测试资源与根清单。

如果同一需求的各步依赖此前的修改，勾选「连续规划」，或使用 `local --plan`。逐一指定可写路径及必要只读实现和测试，使用已提交的测试，不生成新用例。最多 12 条可写路径，所有授权共 64 份、512 KB。规划请求包含授权路径和需求，各步按关联性选择已授权源码，每次仍限制 12 份、64 KB。每轮最多一次规划及四次修改请求，最多三轮。模型回复落盘后可续跑。每步在隔离副本运行测试，下一步能读取累计结果，最终候选未通过时根据诊断重新规划，依赖和证据异常时停止。请查看运行目录内 timeline.json、各轮 plan.json 和各步 scope.json。只有累计候选通过后才可创建分支。

处理彼此独立的需求时，在「免登录 · Agent 编程」点「批量任务 / 续跑」，选择 UTF-8 JSON 任务单，核对所有任务授权后执行。以下示例请替换绝对路径和 `git rev-parse HEAD` 得到的完整提交。

```json
{
  "name": "shop-1",
  "continueOnFailure": false,
  "tasks": [
    {"repo": "D:/Projects/shop", "revision": "替换为40位提交", "question": "运行原始测试", "tool": "pytest"},
    {"repo": "D:/Projects/shop", "revision": "替换为40位提交", "question": "运费上限60元",
     "tool": "pytest", "scope": ["shop", "service", "tests"], "edit": ["shop/cart.py"],
     "context": ["tests/test_shop.py"], "attempts": 2, "repair_failed": true}
  ]
}
```

每单 1 至 20 项，按原提交独立执行，不会自动串接补丁。默认遇到失败就停止，设置 continueOnFailure 为 true 可继续后续项。任务可以指定 create 新文件、regression 独立回归或 cache 专用 Maven 缓存绝对路径。重新选择同一任务单可恢复中断并跳过已有结果，运行记录在任务历史。若需从头重跑，请更改 name，重新确认模型费用。发布补丁前仍需逐项复核。

### 审阅与交付

打开有通过记录的候选补丁，复核后创建本机分支，再点「生成交付包」填写目标分支。工具会检查父提交、差异范围、补丁回放得到的目录树、候选快照和测试记录，再生成 review.md、review.json、candidate.patch、ci.json 和 draft-pr.json。若存在冲突标记、空白错误、额外修改或记录不一致，会停止交付。局部构建会标注范围。人工仍需判断业务行为、升级兼容性和回退方案。

命令行使用 `python -m scripts.remote_executor review <任务目录> --repo <仓库> --base-branch <目标分支>`。加 `--repository owner/name` 可联网查询该提交的 GitHub Actions。只有额外指定 `--open-draft` 并键入 DRAFT 才尝试创建或复用草稿 PR，需已有匹配的远端分支和授权的 GITHUB_TOKEN。程序不会推送分支或合并。无 CI 记录时请单独确认。

需要强制核验时，可重复添加 `--require-ci "工作流名称"`。同一候选提交上的指定工作流必须有记录且所有运行均已成功。缺失、截断、尚未结束、跳过或失败都会阻止本次交付。浏览器任务还会核对两张截图的摘要。

### 客户端更新与稳定性复测

「更新」中填写受信任的本地目录或 HTTPS 目录地址。默认关闭，清空即可停用。启用后立即、每次启动及每 6 小时检查签名清单，自动下载较新版本，核对版本、大小和 SHA256。安装前再次验签和核对文件，在未登录且没有运行任务时确认打开安装向导。便携版也会打开安装向导。更新清单签名与 Windows 系统代码签名相互独立。

发布维护者使用已初始化签名钥匙的 Windows 账号，安装 pywin32，在更新版本并构建后运行 `python scripts/sign_desktop.py --release <输出目录>`。将 desktop-update.json 与 InsightOps-Setup.exe 放到同一更新目录。签名钥匙由当前用户的 DPAPI 保护，位于 `%LOCALAPPDATA%\InsightOps\Signing`，不要放入仓库或分发。更换密钥需要重新分发带新公钥的受信客户端。

正式发行时向 package.ps1 传入 `-RequireTrustedSignature -SigningThumbprint <证书指纹> -TimestampServer <时间戳服务URL>`。使用当前用户的个人证书库，机器证书请加 `-CertificateStore LocalMachine`。构建前检查代码签名用途、私钥、有效期与证书链。客户端及安装包在暂存目录使用 SHA256 签名，逐一从磁盘核验签名者和时间戳，均通过才复制到输出目录。每个版本使用空的输出目录，签名后再生成应用更新清单。省略签名参数仅用于内部构建。

开发者可在已装依赖、psutil 和 pytest 工具链的机器运行 `python scripts/tests/soak_executor.py --out <全新目录> --seconds 259200`。该测试会创建合成仓库、临时本机回环服务和本机任务，模拟进程退出和间歇故障。结果见 stats.json 及 24h.json、72h.json。连续测试需检查进程退出码、错误日志和最大采样间隔。

### 命令行示例

```powershell
python -X utf8 -m scripts.remote_executor doctor
python -X utf8 -m scripts.remote_executor analyze --repo D:\Projects\shop --query fee
python -X utf8 -m scripts.remote_executor batch D:\Projects\plan.json
python -X utf8 -m scripts.remote_executor prepare-frontend --browser --repo D:\Projects\shop-ui
python -X utf8 -m scripts.remote_executor prepare-frontend --repo D:\Projects\shop-ui
python -X utf8 -m scripts.remote_executor local --repo D:\Projects\shop --tool pytest --question "运费最高 60 元，抽取费率函数" --edit shop/cart.py --create shop/rates.py --context tests/test_shop.py --attempts 2 --regression
python -X utf8 -m scripts.remote_executor resume <运行目录>
```

Windows 构建使用 Python 3.12、PyInstaller 6、NSIS 3 和 requirements.txt。运行 `scripts/remote_executor/package.ps1 -Output <输出目录> -Python <python.exe> -MakeNsis <makensis.exe>`。生成便携版、安装包和 SHA256SUMS。

云端保存任务和结果，桌面程序主动连接 HTTPS 工作台。电脑不监听端口，云端无法选择电脑上的路径、命令或 Docker 镜像。图形客户端通过设备租约避免重复领取。电脑关机时不会执行新任务。

## 无需工作台账号

双击 [图形客户端](../../scripts/Start-Desktop-Executor.cmd)，选择「免登录 · 本机测试」。选择可信 Git 仓库根目录与工具链，确认提交后在断网容器中运行已经提交的测试。该模式不访问工作台、不调用模型、不上传代码、不生成补丁。测试结果保存在用户目录下的 `.insightops/local-checks`。Docker 和工具链准备方法见下文。

双击 [站点监控](../../scripts/Monitor-InsightOps.cmd) 可每分钟检查一次公开登录页面、模型配置状态和匿名身份接口。连续两次异常及恢复时在本机窗口提示，关闭窗口停止。执行 `python -X utf8 -m scripts.remote_executor.monitor` 可做一次性检查，异常时返回非零退出码。此检查不验证模型实调、账号登录或服务器资源，不会向外部发送告警。

## 图形客户端

Windows 双击 [启动图形客户端](../../scripts/Start-Desktop-Executor.cmd)，或运行 `python -X utf8 -m scripts.remote_executor.desktop`。需要下方的本机环境、Tk 和包含 V65 迁移的工作台。登录时登记本次连接，自定义设备名，不必填写真实主机名。选择报告、就绪任务、Git 根目录和工具链。核对提交与授权文件后执行。在本机预览补丁和测试结果，点击「回传已预览的结果」后再确认。关闭窗口时注销。已保留的记录可从「打开本机记录」重新预览、回传或创建分支。

在网页单项任务详情中展开「桌面执行器 · 设备与进度」，可查看当前账号和工作区的设备、状态并断开连接。只同步设备名、任务版本和阶段。设备每 20 秒续约，超过 90 秒任务释放。断开连接会阻止后续续约，已经启动的容器或模型请求可能继续运行。桌面用户须重新登录才能再次连接。同账号最多 20 个登记设备，失联记录可手动断开，超过七天在下次登记时清理。任务占用仅在图形客户端之间生效。命令行或其他手工执行者需自行避免重复执行。

## 命令行向导

1. 在云端以工作区所有者或系统管理员登录，打开可记录验证的业务系统报告。在「单项任务」中选择「建立单项任务」，写明允许修改的文件和验收条件。将状态设为「可交给执行者」并保存。需要 Maven 时，报告必须已绑定冻结的工程基线。
2. 打开 Docker Desktop 并等待 Linux 引擎就绪。在 Windows 双击 [启动桌面执行器](../../scripts/Start-Remote-Executor.cmd)。输入工作台用户名和密码，若账号没有 MFA 直接在验证码处回车。密码在终端内输入且不回显。无需输入 SSH 私钥或 VPS 密码。
3. 选择报告和任务。输入可信 Git 仓库的根目录，选择工具链。执行器读取当前 HEAD 对应的已提交文件，忽略没有提交的本地修改。请先确认版本与任务相符。
4. 只跑测试时，在试改文件处直接回车。需要模型试改时，逐个填写允许修改的实现文件，例如 `src/billing.py;src/prices.py`。可以把 `tests/test_billing.py` 填入只读上下文。请在输入 RUN 前确认任务范围和文件内容允许发送给模型。
5. 输入 `RUN` 后执行基线。通过后才会按所选范围尝试修改并执行候选。查看结果和补丁，输入 `SEND` 后回传到原任务。其他输入会将记录保留在本机。回到网页刷新任务和验证记录即可查看。已上传的成功补丁在关联验证的交接包中。
6. 需要采用补丁时，先在本机创建独立分支，对照业务要求复核。程序不会直接改动当前分支、工作目录或推送到远端。

## 有限重试与独立回归测试

图形客户端中选择「最多试改次数」和「生成隔离回归用例」，或在命令行 `run` 后附加 `--attempts 2 --regression`。默认只试改一次，不生成新用例。每次授权最多三次 DeepSeek Pro 调用。原始基线失败、任务已变更、模型不匹配、补丁越界或构建环境异常时停止。候选测试失败或无法复现问题时，下一次从原始提交重新试改，仅反馈失败分类、测试计数和上一次建议，不上传运行日志。

启用回归验证后，生成的独立用例须在原始版本出现新失败，原有用例不能失败，再用同一份用例验证候选代码。复现成功后重试不会替换该用例。支持 pytest、单模块 JUnit 5 和可独立编译的单个 C++ 实现文件。C++ 在隔离副本中附加固定的 CMake 测试目标。临时测试源码、尝试记录及测试报告保存在本机，交付补丁只含授权实现。模型生成的断言仍需人工检查。

## 准备环境

需要 Python 3.11 或更新版本、requests、Git 和本机 Linux Docker 引擎。命令行请从项目根目录运行。Windows 使用 Docker Desktop 的 Linux 引擎，Linux 使用本机 Docker socket。未安装依赖时运行以下命令。

```powershell
python -m pip install -r scripts/remote_executor/requirements.txt
docker build -t insightops-local-toolchains:20261129 infra/local-execution
docker pull maven:3.9.11-eclipse-temurin-21
```

- pytest、CMake 和 CTest 共用本机预装镜像。需要额外依赖时，在本机制作包含这些依赖的工具链镜像。Java 使用 Maven 离线模式，缓存必须为独立依赖目录，不能包含 settings.xml、认证信息或个人配置。Maven 校验报告中的基线版本、POM 和随基线冻结的源码。
- 试改读取进程环境中的 DEEPSEEK_API_KEY，缺少时读取本套 InsightOps 安装目录的 .env，仍缺少则在终端隐式输入。模型为 deepseek-v4-pro，调用发生在桌面端，使用本机配置的额度，不计入云端工作区自动限额。只发送任务字段和所选文件，最多 12 份、合计 64 KB。试改使用唯一文本片段替换已有源码，新建文件按完整内容生成。不会将仓库整体上传。
- 仅选择可信仓库。容器使用断网、非 root、只读源码、临时构建区和固定命令，最长 300 秒，2 核、2 GB。每轮冻结镜像 ID。请勿把包含凭据、私有配置或未经授权材料的工程交给执行器。测试报告由项目代码生成，执行器不会替维护者判断业务通过。
- 本地记录在用户主目录下的 `.insightops/remote-runs/<任务版本 UUID>`。目录含任务、测试日志、JUnit 归档、模型用量、补丁、待回传记录和回执。不要公开分享整个目录。云端只接收结果字段和通过检查后授权发送的补丁，失败的试改留在本地。

## 监听、重发和新建分支

命令行中的报告和任务版本 ID 来自前两条命令。默认站点为 https://insightops.canghaior.com。每次登录会建立独立会话，程序正常退出时注销。命令行不会保存密码。

```powershell
python -X utf8 -m scripts.remote_executor reports
python -X utf8 -m scripts.remote_executor tasks <报告ID>
python -X utf8 -m scripts.remote_executor run <报告ID> --version <任务版本ID> --repo D:\Projects\demo --tool pytest --edit src/billing.py --context tests/test_billing.py
python -X utf8 -m scripts.remote_executor run <报告ID> --watch --repo D:\Projects\demo --tool pytest
python -X utf8 -m scripts.remote_executor submit <运行目录>
python -X utf8 -m scripts.remote_executor branch <运行目录> --repo D:\Projects\demo
```

监听每 30 秒检查一次指定报告，只列出最新、就绪且没有结果的任务版本，各任务均需本机确认。Ctrl+C 结束。其他工具链为 `--tool cmake` 和 `--tool maven --maven-cache <离线依赖目录>`。每次运行先核对任务和本机提交。回传失败用原目录 submit，保留同一请求 ID，防止网络重试生成重复结果。旧版本被更正后会拒绝回传。没有分布式抢占锁，请避免多台电脑同时执行同一任务，以防重复模型费用。

`branch` 只对本地通过检查的候选补丁使用。确认预览后输入 `BRANCH`，生成 `insightops/<任务版本ID>`，拒绝覆盖已有分支。用 `git diff HEAD...<新分支>` 查看差异。不采用时保留原分支即可。基线提交改变、补丁内容变化或原测试缺失时，重新核对任务和代码，必要时在云端建立新的任务版本。
