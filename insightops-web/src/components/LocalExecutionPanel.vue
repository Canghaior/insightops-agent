<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import type { RouteLocationRaw } from 'vue-router'
import { displayTime, evidenceError } from '@/api/buildEvidence'
import type { TaskFields } from '@/api/reportTasks'
import LocalVerificationPanel from './LocalVerificationPanel.vue'
import LocalGitApplication from './LocalGitApplication.vue'
import LocalWorktreeApplication from './LocalWorktreeApplication.vue'
import { cancelLocalExecution, continueLocalExecution, fetchLocalEvidence, fetchLocalExecution, fetchLocalPatch, localExecutionOverview,
  startLocalExecution, type LocalExecutionDetail, type LocalOverview, type LocalRun, type LocalRunEvent,
  type LocalRunStatus, type LocalToolchain, type RegressionComparison } from '@/api/localExecution'

const props = defineProps<{ reportId: string; taskVersionId: string; frozenTask: TaskFields
  initialRunId?: string; reportLocation?: RouteLocationRaw; scopePaths?: string[] }>()
const emit = defineEmits<{ started: [id: string]; completed: [] }>()
const statusLabels: Record<LocalRunStatus, string> = {
  QUEUED: '已受理', ANALYZING: '分析工程', BASELINE: '验证原始版本', EDITING: '试改与核对', TESTING: '测试候选版本',
  SUCCEEDED: '候选测试通过', FAILED: '候选未通过', BLOCKED: '执行受阻', CANCELLED: '已取消', INTERRUPTED: '执行中断',
}
const tools: Record<string, string> = {
  list_files: '列出项目文件', search_code: '搜索代码', read_file: '读取文件', read_files: '读取多份文件', write_file: '实际写入文件',
  write_files: '成组写入文件', run_maven_tests: '运行 Maven', run_project_tests: '构建并测试候选',
}
const toolchainLabels: Record<LocalToolchain, string> = {
  MAVEN: 'Java · Maven', PYTEST: 'Python · pytest', CMAKE: 'C / C++ · CMake / CTest',
}
const overview = ref<LocalOverview>()
const current = ref<LocalExecutionDetail>()
const selectedRun = ref('')
const selectedWorkspace = ref('')
const selectedModel = ref('')
const frozen = props.frozenTask
const instruction = ref([frozen.question, frozen.inScope, frozen.deliverable, frozen.completion].filter(Boolean).join('\n').slice(0, 6000))
const listedPaths = frozen.inScope.match(/(?:src\/(?:main|test)\/[\w.$/-]*|\bpom\.xml\b|\bREADME\.md\b)/g) ?? []
const scopedPaths = listedPaths.filter(path => !path.includes('..')).map(path =>
  path.endsWith('/') || path.split('/').at(-1)?.includes('.') ? path : path + '/')
const scopes = ref((props.scopePaths ?? [...new Set(scopedPaths)]).join('\n'))
const selectedClasses = ref(false)
const selectedToolchain = ref<LocalToolchain>('MAVEN')
const classNames = ref('')
const tests = computed(() => [...new Set(classNames.value.trim().split(/[\s,，]+/).filter(Boolean))])
const validTests = computed(() => selectedToolchain.value !== 'MAVEN' || !selectedClasses.value || (tests.value.length > 0 && tests.value.length <= 12
  && tests.value.every(name => name.length <= 160 && /^[A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)*$/.test(name))))
const patch = ref<{ title: string; content: string }>()
const editingContinuation = ref(false)
const continuationModel = ref('')
const continuationInstruction = ref('')
const error = ref('')
const busy = ref(false)
const downloadBusy = ref(false)
const workspace = computed(() => overview.value?.workspaces.find(item => item.id === selectedWorkspace.value))
const toolchainOptions = computed<LocalToolchain[]>(() => workspace.value ? workspace.value.toolchains ?? ['MAVEN'] : [])
watch(toolchainOptions, options => {
  if (options.length && !options.includes(selectedToolchain.value)) selectedToolchain.value = options[0]!
})
const activeRun = computed(() => overview.value?.runs.find(run => !run.finishedAt))
const canStart = computed(() => overview.value?.taskReady && workspace.value && toolchainOptions.value.includes(selectedToolchain.value) && selectedModel.value &&
  instruction.value.trim() && scopes.value.trim() && validTests.value && !activeRun.value)
