<script setup lang="ts">
import { isAxiosError } from 'axios'
import { onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { useRouter } from 'vue-router'

import { launchRepositoryAnalysis } from '@/api/repositoryAnalysis'
import ResearchModelPicker from '@/components/ResearchModelPicker.vue'
import { packRepository, selectRepository, type RepositorySelection } from '@/utils/repositorySource'

const router = useRouter()
const selection = shallowRef<RepositorySelection | null>(null)
const focus = ref('')
const modelChoice = ref('')
const busy = ref(false)
const message = ref('')
const error = ref('')
const submission = shallowRef<{ requestId: string; source: globalThis.Blob } | null>(null)
let active = true

onBeforeUnmount(() => { active = false })
watch([selection, focus, modelChoice], () => { submission.value = null })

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
    if (!submission.value) {
      message.value = '正在整理项目文本…'
      submission.value = { requestId: globalThis.crypto.randomUUID(), source: await packRepository(selected) }
    }
    if (!active) return
    message.value = '正在上传快照并启动分析…'
    const result = await launchRepositoryAnalysis({
      ...submission.value, rootName: selected.rootName, focus: focus.value.trim(), modelChoice: modelChoice.value,
    })
    if (active) await router.push({ name: 'run-detail', params: { runId: result.runId } })
  } catch (reason) {
    if (isAxiosError(reason)) {
      const status = reason.response?.status
      error.value = reason.response?.data?.message || (status === 413 ? '当前部署拒绝了过大的项目快照。'
        : status === 503 ? '当前后台研究队列不可用。' : '未能启动分析。可以用同一项目重试。')
    } else {
      error.value = reason instanceof Error ? reason.message : '未能准备项目快照。'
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
      <p class="hint">导入 UTF-8 文本。会跳过常见依赖、构建产物、二进制文件、环境变量文件和密钥文件。</p>
      <label>希望重点分析什么（选填）
        <textarea
          v-model="focus" :disabled="busy" rows="3" maxlength="1000"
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
