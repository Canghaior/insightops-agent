// Runs in an offline, disposable container. No endpoint or script comes from the task.
const { chromium } = require("playwright-core")
const { spawn } = require("node:child_process")
const { setTimeout: delay } = require("node:timers/promises")
const { readFileSync, writeFileSync, realpathSync, existsSync, readdirSync } = require("node:fs")
const { resolve, extname, sep } = require("node:path")
const origin = 'http://127.0.0.1:7788'
const root = realpathSync(process.argv[2])
const mime = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript', '.mjs': 'text/javascript',
  '.css': 'text/css', '.svg': 'image/svg+xml', '.json': 'application/json', '.wasm': 'application/wasm' }
const plan = existsSync('/source/insightops.browser.json')
  ? JSON.parse(readFileSync('/source/insightops.browser.json', 'utf8'))
  : { steps: [{ action: 'visible', selector: 'body > :not(script):not(style):not(link)' }] }

async function run() {
  const browser = await chromium.launch({ headless: true })
  const tests = []
  try {
    for (const [name, width, height] of [['desktop', 1280, 800], ['mobile', 390, 844]]) {
      let child
      const api = []
      const page = await browser.newPage({ viewport: { width, height }, serviceWorkers: 'block', acceptDownloads: false })
      page.setDefaultTimeout(3500)
      const errors = []
      page.on('pageerror', () => errors.push('pageerror'))
      page.on('response', r => {
        const url = new URL(r.url())
        if (url.origin === origin && url.pathname.startsWith('/api/')) {
          api.push([r.request().method(), url.pathname, r.status()])
        }
      })
      await page.route('**/*', async route => {
        try {
          const url = new URL(route.request().url())
          if (url.origin !== origin) return route.abort()
          if (plan.backend && url.pathname.startsWith('/api/')) return route.continue()
          if (route.request().method() !== 'GET') return route.abort()
          let path = decodeURIComponent(url.pathname)
          if (path === '/') path = '/index.html'
          const file = realpathSync(resolve(root, '.' + path))
          if (!file.startsWith(root + sep)) return route.abort()
          return route.fulfill({ path: file, contentType: mime[extname(file)] })
        } catch {
          return route.fulfill({ status: 404, body: '' })
        }
      })
      let failure = ''
      let step = 0
      try {
        if (plan.backend) {
          const spring = plan.backend === 'spring'
          let args = ['/tmp/project/server.cjs']
          if (spring) {
            const dir = '/tmp/project/backend/target'
            const jars = readdirSync(dir).filter(n => n.endsWith('.jar') && !/-(tests|sources|javadoc)\.jar$/.test(n))
            if (jars.length !== 1) throw new Error('Expected one Spring Boot executable jar')
            args = ['-Xmx384m', '-jar', resolve(dir, jars[0]), '--server.address=127.0.0.1', '--server.port=7788',
              '--spring.profiles.active=insightops', '--spring.datasource.driver-class-name=org.h2.Driver',
              '--spring.datasource.url=jdbc:h2:mem:io_' + name + ';DB_CLOSE_DELAY=-1',
              '--spring.datasource.username=sa', '--spring.datasource.password=', '--spring.sql.init.mode=always']
          }
          child = spawn(spring ? '/opt/java/openjdk/bin/java' : process.execPath, args, {
            env: { ...process.env, HOST: '127.0.0.1', PORT: '7788' }, stdio: 'ignore'
          })
          let failed = false
          child.on('error', () => { failed = true })
          let ready = false
          for (let poll = 0; poll < (spring ? 450 : 50) && !failed && child.exitCode === null; poll++) {
            try {
              const response = await fetch(origin + '/health', { signal: AbortSignal.timeout(300), redirect: 'error' })
              await response.body?.cancel()
              if (response.ok) { ready = true; break }
            } catch {}
            await delay(100)
          }
          if (!ready || child.exitCode !== null) throw new Error('Backend unavailable')
        }
        await page.goto(origin + (plan.path || '/'), { waitUntil: 'load', timeout: 12000 })
        for (const { action, selector, value } of plan.steps) {
          step++
          const target = page.locator('css=' + selector).first()
          if (action === 'click') await target.click()
          else if (action === 'fill') await target.fill(value)
          else if (action === 'select') await target.selectOption(value)
          else if (action === 'check') await target.check()
          else if (action === 'uncheck') await target.uncheck()
          else if (action === 'hidden') await target.waitFor({ state: 'hidden' })
          else if (action === 'value' || action === 'enabled') {
            await page.waitForFunction(({ css, wanted, kind }) => {
              const el = document.querySelector(css)
              return el && (kind === 'value' ? el.value === wanted : !el.matches(':disabled'))
            }, { css: selector, wanted: value, kind: action })
          }
          else if (action === 'press') await target.press(value)
          else if (action === 'visible') await target.waitFor({ state: 'visible' })
          else if (action === 'text') {
            await target.waitFor({ state: 'visible' })
            await page.waitForFunction(({ css, text }) => document.querySelector(css)?.innerText?.trim() === text,
              { css: selector, text: value })
          } else throw new Error('Unknown action')
        }
        let cursor = 0
        for (const rule of plan.requests || []) {
          step++
          const index = api.findIndex(([method, path, status], i) =>
            i >= cursor && method === rule.method && path === rule.path && status === rule.status)
          if (index < 0) throw new Error('API expectation failed')
          cursor = index + 1
        }
        if (new URL(page.url()).origin !== origin || errors.length) throw new Error('Page error')
      } catch (e) {
        failure = '<failure message="browser step ' + step + ' failed"/>'
        console.error('Browser assertion failed', name, step, e.name, step === 0 ? 'startup' : 'check')
      }
      await page.screenshot({ path: '/tmp/' + name + '.png', animations: 'disabled' })
      await page.close()
      if (child && child.exitCode === null) {
        const stopped = new Promise(resolve => child.once('exit', resolve))
        child.kill('SIGKILL')
        await Promise.race([stopped, delay(1500)])
      }
      console.log('Browser evidence', name, 'steps', step, 'API responses', api.length)
      tests.push('<testcase classname="browser" name="' + name + '">' + failure + '</testcase>')
      if (failure) process.exitCode = 1
    }
    writeFileSync('/tmp/browser.xml', '<testsuite>' + tests.join('') + '</testsuite>')
  } finally {
    await browser.close()
  }
}
run().catch(error => { console.error(error.name, error.message.slice(0, 350)); process.exitCode = 2 })