const canContinue = computed(() => overview.value?.taskReady && current.value?.run.canContinue && !activeRun.value)
const builds = computed(() => current.value?.events.filter(event => event.type === 'BUILD') ?? [])
const testedCandidate = computed(() => {
  const run = current.value?.run
  if (current.value?.verification && current.value.verification.status !== 'PASSED') return undefined
  if (run?.status !== 'SUCCEEDED' || !run.verificationId || !run.patchSha256) return undefined
  return [...builds.value].reverse().find(event => event.details.passed === true && event.details.sourcePatchSha256 === run.patchSha256
    && typeof event.details.build === 'string' && event.details.build.startsWith('candidate-'))
})
const plan = computed(() => current.value?.events.find(event => event.type === 'PLAN'))
const regression = computed(() => current.value?.events.find(event => event.type === 'REGRESSION')?.details.comparison as RegressionComparison | undefined)
const writes = computed(() => current.value?.events.filter(event => event.type === 'TOOL_RESULT' && ['write_file', 'write_files'].includes(event.message)) ?? [])
const roundFiles = computed(() => current.value?.events.find(event => event.type === 'ROUND_CHANGES')?.details.paths as string[] | undefined)
const stopped = computed(() => current.value?.events.find(event => event.type === 'LIMIT')?.message)
const note = computed(() => {
  const message = current.value?.run.note ?? ''
  return stopped.value ? message.replace(stopped.value, '').trim() : message
})
const round = (run: LocalRun) => run.input.continuation?.round ?? 1
const runStatus = (run: LocalRun) => run.note?.startsWith('本轮没有产生新改动') ? '本轮无新改动' : statusLabels[run.status]
let timer: ReturnType<typeof globalThis.setTimeout> | undefined
let disposed = false
let selection = 0
let lastAttempt: { key: string; id: string } | undefined
const announced = new Set<string>()

onMounted(load)
onUnmounted(() => { disposed = true; globalThis.clearTimeout(timer) })

async function load() {
  try {
    const information = await localExecutionOverview(props.reportId, props.taskVersionId)
    if (disposed) return
    overview.value = information
    selectedWorkspace.value = props.reportLocation && information.workspaces.length > 1 ? '' : information.workspaces[0]?.id ?? ''
    selectedModel.value = information.models.find(model => model.id === 'deepseek-flash-thinking')?.id
      ?? information.models.find(model => model.id === 'deepseek-flash')?.id
      ?? information.models[0]?.id ?? ''
    const initial = props.initialRunId ?? information.runs[0]?.id
    if (initial) await inspect(initial)
  } catch (cause) {
    if (!disposed) error.value = evidenceError(cause, '无法读取本地工程运行。')
  }
}

function remember(run: LocalRun) {
  if (!overview.value) return
  overview.value.runs = [run, ...overview.value.runs.filter(item => item.id !== run.id)]
    .sort((a, b) => b.createdAt.localeCompare(a.createdAt))
}

async function inspect(id: string) {
  const token = ++selection
  globalThis.clearTimeout(timer)
  selectedRun.value = id
  current.value = undefined
  patch.value = undefined
  editingContinuation.value = false
  continuationInstruction.value = ''
  error.value = ''
  if (id) await poll(id, token)
}

async function poll(id: string, token: number) {
  try {
    const detail = await fetchLocalExecution(props.reportId, props.taskVersionId, id)
    if (disposed || token !== selection) return
    current.value = detail
    remember(detail.run)
    if (detail.run.finishedAt) {
      if (detail.run.verificationId && !announced.has(id)) {
        announced.add(id)
        emit('completed')
      }
      return
    }
  } catch (cause) {
    if (disposed || token !== selection) return
    error.value = evidenceError(cause, '暂时无法刷新本次执行。')
  }
  timer = globalThis.setTimeout(() => void poll(id, token), 1600)
}

