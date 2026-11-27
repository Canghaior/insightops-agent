<script setup lang="ts">
import { isAxiosError } from 'axios'
import { onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { useRouter } from 'vue-router'

import { appendRepositoryBatch, beginRepositoryImport, launchRepositoryAnalysis } from '@/api/repositoryAnalysis'
import ResearchModelPicker from '@/components/ResearchModelPicker.vue'
import { repositoryBatches, selectRepository, type RepositorySelection } from '@/utils/repositorySource'

interface Submission {
  id: string
  batches: ReturnType<typeof repositoryBatches>
  started: boolean
  exhausted: boolean
  nextBatch: number
  fileCount: number
  pending?: globalThis.Blob
}

const router = useRouter()
const selection = shallowRef<RepositorySelection | null>(null)
const focus = ref('')
const modelChoice = ref('')
const busy = ref(false)
const message = ref('')
const error = ref('')
const submission = shallowRef<Submission | null>(null)
const controller = new globalThis.AbortController()
const signal = controller.signal

function discardSubmission() {
  void submission.value?.batches.return(undefined).catch(() => undefined)
  submission.value = null
}

onBeforeUnmount(() => {
  controller.abort()
  discardSubmission()
})
watch([selection, focus, modelChoice], discardSubmission)

function chooseDirectory(event: globalThis.Event) {
  const input = event.target as globalThis.HTMLInputElement
  error.value = ''
  selection.value = null
  try {
    selection.value = selectRepository(Array.from(input.files ?? []))
  } catch (reason) {
    error.value = reason instanceof Error ? reason.message : '无法读取所选目录。'
  } finally {
    input.value = ''
  }
}

async function launch() {
  const selected = selection.value
  if (!selected || busy.value) return
  busy.value = true
  error.value = ''
  try {
    message.value = '正在读取项目文件…'
    const draft: Submission = submission.value ?? {
      id: globalThis.crypto.randomUUID(), batches: repositoryBatches(selected), started: false,
      exhausted: false, nextBatch: 0, fileCount: 0,
    }
    submission.value = draft
    if (!draft.started) {
      await beginRepositoryImport(draft.id, selected.rootName, signal)
      draft.started = true
    }
    while (!signal.aborted && !draft.exhausted) {
      if (!draft.pending) {
        const next = await draft.batches.next().catch(reason => {
          discardSubmission()
          throw reason
        })
        if (next.done) {
          draft.exhausted = true
          break
        }
        draft.pending = next.value
      }
      const status = await appendRepositoryBatch(draft.id, draft.nextBatch, draft.pending, signal)
      draft.pending = undefined
      draft.nextBatch = status.nextBatch
      draft.fileCount = status.fileCount
      message.value = `已导入 ${draft.fileCount.toLocaleString()} 个文本文件，正在读取剩余文件…`
    }
    if (signal.aborted) return
    if (!draft.fileCount) throw new Error('这些文件里没有可读取的 UTF-8 文本。')
    message.value = `已导入 ${draft.fileCount.toLocaleString()} 个文本文件，正在启动分析…`
    const result = await launchRepositoryAnalysis(draft.id, {
      batchCount: draft.nextBatch, focus: focus.value.trim(), modelChoice: modelChoice.value,
    }, signal)
    if (!signal.aborted) await router.push({ name: 'run-detail', params: { runId: result.runId } })
  } catch (reason) {
    if (signal.aborted) return
    if (isAxiosError(reason)) {
      const status = reason.response?.status
      if (status === 404) discardSubmission()
      error.value = reason.response?.data?.message || (status === 413 ? '部署拒绝了这一批项目文件。'
        : status === 503 ? '当前后台研究队列不可用。' : '导入或启动暂时失败，点击开始整仓分析即可重试。')
    } else {
      error.value = reason instanceof Error ? reason.message : '无法读取项目文件。'
    }
  } finally {
    message.value = ''
    busy.value = false
  }
}
</script>

<template>
  <section class="repository-analysis">
    <div class="section-heading">
      <div>
        <h2>整仓分析</h2>
        <p>从一个项目目录分析模块职责、依赖和源码中的跨模块调用。结果会标注相关文件与行号。</p>
      </div>
    </div>
    <form class="panel repository-form" @submit.prevent="launch">
      <label>选择项目根目录
        <input type="file" webkitdirectory multiple :disabled="busy" @change="chooseDirectory">
      </label>
      <p v-if="selection" class="selection" role="status">
        <strong>{{ selection.rootName }}</strong> · {{ selection.files.length }} 个候选文件
        <span v-if="selection.ignored"> · 跳过 {{ selection.ignored }} 个文件</span>
      </p>
      <p class="hint">分批导入 UTF-8 文本。会跳过常见依赖、构建产物、运行日志、二进制文件、环境变量文件和密钥文件。</p>
      <label>希望重点分析什么（选填）
        <textarea
          v-model="focus" :disabled="busy" rows="3" maxlength="32000"
          placeholder="例如：从下单入口追踪到库存扣减，列出经过的模块、方法和源码位置。"
        />
      </label>
      <ResearchModelPicker v-model="modelChoice" :disabled="busy" />
      <p class="hint">启动分析后，所选研究模型会收到用于回答问题的源码片段。</p>
      <div class="launch">
        <button type="submit" class="primary-button" :disabled="busy || !selection">开始整仓分析</button>
        <span v-if="message" role="status">{{ message }}</span>
      </div>
      <p v-if="error" class="stream-error" role="alert">{{ error }}</p>
    </form>
  </section>
</template>

<style scoped>
.repository-analysis { max-width: 880px; }
.repository-form { display: grid; gap: 16px; padding: 24px; }
.repository-form label { display: grid; gap: 8px; }
.repository-form input, .repository-form textarea { color: inherit; }
.repository-form textarea { padding: 10px 12px; background: var(--panel-soft); border: 1px solid var(--line); border-radius: 8px; resize: vertical; }
.repository-form p { margin: 0; }
.hint { color: var(--muted); line-height: 1.5; }
.selection { overflow-wrap: anywhere; }
.launch { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; }
</style>
