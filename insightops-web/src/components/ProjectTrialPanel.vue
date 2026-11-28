<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { getTasks, saveTask, type TaskVersion } from '@/api/reportTasks'
import { getReport, type ResearchReport } from '@/api/reports'
import { sourceProjectError, type ProjectActivity } from '@/api/repositoryProjects'
import LocalExecutionPanel from '@/components/LocalExecutionPanel.vue'
import { projectLocation } from '@/utils/projectWorkspace'
import { taskDraft } from '@/utils/taskFields'
import { useTaskSubmission } from '@/utils/taskSubmission'

const props = defineProps<{ projectId: string; entry: ProjectActivity }>()
const router = useRouter()
const report = ref<ResearchReport>()
const versions = ref<TaskVersion[]>([])
const selectedId = ref('')
const selected = computed(() => versions.value.find(task => task.id === selectedId.value))
const loading = ref(false)
const loadError = ref('')
const creating = ref(false)
const question = ref('')
const scope = ref('')
const completion = ref('')
const { busy, error, unconfirmed, submit } = useTaskSubmission()
const projectOrigin = '源码项目工作台'
const parentReport = computed(() => projectLocation(props.projectId, 'reports', props.entry.runId))
const splitPaths = (value: string) => [...new Set(value.split(/\r?\n/).map(path => path.trim()).filter(Boolean))]
const savedScopePaths = computed(() => selected.value?.fields.originDetail === projectOrigin
  ? splitPaths(selected.value.fields.inScope) : undefined)
const taskLabel = (question: string) => question.length > 86 ? question.slice(0, 85) + '…' : question
let disposed = false

async function load() {
  const id = props.entry.reportId
  if (!id) return
  loading.value = true
  loadError.value = ''
  try {
    const [research, history] = await Promise.all([getReport(id), getTasks(id)])
    if (disposed) return
    report.value = research
    versions.value = [...history.versions].sort((a, b) => b.createdAt.localeCompare(a.createdAt))
    selectedId.value = props.entry.taskVersionId ?? selectedId.value
    if (!selected.value) selectedId.value = versions.value[0]?.id ?? ''
    creating.value = !selected.value
  } catch (reason) {
    if (!disposed) loadError.value = sourceProjectError(reason, '暂时无法打开这个报告的试改任务。')
  } finally { if (!disposed) loading.value = false }
}

function allowedPath(path: string) {
  return path === 'pom.xml' || path === 'README.md' ||
    (/^src\/(main|test)\//.test(path) && !path.includes('\\') && !path.includes('//') &&
      !path.split('/').some(segment => segment === '.' || segment === '..'))
}

async function createTask() {
  const source = report.value
  if (!source || busy.value) return
  const paths = splitPaths(scope.value)
  const excerpt = source.markdown.split(/\r?\n/).find(line => line.trim())?.trim().slice(0, 1000)
  if (!excerpt || !question.value.trim() || !completion.value.trim()) {
    error.value = '请填写试改目标和验收条件，并确认关联报告可读。'
    return
  }
  if (!paths.length || paths.length > 16 || paths.some(path => !allowedPath(path))) {
    error.value = '请填写 1 至 16 个仓库相对路径，可选 src/main、src/test 下的文件或目录、pom.xml 或 README.md。'
    return
  }
  const fields = {
    ...taskDraft(), origin: 'HUMAN_OR_TOOL' as const, originDetail: projectOrigin, excerpt,
    readiness: 'READY' as const, question: question.value.trim(), inScope: paths.join('\n'), completion: completion.value.trim(),
    deliverable: '提供独立副本的实际代码补丁和 Maven 测试结果。',
    outOfScope: '保持所列路径以外的文件和登记仓库原提交。',
    method: '先运行原版本测试，再试改并使用同一构建方案验证候选。',
    environment: '本机登记的 Maven Git 仓库，以本报告冻结的工程基线为依据。',
    stopConditions: '若原始构建受阻或所列路径不足，保留已取得的证据并说明原因。',
  }
  const task = await submit(JSON.stringify(fields), null, requestId => saveTask(source.id, requestId, null, fields), () => undefined)
  if (!task || disposed) return
  versions.value = [task, ...versions.value.filter(item => item.id !== task.id)]
  selectedId.value = task.id
  creating.value = false
  question.value = ''; scope.value = ''; completion.value = ''
}

