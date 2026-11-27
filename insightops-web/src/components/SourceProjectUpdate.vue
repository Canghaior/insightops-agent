<script setup lang="ts">
import { isAxiosError } from 'axios'
import { onBeforeUnmount, ref, shallowRef } from 'vue'

import {
  beginSourceProjectUpdate, publishSourceProjectUpdate, sourceProjectError, type SourceProject,
} from '@/api/repositoryProjects'
import { selectRepository, type RepositorySelection } from '@/utils/repositorySource'
import { createRepositoryUpload, transferRepositoryUpload, type RepositoryUpload } from '@/utils/repositoryUpload'

const props = defineProps<{ projectId: string; version: number }>()
const emit = defineEmits<{ updated: [project: SourceProject]; cancel: [] }>()

const selection = shallowRef<RepositorySelection | null>(null)
const busy = ref(false)
const progress = ref('')
const error = ref('')
const controller = new globalThis.AbortController()
let upload: RepositoryUpload | undefined

function discardUpload() {
  void upload?.batches.return(undefined).catch(() => undefined)
  upload = undefined
}

function chooseDirectory(event: globalThis.Event) {
  const input = event.target as globalThis.HTMLInputElement
  const files = Array.from(input.files ?? [])
  input.value = ''
  if (!files.length) return
  selection.value = null
  error.value = ''
  discardUpload()
  try {
    selection.value = selectRepository(files)
  } catch (reason) {
    error.value = sourceProjectError(reason, '无法读取所选目录。')
  }
}

async function updateSource() {
  if (!selection.value || busy.value) return
  busy.value = true
  error.value = ''
  progress.value = '正在读取新版源码…'
  const { projectId, version } = props
  const signal = controller.signal
  const draft = upload ?? createRepositoryUpload(selection.value)
  upload = draft
  try {
    await transferRepositoryUpload(draft,
      (id, rootName, uploadSignal) => beginSourceProjectUpdate(projectId, id, rootName, uploadSignal),
      signal, fileCount => { progress.value = '已导入 ' + fileCount.toLocaleString() + ' 个文本文件…' })
    if (signal.aborted) return
    progress.value = '正在保存源码版本…'
    const project = await publishSourceProjectUpdate(projectId, draft.id, draft.nextBatch, version, signal)
    if (!signal.aborted) emit('updated', project)
  } catch (reason) {
    if (signal.aborted) return
    if (draft.readFailed || (isAxiosError(reason) && reason.response?.status === 404)) discardUpload()
    error.value = sourceProjectError(reason, '无法保存源码版本，请重试。')
  } finally {
    busy.value = false
    progress.value = ''
  }
}

onBeforeUnmount(() => {
  controller.abort()
  discardUpload()
})
</script>

<template>
  <form class="panel source-update" @submit.prevent="updateSource">
    <h3>更新源码</h3>
    <p>选择包含新代码的项目目录。保存后，新任务会使用新版源码。</p>
    <div class="source-actions">
      <label class="secondary-button directory-picker">
        {{ selection ? '重新选择目录' : '选择新版目录' }}
        <input type="file" webkitdirectory multiple aria-label="选择新版项目目录" :disabled="busy" @change="chooseDirectory">
      </label>
      <button class="primary-button" type="submit" :disabled="busy || !selection">保存为新版本</button>
      <button class="text-button" type="button" @click="emit('cancel')">{{ busy ? '停止更新' : '取消' }}</button>
    </div>
    <p v-if="selection" role="status">{{ selection.rootName }} · {{ selection.files.length.toLocaleString() }} 个候选文件<span v-if="selection.ignored"> · 跳过 {{ selection.ignored.toLocaleString() }} 个文件</span></p>
    <p v-if="progress" role="status">{{ progress }}</p>
    <p v-if="error" class="source-error" role="alert">{{ error }}</p>
  </form>
</template>

<style scoped>
.source-update { display: grid; gap: 12px; padding: 18px; margin-bottom: 18px; }
.source-update h3, .source-update p { margin: 0; }
.source-update p { color: var(--muted); }
.source-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.directory-picker { position: relative; cursor: pointer; }
.directory-picker input { position: absolute; width: 1px; height: 1px; opacity: 0; }
.directory-picker:focus-within { outline: 2px solid var(--accent); outline-offset: 3px; }
.source-update .source-error { color: var(--danger, #df7378); }
</style>
