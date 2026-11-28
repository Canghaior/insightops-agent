// @vitest-environment happy-dom
import { createApp, nextTick, type App } from 'vue'
import { afterEach, beforeEach, expect, it } from 'vitest'
import { apiClient } from '@/api/client'
import { taskDraft } from '@/utils/taskFields'
import LocalExecutionPanel from './LocalExecutionPanel.vue'

const original = apiClient.defaults.adapter
const time = '2026-11-25T00:00:00Z'
const input = { requestId: 'request', workspace: 'amount', sourceRevision: 'a'.repeat(40),
  modelChoice: 'gpt-6.2-astra', instruction: '拒绝零金额', writeScopes: ['src/main/'] }
const run = { id: 'saved', status: 'SUCCEEDED', input, finishedAt: time, createdAt: time, baselineVersion: 1 }
let host: HTMLElement, app: App, history: boolean, saved: Record<string, unknown> | undefined
let events: unknown[]
beforeEach(() => {
  events = []; history = false; saved = undefined
  apiClient.defaults.adapter = async config => {
    let data: unknown
    if (config.url?.endsWith('/local-execution')) {
      data = { enabled: true, taskReady: true, workspaces: [{ id: 'amount', revision: input.sourceRevision }],
        models: [{ id: input.modelChoice, provider: 'OpenAI', label: 'Astra' }], runs: history ? [run] : [] }
    } else if (config.method === 'post') {
      saved = JSON.parse(config.data)
      data = run
    } else data = { run, events }
    return { config, data: { data }, headers: {}, status: 200, statusText: 'OK' }
  }
})
afterEach(() => { app?.unmount(); host?.remove(); apiClient.defaults.adapter = original })
const settle = async () => { await new Promise(resolve => setTimeout(resolve, 0)); await nextTick() }
async function open(inScope: string) {
  host = document.createElement('div'); document.body.appendChild(host)
  app = createApp(LocalExecutionPanel, { reportId: 'report', taskVersionId: 'task',
    frozenTask: { ...taskDraft(), question: '拒绝零金额', inScope, completion: '正金额保留两位' } })
  app.mount(host); await settle()
}

it('prefills the frozen question and explicit paths and submits selected classes as a named plan', async () => {
  await open('只改 src/main/java/example/Rule.java 和 src/test/java/example/')
  const [instruction, scopes] = [...host.querySelectorAll('textarea')]
  expect(instruction!.value).toContain('拒绝零金额')
  expect(scopes!.value).toBe('src/main/java/example/Rule.java\nsrc/test/java/example/')
  const profile = [...host.querySelectorAll('select')].at(-1)!
  profile.selectedIndex = 1; profile.dispatchEvent(new Event('change')); await nextTick()
  const selector = [...host.querySelectorAll('textarea')].at(-1)!
  selector.value = 'AmountRuleTest,NewRuleTest'; selector.dispatchEvent(new Event('input')); await nextTick()
  host.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true })); await settle()
  expect(saved?.buildPlan).toEqual({ mode: 'SELECTED_CLASSES', testClasses: ['AmountRuleTest', 'NewRuleTest'] })
})

it('leaves textual scope for confirmation, and old runs keep their original evidence presentation', async () => {
  history = true
  await open('仅修改金额规则')
  expect(host.querySelectorAll('textarea')[1]!.value).toBe('')
  expect(host.textContent).toContain('冻结任务范围未列出具体路径')
  expect(host.querySelector('[aria-label="回归用例对照"]')).toBeNull()
})

it('renders new test discrimination separately from original coverage and shows the executed command', async () => {
  history = true
  events = [{ sequence: 1, type: 'BUILD', message: '候选', details: { command: ['mvn', '-Dtest=MoneyTest', 'test'] } },
    { sequence: 2, type: 'REGRESSION', message: '回归', details: { comparison: { baselineExecuted: 2,
      baselinePassingOnCandidate: 2, failedThenPassed: 1, undistinguished: 1, testFiles: [], limitation: '',
      cases: [{ suite: 'X', className: 'X', name: 'zero', outcome: 'FAILURE_TO_PASS', reason: '' }] } } }]
  await open('src/main/')
  const summary = host.querySelector('[aria-label="回归用例对照"]')!.textContent
  expect(summary).toContain('原回归通过 2 项')
  expect(summary).toContain('在候选通过 1 项')
  expect(summary).toContain('1 组无法区分')
  expect(host.textContent).toContain('mvn -Dtest=MoneyTest test')
})

it('continues a saved limited run in the same task and shows the delta beside the current build result', async () => {
  const parent = { ...run, canContinue: true, patchSha256: 'c'.repeat(64),
    note: '候选 Maven 通过。已达到试改阶段的模型轮次上限。' }
  const child = { ...parent, id: 'continued', note: '候选 Maven 通过。',
    input: { ...input, continuation: { runId: parent.id, patchSha256: parent.patchSha256, round: 2 } } }
  let submittedPath = ''
  const parentEvents = [{ sequence: 1, type: 'LIMIT', message: '已达到试改阶段的模型轮次上限。', details: {} }]
  const childEvents = [{ sequence: 2, type: 'ROUND_CHANGES', message: '已保存本轮文件改动', details: { paths: ['src/main/Rule.java'] } },
    { sequence: 3, type: 'BUILD', message: '候选 Maven 结果', details: { exitCode: 0, passed: true } }]
  apiClient.defaults.adapter = async config => {
    let data: unknown
    if (config.url?.endsWith('/local-execution')) {
      data = { data: { enabled: true, taskReady: true, workspaces: [], models: [], runs: [parent] } }
    } else if (config.method === 'post') {
      submittedPath = config.url ?? ''
      saved = JSON.parse(config.data)
      data = { data: child }
    } else if (config.url?.endsWith('/round-patch')) {
      data = '+本轮变更'
    } else {
      data = { data: config.url?.endsWith('/continued') ? { run: child, events: childEvents } : { run: parent, events: parentEvents } }
    }
    return { config, data, headers: {}, status: 200, statusText: 'OK' }
  }
  await open('src/main/')
  const button = (label: string) => [...host.querySelectorAll('button')].find(item => item.textContent?.trim() === label)!
  expect(host.textContent).toContain('第 1 轮')
  expect(host.textContent).toContain('模型轮次上限')
  button('继续试改').click(); await nextTick()
  const form = host.querySelector<HTMLFormElement>('form[aria-label="继续试改"]')!
  const goal = form.querySelector('textarea')!
  goal.value = '沿用上轮改动，补齐校验'; goal.dispatchEvent(new Event('input')); await nextTick()
  form.dispatchEvent(new Event('submit', { cancelable: true })); await settle()
  expect(submittedPath).toBe('/reports/report/tasks/versions/task/local-execution/runs/saved/continue')
  expect(saved).toEqual({ requestId: expect.any(String), instruction: '沿用上轮改动，补齐校验' })
  expect(host.textContent).toContain('第 2 轮')
  expect(host.querySelector('[aria-label="本轮文件改动"]')?.textContent).toContain('src/main/Rule.java')
  expect(host.querySelector('[aria-label="实际构建结果"]')?.textContent).toContain('候选 Maven 结果 · 通过')
  button('查看本轮补丁').click(); await settle()
  expect(host.querySelector('[aria-label="本轮补丁"]')?.textContent).toBe('+本轮变更')
  button('查看上轮').click(); await settle()
  expect(host.querySelector('article')?.textContent).toContain('已达到试改阶段的模型轮次上限')
})
