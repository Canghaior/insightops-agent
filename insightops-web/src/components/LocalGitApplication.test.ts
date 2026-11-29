// @vitest-environment happy-dom
import { createApp, nextTick } from 'vue'
import { expect, it } from 'vitest'
import { apiClient } from '@/api/client'
import LocalGitApplication from './LocalGitApplication.vue'

it.each(['Java / Maven', 'Python / pytest', 'C / C++ · CMake / CTest'])(
  'confirms the %s preview and records application and rollback separately', async (testToolchain) => {
  const original = apiClient.defaults.adapter
  const host = document.createElement('div')
  document.body.appendChild(host)
  const app = createApp(LocalGitApplication, { reportId: 'report', taskVersionId: 'task', runId: 'run',
    repositories: [{ id: 'sample' }], testSummary: '4 通过', testToolchain })
  const originalTip = 'a'.repeat(40), appliedTip = 'b'.repeat(40), revertedTip = 'c'.repeat(40)
  const appliedPlan = { repository: 'sample', branch: 'qa', revision: originalTip, resultTree: 'e'.repeat(40),
    patchSha256: 'd'.repeat(64), rollbackOf: null }
  const rollbackPlan = { ...appliedPlan, revision: appliedTip, rollbackOf: 'applied', resultTree: 'f'.repeat(40) }
  const sent: { path: string; body: Record<string, unknown> }[] = []
  apiClient.defaults.adapter = async config => {
    let data: unknown = []
    const path = config.url ?? ''
    if (path.endsWith('/branches')) {
      data = [{ name: 'editing', revision: originalTip, checkedOut: true }, { name: 'qa', revision: originalTip, checkedOut: false }]
    } else if (config.method === 'post') {
      const body = JSON.parse(config.data)
      sent.push({ path, body })
      if (path.endsWith('/preview')) {
        data = { plan: body.rollbackOf ? rollbackPlan : appliedPlan, testedTree: true,
          paths: ['src/main/Receipt.java'], diff: '+received++' }
      } else {
        const rollback = !!body.plan.rollbackOf
        data = { id: rollback ? 'reverted' : 'applied', plan: body.plan, commit: rollback ? revertedTip : appliedTip,
          state: 'COMMITTED', recordedAt: '2026-11-28T10:28:00Z', message: rollback ? '撤销提交已保存。' : '补丁已应用。' }
      }
    }
    return { config, data: { data }, headers: {}, status: 200, statusText: 'OK' }
  }
  const settle = async () => { await new Promise(resolve => setTimeout(resolve, 0)); await nextTick() }
  const button = (name: string) => [...host.querySelectorAll('button')].find(item => item.textContent?.trim() === name)
  const choose = (select: HTMLSelectElement, value: string) => {
    select.value = value
    select.dispatchEvent(new Event('change'))
  }
  try {
    app.mount(host); await settle()
    button('应用到 Git 分支')!.click(); await nextTick()
    expect(button('确认应用')).toBeUndefined()
    choose(host.querySelectorAll('select')[0]!, 'sample'); await settle()
    expect(host.querySelector<HTMLOptionElement>('option[value=editing]')?.disabled).toBe(true)
    choose(host.querySelectorAll('select')[1]!, 'qa'); await nextTick()
    host.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true })); await settle()
    expect(sent).toHaveLength(1)
    expect(host.querySelector('[aria-label="Git 确认预览"]')?.textContent).toContain('试改候选 · ' + testToolchain + ' · 4 通过')
    button('确认应用')!.click(); await settle()
    expect(sent.at(-1)?.body.plan).toEqual(appliedPlan)
    expect(host.textContent).toContain('已应用')
    button('预览回滚')!.click(); await settle()
    expect(sent.at(-1)?.body.rollbackOf).toBe('applied')
    button('确认回滚')!.click(); await settle()
    expect(sent.at(-1)?.body.plan).toEqual(rollbackPlan)
    expect(host.textContent).toContain('已回滚')
    expect(button('预览回滚')).toBeUndefined()
  } finally {
    app.unmount()
    host.remove()
    apiClient.defaults.adapter = original
  }
})