async function start() {
  if (!canStart.value || !workspace.value || busy.value) return
  const buildPlan = selectedToolchain.value !== 'MAVEN'
    ? { mode: 'ALL_TESTS' as const, testClasses: [], toolchain: selectedToolchain.value }
    : selectedClasses.value ? { mode: 'SELECTED_CLASSES' as const, testClasses: tests.value } : undefined
  const data = { workspace: workspace.value.id, sourceRevision: workspace.value.revision, modelChoice: selectedModel.value,
    instruction: instruction.value.trim(), writeScopes: scopes.value.split(/\r?\n/).map(item => item.trim()).filter(Boolean),
    ...(buildPlan ? { buildPlan } : {}) }
  await submitRun(JSON.stringify(data), requestId => startLocalExecution(props.reportId, props.taskVersionId, { ...data, requestId }),
    '本地试改未能启动。')
}

function toggleContinuation() {
  editingContinuation.value = !editingContinuation.value
  continuationModel.value = selectedModel.value || current.value?.run.input.modelChoice || ''
}

async function resume() {
  const id = current.value?.run.id
  if (!id || !canContinue.value || busy.value) return
  const instruction = continuationInstruction.value.trim()
  const choice = continuationModel.value === current.value?.run.input.modelChoice ? undefined : continuationModel.value
  await submitRun(JSON.stringify([id, instruction, choice]), requestId =>
    continueLocalExecution(props.reportId, props.taskVersionId, id, requestId, instruction, choice), '续跑未能启动。')
}

async function submitRun(key: string, submit: (requestId: string) => Promise<LocalRun>, fallback: string) {
  if (lastAttempt?.key !== key) lastAttempt = { key, id: globalThis.crypto.randomUUID() }
  error.value = ''
  busy.value = true
  try {
    const run = await submit(lastAttempt.id)
    if (disposed) return
    lastAttempt = undefined
    remember(run)
    emit('started', run.id)
    await inspect(run.id)
  } catch (cause) {
    if (!disposed) error.value = evidenceError(cause, fallback)
  } finally { busy.value = false }
}

async function cancel() {
  const id = current.value?.run.id
  if (!id || busy.value) return
  busy.value = true
  try {
    const run = await cancelLocalExecution(props.reportId, props.taskVersionId, id)
    if (current.value?.run.id === id) current.value.run = run
    remember(run)
  } catch (cause) {
    error.value = evidenceError(cause, '暂时无法发送取消请求。')
  } finally { busy.value = false }
}

async function showPatch(roundOnly: boolean) {
  const id = current.value?.run.id
  if (!id) return
  try {
    const content = await fetchLocalPatch(props.reportId, props.taskVersionId, id, roundOnly)
    if (current.value?.run.id === id) patch.value = { title: roundOnly ? '本轮补丁' : '累计补丁', content }
  } catch (cause) { error.value = evidenceError(cause, '暂时无法查看补丁。') }
}

async function download() {
  const id = current.value?.run.id
  if (!id || downloadBusy.value) return
  downloadBusy.value = true
  error.value = ''
  try {
    const file = await fetchLocalEvidence(props.reportId, props.taskVersionId, id)
    const url = globalThis.URL.createObjectURL(file)
    const link = globalThis.document.createElement('a')
    link.href = url
    link.download = `InsightOps-本地运行-${id}.zip`
    link.click()
    globalThis.setTimeout(() => globalThis.URL.revokeObjectURL(url), 30_000)
  } catch (cause) {
    if (!disposed && current.value?.run.id === id) error.value = evidenceError(cause, '暂时无法下载执行原件。')
  } finally { downloadBusy.value = false }
}

function buildSummary(event: LocalRunEvent) {
  const { exitCode, counts, issue } = event.details
  const c = counts as { passed: number; failures: number; errors: number; skipped: number } | null
  return `退出码 ${exitCode ?? '未取得'}${c ? `，${c.passed} 通过 / ${c.failures} 失败 / ${c.errors} 错误 / ${c.skipped} 跳过` : '，无可解析测试计数'}${issue ? `。${issue}` : ''}`
}

