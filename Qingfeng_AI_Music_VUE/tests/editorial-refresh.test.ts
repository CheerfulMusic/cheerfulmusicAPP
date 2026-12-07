// @vitest-environment happy-dom
import { afterEach, expect, it, vi } from 'vitest'
import { defineComponent, h, KeepAlive, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { useEditorialReturnRefresh } from '../src/shared/http/editorial-refresh'
afterEach(() => { vi.restoreAllMocks() })

it('refreshes on return, coalesces focus events and removes listeners on unmount', async () => {
  let now = 10000
  vi.spyOn(Date, 'now').mockImplementation(() => now)
  let visible = 'visible'
  vi.spyOn(document, 'visibilityState', 'get').mockImplementation(() => visible as DocumentVisibilityState)
  const reload = vi.fn().mockResolvedValue(undefined)
  const wrapper = mount(defineComponent({ setup() { useEditorialReturnRefresh(reload); return () => h('div') } }))
  now += 2000; visible = 'hidden'; document.dispatchEvent(new Event('visibilitychange')); await flushPromises()
  expect(reload).not.toHaveBeenCalled()
  visible = 'visible'; document.dispatchEvent(new Event('visibilitychange')); window.dispatchEvent(new Event('focus')); await flushPromises()
  expect(reload).toHaveBeenCalledTimes(1)
  wrapper.unmount(); now += 2000; window.dispatchEvent(new Event('focus')); await flushPromises()
  expect(reload).toHaveBeenCalledTimes(1)
})
it('reloads a kept-alive page on activation and skips inactive pages', async () => {
  const reload = vi.fn().mockResolvedValue(undefined), shown = ref(true)
  const Child = defineComponent({ setup() { useEditorialReturnRefresh(reload); return () => h('div') } })
  const wrapper = mount(defineComponent({ setup: () => () => h(KeepAlive, null, { default: () => shown.value ? h(Child) : null }) }))
  await flushPromises(); expect(reload).not.toHaveBeenCalled()
  shown.value = false; await flushPromises(); window.dispatchEvent(new Event('focus')); await flushPromises()
  expect(reload).not.toHaveBeenCalled()
  shown.value = true; await flushPromises(); expect(reload).toHaveBeenCalledTimes(1)
  wrapper.unmount()
})