onMounted(load)
onUnmounted(() => { disposed = true })
</script>

<template>
  <section class="panel project-trial" aria-label="项目代码试改">
    <header>
      <div>
        <h3>Agent 试改</h3>
        <p v-if="entry.reportTitle" class="subtle">基于报告「{{ entry.reportTitle }}」</p>
      </div>
      <RouterLink class="secondary-button" :to="parentReport">查看依据报告</RouterLink>
    </header>
    <p v-if="loading" role="status">正在读取试改任务…</p>
    <div v-if="loadError" role="alert" class="stream-error">
      {{ loadError }} <button type="button" class="text-button" @click="load">重新读取</button>
    </div>
    <template v-if="report && !loading && !loadError">
      <div v-if="versions.length && !creating" class="trial-actions">
        <label>试改任务
          <select v-model="selectedId">
            <option v-for="task in versions" :key="task.id" :value="task.id">{{ taskLabel(task.fields.question) }} · 第 {{ task.version }} 版</option>
          </select>
        </label>
        <button type="button" class="secondary-button" @click="creating = true">新建试改任务</button>
      </div>
      <details v-if="selected && !creating && selected.fields.question.length > 86" class="trial-goal">
        <summary>查看完整试改目标</summary>
        <p>{{ selected.fields.question }}</p>
      </details>
      <form v-if="creating" class="trial-form" @submit.prevent="createTask">
        <fieldset :disabled="busy || unconfirmed">
          <label>试改目标<textarea v-model="question" rows="3" maxlength="1000" required /></label>
          <label>允许改动的路径
            <textarea v-model="scope" rows="2" maxlength="2000" required placeholder="每行一个仓库相对路径，目录以 / 结尾" />
          </label>
          <label>验收条件<textarea v-model="completion" rows="2" maxlength="2000" required placeholder="例如：Maven 测试通过，并提供这次配置修改的补丁" /></label>
        </fieldset>
        <p v-if="error" class="stream-error" role="alert">{{ error }}</p>
        <div class="trial-actions">
          <button type="submit" class="primary-button" :disabled="busy">
            {{ busy ? '正在保存…' : unconfirmed ? '核对保存结果' : '保存任务并选择本地仓库' }}
          </button>
          <button v-if="selected" type="button" class="text-button" :disabled="busy || unconfirmed" @click="creating = false">返回已有任务</button>
        </div>
      </form>
      <LocalExecutionPanel
        v-else-if="selected?.engineeringBaselineId" :key="selected.id" :report-id="report.id"
        :task-version-id="selected.id" :frozen-task="selected.fields" :scope-paths="savedScopePaths"
        :initial-run-id="entry.kind === 'TRIAL' && entry.taskVersionId === selected.id ? entry.id : undefined"
        :report-location="parentReport"
        @started="router.replace(projectLocation(projectId, 'trial', $event))"
      />
      <p v-else class="subtle">这项任务缺少冻结的工程基线，请在带基线的报告中建立任务。</p>
    </template>
  </section>
</template>

<style scoped>
.project-trial, .trial-form { display: grid; grid-template-columns: minmax(0, 1fr); gap: 16px; }
.project-trial { padding: 22px; min-width: 0; }
.project-trial header, .trial-actions { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
.project-trial h3, .project-trial p { margin: 0; }
.project-trial header > div { min-width: 0; overflow-wrap: anywhere; }
.project-trial header p { margin-top: 6px; }
.project-trial label, .trial-form fieldset { display: grid; grid-template-columns: minmax(0, 1fr); gap: 8px; min-width: 0; }
.trial-form fieldset { border: 0; padding: 0; margin: 0; gap: 14px; }
.trial-actions label { flex: 1 1 240px; max-width: 56rem; }
.project-trial :is(select, textarea) { width: 100%; min-width: 0; color: inherit; background: var(--panel-soft); border: 1px solid var(--line); border-radius: 8px; padding: 9px 11px; }
.trial-goal { color: var(--muted); overflow-wrap: anywhere; }
.trial-goal summary { cursor: pointer; }
.trial-goal p { margin-top: 8px; white-space: pre-wrap; }
.trial-form textarea { resize: vertical; }
</style>