function written(event: LocalRunEvent) {
  type Receipt = { path: string; created: boolean }
  const output = event.details.output as { ok?: boolean; result?: Receipt | Receipt[]; error?: string }
  if (!output?.ok || !output.result) return `写入未完成 · ${output?.error ?? ''}`
  const receipts = Array.isArray(output.result) ? output.result : [output.result]
  return receipts.map(item => `${item.created ? '新增' : '修改'} ${item.path}`).join('、')
}
</script>

<template>
  <p v-if="!overview && error" class="stream-error" role="alert">{{ error }}</p>
  <p v-else-if="reportLocation && !overview" class="subtle" role="status">正在读取本地工程环境…</p>
  <p v-else-if="reportLocation && !overview?.enabled" class="subtle">当前实例未开启本地工程执行。</p>
  <section v-if="overview?.enabled" aria-label="本地工程执行" class="local-execution">
    <header><h5>本地工程执行</h5></header>
    <p v-if="!overview.taskReady">任务就绪后，可选择登记仓库与工具链开始试改。</p>
    <p v-else-if="!overview.workspaces.length">没有适用于此任务的本地仓库。请核对仓库登记、根目录构建配置和验证环境。</p>
    <p v-else-if="!overview.models.length">当前没有已启用的执行模型。</p>
    <details v-else :open="!selectedRun" class="start-form">
      <summary>发起本地试改</summary>
      <form @submit.prevent="start">
        <div class="fields">
          <label>本地仓库 <select v-model="selectedWorkspace" required><option v-if="reportLocation" disabled value="">选择登记仓库</option><option v-for="item in overview.workspaces" :key="item.id" :value="item.id">{{ item.id }}</option></select></label>
          <label>执行模型 <select v-model="selectedModel"><option v-for="item in overview.models" :key="item.id" :value="item.id">{{ item.label }} · {{ item.provider }}</option></select></label>
          <label v-if="toolchainOptions.length">工具链
            <select v-model="selectedToolchain">
              <option v-for="toolchain in toolchainOptions" :key="toolchain" :value="toolchain">{{ toolchainLabels[toolchain] }}</option>
            </select>
          </label>
        </div>
        <p v-if="workspace" class="revision">Git 起点 <code>{{ workspace.revision }}</code></p>
        <label>本地改动指令 <textarea v-model="instruction" :maxlength="6000" rows="4" required placeholder="说明要改变的行为、要保留的行为和需要验证的结果。" /></label>
        <label>允许写入的路径 <textarea v-model="scopes" :readonly="!!scopePaths" rows="3" required aria-describedby="local-execution-path-help" placeholder="每行一个仓库相对路径" /></label>
        <p id="local-execution-path-help" class="hint">{{ scopedPaths.length ? '已从冻结任务范围提取路径，请核对。' : '冻结任务范围未列出具体路径，请填写本次授权的文件或目录。' }}每行一个，目录以 / 结尾。系统将在首次模型调用前执行原版本测试。</p>
        <template v-if="selectedToolchain === 'MAVEN' && workspace">
          <label>构建方案 <select v-model="selectedClasses"><option :value="false">Maven test · 默认测试范围</option><option :value="true">Maven test · 指定测试类</option></select></label>
          <label v-if="selectedClasses">测试类名 <textarea v-model="classNames" rows="2" placeholder="AmountRuleTest, AmountRuleRegressionTest" required /></label>
          <p v-if="selectedClasses" class="hint">输入 1 至 12 个类名，可用逗号或换行分隔。请包含已有测试与计划新增的回归类。</p>
        </template>
        <p v-else-if="workspace" class="hint">使用登记提交与本机验证镜像，执行项目配置的全部测试。</p>
        <button type="submit" class="send-button" :disabled="busy || !canStart">开始本地试改</button>
      </form>
    </details>

    <p v-if="error" class="stream-error" role="alert">{{ error }}</p>
    <label v-if="overview.runs.length">试改轮次
      <select :value="selectedRun" @change="inspect(($event.target as HTMLSelectElement).value)">
        <option v-for="item in overview.runs" :key="item.id" :value="item.id">第 {{ round(item) }} 轮 · {{ runStatus(item) }} · {{ item.input.workspace }} · {{ displayTime(item.createdAt) }}</option>
      </select>
    </label>
    <article v-if="current" class="execution-detail">
      <div role="status" aria-live="polite">
        <strong>第 {{ round(current.run) }} 轮 · {{ runStatus(current.run) }}</strong>
        <span v-if="current.run.cancelRequested && !current.run.finishedAt"> · 已请求取消</span>
        <p v-if="stopped" class="round-limit">{{ stopped }}</p>
        <p v-if="note">{{ note }}</p>
      </div>
      <LocalVerificationPanel v-if="current.verification" :gate="current.verification" />
      <p class="revision">
        <span>{{ current.run.baselineVersion ? '任务基线 v' + current.run.baselineVersion : 'Git 基线' }}</span>
        · {{ toolchainLabels[current.run.input.buildPlan?.toolchain ?? 'MAVEN'] }}
        · {{ current.run.input.modelChoice }} · <code>{{ current.run.input.sourceRevision }}</code>
      </p>
      <div v-if="current.run.input.continuation || current.run.canContinue" class="actions">
        <button
          v-if="current.run.input.continuation" type="button" class="secondary-button"
          @click="inspect(current.run.input.continuation.runId)"
        >
          查看上轮
        </button>
        <button
          v-if="current.run.canContinue" type="button" class="send-button" :disabled="busy || !canContinue"
          :aria-expanded="editingContinuation" @click="toggleContinuation"
        >
          继续试改
        </button>
      </div>
      <form v-if="editingContinuation" class="continue-form" aria-label="继续试改" @submit.prevent="resume">
        <label v-if="overview.models.length">续跑模型
          <select v-model="continuationModel">
            <option v-for="item in overview.models" :key="item.id" :value="item.id">{{ item.label }} · {{ item.provider }}</option>
          </select>
        </label>
        <label>续跑说明 <textarea
          v-model="continuationInstruction" :maxlength="6000" rows="3"
          placeholder="填写这轮接着改什么，留空沿用上一轮指令。"
        /></label>
        <p class="hint">从第 {{ round(current.run) }} 轮保存的补丁开始，沿用该轮的写入范围和测试方案。上轮模型为 {{ current.run.input.modelChoice }}。</p>
        <button type="submit" class="send-button" :disabled="busy || !canContinue">开始下一轮</button>
      </form>
      <button v-if="!current.run.finishedAt" type="button" class="secondary-button" :disabled="busy || current.run.cancelRequested" @click="cancel">取消本地执行</button>
      <details v-if="plan"><summary>查看工程分析和试改计划</summary><pre>{{ plan.details.text }}</pre></details>
      <section v-if="roundFiles" aria-label="本轮文件改动">
        <h6>本轮文件改动</h6>
        <ul v-if="roundFiles.length"><li v-for="path in roundFiles" :key="path"><code>{{ path }}</code></li></ul>
        <p v-else>本轮无新增改动。</p>
      </section>
      <ul v-else-if="writes.length" aria-label="实际文件改动"><li v-for="event in writes" :key="event.sequence">{{ written(event) }}</li></ul>
      <ul v-if="builds.length" aria-label="实际构建结果">
        <li v-for="event in builds" :key="event.sequence">
          <strong>{{ event.message }}</strong><span v-if="typeof event.details.passed === 'boolean'"> · {{ event.details.passed ? '通过' : '未通过' }}</span> · {{ buildSummary(event) }}
          <code v-if="Array.isArray(event.details.command)">{{ event.details.command.join(' ') }}</code>
          <p v-if="event.details.issue">{{ event.details.issue }}</p>
        </li>
      </ul>
      <section v-if="regression" aria-label="回归用例对照">
        <h6>回归用例对照</h6>
        <p>原回归通过 {{ regression.baselinePassingOnCandidate }} 项，基线实际执行 {{ regression.baselineExecuted }} 项。</p>
        <p>{{ current.run.toolchainSnapshot ? '基线用例' : '新增用例' }}在旧实现断言失败、在候选通过 {{ regression.failedThenPassed }} 项。另有 {{ regression.undistinguished }} 组无法区分。</p>
        <p v-if="regression.limitation">{{ regression.limitation }}</p>
        <p v-if="regression.unobservedTestSources?.length">未在测试 XML 定位到的新增 Java 源文件：{{ regression.unobservedTestSources.join('、') }}</p>
        <details v-if="regression.cases.length">
          <summary>查看逐项匹配</summary>
          <ul>
            <li v-for="row in regression.cases" :key="JSON.stringify([row.suite, row.className, row.name])">
              {{ row.className }} · {{ row.name }} · {{ row.outcome === 'FAILURE_TO_PASS' ? '旧失败 → 新通过' : row.reason }}
            </li>
          </ul>
        </details>
      </section>
      <details v-if="current.events.length">
        <summary>查看 {{ current.events.length }} 条模型与执行记录</summary>
        <details v-for="event in current.events" :key="event.sequence" class="event"><summary>{{ tools[event.message] ?? event.message }} · {{ event.type }} · {{ displayTime(event.createdAt) }}</summary><pre>{{ JSON.stringify(event.details, null, 2) }}</pre></details>
      </details>
      <div v-if="current.run.finishedAt" class="actions">
        <button v-if="current.run.patchSha256" type="button" class="secondary-button" @click="showPatch(true)">查看本轮补丁</button>
        <button v-if="current.run.patchSha256 && current.run.input.continuation" type="button" class="secondary-button" @click="showPatch(false)">查看累计补丁</button>
        <button type="button" class="secondary-button" :disabled="downloadBusy" @click="download">下载本地运行原件</button>
        <RouterLink v-if="reportLocation && current.run.verificationId" :to="reportLocation">查看项目报告与验证</RouterLink>
        <a v-else-if="current.run.verificationId" :href="'#verification-' + current.run.verificationId">查看关联验证</a>
      </div>
      <pre v-if="patch" :aria-label="patch.title">{{ patch.content || '没有文件改动。' }}</pre>
      <LocalWorktreeApplication
        v-if="testedCandidate"
        :key="'worktree-' + current.run.id"
        :report-id="reportId"
        :task-version-id="taskVersionId"
        :run-id="current.run.id"
      />
      <LocalGitApplication
        v-if="testedCandidate" :key="current.run.id" :report-id="reportId"
        :task-version-id="taskVersionId" :run-id="current.run.id" :repositories="overview.workspaces"
        :test-toolchain="toolchainLabels[current.run.input.buildPlan?.toolchain ?? 'MAVEN']"
        :test-summary="buildSummary(testedCandidate)"
      />
    </article>
  </section>
