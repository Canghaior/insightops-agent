<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { displayTime, evidenceError } from '@/api/buildEvidence'
import { confirmGitChange, listGitBranches, listGitChanges, previewGitChange,
  type GitBranch, type GitChange, type GitPreview, type GitSelection } from '@/api/localExecution'

const props = defineProps<{ reportId: string; taskVersionId: string; runId: string;
  repositories: { id: string }[]; testSummary: string; testToolchain: string }>()
const repository = ref('')
const branch = ref('')
const branches = ref<GitBranch[]>([])
const changes = ref<GitChange[]>([])
const applying = ref(false)
const loadingBranches = ref(false)
const busy = ref(false)
const pending = ref('')
const error = ref('')
const message = ref('')
const preview = ref<{ result: GitPreview; requestId: string }>()
const short = (revision: string) => revision.slice(0, 12)
let branchQuery = 0

function resetPreview() { preview.value = undefined }

watch(repository, async selected => {
  const query = ++branchQuery
  branch.value = ''
  branches.value = []
  resetPreview()
  loadingBranches.value = !!selected
  error.value = ''
  if (!selected) return
  try {
    const result = await listGitBranches(props.reportId, props.taskVersionId, props.runId, selected)
    if (branchQuery === query) branches.value = result
  } catch (cause) {
    if (branchQuery === query) error.value = evidenceError(cause, '暂时无法读取所选仓库的本机分支。')
  } finally {
    if (branchQuery === query) loadingBranches.value = false
  }
})
watch(branch, resetPreview)

async function loadHistory() {
  try {
    changes.value = await listGitChanges(props.reportId, props.taskVersionId, props.runId)
  } catch (cause) { error.value = evidenceError(cause, '暂时无法读取应用记录。') }
}
onMounted(loadHistory)

async function showPreview(selection: GitSelection) {
  if (busy.value || !selection.repository || !selection.branch) return
  applying.value = true
  resetPreview()
  message.value = ''
  error.value = ''
  pending.value = selection.rollbackOf ? '正在预演撤销提交…' : '正在核对补丁与目标分支…'
  busy.value = true
  try {
    const result = await previewGitChange(props.reportId, props.taskVersionId, props.runId, selection)
    preview.value = { result, requestId: globalThis.crypto.randomUUID() }
  } catch (cause) { error.value = evidenceError(cause, 'Git 分支预览未完成。') }
  finally { busy.value = false }
}

async function confirm() {
  const selected = preview.value
  if (!selected || busy.value) return
  error.value = ''
  message.value = ''
  pending.value = selected.result.plan.rollbackOf ? '正在提交回滚…' : '正在提交到所选分支…'
  busy.value = true
  try {
    const result = await confirmGitChange(props.reportId, props.taskVersionId, props.runId, selected.requestId, selected.result.plan)
    changes.value = [...changes.value.filter(item => item.id !== result.id), result]
    if (result.state === 'REJECTED') error.value = result.message
    else message.value = result.message
    resetPreview()
    applying.value = false
  } catch (cause) { error.value = evidenceError(cause, '暂时无法确认 Git 操作，请核对应用记录。') }
  finally { busy.value = false }
}

function canRollback(item: GitChange) {
  return item.state === 'COMMITTED' && !item.plan.rollbackOf &&
    !changes.value.some(change => change.plan.rollbackOf === item.id && change.state !== 'REJECTED')
}

function status(item: GitChange) {
  if (item.state === 'PENDING') return '待核对 Git 结果'
  if (item.state === 'REJECTED') return '未提交'
  return item.plan.rollbackOf ? '已回滚' : '已应用'
}
</script>

