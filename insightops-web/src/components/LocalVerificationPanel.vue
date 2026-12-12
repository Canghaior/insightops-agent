<script setup lang="ts">
import type { LocalVerification, VerificationState } from '@/api/localExecution'

defineProps<{ gate: LocalVerification }>()
const labels: Record<VerificationState, string> = { NOT_RUN: '未运行', BLOCKED: '受阻', FAILED: '失败', PASSED: '通过' }
const stages = { STARTUP: '启动', HTTP: 'HTTP', BUSINESS: '业务验证' }
const columns = ['compile', 'tests', 'startup', 'http', 'business', 'status'] as const
</script>

<template>
  <section aria-label="分层验证" class="verification">
    <h4>任务验证 · <span :data-state="gate.status">{{ labels[gate.status] }}</span></h4>
    <p>要求验证至{{ stages[gate.required] }}。{{ gate.reason }}。</p>
    <p class="hint">下表为固定回放。对照组仅供比较。候选测试通过不代表应用可用。</p>
    <div v-if="gate.rows.length" class="scroll">
      <table>
        <thead><tr><th>回放与实测值</th><th>编译</th><th>测试</th><th>启动</th><th>HTTP</th><th>业务</th><th>结论</th></tr></thead>
        <tbody>
          <tr v-for="row in gate.rows" :key="row.observation.sampleId">
            <th scope="row">
              <details>
                <summary>{{ row.observation.candidate ? '候选' : '对照' }} · {{ row.observation.label }}</summary>
                <code>{{ row.observation.sampleId }} · {{ row.observation.sourceRevision.slice(0, 10) }}</code>
                <p v-if="row.reason">{{ row.reason }}</p>
                <p v-for="(value, key) in row.observation.runtime?.measurements" :key="key">{{ key }} · {{ value }}</p>
                <p v-for="(ok, name) in row.observation.runtime?.checks" :key="name">{{ ok ? '通过' : '失败' }} · {{ name }}</p>
              </details>
            </th>
            <td v-for="key in columns" :key="key" :data-state="row[key]">
              {{ labels[row[key]] }}<small v-if="key === 'http' && row.observation.runtime?.httpCode"> {{ row.observation.runtime.httpCode }}</small>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <p class="digest">证据 SHA-256 · <code>{{ gate.evidenceSha256 }}</code></p>
  </section>
</template>

<style scoped>
.verification { min-width: 0; margin: 1rem 0; padding: .9rem; border: 1px solid #c9d6e3; border-radius: .6rem; background: #f9fbfd; color: #20364a; }
h4, p { margin: 0 0 .45rem; }
.hint, .digest, details p, code { font-size: .82rem; color: #4b6176; overflow-wrap: anywhere; }
.digest { margin: .65rem 0 0; }
.scroll { overflow-x: auto; }
table { border-collapse: collapse; width: 100%; font-size: .87rem; }
th, td { padding: .55rem .4rem; border-bottom: 1px solid #dde6ee; white-space: nowrap; text-align: center; }
th:first-child { text-align: left; min-width: 12rem; white-space: normal; }
summary { cursor: pointer; }
details p { font-weight: 400; margin: .3rem 0; }
[data-state="FAILED"] { color: #a52c27; font-weight: 650; }
[data-state="BLOCKED"] { color: #895508; }
[data-state="PASSED"] { color: #09674e; }
[data-state="NOT_RUN"] { color: #566477; }
</style>
