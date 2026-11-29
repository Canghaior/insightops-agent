<script setup lang="ts">
import { ArrowRight, FolderOpened, Operation, Plus, Switch } from '@element-plus/icons-vue'
import { computed, onMounted, ref, watch } from 'vue'

import { listProjects } from '@/api/projects'
import { listSourceProjects, type SourceProject } from '@/api/repositoryProjects'
import { getReport } from '@/api/reports'
import { getResearchModels } from '@/api/researchModels'
import { listRuns, type RunStatus, type RunSummary } from '@/api/runs'
import { listKnowledgeUploads } from '@/api/uploads'
import RunEvidenceQuality from '@/components/RunEvidenceQuality.vue'
import { useAuthStore } from '@/stores/auth'
import { useSystemStore } from '@/stores/system'

const auth = useAuthStore()
const systemStore = useSystemStore()
const defaultModel = ref('')
const modelState = computed(() => !systemStore.status ? '尚未取得状态'
  : systemStore.status.model.ready ? '已配置，尚未验证外部服务' : '尚未具备生成条件')
const capabilityLabels: Record<string, string> = {
  CONFIGURED_UNVERIFIED: '已配置，待运行验证', DISABLED: '已关闭',
  MISSING_CONFIGURATION: '待配置', DEGRADED: '部分能力', UNKNOWN: '尚未确认',
}
const runLabels: Record<RunStatus, string> = {
  CREATED: '排队中', RUNNING: '运行中', PAUSED: '已暂停',
  SUCCEEDED: '已完成', FAILED: '失败', CANCELLED: '已取消',
}
const startingPoints = [
  { to: '/source-projects', title: '打开源码项目', description: '在同一个项目里查看源码、问答、试改和历史。', icon: FolderOpened },
  { to: '/upgrade-assessment', title: '评估版本升级', description: '选择当前版本与目标版本，查看影响和验证建议。', icon: Switch },
  { to: { path: '/business-systems', query: { intent: 'decision' } }, title: '做一项系统决策', description: '围绕业务规则或代码改动，形成可验证的方案。', icon: Operation },
]

const projectCount = ref<number | null>(null), runCount = ref<number | null>(null), fileCount = ref<number | null>(null)
const recentProjects = ref<SourceProject[] | null>(null), recentRuns = ref<RunSummary[] | null>(null)
const loading = ref(true), dataError = ref('')
const exampleReportId = (import.meta.env.VITE_LOCAL_CASE_REPORT_ID as string | undefined)?.trim()
const visibleExampleId = ref<string | null>(null)

watch(() => [auth.account?.userId, auth.account?.workspaceId], async ([userId], _, onCleanup) => {
  visibleExampleId.value = null
  if (!exampleReportId || !userId) return
  let current = true
  onCleanup(() => { current = false })
  try {
    const report = await getReport(exampleReportId)
    if (current && report?.id === exampleReportId) visibleExampleId.value = report.id
  } catch {
    // Report access is resolved by the normal authenticated endpoint.
  }
}, { immediate: true })

watch(() => auth.account?.workspaceId, async (workspaceId, _, onCleanup) => {
  projectCount.value = runCount.value = fileCount.value = null
  recentProjects.value = recentRuns.value = null
  defaultModel.value = ''
  dataError.value = ''
  loading.value = !!workspaceId
  if (!workspaceId) return
  let current = true
  onCleanup(() => { current = false })
  const [projects, runs, files, sources, models] = await Promise.allSettled([
    listProjects(), listRuns(0, 4), listKnowledgeUploads(), listSourceProjects(), getResearchModels(),
  ])
  if (!current) return
  if (projects.status === 'fulfilled') projectCount.value = projects.value.filter(item => item.enabled).length
  if (runs.status === 'fulfilled') { runCount.value = runs.value.total; recentRuns.value = runs.value.items }
  if (files.status === 'fulfilled') fileCount.value = files.value.filter(item => item.status === 'SUCCEEDED').length
  if (sources.status === 'fulfilled') {
    recentProjects.value = [...sources.value]
      .sort((first, second) => second.importedAt.localeCompare(first.importedAt)).slice(0, 4)
  }
  if (models.status === 'fulfilled') defaultModel.value = models.value.defaultLabel
  if ([projects, runs, files, sources, models].some(result => result.status === 'rejected')) {
    dataError.value = '部分工作台数据读取失败。'
  }
  loading.value = false
}, { immediate: true })
onMounted(() => { void systemStore.refresh() })