<template>
  <section class="git-application" aria-label="Git 分支应用">
    <div v-if="!applying">
      <button type="button" class="secondary-button" :disabled="!repositories.length" @click="applying = true">
        应用到 Git 分支
      </button>
    </div>
    <form
      v-if="applying && !preview?.result.plan.rollbackOf" class="branch-form"
      @submit.prevent="showPreview({ repository, branch })"
    >
      <div class="branch-fields">
        <label>目标仓库
          <select v-model="repository" :disabled="busy" required>
            <option value="">选择登记仓库</option>
            <option v-for="item in repositories" :key="item.id" :value="item.id">{{ item.id }}</option>
          </select>
        </label>
        <label>目标 Git 分支
          <select v-model="branch" :disabled="busy || loadingBranches || !branches.length" required>
            <option value="">{{ loadingBranches ? '正在读取本机分支…' : '选择本机分支' }}</option>
            <option v-for="item in branches" :key="item.name" :value="item.name" :disabled="item.checkedOut">
              {{ item.name }} · {{ short(item.revision) }}{{ item.checkedOut ? ' · 已检出' : '' }}
            </option>
          </select>
        </label>
      </div>
      <p v-if="repository && branches.length && branches.every(item => item.checkedOut)" class="subtle">
        此仓库的本机分支正在被工作区检出。请选择可用的本机分支。
      </p>
      <div class="actions">
        <button type="submit" class="secondary-button" :disabled="busy || !branch">预览应用</button>
        <button type="button" class="text-button" :disabled="busy" @click="applying = false; resetPreview()">取消</button>
      </div>
    </form>

    <section v-if="preview" class="branch-preview" aria-label="Git 确认预览">
      <h6>{{ preview.result.plan.rollbackOf ? '回滚预览' : '应用预览' }}</h6>
      <p>
        {{ preview.result.plan.repository }} / <strong>{{ preview.result.plan.branch }}</strong>
        · 当前提交 <code>{{ short(preview.result.plan.revision) }}</code>
      </p>
      <p v-if="preview.result.plan.rollbackOf">确认后在该分支追加撤销提交。</p>
      <template v-else>
        <p>试改候选 · {{ testToolchain }} · {{ testSummary }}</p>
        <p>
          {{ preview.result.testedTree
            ? '目标起点的文件与试改起点一致。'
            : '目标起点有其他改动。本轮测试针对试改候选，请在目标分支复测。' }}
        </p>
      </template>
      <ul aria-label="目标分支将改动的文件">
        <li v-for="path in preview.result.paths" :key="path"><code>{{ path }}</code></li>
      </ul>
      <details>
        <summary>{{ preview.result.plan.rollbackOf ? '查看撤销补丁' : '查看目标分支累计补丁' }}</summary>
        <pre aria-label="Git 变更预览">{{ preview.result.diff }}</pre>
      </details>
      <div class="actions">
        <button type="button" class="send-button" :disabled="busy" @click="confirm">
          {{ preview.result.plan.rollbackOf ? '确认回滚' : '确认应用' }}
        </button>
        <button
          v-if="preview.result.plan.rollbackOf" type="button" class="text-button"
          :disabled="busy" @click="resetPreview(); applying = false"
        >
          取消回滚
        </button>
      </div>
    </section>
    <p v-if="busy" role="status">{{ pending }}</p>
    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="error" class="stream-error" role="alert">{{ error }}</p>
    <section v-if="changes.length" aria-label="Git 应用记录">
      <h6>Git 应用记录</h6>
      <ul class="branch-history">
        <li v-for="item in [...changes].reverse()" :key="item.id">
          <div><strong>{{ status(item) }}</strong> · {{ item.plan.repository }} / {{ item.plan.branch }} · {{ displayTime(item.recordedAt) }}</div>
          <p v-if="item.state === 'COMMITTED'"><code>{{ short(item.plan.revision) }}</code> → <code>{{ short(item.commit) }}</code></p>
          <p v-else>{{ item.message }}</p>
          <button
            v-if="canRollback(item)" type="button" class="secondary-button" :disabled="busy"
            @click="showPreview({ repository: item.plan.repository, branch: item.plan.branch, rollbackOf: item.id })"
          >
            预览回滚
          </button>
          <button v-if="item.state === 'PENDING'" type="button" class="text-button" :disabled="busy" @click="loadHistory">刷新应用记录</button>
        </li>
      </ul>
    </section>
  </section>
</template>

<style scoped>
.git-application, .branch-form, .branch-preview, label, .branch-history { display: grid; gap: .55rem; min-width: 0; }
.branch-fields { display: grid; grid-template-columns: repeat(auto-fit, minmax(12rem, 1fr)); gap: .65rem; }
select { width: 100%; min-width: 0; }
.actions { display: flex; flex-wrap: wrap; gap: .5rem; align-items: center; }
.branch-preview, .branch-history > li { border: 1px solid var(--border, var(--line)); border-radius: .5rem; padding: .7rem; }
.branch-preview p, .branch-history p, h6 { margin: 0; }
.branch-history { padding: 0; list-style: none; }
.branch-history button { margin-top: .4rem; }
pre { max-height: 20rem; overflow: auto; white-space: pre-wrap; overflow-wrap: anywhere; }
code { overflow-wrap: anywhere; }
</style>
