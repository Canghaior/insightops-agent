<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { batchName, buildFileUrl, caseStatuses, reportBuildOverview, type BuildCounts, type ReportBuildOverview } from '@/api/buildEvidence'
import type { ResearchReport } from '@/api/reports'

const props = defineProps<{ report: ResearchReport; reviewAccess: 'closed' | 'checking' | 'open' | 'error'; revision: number }>()
const overview = ref<ReportBuildOverview>()
const loadFailed = ref(false)
let latestRequest = 0

async function loadBuilds() {
  const request = ++latestRequest
  overview.value = undefined
  loadFailed.value = false
  if (props.reviewAccess !== 'open') return
  try {
    const result = await reportBuildOverview(props.report.id)
    if (request === latestRequest) overview.value = result
  } catch { if (request === latestRequest) loadFailed.value = true }
}
watch(() => [props.report.id, props.reviewAccess, props.revision] as const, loadBuilds, { immediate: true })

function versionKey(value: string) {
  return value.trim().toLowerCase().replace(/^v(?=\d)/, '').replace(/[.-](release|final|ga)$/, '')
}
const endpoints = computed(() => {
  const research = props.report.research
  const referenced = new Set([...(research?.answer ?? '').matchAll(/\[(S\d+)\]/g)].map(match => match[1]))
  return [
    { label: '当前版', version: research?.inputs?.currentVersion ?? '' },
    { label: '目标版', version: research?.inputs?.targetVersion ?? '' },
  ].map(({ label, version }) => {
    const citations = research?.citations?.filter(citation => citation.versionLabel
      && versionKey(citation.versionLabel) === versionKey(version)) ?? []
    return { label, version, citations, cited: citations.find(citation => referenced.has(citation.label)) }
  })
})
const archiveOnly = computed(() => props.report.research?.inputs?.archiveEndpointsOnly === true)
const pending = computed(() => props.reviewAccess === 'checking' || (props.reviewAccess === 'open' && !overview.value && !loadFailed.value))
const total = (counts: BuildCounts) => counts.passed + counts.failures + counts.errors + counts.skipped
const buildLabel = (outcome: string | null) => outcome === 'FAILURE' ? '构建失败' : outcome === 'SUCCESS' ? '构建成功' : '构建状态待核对'
</script>

<template>
  <section class="upgrade-overview" aria-label="升级验收摘要">
    <article class="overview-card">
      <h4>资料覆盖</h4>
      <ul class="summary-list">
        <li v-for="endpoint in endpoints" :key="endpoint.label">
          <span>{{ endpoint.label }} <strong>{{ endpoint.version }}</strong></span>
          <a v-if="endpoint.cited" :href="endpoint.cited.url" target="_blank" rel="noreferrer">{{ endpoint.cited.label }} · 正文已引用</a>
          <small v-else>{{ endpoint.citations.length ? '已取得资料，正文引用待核对' : '缺少该版本来源' }}</small>
        </li>
      </ul>
      <p v-if="archiveOnly" class="subtle">本次检索官方归档的起止版本，中间变更待核对。</p>
      <p v-else-if="report.research?.evidenceQuality?.coverage?.external.missing" class="subtle">其余资料缺口见报告正文。</p>
    </article>

    <article class="overview-card">
      <h4>构建卡点</h4>
      <p v-if="pending" role="status" class="subtle">正在读取构建证据…</p>
      <p v-else-if="loadFailed || reviewAccess === 'error'" class="subtle">暂时无法读取构建证据。<button v-if="loadFailed" type="button" class="text-button" @click="loadBuilds">重试</button></p>
      <p v-else-if="!overview?.builds.length" class="subtle">此报告暂无关联的构建记录。</p>
      <ul v-else class="summary-list">
        <li v-for="build in overview.builds" :key="build.summary.id">
          <span>{{ batchName(build.summary) }} <strong :class="{ warning: build.outcome === 'FAILURE' }">{{ buildLabel(build.outcome) }}</strong></span>
          <small v-if="build.diagnostic">{{ build.diagnostic }}</small>
          <small v-if="build.outcome === 'FAILURE' && build.note">{{ build.note }}</small>
          <a v-if="build.logFileId && build.outcome === 'FAILURE'" :href="buildFileUrl(build.summary.reportId, build.summary.id, build.logFileId)">下载构建日志</a>
        </li>
      </ul>
    </article>

    <article class="overview-card">
      <h4>回归结果</h4>
      <p v-if="pending" class="subtle">正在读取用例结果…</p>
      <p v-else-if="loadFailed || reviewAccess === 'error'" class="subtle">暂时无法读取用例结果。</p>
      <p v-else-if="!overview?.builds.length" class="subtle">此报告暂无关联的回归结果。</p>
      <ul v-else class="summary-list">
        <li v-for="build in overview.builds" :key="build.summary.id">
          <span>{{ batchName(build.summary) }}</span>
          <template v-if="total(build.summary.counts)">
            <strong class="counts" :class="{ warning: build.summary.counts.failures + build.summary.counts.errors > 0 }">
              {{ build.summary.counts.passed }} 通过 · {{ build.summary.counts.failures + build.summary.counts.errors }} 未通过 · {{ build.summary.counts.skipped }} 跳过
            </strong>
            <ul v-if="build.noteworthy.length" class="regression-notes">
              <li v-for="(test, index) in build.noteworthy" :key="index">{{ test.name }} · {{ caseStatuses[test.status] }}</li>
            </ul>
          </template>
          <small v-else>{{ build.outcome === 'FAILURE' ? '构建失败，尚无回归结果' : '尚无用例结果' }}</small>
        </li>
      </ul>
    </article>
    <RouterLink
      v-if="overview?.reusedFromReportId" class="verification-link"
      :to="{ name: 'reports', query: { reportId: overview.reusedFromReportId }, hash: '#task-build-evidence' }"
    >
      沿用同一基线和版本范围的历史验证 · 查看原报告及原件
    </RouterLink>
    <a v-else-if="reviewAccess === 'open'" class="verification-link" href="#task-build-evidence">{{ overview?.hasMore ? '查看全部工程证据' : '查看验证记录与原件' }}</a>
  </section>
</template>

<style scoped>
.upgrade-overview { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 225px), 1fr)); gap: 12px; margin: 16px 0; }
.overview-card { min-width: 0; overflow-wrap: anywhere; padding: 14px; border: 1px solid var(--line); background: var(--panel-soft); border-radius: 10px; }
.overview-card h4 { margin: 0 0 10px; }
.overview-card p { margin: 10px 0 0; font-size: .84rem; }
.summary-list { display: grid; gap: 8px; margin: 0; padding: 0; list-style: none; }
.summary-list > li { display: grid; gap: 4px; font-size: .84rem; }
.summary-list > li + li { border-top: 1px solid var(--line); padding-top: 8px; }
.summary-list a, .summary-list small { font-size: .8rem; }
.summary-list small, .regression-notes { color: var(--muted); }
.warning { color: var(--warning); }
.counts { font-size: .81rem; }
.regression-notes { padding-left: 16px; margin: 0; font-size: .78rem; }
.verification-link { grid-column: 1 / -1; font-size: .83rem; }
</style>