</template>

<style scoped>
.local-execution { display: grid; gap: .75rem; padding: 1rem; border: 1px solid var(--border, var(--line)); border-radius: .75rem; }
.local-execution h5, .local-execution p { margin: 0; }
.start-form form, .execution-detail, .continue-form { display: grid; gap: .65rem; padding-top: .7rem; }
.continue-form { padding: .75rem; border: 1px solid var(--border, var(--line)); border-radius: .5rem; }
.round-limit { color: var(--warning); }
.execution-detail h6 { margin: 0 0 .35rem; }
.fields { display: grid; grid-template-columns: repeat(auto-fit, minmax(12rem, 1fr)); gap: .75rem; }
label { display: grid; gap: .35rem; }
textarea { resize: vertical; }
.hint, .revision { font-size: .875rem; overflow-wrap: anywhere; }
.actions { display: flex; flex-wrap: wrap; gap: .5rem; align-items: center; }
summary { cursor: pointer; }
.event { margin: .4rem 0 0 .75rem; }
pre { padding: .6rem; overflow: auto; max-height: 22rem; background: var(--surface); white-space: pre-wrap; overflow-wrap: anywhere; }
ul { margin: 0; padding-inline-start: 1.25rem; }
.send-button, .secondary-button { justify-self: start; }
</style>
