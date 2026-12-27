<script setup lang="ts">
import { onUnmounted, ref } from 'vue'
import { apiClient } from '@/api/client'

const props = defineProps<{ version: string }>()
const emit = defineEmits<{ refresh: [] }>()
interface Device { id: string; label: string; online: boolean; version?: string; stage?: string; active: boolean }
const labels: Record<string, string> = {
  CLAIM: '已领取', BASELINE: '基线测试', PROPOSE: '生成修改', TEST: '候选测试',
  RETRY: '重试修改', REVIEW: '待本机复核', FAILED: '执行受阻',
}
const devices = ref<Device[]>([])
const error = ref('')
const loading = ref(false)
const active = ref(false)
const removing = ref('')
let timer: number | undefined
let generation = 0
async function refresh() {
  const token = ++generation
  globalThis.window.clearTimeout(timer)
  loading.value = true
  try {
    const { data } = await apiClient.get<{ data: Device[] }>('/desktop-executors')
    if (token !== generation) return
    const wasRunning = devices.value.some(d => d.version === props.version && d.active)
    devices.value = data.data
    if (wasRunning && !devices.value.some(d => d.version === props.version && d.active)) emit('refresh')
    error.value = ''
  } catch {
    if (token === generation) error.value = '未能刷新设备。请确认工作区权限和服务器版本。'
  } finally {
    if (token === generation) {
      loading.value = false
      if (active.value) timer = globalThis.window.setTimeout(refresh, 5000)
    }
  }
}
function stop() {
  ++generation
  globalThis.window.clearTimeout(timer)
  active.value = false
  removing.value = ''
}
function toggle(event: globalThis.Event) {
  if (!(event.target as globalThis.HTMLDetailsElement).open) return stop()
  active.value = true
  void refresh()
}
async function disconnect(id: string) {
  try {
    await apiClient.post('/desktop-executors/' + encodeURIComponent(id) + '/disconnect', {})
    removing.value = ''
    if (active.value) await refresh()
  } catch { error.value = '断开失败，请刷新后重试。' }
}
onUnmounted(stop)
</script>

<template>
  <details class="desktop" @toggle="toggle">
    <summary>桌面执行器 · 设备与进度</summary>
    <p class="subtle">打开电脑上的图形执行器，登录同一工作区后选择任务。展开时每 5 秒刷新。</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-else-if="!devices.length" role="status">{{ loading ? '正在读取设备…' : '当前账号还没有连接设备。' }}</p>
    <div v-for="d in devices" :key="d.id" class="row">
      <strong>{{ d.label }}</strong>
      <span>{{ d.online ? '在线' : '离线' }}</span>
      <span role="status">{{ !d.version ? '空闲' : !d.active ? '任务连接已过期' : d.version === version ? labels[d.stage ?? ''] : '正在处理其他任务' }}</span>
      <button v-if="removing !== d.id" class="text-button" type="button" @click="removing = d.id">断开</button>
      <template v-else>
        <span>断开将释放任务。已启动的本机测试可能继续运行。</span>
        <button class="text-button" type="button" @click="disconnect(d.id)">确认断开</button>
        <button class="text-button" type="button" @click="removing = ''">取消</button>
      </template>
    </div>
  </details>
</template>

<style scoped>
.desktop { padding: 12px 16px; border: 1px solid currentColor; border-radius: 10px; margin-block: 12px; }
summary { cursor: pointer; font-weight: 600; }
.row { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; padding-block: 6px; overflow-wrap: anywhere; }
</style>
