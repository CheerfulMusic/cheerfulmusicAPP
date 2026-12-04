import assert from 'node:assert/strict'
import { mkdir, writeFile } from 'node:fs/promises'
import { resolve } from 'node:path'
import { pathToFileURL } from 'node:url'

// Run against an isolated local frontend. Every API request is intercepted, including consent writes.
const modulePath = process.env.QF_PLAYWRIGHT_MODULE || 'playwright'
const { chromium, devices } = await import(modulePath.startsWith('/') ? pathToFileURL(modulePath).href : modulePath)
const base = process.env.QF_PRIVACY_BASE_URL || 'http://127.0.0.1:5175'
assert.ok(['127.0.0.1', 'localhost'].includes(new URL(base).hostname), 'Use a local frontend only')
const output = process.env.QF_PRIVACY_OUTPUT
assert.ok(output, 'Set QF_PRIVACY_OUTPUT to the dedicated build/verification directory')
await mkdir(output, { recursive: true })
const modes = process.argv.slice(2).length ? process.argv.slice(2) : ['desktop', 'mobile']
const browser = await chromium.launch({ headless: true })
const results = []

async function check(mode) {
  const context = await browser.newContext({ ...(mode === 'mobile' ? devices['iPhone 13'] : { viewport: { width: 1440, height: 960 } }), storageState: { cookies: [], origins: [] } })
  const calls = [], events = [], failures = []
  let grantAvailable = true, deleteAvailable = true
  let grantDelay
  await context.route(`${base}/api/**`, async route => {
    const request = route.request(), path = new URL(request.url()).pathname
    calls.push({ path, method: request.method(), diagnostic: request.headers()['x-qf-diagnostic-consent'] || '' })
    let data
    if (path === '/api/public/events') { events.push(request.postDataJSON()); return route.fulfill({ status: 204 }) }
    if (path.endsWith('/invite/status')) data = { enabled: false, admitted: true, csrfToken: 'fixture-csrf', expiresAt: '' }
    else if (path.endsWith('/csrf')) data = { token: 'fixture-csrf' }
    else if (path.endsWith('/session')) data = { creatorId: 'fixture-account' }
    else if (path.endsWith('/listening/status')) data = { authenticated: false, previewSeconds: 30, cdnOrigin: '' }
    else if (path.endsWith('/status')) data = { enabled: false, authenticated: false }
    else if (path.endsWith('/hot-songs')) data = { songs: [] }
    else if (path.endsWith('/trace-consent')) {
      if (request.method() === 'POST' && grantDelay) await grantDelay
      if (request.method() === 'POST' && !grantAvailable || request.method() === 'DELETE' && !deleteAvailable) return route.fulfill({ status: 503, json: { error: 'DIAGNOSTICS_UNAVAILABLE' } })
      data = request.method() === 'POST' ? { enabled: true, token: 'fixture-grant' } : request.method() === 'DELETE' ? { deleted: true } : { authorized: true }
    } else return route.fulfill({ status: 404, json: { error: 'NO_REGRESSION_FIXTURE' } })
    return route.fulfill({ json: data })
  })
  const page = await context.newPage()
  page.on('pageerror', error => failures.push(error.message))
  const card = page.locator('#privacy-consent-card')
  const button = text => card.getByRole('button', { name: text, exact: true })
  const footer = page.locator('footer .privacy-settings-link:visible').last()
  const open = async () => { await footer.click(); await card.waitFor({ state: 'visible' }) }
  const off = async () => card.waitFor({ state: 'detached' })
  const screenshot = name => page.screenshot({ path: resolve(output, `${mode}-${name}.png`) })

  async function checkInitialHtml(response, language) {
    const meta = await page.evaluate(html => {
      const doc = new DOMParser().parseFromString(html, 'text/html')
      return { title: doc.title, heading: doc.querySelector('h1')?.textContent,
        canonical: doc.querySelector('link[rel=canonical]')?.getAttribute('href'),
        alternates: Object.fromEntries([...doc.querySelectorAll('link[rel=alternate][hreflang]')].map(link => [link.getAttribute('hreflang'), link.getAttribute('href')])) }
    }, await response.text())
    assert.equal(meta.canonical, 'https://cheerfulmusic.com' + (language === 'zh-CN' ? '/zh/' : '/'))
    assert.equal(meta.alternates.en, 'https://cheerfulmusic.com/')
    assert.equal(meta.alternates['zh-CN'], 'https://cheerfulmusic.com/zh/')
    assert.equal(meta.alternates['x-default'], 'https://cheerfulmusic.com/')
    assert.equal(meta.title, language === 'zh-CN' ? '青妙Ai｜人人都能成为创作者' : 'cheerfulmusic Ai | Everyone Can Be a Creator')
    assert.equal(meta.heading, language === 'zh-CN' ? '做自己的歌' : 'cheerfulmusic Ai — Everyone Can Be a Creator')
  }
  const initial = await page.goto(`${base}/zh/?privacy_probe=private-value#probe`, { waitUntil: 'networkidle' })
  await checkInitialHtml(initial, 'zh-CN')
  await card.waitFor()
  assert.equal(await page.title(), '青妙Ai')
  assert.equal(await page.locator('link[rel=canonical]').getAttribute('href'), 'https://cheerfulmusic.com/zh/')
  assert.equal(await page.locator('link[hreflang="x-default"]').getAttribute('href'), 'https://cheerfulmusic.com/')
  await page.getByRole('button', { name: 'Switch to English', exact: true }).first().click()
  await page.waitForFunction(() => document.title === 'cheerfulmusic Ai | Everyone Can Be a Creator')
  assert.equal(new URL(page.url()).pathname, '/')
  assert.equal(new URL(page.url()).search, '?privacy_probe=private-value')
  assert.equal(new URL(page.url()).hash, '#probe')
  await page.getByRole('button', { name: '切换到中文', exact: true }).first().click()
  await page.waitForFunction(() => document.title === '青妙Ai')
  assert.equal(new URL(page.url()).pathname, '/zh/')
  assert.match(await card.innerText(), /帮助改善创作体验/)
  assert.match(await card.innerText(), /性能诊断会关联当前账号/)
  assert.equal(events.length, 0, 'No analytics before a choice')
  assert.equal(calls.filter(c => c.path.endsWith('/trace-consent')).length, 0)
  assert.equal(await page.locator('.diagnostic-control,.consent-chip').count(), 0)
  const styles = await card.locator('.consent-choice').evaluateAll(nodes => nodes.map(node => ({ background: getComputedStyle(node).backgroundColor, color: getComputedStyle(node).color, width: node.getBoundingClientRect().width, height: node.getBoundingClientRect().height })))
  assert.deepEqual(styles[0], styles[1], 'Accept and reject have equal prominence and target sizes')
  assert.ok(styles[0].height >= 44)
  const [cardBox, ctaBox] = await Promise.all([card.boundingBox(), page.locator('main a[href="/create"]').first().boundingBox()])
  assert.ok(ctaBox && ctaBox.y + ctaBox.height <= cardBox.y, 'The main creation action remains unobscured')
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), 'No horizontal overflow')
  await screenshot('initial')

  await button('自定义').click()
  const usage = card.getByRole('switch', { name: '使用分析', exact: true })
  const diagnostic = card.getByRole('switch', { name: '性能诊断', exact: true })
  assert.equal(await usage.isChecked(), false)
  assert.equal(await diagnostic.isChecked(), false)
  assert.equal(await diagnostic.isDisabled(), true)
  await screenshot('custom-defaults')
  await usage.check()
  const [eventRequest] = await Promise.all([page.waitForRequest(`${base}/api/public/events`), button('保存选择').click()])
  await off()
  const event = eventRequest.postDataJSON()
  assert.deepEqual(Object.keys(event).sort(), ['event', 'pagePath', 'payload', 'referrer', 'sessionId', 'visitorId'])
  assert.equal(event.pagePath, '/zh/')
  assert.ok(!JSON.stringify(event).includes('private-value'), 'Query strings and fragments are not reported')
  assert.equal(calls.filter(c => c.path.endsWith('/trace-consent') && c.method === 'POST').length, 0, 'Analytics-only never grants diagnostics')

  await open()
  assert.equal(await usage.isChecked(), true)
  assert.equal(await diagnostic.isChecked(), false)
  await diagnostic.check(); await button('保存选择').click(); await off()
  await open()
  await page.waitForFunction(() => document.querySelector('#privacy-consent-card')?.textContent.includes('本页面诊断已开启'))
  assert.match(await card.innerText(), /本页面诊断已开启/)
  assert.ok(calls.some(c => c.method === 'GET' && c.diagnostic === 'fixture-grant'))
  await screenshot('diagnostics-on')
  await diagnostic.uncheck(); await button('保存选择').click(); await off()
  assert.equal(await page.evaluate(() => localStorage.getItem('qf.analytics.optout')), '0')
  assert.ok(calls.some(c => c.method === 'DELETE' && !c.diagnostic), 'Withdrawal stops headers before server cleanup')

  await open(); await button('全部同意').click(); await off()
  const grantsBeforeReload = calls.filter(c => c.path.endsWith('/trace-consent') && c.method === 'POST').length
  await page.reload({ waitUntil: 'networkidle' })
  assert.equal(await card.count(), 0, 'Saved analytics choice does not create a permanent floating chip')
  await open()
  assert.equal(await usage.isChecked(), true)
  assert.equal(await diagnostic.isChecked(), false, 'Refresh requires new diagnostic consent')
  assert.equal(calls.filter(c => c.path.endsWith('/trace-consent') && c.method === 'POST').length, grantsBeforeReload)
  await button('全部拒绝').click(); await off()
  const eventsAfterReject = events.length
  const callsAfterReject = calls.length
  await page.reload({ waitUntil: 'networkidle' })
  assert.equal(await card.count(), 0)
  assert.equal(events.length, eventsAfterReject, 'No analytics after rejection and reload')
  assert.ok(calls.slice(callsAfterReject).every(c => !c.diagnostic), 'No diagnostic headers after rejection')

  await open(); grantAvailable = false
  let releaseGrant
  grantDelay = new Promise(resolve => { releaseGrant = resolve })
  await button('全部同意').click()
  await off() // A slow or failed service must never require a second selection.
  await screenshot('accepted-service-pending')
  releaseGrant(); grantDelay = undefined
  await page.locator('footer .privacy-settings-status:visible').last().waitFor()
  assert.match(await page.locator('footer .privacy-settings-status:visible').last().innerText(), /未开启/)
  await open()
  await card.getByRole('alert').waitFor()
  assert.equal(await diagnostic.isChecked(), true, 'The explicit choice is retained even when the service is off')
  assert.match(await card.innerText(), /已同意性能诊断，当前未开启/)
  assert.match(await card.innerText(), /未开启/)
  assert.ok(!(await card.innerText()).includes('本页面诊断已开启'))
  await screenshot('unavailable')
  grantAvailable = true
  await button('全部同意').click(); await off(); await open()
  deleteAvailable = false
  await button('全部拒绝').click()
  await off()
  await page.waitForFunction(() => [...document.querySelectorAll('footer .privacy-settings-status')].some(node => node.textContent.includes('清理待确认')))
  await open()
  await card.getByRole('alert').waitFor()
  assert.match(await card.innerText(), /未能确认删除服务端记录/)
  assert.ok(!(await card.innerText()).includes('服务端记录已清除'))
  deleteAvailable = true
  await button('重试清理').click()
  await page.waitForFunction(() => document.querySelector('#privacy-consent-card')?.textContent.includes('服务端记录已清除'))
  await button('关闭隐私设置').click(); await off()

  // A second tab can withdraw a grant on this page without ever receiving its token.
  await open(); await button('全部同意').click(); await off()
  const other = await context.newPage()
  await other.goto(`${base}/zh/`, { waitUntil: 'networkidle' })
  await other.locator('footer .privacy-settings-link:visible').last().click()
  await other.locator('#privacy-consent-card').getByRole('button', { name: '全部拒绝', exact: true }).click()
  await page.waitForFunction(() => localStorage.getItem('qf.analytics.optout') === '1')
  await open()
  await page.waitForFunction(() => document.querySelector('#privacy-consent-card')?.textContent.includes('性能诊断未开启'))
  assert.equal(await diagnostic.isChecked(), false)
  await other.close()
  await button('关闭隐私设置').click(); await off()

  // Root URL determines English even with the saved Chinese interface preference.
  const englishInitial = await page.goto(`${base}/`, { waitUntil: 'networkidle' })
  await checkInitialHtml(englishInitial, 'en')
  await page.locator('footer .privacy-settings-link:visible').last().click()
  assert.equal(await page.title(), 'cheerfulmusic Ai | Everyone Can Be a Creator')
  assert.equal(await page.locator('link[rel=canonical]').getAttribute('href'), 'https://cheerfulmusic.com/')
  assert.match(await card.innerText(), /Help improve your creative experience/)
  assert.equal(await card.getByRole('switch', { name: 'Usage analytics', exact: true }).isChecked(), false)
  await screenshot('english')
  assert.deepEqual(failures, [], 'No uncaught page errors')
  results.push({ mode, status: 'passed', viewport: page.viewportSize(), analyticsPayloadKeys: Object.keys(event), assertions: ['default off', 'equal choices', 'main action visible', 'separate diagnostic grant', 'analytics dependency', 'refresh resets diagnostics', 'rejection stops both', 'accept all completes before service response', 'unavailable service retains choice without enabling diagnostics', 'cleanup retry', 'cross-tab withdrawal', 'English root', 'language switch preserves URL parameters and fragment', 'home canonical and x-default', 'initial HTML SEO'], eventsCaptured: events.length })
  await context.close()
}
try {
  for (const mode of modes) { await check(mode); console.log(JSON.stringify(results.at(-1))) }
  await writeFile(resolve(output, 'privacy-browser-results.json'), JSON.stringify(results, null, 2) + '\n')
} finally { await browser.close() }
