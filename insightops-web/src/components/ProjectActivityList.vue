<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { getProjectActivity, sourceProjectError, type ProjectActivity, type ProjectActivityPage, type ProjectActivityView } from '@/api/repositoryProjects'
import { activityKinds, activityStatus, activityTab, activityTitle, projectLocation } from '@/utils/projectWorkspace'

const props = defineProps<{ projectId: string; view: ProjectActivityView }>()
const page = ref(0)
const result = ref<ProjectActivityPage>()
const error = ref('')
const loading = ref(false)
let sequence = 0
const heading = computed(() => props.view === 'HISTORY' ? '运行历史'
  : props.view === 'REPORTS' ? '项目报告' : '选择试改依据')
const empty = computed(() => props.view === 'HISTORY' ? '这个项目还没有运行记录。'
  : props.view === 'REPORTS' ? '完成问答或评估后，可将结果保存到项目报告。'
    : '完成并保存项目决策评估或符合条件的升级评估后，可在这里发起试改。')

async function load(target: number) {
  const request = ++sequence
  loading.value = true
  error.value = ''
  try {
    const data = await getProjectActivity(props.projectId, props.view, target)
    if (request !== sequence) return
    result.value = data
    page.value = target
  } catch (reason) {
    if (request === sequence) error.value = sourceProjectError(reason, '项目记录暂时无法读取。')
  } finally {
    if (request === sequence) loading.value = false
  }
}

function destination(entry: ProjectActivity) {
  const tab = props.view === 'REPORTS' ? 'reports' : props.view === 'TRIAL_REPORTS' ? 'trial' : activityTab(entry)
  return projectLocation(props.projectId, tab, entry.id)
}

watch(() => [props.projectId, props.view], () => { result.value = undefined; void load(0) }, { immediate: true })
onUnmounted(() => { sequence++ })
</script>

<template>
  <section class="panel project-records" :aria-label="heading">
    <header>
      <h3>{{ heading }}</h3>
      <button type="button" class="text-button" :disabled="loading" @click="load(page)">刷新记录</button>
    </header>
    <p v-if="error" role="alert" class="stream-error">{{ error }}</p>
    <p v-else-if="loading && !result" role="status">正在读取项目记录…</p>
    <p v-else-if="!result?.items.length" class="subtle">{{ empty }}</p>
    <ul v-if="result?.items.length">
      <li v-for="entry in result.items" :key="entry.id">
        <div class="record-content">
          <RouterLink :to="destination(entry)">{{ view === 'HISTORY' ? activityTitle(entry) : entry.reportTitle || activityTitle(entry) }}</RouterLink>
          <span class="record-meta">
            {{ activityKinds[entry.kind] }}<template v-if="entry.sourceVersion"> · 源码 v{{ entry.sourceVersion }}</template>
            · {{ new Date(entry.createdAt).toLocaleString('zh-CN') }}
          </span>
        </div>
        <div class="record-actions">
          <span v-if="view === 'HISTORY'" class="status-pill" :class="'status-' + entry.status.toLowerCase()">{{ activityStatus(entry.status) }}</span>
          <RouterLink
            v-if="view === 'HISTORY' && entry.reportId" class="secondary-button"
            :to="projectLocation(projectId, 'reports', entry.runId)"
          >
            查看报告
          </RouterLink>
          <RouterLink
            v-if="view === 'REPORTS' && entry.trialReady" class="secondary-button"
            :to="projectLocation(projectId, 'trial', entry.id)"
          >
            基于此报告试改
          </RouterLink>
        </div>
      </li>
    </ul>
    <nav v-if="page || result?.hasMore" aria-label="项目记录分页">
      <button type="button" class="secondary-button" :disabled="!page || loading" @click="load(page - 1)">上一页</button>
      <button type="button" class="secondary-button" :disabled="!result?.hasMore || loading" @click="load(page + 1)">下一页</button>
    </nav>
  </section>
</template>

<style scoped>
.project-records { padding: 20px; }
.project-records header, .project-records li, .project-records nav { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.project-records h3 { margin: 0; }
.project-records ul { padding: 0; margin: 14px 0 0; list-style: none; }
.project-records li { padding: 13px 0; border-top: 1px solid var(--line); }
.record-content { display: grid; gap: 5px; min-width: 0; overflow-wrap: anywhere; }
.record-content a { font-weight: 650; }
.record-meta { color: var(--muted); font-size: .86rem; }
.record-actions { display: flex; align-items: center; flex: 0 0 auto; gap: 8px; }
.project-records nav { margin-top: 16px; }
@media (max-width: 660px) {
  .project-records li { flex-direction: column; align-items: flex-start; }
}
</style>
