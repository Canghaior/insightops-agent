<script setup lang="ts">
import { computed, defineAsyncComponent, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  getProjectActivityEntry, getSourceProject, launchSourceProjectTask, projectDecisionSystem, sourceProjectError,
  type ProjectActivity, type ProjectTaskRequest, type SourceProject, type SourceProjectBaseline, type SourceProjectDetail,
} from '@/api/repositoryProjects'
import ProjectActivityList from '@/components/ProjectActivityList.vue'
import ProjectRunPanel from '@/components/ProjectRunPanel.vue'
import ResearchModelPicker from '@/components/ResearchModelPicker.vue'
import SourceProjectBaselineCapture from '@/components/SourceProjectBaselineCapture.vue'
import SourceProjectUpdate from '@/components/SourceProjectUpdate.vue'
import SourceProjectUpgradeView from './SourceProjectUpgradeView.vue'
import { projectLocation, workspaceTabs, type WorkspaceTab } from '@/utils/projectWorkspace'

const ReportsView = defineAsyncComponent(() => import('./ReportsView.vue'))
const ProjectTrialPanel = defineAsyncComponent(() => import('@/components/ProjectTrialPanel.vue'))
const props = defineProps<{ id: string }>()
const router = useRouter()
const route = useRoute()
const tabs = Object.entries(workspaceTabs) as [WorkspaceTab, string][]
const tab = computed<WorkspaceTab>(() => {
  const value = route.query.tab
  return typeof value === 'string' && Object.hasOwn(workspaceTabs, value) ? value as WorkspaceTab : 'ask'
})
const entryId = computed(() => typeof route.query.entry === 'string' ? route.query.entry : '')
const detail = ref<SourceProjectDetail>()
const entry = ref<ProjectActivity>()
const question = ref('')
const modelChoice = ref('')
const loading = ref(false)
const loadingEntry = ref(false)
const submitting = ref(false)
const settingsOpen = ref(false)
const updating = ref(false)
const capturingBaseline = ref(false)
const openingDecision = ref(false)
const error = ref('')
const entryError = ref('')
const launchError = ref('')
const notice = ref('')
let pending: ProjectTaskRequest | undefined
let loadSequence = 0
let entrySequence = 0

async function load() {
  const sequence = ++loadSequence
  loading.value = true
  error.value = ''
  try {
    const data = await getSourceProject(props.id, 0)
    if (sequence === loadSequence) detail.value = data
  } catch (reason) {
    if (sequence === loadSequence) error.value = sourceProjectError(reason, '无法读取源码项目。')
  } finally {
    if (sequence === loadSequence) loading.value = false
  }
}

async function loadEntry() {
  const sequence = ++entrySequence
  const id = entryId.value
  entry.value = undefined
  entryError.value = ''
  loadingEntry.value = !!id
  if (!id) return
  try {
    const data = await getProjectActivityEntry(props.id, id)
    if (sequence !== entrySequence) return
    if ((tab.value === 'reports' && !data.reportId) || (tab.value === 'trial' && !data.trialReady) ||
      (data.kind === 'TRIAL' && tab.value !== 'trial' && tab.value !== 'reports')) {
      entryError.value = '这条记录无法在当前入口打开，请从项目历史选择。'
    } else entry.value = data
  } catch (reason) {
    if (sequence === entrySequence) entryError.value = sourceProjectError(reason, '找不到该项目记录。')
  } finally {
    if (sequence === entrySequence) loadingEntry.value = false
  }
}

async function launch() {
  const project = detail.value?.project
  const focus = question.value.trim()
  if (!project || !focus || submitting.value) return
  const model = modelChoice.value
  if (!pending || pending.focus !== focus || pending.version !== project.version || pending.modelChoice !== model) {
    pending = { requestId: globalThis.crypto.randomUUID(), version: project.version, focus, modelChoice: model }
  }
  const submitted = pending
  submitting.value = true
  launchError.value = ''
  try {
    const result = await launchSourceProjectTask(project.id, submitted)
    if (pending !== submitted) return
    pending = undefined
    question.value = ''
    if (tab.value === 'ask' && !entryId.value) await router.push(projectLocation(project.id, 'ask', result.runId))
  } catch (reason) {
    if (pending === submitted) launchError.value = sourceProjectError(reason, '无法提交项目问题，请重试。')
  } finally {
    if (props.id === project.id) submitting.value = false
  }
}

