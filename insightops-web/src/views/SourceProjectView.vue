<script setup lang="ts">
import { ref, watch } from 'vue'

import {
  getSourceProject, launchSourceProjectTask, sourceProjectError,
  type ProjectTaskRequest, type SourceProject, type SourceProjectDetail,
} from '@/api/repositoryProjects'
import ResearchModelPicker from '@/components/ResearchModelPicker.vue'
import SourceProjectUpdate from '@/components/SourceProjectUpdate.vue'

const props = defineProps<{ id: string }>()
const detail = ref<SourceProjectDetail | null>(null)
const page = ref(0)
const question = ref('')
const modelChoice = ref('')
const loading = ref(false)
const submitting = ref(false)
const updating = ref(false)
const error = ref('')
const launchError = ref('')
const notice = ref('')
let pending: ProjectTaskRequest | undefined
let loadSequence = 0

const taskStatus: Record<string, string> = {
  CREATED: '排队中', RUNNING: '进行中', SUCCEEDED: '已完成', FAILED: '失败',
  PAUSED: '已暂停', CANCELLED: '已取消', INTERRUPTED: '已中断', TIMED_OUT: '超时',
}

async function load(targetPage: number) {
  const id = props.id
  const sequence = ++loadSequence
  loading.value = true
  error.value = ''
  try {
    const current = await getSourceProject(id, targetPage)
    if (sequence !== loadSequence) return
    detail.value = current
    page.value = targetPage
  } catch (reason) {
    if (sequence === loadSequence) error.value = sourceProjectError(reason, '无法读取项目和任务历史。')
  } finally {
    if (sequence === loadSequence) loading.value = false
  }
}

async function launch() {
  const project = detail.value?.project
  const focus = question.value.trim()
  if (!project || !focus || submitting.value) return
  const version = project.version
  const model = modelChoice.value
  if (!pending || pending.focus !== focus || pending.version !== version || pending.modelChoice !== model) {
    pending = { requestId: globalThis.crypto.randomUUID(), version, focus, modelChoice: model }
  }
  submitting.value = true
  launchError.value = ''
  notice.value = ''
  try {
    await launchSourceProjectTask(project.id, pending)
    if (props.id !== project.id) return
    pending = undefined
    question.value = ''
    notice.value = '任务已提交，可以在下方打开运行详情。'
    await load(0)
  } catch (reason) {
    if (props.id === project.id) launchError.value = sourceProjectError(reason, '无法提交项目任务，请重试。')
  } finally {
    if (props.id === project.id) submitting.value = false
  }
}

function sourceUpdated(project: SourceProject) {
  if (detail.value) detail.value = { ...detail.value, project }
  updating.value = false
  notice.value = '已保存源码 v' + project.version + '。'
  void load(page.value)
}

function taskTitle(value: string) {
  const separator = value.indexOf('\n')
  return value.startsWith('整仓分析 · ') && separator >= 0 ? value.slice(separator + 1) : value
}

watch(() => props.id, () => {
  detail.value = null
  question.value = ''
  pending = undefined
  notice.value = ''
  launchError.value = ''
  updating.value = false
  submitting.value = false
  void load(0)
}, { immediate: true })
</script>

<template>
  <section>
    <RouterLink class="back" to="/source-projects">← 源码项目</RouterLink>
    <p v-if="error" class="source-error" role="alert">{{ error }}</p>
    <p v-if="loading && !detail" role="status">正在打开项目…</p>
    <template v-if="detail">
      <div class="section-heading project-heading">
        <div>
          <h2>{{ detail.project.name }}</h2>
          <p>
            源码 v{{ detail.project.version }} · {{ detail.project.fileCount.toLocaleString() }} 个文本文件
            · {{ detail.project.rootName }}
          </p>
        </div>
        <button v-if="!updating" type="button" class="secondary-button" @click="updating = true">更新源码</button>
      </div>
      <SourceProjectUpdate
        v-if="updating" :project-id="detail.project.id" :version="detail.project.version"
        @updated="sourceUpdated" @cancel="updating = false"
      />
      <div class="workspace-columns">
        <form class="panel task-form" @submit.prevent="launch">
          <h3>新建任务</h3>
          <label>问题或任务要求
            <textarea
              v-model="question" maxlength="32000" rows="6" :disabled="submitting"
              placeholder="例如，请按源码证据列出最值得优先升级的 3 项，说明涉及的业务流程和验证方法。" required
            />
          </label>
          <ResearchModelPicker v-model="modelChoice" :disabled="submitting" />
          <p class="task-hint">模型会收到回答此任务所需的源码片段。</p>
          <div>
            <button class="primary-button" type="submit" :disabled="submitting || !question.trim()">
              {{ submitting ? '正在提交…' : '启动任务' }}
            </button>
          </div>
          <p v-if="launchError" class="source-error" role="alert">{{ launchError }}</p>
          <p v-if="notice" role="status">{{ notice }}</p>
        </form>
        <section class="panel task-history" aria-labelledby="project-task-history">
          <header>
            <h3 id="project-task-history">任务历史</h3>
            <button type="button" class="text-button" :disabled="loading" @click="load(page)">刷新</button>
          </header>
          <ul v-if="detail.tasks.length">
            <li v-for="task in detail.tasks" :key="task.runId">
              <RouterLink :to="{ name: 'run-detail', params: { runId: task.runId } }">{{ taskTitle(task.question) }}</RouterLink>
              <p>{{ taskStatus[task.status] || task.status }} · 源码 v{{ task.version }} · {{ new Date(task.createdAt).toLocaleString('zh-CN') }}</p>
            </li>
          </ul>
          <p v-else>{{ loading ? '正在读取任务…' : '暂无任务。' }}</p>
          <nav v-if="page || detail.hasMore" aria-label="任务历史分页">
            <button type="button" class="secondary-button" :disabled="!page || loading" @click="load(page - 1)">上一页</button>
            <button type="button" class="secondary-button" :disabled="!detail.hasMore || loading" @click="load(page + 1)">下一页</button>
          </nav>
        </section>
      </div>
    </template>
  </section>
</template>

<style scoped>
.project-heading { margin-top: 12px; }
.workspace-columns { display: grid; grid-template-columns: minmax(0, 1.25fr) minmax(0, 1fr); gap: 16px; align-items: start; }
.task-form, .task-history { display: grid; gap: 14px; padding: 20px; }
.task-form h3, .task-history h3, .task-form p, .task-history p { margin: 0; }
.task-form label { display: grid; gap: 8px; }
.task-form textarea { min-width: 0; resize: vertical; border: 1px solid var(--line); border-radius: 8px; padding: 12px; background: var(--panel-soft); color: inherit; }
.task-history header, .task-history nav { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.task-history ul { display: grid; list-style: none; margin: 0; padding: 0; }
.task-history li { display: grid; gap: 5px; padding: 12px 0; border-top: 1px solid var(--line); }
.task-history li a { overflow-wrap: anywhere; }
.task-history p, .task-hint { color: var(--muted); font-size: .9rem; }
.source-error { color: var(--danger, #df7378); }
@media (max-width: 950px) {
  .workspace-columns { grid-template-columns: minmax(0, 1fr); }
}
</style>