const formatDate = (value: string) => new Date(value).toLocaleString('zh-CN', {
  month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit',
})
</script>

<template>
  <section class="workbench">
    <header class="workbench-intro">
      <div>
        <h2>工程工作台</h2>
        <p>用项目源码做问答、升级评估和试改，回到原项目查看报告与验证结果。</p>
      </div>
      <div class="intro-actions">
        <span v-if="defaultModel" class="model-context">默认研究模型 <strong>{{ defaultModel }}</strong></span>
        <RouterLink class="primary-button" to="/repository-analysis"><el-icon aria-hidden="true"><Plus /></el-icon>导入源码</RouterLink>
      </div>
    </header>

    <section aria-labelledby="start-heading">
      <h3 id="start-heading" class="board-heading">开始任务</h3>
      <ul class="start-grid">
        <li v-for="item in startingPoints" :key="item.title">
          <RouterLink :to="item.to" class="start-card">
            <span class="entry-icon"><el-icon aria-hidden="true"><component :is="item.icon" /></el-icon></span>
            <el-icon class="entry-arrow" aria-hidden="true"><ArrowRight /></el-icon>
            <strong>{{ item.title }}</strong>
            <span class="entry-description">{{ item.description }}</span>
          </RouterLink>
        </li>
      </ul>
    </section>

    <div class="recent-grid">
      <article class="panel recent-card">
        <div class="recent-header">
          <h3>最近源码项目</h3>
          <RouterLink class="text-link" to="/source-projects">全部项目 <el-icon aria-hidden="true"><ArrowRight /></el-icon></RouterLink>
        </div>
        <p v-if="loading" class="subtle" role="status">正在读取项目…</p>
        <ul v-else-if="recentProjects?.length" class="recent-list">
          <li v-for="project in recentProjects" :key="project.id">
            <RouterLink :to="{ name: 'source-project', params: { id: project.id } }" class="project-entry">
              <span class="entry-icon"><el-icon aria-hidden="true"><FolderOpened /></el-icon></span>
              <span class="project-entry-text">
                <strong>{{ project.name }}</strong>
                <small>源码 v{{ project.version }} · {{ project.fileCount.toLocaleString() }} 个文本文件</small>
              </span>
              <el-icon class="row-arrow" aria-hidden="true"><ArrowRight /></el-icon>
            </RouterLink>
          </li>
        </ul>
        <p v-else class="subtle">{{ recentProjects ? '还没有源码项目。导入源码后可在这里继续。' : '暂时无法读取源码项目。' }}</p>
      </article>

      <article class="panel recent-card">
        <div class="recent-header">
          <h3>最近运行</h3>
          <RouterLink class="text-link" to="/runs">全部记录 <el-icon aria-hidden="true"><ArrowRight /></el-icon></RouterLink>
        </div>
        <p v-if="loading" class="subtle" role="status">正在读取运行…</p>
        <ul v-else-if="recentRuns?.length" class="recent-list">
          <li v-for="run in recentRuns" :key="run.id" class="run-entry">
            <div class="run-line">
              <RouterLink :to="'/runs/' + run.id">{{ run.question.split('\n')[0]?.slice(0, 96) || '查看运行' }}</RouterLink>
              <span class="run-state" :class="run.status.toLowerCase()">{{ runLabels[run.status] ?? run.status }}</span>
            </div>
            <div class="run-meta">
              <time :datetime="run.createdAt">{{ formatDate(run.createdAt) }}</time>
              <RunEvidenceQuality v-if="run.status === 'SUCCEEDED'" :run-id="run.id" compact />
            </div>
          </li>
        </ul>
        <p v-else class="subtle">{{ recentRuns ? '还没有运行记录。' : '暂时无法读取运行记录。' }}</p>
      </article>
    </div>

    <div class="workbench-footer">
      <div class="workbench-meta" aria-label="工作区统计">
        <RouterLink to="/projects">关注技术 <strong>{{ projectCount ?? '—' }}</strong></RouterLink>
        <RouterLink to="/runs">运行记录 <strong>{{ runCount ?? '—' }}</strong></RouterLink>
        <RouterLink to="/knowledge-files">可用资料 <strong>{{ fileCount ?? '—' }}</strong></RouterLink>
      </div>
      <RouterLink v-if="visibleExampleId" class="text-link" :to="{ path: '/reports', query: { reportId: visibleExampleId } }">查看已完成案例</RouterLink>
      <RouterLink v-else class="text-link" to="/reports">查看报告与验证</RouterLink>
    </div>
    <p v-if="dataError" class="subtle" role="status">{{ dataError }}</p>

    <details class="panel capability-card">
      <summary>环境与研究能力</summary>
      <div class="capability-header">
        <p class="subtle">这里显示当前配置。外部服务状态可在一次实际运行中核对。</p>
        <button type="button" class="text-button" :disabled="systemStore.loading" @click="systemStore.refresh">刷新状态</button>
      </div>
      <p v-if="systemStore.error" role="status">{{ systemStore.error }}</p>
      <p v-else-if="!systemStore.status">正在读取当前环境配置…</p>
      <template v-else>
        <p class="subtle">模型 {{ systemStore.status.model.model }} · {{ modelState }} · {{ formatDate(systemStore.status.timestamp) }}</p>
        <ul v-if="systemStore.status.capabilities?.length" class="capability-list">
          <li v-for="capability in systemStore.status.capabilities" :key="capability.id">
            <div><strong>{{ capability.label }}</strong><span>{{ capabilityLabels[capability.status] ?? '尚未确认' }}</span></div>
            <p>{{ capability.detail }}</p>
          </li>
        </ul>
      </template>
    </details>
  </section>
