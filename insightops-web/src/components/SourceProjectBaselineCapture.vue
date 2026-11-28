<script setup lang="ts">
import { ref } from 'vue'
import { captureProjectBaseline, sourceProjectError, type SourceProjectBaseline } from '@/api/repositoryProjects'

const props = defineProps<{ projectId: string; sourceVersion: number }>()
const emit = defineEmits<{ saved: [baseline: SourceProjectBaseline]; cancel: [] }>()
const dependencyTree = ref('')
const mavenVersion = ref('')
const runtimeEvidence = ref('')
const focusDependencies = ref('')
const busy = ref(false)
const error = ref('')
let request: { id: string; evidence: string } | undefined

async function save() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  const fields = { sourceVersion: props.sourceVersion, dependencyTree: dependencyTree.value.trim(),
    mavenVersion: mavenVersion.value.trim(), runtimeEvidence: runtimeEvidence.value.trim(),
    focusDependencies: focusDependencies.value.split(/[\s,，]+/).filter(Boolean) }
  const evidence = JSON.stringify(fields)
  if (!request || request.evidence !== evidence) request = { id: globalThis.crypto.randomUUID(), evidence }
  try {
    const saved = await captureProjectBaseline(props.projectId, { requestId: request.id, ...fields })
    emit('saved', saved)
  } catch (reason) {
    error.value = sourceProjectError(reason, '保存运行基线失败，请核对资料后重试。')
  } finally { busy.value = false }
}
</script>

<template>
  <form class="baseline-capture" @submit.prevent="save">
    <label>Maven 版本输出
      <textarea v-model="mavenVersion" required :disabled="busy" rows="2" placeholder="粘贴 mvn -v 的实际输出" />
    </label>
    <label>已解析依赖树
      <textarea v-model="dependencyTree" required :disabled="busy" rows="4" placeholder="粘贴 dependency:tree 的输出" />
    </label>
    <label>运行环境取证
      <textarea v-model="runtimeEvidence" required :disabled="busy" rows="4" placeholder="填入 JDK、容器、数据库版本及其核对方法" />
    </label>
    <label>关注依赖（可选）
      <textarea v-model="focusDependencies" :disabled="busy" rows="2" placeholder="大型项目可填入 groupId:artifactId，用逗号或换行分隔" />
    </label>
    <div class="baseline-actions">
      <button class="primary-button" type="submit" :disabled="busy">{{ busy ? '正在保存…' : '保存运行基线' }}</button>
      <button class="text-button" type="button" :disabled="busy" @click="emit('cancel')">取消</button>
    </div>
    <p v-if="error" role="alert" class="baseline-error">{{ error }}</p>
  </form>
</template>

<style scoped>
.baseline-capture, label { display: grid; gap: 8px; }
.baseline-capture { gap: 14px; margin-top: 14px; }
.baseline-capture textarea { min-width: 0; padding: 10px; resize: vertical; color: inherit; background: var(--panel-soft); border: 1px solid var(--line); border-radius: 8px; }
.baseline-actions { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.baseline-error { color: var(--danger, #df7378); margin: 0; }
</style>
