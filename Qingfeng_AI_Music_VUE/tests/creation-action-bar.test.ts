// @vitest-environment jsdom
import { mount, flushPromises } from '@vue/test-utils'
import { afterEach, expect, it, vi } from 'vitest'
import CreationActionBar from '../src/modules/studio/components/CreationActionBar.vue'

afterEach(() => { document.body.innerHTML = ''; vi.restoreAllMocks() })

it('keeps submit and cost separate, preserving native disabled and form submission', async () => {
  const submit = vi.fn()
  const page = mount({ components: { CreationActionBar }, data: () => ({ busy: true }),
    methods: { submit }, template: `<form @submit.prevent="submit"><CreationActionBar note="歌词 0 · 音乐 5">
      <button type="submit" :disabled="busy">一键生成音乐 →</button>
      <template #cost><span>预计消耗 5 积分</span></template>
    </CreationActionBar></form>` }, { attachTo: document.body })
  try {
    expect(page.get('.studio-submit-cost').text()).toContain('预计消耗 5 积分')
    expect(page.get('button').element.disabled).toBe(true)
    await page.get('button').trigger('click'); expect(submit).not.toHaveBeenCalled()
    await page.setData({ busy: false }); page.get('button').element.click()
    expect(submit).toHaveBeenCalledTimes(1)
  } finally { page.unmount() }
})

it('releases the fixed bar while typing and restores it on blur without leaking listeners', async () => {
  const remove = vi.spyOn(document, 'removeEventListener')
  const input = document.createElement('textarea'); document.body.append(input)
  const page = mount(CreationActionBar, { attachTo: document.body, slots: { default: '<button>生成歌词</button>' } })
  input.focus(); await flushPromises()
  expect(page.classes()).toContain('is-editing')
  input.blur(); await flushPromises()
  expect(page.classes()).not.toContain('is-editing')
  page.unmount()
  expect(remove).toHaveBeenCalledWith('focusin', expect.any(Function))
  expect(remove).toHaveBeenCalledWith('focusout', expect.any(Function))
})

it('does not take over the viewport for embedded photo creation', () => {
  const page = mount(CreationActionBar, { props: { fixed: false }, slots: { default: '<button type="button">核对歌词进度</button>' } })
  try { expect(page.classes()).toContain('is-inline'); expect(page.get('button').attributes('type')).toBe('button') }
  finally { page.unmount() }
})