async function openDecision() {
  if (openingDecision.value) return
  const projectId = props.id
  openingDecision.value = true
  launchError.value = ''
  try {
    const { systemId } = await projectDecisionSystem(projectId)
    if (props.id === projectId && tab.value === 'trial') {
      await router.push({ name: 'system-decision', params: { id: systemId }, query: { sourceProject: projectId } })
    }
  } catch (reason) {
    if (props.id === projectId) launchError.value = sourceProjectError(reason, '无法打开项目的系统决策评估。')
  } finally { openingDecision.value = false }
}

function sourceUpdated(project: SourceProject) {
  if (detail.value) detail.value = { ...detail.value, project, baseline: null }
  capturingBaseline.value = false
  updating.value = false
  notice.value = '已保存源码 v' + project.version + '。'
  void load()
}

function configureBaseline() {
  settingsOpen.value = true
  updating.value = false
  capturingBaseline.value = true
}

function baselineSaved(baseline: SourceProjectBaseline) {
  if (detail.value) detail.value = { ...detail.value, baseline }
  capturingBaseline.value = false
  settingsOpen.value = false
  notice.value = '当前源码版本的运行基线已保存。'
}

watch(() => props.id, () => {
  detail.value = undefined
  question.value = ''
  pending = undefined
  notice.value = ''
  launchError.value = ''
  settingsOpen.value = false
  updating.value = false
  capturingBaseline.value = false
  submitting.value = false
  void load()
}, { immediate: true })
watch([() => props.id, tab, entryId], loadEntry, { immediate: true })
onUnmounted(() => { loadSequence++; entrySequence++; pending = undefined })
</script>

<template>
  <section class="source-workspace">
    <RouterLink class="back" to="/source-projects">← 源码项目</RouterLink>
    <p v-if="error" class="stream-error" role="alert">
      {{ error }}
      <button type="button" class="text-button" @click="load">重新读取</button>
    </p>
    <p v-if="loading && !detail" role="status">正在打开项目…</p>
    <template v-if="detail">
      <header class="section-heading workspace-heading">
        <div>
          <h2>{{ detail.project.name }}</h2>
          <p>
            源码 v{{ detail.project.version }} · {{ detail.project.fileCount.toLocaleString() }} 个文本文件
            · {{ detail.baseline ? '已保存运行基线' : '待补运行基线' }}
          </p>
        </div>
        <button
          class="secondary-button" type="button" :aria-expanded="settingsOpen" aria-controls="workspace-source-settings"
          @click="settingsOpen = !settingsOpen"
        >
          源码与基线
        </button>
      </header>
      <nav class="workspace-tabs" aria-label="项目操作">
        <RouterLink
          v-for="[key, label] in tabs" :key="key" :to="projectLocation(id, key)"
          :aria-current="tab === key ? 'page' : undefined" :class="{ active: tab === key }"
        >
          {{ label }}
        </RouterLink>
      </nav>

      <section v-if="settingsOpen" id="workspace-source-settings" class="panel source-settings" aria-label="源码与运行基线">
        <div class="workspace-actions">
          <button type="button" class="secondary-button" @click="updating = true; capturingBaseline = false">更新源码</button>
          <button type="button" class="secondary-button" @click="configureBaseline">
            {{ detail.baseline ? '更新运行基线' : '添加运行基线' }}
          </button>
        </div>
        <SourceProjectUpdate
          v-if="updating" :project-id="id" :version="detail.project.version"
          @updated="sourceUpdated" @cancel="updating = false"
        />
        <SourceProjectBaselineCapture
          v-if="capturingBaseline" :project-id="id" :source-version="detail.project.version"
          @saved="baselineSaved" @cancel="capturingBaseline = false"
        />
      </section>
      <p v-if="notice" role="status" class="success-notice">{{ notice }}</p>

      <p v-if="loadingEntry" role="status">正在打开项目记录…</p>
      <div v-else-if="entryError" role="alert" class="stream-error">
        {{ entryError }} <RouterLink :to="projectLocation(id, 'history')">查看项目历史</RouterLink>
      </div>
      <template v-else-if="entry">
        <div class="workspace-actions">
          <RouterLink class="text-button" :to="projectLocation(id, tab)">
            ← {{
              tab === 'ask' ? '继续提问' : tab === 'upgrade' ? '发起新评估' : tab === 'trial' ? '选择试改依据' : workspaceTabs[tab]
            }}
          </RouterLink>
          <RouterLink
            v-if="tab === 'reports' && entry.trialReady" class="primary-button"
            :to="projectLocation(id, 'trial', entry.id)"
          >
            基于此报告试改
          </RouterLink>
        </div>
        <ReportsView v-if="tab === 'reports' && entry.reportId" :key="entry.reportId" :project-report-id="entry.reportId" />
        <ProjectTrialPanel v-else-if="tab === 'trial'" :key="entry.id" :project-id="id" :entry="entry" />
        <ProjectRunPanel v-else :key="entry.id" :project-id="id" :entry="entry" />
      </template>

      <form v-else-if="tab === 'ask'" class="panel workspace-form" @submit.prevent="launch">
        <h3>向项目提问</h3>
        <label>问题
          <textarea
            v-model="question" maxlength="32000" rows="5" :disabled="submitting" required
            placeholder="例如：待上架件数来自哪里？请给出文件、行号和取数条件。"
          />
        </label>
        <p class="subtle">本次使用已保存的源码 v{{ detail.project.version }}，相关片段会提供给所选模型。</p>
        <p v-if="launchError" class="stream-error" role="alert">{{ launchError }}</p>
        <div class="workspace-question-footer">
          <ResearchModelPicker v-model="modelChoice" :disabled="submitting" />
          <button class="primary-button" type="submit" :disabled="submitting || !question.trim()">
            {{ submitting ? '正在提交…' : '开始问答' }}
          </button>
        </div>
      </form>
      <template v-else-if="tab === 'upgrade'">
        <SourceProjectUpgradeView
          v-if="detail.baseline" :id="id" :key="detail.baseline.baselineId" embedded
          @started="run => router.push(projectLocation(id, 'upgrade', run))"
        />
        <div v-else class="panel workspace-form">
          <h3>升级评估</h3>
          <p>保存当前源码版本的运行基线后，可自动带出组件、当前版本和 JDK。</p>
          <button type="button" class="primary-button" @click="configureBaseline">添加运行基线</button>
        </div>
      </template>
      <template v-else>
        <div v-if="tab === 'trial'" class="workspace-actions">
          <button type="button" class="primary-button" :disabled="openingDecision" @click="openDecision">
            {{ openingDecision ? '正在打开…' : '新建项目决策评估' }}
          </button>
          <p v-if="launchError" class="stream-error" role="alert">{{ launchError }}</p>
        </div>
        <ProjectActivityList :project-id="id" :view="tab === 'history' ? 'HISTORY' : tab === 'reports' ? 'REPORTS' : 'TRIAL_REPORTS'" />
      </template>
    </template>
  </section>
