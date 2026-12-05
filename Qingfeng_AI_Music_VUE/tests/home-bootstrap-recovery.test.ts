import { readFileSync } from 'node:fs'
import { Window } from 'happy-dom'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { renderSitePage } from '../build/site-seo'
import { sitePage } from '../src/shared/i18n/site-seo'

const shell = readFileSync('index.html', 'utf8')
const windows: Window[] = []
function page(path = '/') {
  const window = new Window({ url: `https://cheerfulmusic.com${path}?source=retry#home` })
  windows.push(window)
  const html = renderSitePage(shell, sitePage(path)!)
  window.document.write(html)
  window.eval(window.document.querySelector('script[data-home-recovery]')!.textContent!)
  window.document.dispatchEvent(new window.Event('DOMContentLoaded'))
  return window
}
function fail(window: Window, kind: 'script' | 'link', url: string) {
  const resource = window.document.createElement(kind)
  if (kind === 'link') {
    resource.setAttribute('rel', 'stylesheet')
    resource.setAttribute('href', url)
  } else resource.setAttribute('src', url)
  window.document.head.append(resource)
  resource.dispatchEvent(new window.Event('error'))
}
const notice = (window: Window) => window.document.querySelector('aside')!
async function mount(window: Window) {
  window.document.getElementById('app')!.innerHTML = '<main>Mounted app</main>'
  await window.happyDOM.waitUntilComplete()
}

afterEach(async () => {
  vi.restoreAllMocks()
  await Promise.all(windows.splice(0).map(window => window.happyDOM.close()))
})

describe('homepage bootstrap recovery', () => {
  it.each([['/', 'Reload'], ['/zh/', '重新加载']])('inlines layout and a hidden localized retry before resources at %s', (path, label) => {
    const window = page(path)
    expect(window.document.head.firstElementChild?.getAttribute('charset')).toBe('UTF-8')
    expect(window.document.head.firstElementChild?.nextElementSibling?.getAttribute('data-home-recovery')).toBe('')
    expect(window.document.querySelector('style[data-home-recovery]')?.textContent).toContain('max-width: 42rem')
    expect(notice(window).hidden).toBe(true)
    expect(window.document.getElementById('qf-home-reload')?.textContent).toBe(label)
    expect(notice(window).closest('#app')).toBeNull()
  })

  it.each([['script'], ['link'], ['script', 'link']] as Array<Array<'script' | 'link'>>)('shows a retry when startup resources fail: %s', async (...kinds) => {
    const window = page()
    for (const kind of kinds) fail(window, kind, kind === 'script' ? '/assets/index-abc.js' : '/assets/index-abc.css')
    expect(notice(window).hidden).toBe(false)
    expect(window.document.querySelector('#app > .seo-landing h1')?.textContent).toContain('Everyone Can Be a Creator')
    if (kinds.includes('link')) {
      await mount(window)
      expect(notice(window).hidden).toBe(false)
    }
  })

  it('remembers an error arriving before the body has been parsed', () => {
    const window = new Window()
    windows.push(window)
    const html = renderSitePage(shell, sitePage('/')!)
    window.document.write(html)
    const script = window.document.querySelector('script[data-home-recovery]')!.textContent!
    const body = window.document.body.innerHTML
    window.document.body.innerHTML = ''
    window.eval(script)
    fail(window, 'script', '/assets/index-abc.js')
    window.document.body.innerHTML = body
    window.document.dispatchEvent(new window.Event('DOMContentLoaded'))
    expect(notice(window).hidden).toBe(false)
  })

  it('ignores unrelated resources and script errors after a successful mount', async () => {
    const window = page()
    fail(window, 'script', '/brand/wechat-card.js')
    fail(window, 'link', '/assets/other-page.css')
    await mount(window)
    fail(window, 'script', '/assets/later-page.js')
    expect(notice(window).hidden).toBe(true)
  })

  it('reloads only after a click, preserving the current URL', () => {
    const window = page()
    const reload = vi.spyOn(window.location, 'reload').mockImplementation(() => {})
    fail(window, 'script', '/assets/index-abc.js')
    expect(reload).not.toHaveBeenCalled()
    window.document.querySelector('button')!.click()
    expect(reload).toHaveBeenCalledOnce()
    expect(window.location.href).toBe('https://cheerfulmusic.com/?source=retry#home')
  })

  it('clears an entry failure when the existing application recovers and replaces the initial HTML', async () => {
    const window = page()
    fail(window, 'script', '/assets/index-abc.js')
    expect(notice(window).hidden).toBe(false)
    await mount(window)
    expect(notice(window).hidden).toBe(true)
  })
})
