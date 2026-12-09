<script setup lang="ts">
import { computed, ref } from 'vue'
import { displayTime, evidenceError } from '@/api/buildEvidence'
import { confirmWorktreeChange, fetchWorktreeSettings, previewWorktreeChange, setWorktreeTarget,
  type WorktreePreview, type WorktreeSettings } from '@/api/localExecution'

const props = defineProps<{ reportId: string; taskVersionId: string; runId: string }>()
const args = () => [props.reportId, props.taskVersionId, props.runId] as const
const opened = ref(false)
const settings = ref<WorktreeSettings>()
const editing = ref(false)
const directory = ref('')
const preview = ref<WorktreePreview>()
const progress = ref('')
const error = ref('')
const busy = computed(() => Boolean(progress.value))
const pending = computed(() => preview.value?.files.filter(file => file.pending).length ?? 0)

async function perform(message: string, fallback: string, action: () => Promise<void>) {
  if (busy.value) return
  error.value = ''
  progress.value = message
  try { await action() }
  catch (cause) { error.value = evidenceError(cause, fallback) }
  finally { progress.value = '' }
}

async function open() {
  opened.value = true
  await perform('正在读取原目录关联…', '暂时无法读取原目录关联。', async () => {
    settings.value = await fetchWorktreeSettings(...args())
    if (!settings.value.target && settings.value.canSetTarget) editTarget()
  })
}

function editTarget() {
  preview.value = undefined
  directory.value = settings.value?.target?.directory ?? ''
  editing.value = true
  error.value = ''
}

async function saveTarget(value: string | null) {
  await perform('正在保存原目录关联…', '暂时无法保存原目录关联。', async () => {
    settings.value = await setWorktreeTarget(...args(), value)
    preview.value = undefined
    editing.value = !settings.value.target
    directory.value = settings.value.target?.directory ?? ''
  })
}

async function showPreview() {
  preview.value = undefined
  await perform('正在核对试改补丁和原目录文件…', '暂时无法预览原目录改动。', async () => {
    preview.value = await previewWorktreeChange(...args())
  })
}

async function confirm() {
  const selected = preview.value
  if (!selected || !settings.value) return
  await perform('正在将补丁写入原项目目录…', '暂时无法确认写入结果，请重试或查看应用记录。', async () => {
    const receipt = await confirmWorktreeChange(...args(), selected.previewId)
    if (settings.value) settings.value.lastApplication = receipt
    preview.value = undefined
  })
}
</script>

<template>
  <section class="worktree-application" aria-label="原目录应用">
    <div v-if="!opened">
      <button class="secondary-button" type="button" @click="open">应用到原目录</button>
    </div>
    <template v-else>
      <div class="actions">
        <h6>应用到原目录</h6>
        <button class="text-button" type="button" :disabled="busy" @click="opened = false; preview = undefined">收起</button>
      </div>
      <template v-if="settings">
        <form v-if="editing" class="target-form" @submit.prevent="saveTarget(directory.trim())">
          <label>原项目 Git 根目录
            <input v-model="directory" placeholder="D:\你的项目" required maxlength="1024" :disabled="busy" />
          </label>
          <p class="hint">同一个登记仓库的后续试改会使用此目录。</p>
          <div class="actions">
            <button class="secondary-button" type="submit" :disabled="busy || !directory.trim()">保存关联</button>
            <button v-if="settings.target" class="text-button" type="button" :disabled="busy" @click="editing = false">取消更换</button>
            <button v-if="settings.target" class="text-button" type="button" :disabled="busy" @click="saveTarget(null)">解除关联</button>
          </div>
        </form>
        <template v-else-if="settings.target">
          <p>目标目录 <code>{{ settings.target.directory }}</code></p>
          <div class="actions">
            <button class="secondary-button" type="button" :disabled="busy" @click="showPreview">预览原目录改动</button>
            <button v-if="settings.canSetTarget" class="text-button" type="button" :disabled="busy" @click="editTarget">更换目录</button>
          </div>
        </template>
        <p v-else class="hint">请由 InsightOps 系统管理员关联原项目目录。</p>
        <section v-if="preview" class="preview" aria-label="原目录改动预览">
          <p>目标目录 <code>{{ preview.directory }}</code></p>
          <ul>
            <li v-for="file in preview.files" :key="file.path">
              {{ file.pending ? (file.added ? '新增' : '修改') : '已包含改动' }} · <code>{{ file.path }}</code>
            </li>
          </ul>
          <details>
            <summary>查看通过测试的补丁</summary>
            <pre aria-label="原目录补丁">{{ preview.diff }}</pre>
          </details>
          <p v-if="pending" class="hint">确认后将写入 {{ pending }} 个文件，改动会出现在原项目的 Git 工作区。</p>
          <p v-else class="hint">目标目录已包含本次试改补丁。</p>
          <div class="actions">
            <button v-if="pending" class="send-button" type="button" :disabled="busy" @click="confirm">确认写入原目录</button>
            <button class="text-button" type="button" :disabled="busy" @click="preview = undefined">关闭预览</button>
          </div>
        </section>
        <section v-if="settings.lastApplication" class="receipt" role="status">
          <p>
            <strong>{{ settings.lastApplication.changedPaths.length ? '已写入原项目' : '原项目已包含补丁' }}</strong>
            · {{ displayTime(settings.lastApplication.recordedAt) }}
          </p>
          <p><code>{{ settings.lastApplication.directory }}</code></p>
          <ul v-if="settings.lastApplication.changedPaths.length">
            <li v-for="path in settings.lastApplication.changedPaths" :key="path"><code>{{ path }}</code></li>
          </ul>
        </section>
      </template>
      <p v-if="progress" role="status">{{ progress }}</p>
      <p v-if="error" class="stream-error" role="alert">{{ error }}</p>
      <button v-if="!settings && error" class="secondary-button" type="button" :disabled="busy" @click="open">重试</button>
    </template>
  </section>
</template>

<style scoped>
.worktree-application, .target-form, .preview, .receipt, label { display: grid; gap: .55rem; min-width: 0; }
.worktree-application p, .worktree-application h6 { margin: 0; }
.actions { display: flex; flex-wrap: wrap; gap: .5rem; align-items: center; }
.target-form input { width: min(100%, 38rem); }
.preview, .receipt { border: 1px solid var(--border, var(--line)); border-radius: .5rem; padding: .7rem; }
.hint, code { overflow-wrap: anywhere; }
.hint { font-size: .875rem; }
ul { margin: 0; padding-inline-start: 1.25rem; }
pre { max-height: 20rem; overflow: auto; white-space: pre-wrap; overflow-wrap: anywhere; }
</style>
