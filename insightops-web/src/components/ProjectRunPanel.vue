<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { saveRunReport } from '@/api/reports'
import { sourceProjectError, type ProjectActivity } from '@/api/repositoryProjects'
import { getRun, type RunDetail } from '@/api/runs'
import { getWorkflowRun, type WorkflowRunNode } from '@/api/workflowRuns'
import MarkdownContent from '@/components/MarkdownContent.vue'
import RunEvidenceQuality from '@/components/RunEvidenceQuality.vue'
import { activityStatus, activityTitle, projectLocation } from '@/utils/projectWorkspace'

const props = defineProps<{ projectId: string; entry: ProjectActivity }>()
const run = ref<RunDetail>()
const nodes = ref<WorkflowRunNode[]>([])
const loadingError = ref('')
const saveError = ref('')
const saved = ref(false)
const saving = ref(false)
let sequence = 0
let timer: ReturnType<typeof globalThis.setTimeout> | undefined

const assessment = computed(() => props.entry.kind === 'UPGRADE' || props.entry.kind === 'DECISION')
const status = computed(() => run.value?.status ?? props.entry.status)
const live = computed(() => status.value === 'CREATED' || status.value === 'RUNNING')
const settled = new Set(['SUCCEEDED', 'REUSED', 'SKIPPED', 'FAILED', 'CANCELLED'])
const nodeNames: Record<string, string> = {
  releases: '版本发布说明', current_docs: '当前版本资料', target_migration: '目标版本资料',
  team_docs: '项目资料', review_inputs: '核对评估输入',
}
const nodeStates: Record<string, string> = {
  PENDING: '等待', RUNNING: '执行中', SUCCEEDED: '已返回', REUSED: '已使用历史结果',
  SKIPPED: '已跳过', FAILED: '未取到资料', CANCELLED: '已取消',
}
const phase = computed(() => {
  if (status.value === 'SUCCEEDED') return assessment.value ? '评估已完成' : '回答已完成'
  if (status.value !== 'RUNNING') return activityStatus(status.value)
  if (!assessment.value) return run.value?.toolCalls.length ? '正在根据源码回答' : '正在准备源码问答'
  if (nodes.value.length && nodes.value.every(node => settled.has(node.status))) return '正在生成评估结论'
  return nodes.value.length ? '正在查找评估资料' : '正在准备评估'
})

async function poll(token: number) {
  const id = props.entry.runId
  const outcomes = await Promise.allSettled([getRun(id), assessment.value ? getWorkflowRun(id) : Promise.resolve(undefined)] as const)
  if (token !== sequence) return
  const [detail, workflow] = outcomes
  if (detail.status === 'fulfilled') {
    run.value = detail.value
    loadingError.value = ''
  } else {
    loadingError.value = sourceProjectError(detail.reason, '暂时无法更新运行状态。')
  }
  if (workflow.status === 'fulfilled' && workflow.value) nodes.value = workflow.value.nodes
  if (live.value) timer = globalThis.setTimeout(() => void poll(token), 1800)
}

function refresh() {
  globalThis.clearTimeout(timer)
  void poll(++sequence)
}

async function save() {
  const id = props.entry.runId
  if (saving.value) return
  saving.value = true
  saveError.value = ''
  try {
    await saveRunReport(id)
    if (props.entry.runId === id) saved.value = true
  } catch (reason) {
    if (props.entry.runId === id) saveError.value = sourceProjectError(reason, '报告暂时无法保存，请重试。')
  } finally {
    if (props.entry.runId === id) saving.value = false
  }
}

watch(() => props.entry.runId, () => {
  run.value = undefined
  nodes.value = []
  loadingError.value = ''
  saveError.value = ''
  saving.value = false
  saved.value = false
  refresh()
}, { immediate: true })
onUnmounted(() => { sequence++; globalThis.clearTimeout(timer) })
</script>

<template>
  <article class="panel project-run" aria-label="项目运行详情">
    <header>
      <div>
        <h3>{{ activityTitle(entry) }}</h3>
        <p v-if="entry.sourceVersion" class="subtle">本次采用源码 v{{ entry.sourceVersion }}</p>
      </div>
      <span class="status-pill" :class="'status-' + status.toLowerCase()" role="status">{{ phase }}</span>
    </header>
    <p v-if="loadingError" class="stream-error" role="alert">
      {{ loadingError }}
      <button type="button" class="text-button" @click="refresh">重新读取</button>
    </p>
    <section v-if="nodes.length" class="stage-panel" aria-label="评估进度">
      <h4>评估进度</h4>
      <ul>
        <li v-for="node in nodes" :key="node.id">
          <span>{{ nodeNames[node.logicalNodeId] ?? node.toolName }}</span>
          <span>{{ nodeStates[node.status] ?? activityStatus(node.status) }}</span>
        </li>
      </ul>
    </section>
    <p v-if="run?.failureMessage" class="stream-error" role="alert">{{ run.failureMessage }}</p>
    <p v-if="saveError" class="stream-error" role="alert">{{ saveError }}</p>
    <div class="run-actions">
      <RouterLink
        v-if="entry.reportId || saved" class="primary-button"
        :to="projectLocation(projectId, 'reports', entry.runId)"
      >
        打开项目报告
      </RouterLink>
      <button v-else-if="status === 'SUCCEEDED' && run?.answer" type="button" class="primary-button" :disabled="saving" @click="save">
        {{ saving ? '正在保存…' : '保存为研究报告' }}
      </button>
      <RouterLink class="text-button" :to="{ name: 'run-detail', params: { runId: entry.runId } }">查看完整运行日志</RouterLink>
    </div>
    <template v-if="run?.answer">
      <RunEvidenceQuality v-if="status === 'SUCCEEDED'" :key="entry.runId" :run-id="entry.runId" />
      <MarkdownContent :content="run.answer" :sources="run.sources" />
    </template>
  </article>
</template>

<style scoped>
.project-run { padding: 22px; display: grid; gap: 17px; min-width: 0; }
.project-run header { display: flex; justify-content: space-between; align-items: flex-start; gap: 14px; flex-wrap: wrap; }
.project-run :is(h3, h4, p) { margin: 0; }
.project-run header p { margin-top: 6px; }
.stage-panel { padding: 12px 15px; background: var(--panel-soft); border: 1px solid var(--line); border-radius: 10px; }
.stage-panel ul { list-style: none; display: flex; flex-wrap: wrap; margin: 10px 0 0; padding: 0; gap: 8px 18px; }
.stage-panel li { display: flex; gap: 7px; color: var(--muted); }
.stage-panel li span:last-child { color: var(--text); }
.run-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; }
</style>