</template>

<style scoped>
.workbench { display: grid; gap: 22px; }
.workbench-intro {
  display: flex; justify-content: space-between; align-items: flex-end; gap: 22px; flex-wrap: wrap;
  padding: 25px 27px; border: 1px solid var(--line); border-radius: 15px;
  background: linear-gradient(115deg, var(--panel) 45%, #edf3ff);
}
.workbench-intro h2 { margin: 0; font-size: clamp(27px, 3vw, 38px); letter-spacing: -.035em; line-height: 1.25; }
.workbench-intro p { margin: 9px 0 0; max-width: 45rem; color: var(--muted); font-size: 14px; line-height: 1.65; }
.intro-actions { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.intro-actions .primary-button { display: inline-flex; align-items: center; gap: 7px; white-space: nowrap; }
.model-context { padding: 7px 9px; border: 1px solid var(--line); border-radius: 7px; background: var(--panel); color: var(--muted); font-size: 12px; }
.model-context strong { color: var(--text); margin-left: 4px; }
.board-heading { margin: 0 0 10px; font-size: 17px; }
.start-grid, .recent-list { list-style: none; margin: 0; padding: 0; }
.start-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 12px; }
.start-grid li { display: grid; }
.start-card {
  position: relative; display: grid; align-content: start; gap: 7px; padding: 15px;
  border: 1px solid var(--line); border-radius: 13px; background: var(--panel); min-width: 0;
}
.start-card:hover { border-color: var(--accent); background: var(--surface); }
.entry-icon {
  display: grid; place-items: center; flex: 0 0 32px; width: 32px; height: 32px;
  border-radius: 9px; background: var(--accent-soft); color: var(--accent); font-size: 16px;
}
.entry-arrow { position: absolute; top: 18px; right: 15px; color: var(--muted); }
.start-card strong { margin-top: 3px; font-size: 15px; }
.entry-description { font-size: 13px; line-height: 1.55; color: var(--muted); }
.recent-grid { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1.25fr); gap: 14px; align-items: stretch; }
.recent-card { padding: 16px 18px; min-width: 0; }
.recent-header { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 7px; }
.recent-header h3 { margin: 0; font-size: 16px; }
.text-link { display: inline-flex; align-items: center; gap: 3px; flex-shrink: 0; color: var(--accent); font-size: 13px; }
.text-link:hover { text-decoration: underline; }
.recent-list > li + li { border-top: 1px solid var(--line); }
.project-entry { display: flex; align-items: center; gap: 10px; min-width: 0; padding: 10px 4px; }
.project-entry:hover strong, .run-line a:hover { color: var(--accent); }
.project-entry-text { min-width: 0; }
.project-entry-text strong, .project-entry-text small { display: block; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.project-entry-text strong { font-size: 14px; }
.project-entry-text small { margin-top: 3px; color: var(--muted); font-size: 12px; }
.row-arrow { margin-left: auto; color: var(--muted); }
.run-entry { padding: 10px 0; }
.run-line { display: flex; align-items: center; gap: 9px; }
.run-line a { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 13px; font-weight: 650; }
.run-state { flex-shrink: 0; margin-left: auto; border-radius: 5px; padding: 3px 6px; color: var(--muted); background: var(--panel-soft); font-size: 11px; }
.run-state.succeeded { color: var(--success); background: var(--success-soft); }
.run-state.failed { color: var(--danger); background: var(--danger-soft); }
.run-state.running { color: var(--accent-strong); background: var(--accent-soft); }
.run-meta { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; color: var(--muted); margin-top: 4px; font-size: 11px; }
.workbench-footer, .workbench-meta { display: flex; align-items: center; gap: 11px 17px; flex-wrap: wrap; }
.workbench-footer { justify-content: space-between; }
.workbench-meta a { color: var(--muted); font-size: 13px; }
.workbench-meta a:hover { color: var(--accent); }
.workbench-meta strong { margin-left: 4px; color: var(--text); }
.capability-card { padding: 13px 16px; }
.capability-card summary { color: var(--text); font-size: 14px; cursor: pointer; }
.capability-header { display: flex; align-items: center; justify-content: space-between; gap: 10px; }
.capability-list { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(230px, 100%), 1fr)); gap: 10px; padding: 0; margin: 12px 0 0; list-style: none; }
.capability-list li { padding: 10px; border: 1px solid var(--line); border-radius: 8px; background: var(--surface); }
.capability-list li div { display: flex; justify-content: space-between; flex-wrap: wrap; gap: 5px; font-size: 13px; }
.capability-list li span, .capability-list li p { color: var(--muted); font-size: 12px; }
.capability-list li p { margin: 5px 0 0; line-height: 1.55; }
@media (max-width: 1050px) { .recent-grid { grid-template-columns: minmax(0, 1fr); } }
@media (max-width: 760px) {
  .workbench { gap: 17px; }
  .workbench-intro { padding: 19px 16px; gap: 13px; }
  .start-grid { grid-template-columns: 1fr; gap: 8px; }
  .start-card { grid-template-columns: 32px minmax(0, 1fr); align-items: center; column-gap: 10px; padding: 11px; }
  .start-card .entry-icon { grid-row: 1 / 3; }
  .start-card strong { margin: 0; padding-right: 21px; }
  .entry-arrow { top: 14px; right: 11px; }
  .entry-description { grid-column: 2; }
}
</style>
