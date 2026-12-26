# 在电脑上执行云端的单项任务

云端保存任务和结果，桌面程序主动连接 HTTPS 工作台。电脑不监听端口，云端无法选择电脑上的路径、命令或 Docker 镜像。一个操作员在一台电脑上领取并复核任务。电脑关机时不会执行新任务。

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
- 试改读取进程环境中的 DEEPSEEK_API_KEY，缺少时读取本套 InsightOps 安装目录的 .env，仍缺少则在终端隐式输入。模型为 deepseek-v4-pro，调用发生在桌面端，使用本机配置的额度，不计入云端工作区自动限额。只发送任务字段和所选文件，最多 12 份、合计 64 KB。试改仅支持替换已有源码的唯一文本片段。不会将仓库整体上传。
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
