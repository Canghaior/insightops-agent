// @vitest-environment happy-dom
import { createApp, defineComponent, type App } from 'vue'
import { createMemoryHistory, createRouter } from 'vue-router'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { apiClient } from '@/api/client'
import SourceProjectView from './SourceProjectView.vue'

const original = apiClient.defaults.adapter
const stamp = '2026-11-28T00:00:00Z'
const project = { id: 'wms', name: 'JeeWMS', version: 1, fileCount: 4484 }
const baseline = { baselineId: 'baseline', systemId: 'system', capturedAt: stamp }
const runId = 'assessment'
const activity = { id: runId, runId, kind: 'UPGRADE', title: 'Spring MVC', status: 'CREATED', sourceVersion: 1,
  currentVersion: '4.0.9', targetVersion: '4.1.5', createdAt: stamp, reportId: null, trialReady: false }
let app: App | undefined
let host: HTMLElement | undefined

afterEach(() => {
  app?.unmount()
  host?.remove()
  apiClient.defaults.adapter = original
})

async function open(path: string) {
  const Empty = defineComponent({ render: () => null })
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/source-projects', name: 'source-projects', component: Empty },
    { path: '/source-projects/:id', name: 'source-project', component: SourceProjectView, props: true },
    { path: '/runs/:runId', name: 'run-detail', component: Empty },
    { path: '/upgrade-assessment', name: 'upgrade-assessment', component: Empty },
  ] })
  await router.push(path)
  host = document.createElement('div')
  document.body.appendChild(host)
  app = createApp(SourceProjectView, { id: 'wms' }).use(router)
  app.mount(host)
  return router
}

const visible = (value: string) => vi.waitFor(() => expect(host?.textContent).toContain(value))
const button = (label: string) => [...host!.querySelectorAll('button')].find(el => el.textContent?.trim() === label)!

describe('源码项目工作台', () => {
  it('keeps a launched upgrade in its project and follows real workflow stages', async () => {
    let stage = 'CREATED'
    const node = { id: 'node', logicalNodeId: 'current_docs', toolName: 'knowledge_hybrid_search', status: 'PENDING' }
    const client = apiClient.defaults
    client.adapter = async config => {
      let data: unknown
      switch (config.url) {
        case '/repository-projects/wms': data = { project, baseline }; break
        case '/repository-projects/wms/upgrade-profile':
          data = { ...baseline, sourceVersion: 1, systemRevision: 1, java: { version: '8' },
            components: [{ id: 'spring', label: 'Spring MVC', current: { version: '4.0.9' }, targets: ['4.1.5'] }] }
          break
        case '/research-models': data = { defaultLabel: 'Astra', options: [] }; break
        case '/repository-projects/wms/upgrade-runs': data = { runId }; break
        case '/repository-projects/wms/activity/assessment': data = activity; break
        case '/runs/assessment': data = { status: stage, answer: null, toolCalls: [] }; break
        case '/agent-workflows/runs/assessment': data = { nodes: [{ ...node, status: stage === 'RUNNING' ? 'SUCCEEDED' : 'PENDING' }] }; break
        default: throw new Error('Unexpected request ' + config.url)
      }
      return { config, data: { data }, headers: {}, status: 200, statusText: 'OK' }
    }
    const router = await open('/source-projects/wms?tab=upgrade')
    await visible('Spring MVC')
    button('确认目标版本并运行').click()
    await visible('排队中')
    expect(router.currentRoute.value.fullPath).toBe('/source-projects/wms?tab=upgrade&entry=assessment')
    stage = 'RUNNING'
    await vi.waitFor(() => expect(host?.textContent).toContain('正在生成评估结论'), { timeout: 4500 })
    expect(host?.textContent).toContain('当前版本资料')
    expect(host?.querySelector('nav[aria-label="项目操作"] a[aria-current="page"]')?.textContent).toBe('升级评估')
  })

  it('restores a project report directly using the scoped record without loading the global report center', async () => {
    const called: string[] = []
    apiClient.defaults.adapter = async config => {
      const url = config.url ?? ''
      called.push(url)
      const data: Record<string, unknown> = {
        '/repository-projects/wms': { project, baseline },
        '/repository-projects/wms/activity/assessment': { ...activity, reportId: 'saved-report', trialReady: true },
        '/reports/saved-report': { id: 'saved-report', reportType: 'RESEARCH', title: 'JeeWMS 保存的评估',
          markdown: '# 原报告', periodStart: stamp, periodEnd: stamp, itemCount: 1 },
      }
      if (!(url in data)) throw new Error('Unexpected request ' + url)
      return { config, data: { data: data[url] }, headers: {}, status: 200, statusText: 'OK' }
    }
    await open('/source-projects/wms?tab=reports&entry=assessment')
    await visible('JeeWMS 保存的评估')
    expect(called).not.toContain('/reports')
    expect(called).not.toContain('/delivery-channels')
    const trial = [...host!.querySelectorAll('a')].find(el => el.textContent?.trim() === '基于此报告试改')
    expect(trial?.getAttribute('href')).toBe('/source-projects/wms?tab=trial&entry=assessment')
  })
})