</template>

<style scoped>
.source-workspace { display: grid; grid-template-columns: minmax(0, 1fr); gap: 16px; }
.workspace-heading { margin: 0; align-items: center; flex-wrap: wrap; gap: 12px 16px; }
.workspace-heading h2 { font-size: clamp(25px, 3vw, 34px); line-height: 1.2; }
.workspace-heading p { margin: 8px 0 0; color: var(--muted); font-size: 13px; }
.workspace-tabs { display: flex; align-items: center; flex-wrap: wrap; gap: 4px; padding: 5px; border: 1px solid var(--line); border-radius: 11px; background: var(--panel); }
.workspace-tabs a { color: var(--muted); text-decoration: none; padding: 9px 12px; border-radius: 7px; white-space: nowrap; }
.workspace-tabs a:hover { color: var(--text); background: var(--surface); }
.workspace-tabs a.active { background: var(--accent-soft); color: var(--accent-strong); font-weight: 650; }
.workspace-tabs a:focus-visible { outline: 2px solid var(--accent); outline-offset: -2px; border-radius: 4px; }
.workspace-actions { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 10px; }
.source-settings { padding: 16px 20px; display: grid; gap: 12px; }
.source-settings .workspace-actions { justify-content: flex-start; }
.workspace-form { display: grid; gap: 15px; padding: clamp(16px, 3vw, 24px); max-width: 940px; }
.workspace-form :is(h3, p) { margin: 0; }
.workspace-form label { display: grid; gap: 8px; }
.workspace-form textarea { min-width: 0; resize: vertical; border: 1px solid var(--line); border-radius: 8px; padding: 12px; background: var(--panel-soft); color: inherit; }
.workspace-question-footer { display: flex; align-items: center; justify-content: space-between; gap: 10px 14px; flex-wrap: wrap; }
.workspace-form button { justify-self: start; }
@media (max-width: 520px) {
  .workspace-question-footer .primary-button { width: 100%; }
}
</style>
