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
let verification: unknown
let events: unknown[]
beforeEach(() => {
  verification = null; events = []; history = false; saved = undefined
  apiClient.defaults.adapter = async config => {
    let data: unknown
    if (config.url?.endsWith('/local-execution')) {
      data = { enabled: true, taskReady: true, workspaces: [{ id: 'amount', revision: input.sourceRevision }],
        models: [{ id: input.modelChoice, provider: 'OpenAI', label: 'Astra' }], runs: history ? [run] : [] }
    } else if (config.method === 'post') {
      saved = JSON.parse(config.data)
      data = run
    } else data = { run, events, verification }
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
  expect(host.querySelector('[aria-label="原目录应用"]')).toBeNull()
})

it('uses a verified run to preview the associated original directory before enabling writes', async () => {
  const tested = { ...run, verificationId: 'verified', patchSha256: 'd'.repeat(64) }
  const target = { id: 'target', directory: 'D:\\my-project' }
  const previewId = 'preview-id'
  const changes: { method?: string; body: unknown }[] = []
  const passed = { sequence: 1, type: 'BUILD', message: '候选', details: {
    build: 'candidate-1', passed: true, sourcePatchSha256: tested.patchSha256,
  } }
  apiClient.defaults.adapter = async config => {
    const url = config.url ?? ''
    let data: unknown
    if (url.endsWith('/local-execution')) {
      data = { enabled: true, taskReady: true, workspaces: [], models: [], runs: [tested] }
    } else if (url.endsWith('/worktree-target')) {
      if (config.method === 'put') changes.push({ method: config.method, body: JSON.parse(config.data) })
      data = { target: config.method === 'put' ? target : null, canSetTarget: true, lastApplication: null }
    } else if (url.endsWith('/worktree-applications/preview')) {
      data = { previewId, directory: target.directory, files: [{ path: 'src/price.py', added: false, pending: true }],
        diff: '+improved' }
    } else if (url.endsWith('/worktree-applications')) {
      changes.push({ method: config.method, body: JSON.parse(config.data) })
      data = { previewId, directory: target.directory, changedPaths: ['src/price.py'], recordedAt: time }
    } else if (url.endsWith('/applications')) data = []
    else data = { run: tested, events: [passed] }
    return { config, data: { data }, headers: {}, status: 200, statusText: 'OK' }
  }
  await open('src/main/')
  const panel = host.querySelector('[aria-label="原目录应用"]')!
  const button = (label: string) => [...panel.querySelectorAll('button')].find(item => item.textContent?.trim() === label)
  button('应用到原目录')!.click(); await settle()
  expect(button('确认写入原目录')).toBeUndefined()
  const directory = panel.querySelector('input')!
  directory.value = target.directory; directory.dispatchEvent(new Event('input')); await nextTick()
  panel.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true })); await settle()
  expect(changes).toEqual([{ method: 'put', body: { directory: target.directory } }])
  expect(button('确认写入原目录')).toBeUndefined()
  button('预览原目录改动')!.click(); await settle()
  expect(panel.querySelector('[aria-label="原目录改动预览"]')?.textContent).toContain('src/price.py')
  button('确认写入原目录')!.click(); await settle()
  expect(changes.at(-1)).toEqual({ method: 'post', body: { previewId } })
  expect(panel.querySelector('[role=status]')?.textContent).toContain('已写入原项目')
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

it('requests Flash thinking on a historical run without changing its original model', async () => {
  const parent = { ...run, canContinue: true, patchSha256: 'c'.repeat(64) }
  apiClient.defaults.adapter = async config => {
    let data: unknown = { run: parent, events: [] }
    if (config.url?.endsWith('/local-execution')) {
      data = { enabled: true, taskReady: true, workspaces: [], models: [
        { id: 'deepseek-flash', label: 'Flash', provider: 'deepseek' },
        { id: 'deepseek-flash-thinking', label: 'Flash thinking', provider: 'deepseek' },
        { id: 'deepseek-v4-pro', label: 'Pro', provider: 'deepseek' },
      ], runs: [parent] }
    } else if (config.method === 'post') {
      saved = JSON.parse(config.data)
      data = { ...parent, id: 'next' }
    }
    return { config, data: { data }, headers: {}, status: 200, statusText: 'OK' }
  }
  await open('src/main/')
  const button = [...host.querySelectorAll('button')].find(item => item.textContent?.trim() === '继续试改')!
  button.click()
  await nextTick()
  const form = host.querySelector<HTMLFormElement>('form[aria-label="继续试改"]')!
  expect(form.querySelector('select')?.value).toBe('deepseek-flash-thinking')
  form.dispatchEvent(new Event('submit', { cancelable: true }))
  await settle()
  expect(saved?.modelChoice).toBe('deepseek-flash-thinking')
  expect(parent.input.modelChoice).toBe('gpt-6.2-astra')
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

it('shows the separate startup failure and the four replay states despite candidate test success', async () => {
  history = true
  verification = { required: 'HTTP', status: 'FAILED', reason: '启动失败', evidenceSha256: 'f'.repeat(64),
    rows: [{ compile: 'PASSED', tests: 'PASSED', startup: 'FAILED', http: 'BLOCKED', business: 'NOT_RUN',
      status: 'FAILED', observation: { candidate: true, sampleId: 'sample', label: '固定样例', sourceRevision: 'abcd' } }] }
  await open('src/main/')
  const panel = host.querySelector('[aria-label="分层验证"]')!
  expect(panel.textContent).toContain('启动失败')
  expect([...panel.querySelectorAll('td')].map(cell => cell.textContent.trim()))
    .toEqual(['通过', '通过', '失败', '受阻', '未运行', '失败'])
})
