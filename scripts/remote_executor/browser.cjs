// Runs in an offline, disposable container. No endpoint or script comes from the task.
const { chromium } = require("playwright-core")
const { readFileSync, writeFileSync, realpathSync, existsSync } = require("node:fs")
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
      const page = await browser.newPage({ viewport: { width, height }, serviceWorkers: 'block', acceptDownloads: false })
      page.setDefaultTimeout(3500)
      const errors = []
      page.on('pageerror', () => errors.push('pageerror'))
      await page.route('**/*', async route => {
        try {
          const url = new URL(route.request().url())
          if (url.origin !== origin || route.request().method() !== 'GET') return route.abort()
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
        await page.goto(origin + (plan.path || '/'), { waitUntil: 'load', timeout: 12000 })
        for (const { action, selector, value } of plan.steps) {
          step++
          const target = page.locator('css=' + selector).first()
          if (action === 'click') await target.click()
          else if (action === 'fill') await target.fill(value)
          else if (action === 'select') await target.selectOption(value)
          else if (action === 'check') await target.check()
          else if (action === 'press') await target.press(value)
          else if (action === 'visible') await target.waitFor({ state: 'visible' })
          else if (action === 'text') {
            await target.waitFor({ state: 'visible' })
            await page.waitForFunction(({ css, text }) => document.querySelector(css)?.innerText?.trim() === text,
              { css: selector, text: value })
          } else throw new Error('Unknown action')
        }
        if (new URL(page.url()).origin !== origin || errors.length) throw new Error('Page error')
      } catch (e) {
        failure = '<failure message="browser step ' + step + ' failed"/>'
        console.error('Browser assertion failed', name, step, e.name)
      }
      await page.screenshot({ path: '/tmp/' + name + '.png', animations: 'disabled' })
      await page.close()
      tests.push('<testcase classname="browser" name="' + name + '">' + failure + '</testcase>')
      if (failure) process.exitCode = 1
    }
    writeFileSync('/tmp/browser.xml', '<testsuite>' + tests.join('') + '</testsuite>')
  } finally {
    await browser.close()
  }
}
run().catch(error => { console.error(error.name, error.message.slice(0, 350)); process.exitCode = 2 })
