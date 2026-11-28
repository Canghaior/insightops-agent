<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { isAxiosError } from 'axios'
import ResearchModelPicker from '@/components/ResearchModelPicker.vue'
import { originalUrl } from '@/api/engineeringBaselines'
import { launchProjectUpgrade, projectUpgradeProfile, sourceProjectError, type ProjectUpgradeProfile } from '@/api/repositoryProjects'
import { projectLocation } from '@/utils/projectWorkspace'

const props = defineProps<{ id: string; embedded?: boolean }>()
const emit = defineEmits<{ started: [runId: string] }>()
const router = useRouter()
const profile = ref<ProjectUpgradeProfile>()
const componentId = ref('')
const target = ref('')
const modelChoice = ref('')
const loading = ref(true)
const submitting = ref(false)
const stale = ref(false)
const error = ref('')
const selected = computed(() => profile.value?.components.find(component => component.id === componentId.value))
const advanced = computed(() => profile.value && ({ name: 'upgrade-assessment', query: {
  systemId: profile.value.systemId, baselineId: profile.value.baselineId, sourceProjectId: props.id,
} }))
let generation = 0
let attempt: { key: string; id: string } | undefined

watch(componentId, () => {
  const targets = selected.value?.targets ?? []
  target.value = targets.length === 1 ? targets[0]! : ''
})

async function load() {
  const current = ++generation
  loading.value = true
  submitting.value = false
  stale.value = false
  error.value = ''
  profile.value = undefined
  componentId.value = ''
  target.value = ''
  try {
    const data = await projectUpgradeProfile(props.id)
    if (current !== generation) return
    profile.value = data
    componentId.value = data.components[0]?.id ?? ''
  } catch (reason) {
    if (current === generation) error.value = sourceProjectError(reason, '无法载入项目运行基线。')
  } finally { if (current === generation) loading.value = false }
}

async function launch() {
  const data = profile.value
  if (!data?.java || !selected.value || !target.value.trim() || loading.value || submitting.value || stale.value) return
  const current = generation
  const payload = { sourceVersion: data.sourceVersion, systemRevision: data.systemRevision, baselineId: data.baselineId,
    componentId: selected.value.id, targetVersion: target.value.trim(), ...(modelChoice.value && { modelChoice: modelChoice.value }) }
  const key = JSON.stringify([props.id, payload])
  if (attempt?.key !== key) attempt = { key, id: globalThis.crypto.randomUUID() }
  submitting.value = true
  error.value = ''
  try {
    const result = await launchProjectUpgrade(props.id, { ...payload, requestId: attempt.id })
    if (current !== generation) return
    if (props.embedded) emit('started', result.runId)
    else await router.push(projectLocation(props.id, 'upgrade', result.runId))
  } catch (reason) {
    if (current !== generation) return
    stale.value = isAxiosError(reason) && reason.response?.status === 409
    error.value = sourceProjectError(reason, '升级评估启动失败，请核对目标版本后重试。')
  } finally { if (current === generation) submitting.value = false }
}

watch(() => props.id, load, { immediate: true })
onUnmounted(() => { generation++ })
</script>

<template>
  <section class="project-upgrade">
    <RouterLink v-if="!embedded" class="back" :to="projectLocation(id, 'upgrade')">← 返回源码项目</RouterLink>
    <p v-if="loading" role="status" class="subtle">正在读取运行基线…</p>
    <p v-if="error" class="stream-error" role="alert">{{ error }}</p>
    <button v-if="stale || (error && !profile)" class="secondary-button" type="button" @click="load">重新读取基线</button>
    <form v-if="profile && selected && profile.java" class="panel upgrade-form" @submit.prevent="launch">
      <h3>升级评估</h3>
      <div class="upgrade-fields">
        <label>组件
          <select v-model="componentId" :disabled="submitting">
            <option v-for="item in profile.components" :key="item.id" :value="item.id">{{ item.label }}</option>
          </select>
        </label>
        <div><span class="field-label">当前版本</span><strong>{{ selected.current.version }}</strong></div>
        <div><span class="field-label">JDK</span><strong>{{ profile.java.version }}</strong></div>
      </div>
      <details class="evidence-origin">
        <summary>预填依据 · 源码 v{{ profile.sourceVersion }}</summary>
        <ul>
          <li v-for="(value, index) in [selected.current, profile.java]" :key="index">
            {{ value.evidence }} · <a :href="originalUrl(profile.systemId, profile.baselineId, value.path)">{{ value.path }} 第 {{ value.line }} 行</a>
          </li>
        </ul>
      </details>
      <label class="target">目标版本
        <select v-if="selected.targets.length" v-model="target" :disabled="submitting" required aria-describedby="target-note">
          <option value="" disabled>选择一个目标版本</option>
          <option v-for="version in selected.targets" :key="version" :value="version">{{ version }}</option>
        </select>
        <input v-else v-model.trim="target" :disabled="submitting" required maxlength="80" placeholder="例如 4.1.5.RELEASE" />
      </label>
      <p v-if="selected.targets.length" id="target-note" class="subtle">可选版本来自已归档的官方发布说明。</p>
      <div class="upgrade-actions">
        <button class="primary-button" type="submit" :disabled="submitting || stale || !target.trim()">
          {{ submitting ? '正在启动…' : '确认目标版本并运行' }}
        </button>
        <RouterLink v-if="advanced" class="text-button" :to="advanced">完整表单</RouterLink>
      </div>
      <details class="model-options"><summary>研究模型</summary><ResearchModelPicker v-model="modelChoice" :disabled="submitting" /></details>
    </form>
    <div v-else-if="profile" class="panel upgrade-form">
      <p>{{ profile.components.length ? '这份基线没有可识别的 JDK 记录。' : '这份基线暂未匹配到已关注的组件和实际版本。' }}</p>
      <RouterLink v-if="advanced" class="secondary-button" :to="advanced">打开完整表单</RouterLink>
    </div>
  </section>
</template>

<style scoped>
.project-upgrade { max-width: 900px; }
.upgrade-form { display: grid; gap: 16px; padding: 22px; }
.upgrade-form h3 { margin: 0; }
.upgrade-fields { display: grid; grid-template-columns: minmax(0, 1.4fr) repeat(2, minmax(0, 1fr)); gap: 14px; align-items: center; }
.upgrade-fields label, .target { display: grid; gap: 7px; min-width: 0; }
.upgrade-fields > div { border: 1px solid var(--line); border-radius: 10px; padding: 10px 12px; overflow-wrap: anywhere; }
.field-label { display: block; color: var(--muted); font-size: .85rem; margin-bottom: 6px; }
.upgrade-form select, .upgrade-form input { background: var(--panel-soft); color: inherit; border: 1px solid var(--line); border-radius: 8px; padding: 9px 11px; }
.upgrade-form :is(select, input):focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.evidence-origin, .model-options { color: var(--muted); font-size: .9rem; }
summary { cursor: pointer; }
.upgrade-actions { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; }
.target { max-width: 420px; }
.upgrade-form p { margin: 0; }
@media (max-width: 600px) {
  .upgrade-fields { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .upgrade-fields label { grid-column: 1 / -1; }
}
</style>
