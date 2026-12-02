// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { defineComponent, ref } from 'vue'
import { enableAutoUnmount, mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import CreationMusicChoices from '../src/modules/studio/components/CreationMusicChoices.vue'
import type { MusicCatalog, MusicPreferences } from '../src/modules/works/api/music-settings'
import { setLocale } from '../src/shared/i18n'

const catalog: MusicCatalog = JSON.parse(readFileSync('../Qingfeng_AI_Music/qf-infrastructure/src/main/resources/music/catalog-v1.json', 'utf8'))
const legacy: MusicPreferences = {version:1, recipeId:null, choices:{emotion:['warm'], tempo:['bright']}, vocalGender:'AUTO', freeText:'', negativeText:''}

function mountChoices(saved = legacy) {
  return mount(defineComponent({
    components: { CreationMusicChoices },
    setup: () => ({ prefs: ref<MusicPreferences>(JSON.parse(JSON.stringify(saved))), catalog }),
    template: '<CreationMusicChoices v-model="prefs" :catalog="catalog" :disabled="false" />',
  }), { global: { stubs: { Teleport: true } } })
}

enableAutoUnmount(afterEach)
beforeEach(() => {
  setLocale('zh-CN')
  vi.spyOn(HTMLDialogElement.prototype, 'showModal').mockImplementation(function (this: HTMLDialogElement) { this.open = true })
  vi.spyOn(HTMLDialogElement.prototype, 'close').mockImplementation(function (this: HTMLDialogElement) { this.open = false })
})
afterEach(() => { vi.restoreAllMocks(); setLocale('zh-CN') })

it('restores legacy choices, applies or cancels moods, and blocks a conflicting drum kit', async () => {
  const panel = mountChoices()
  const rows = panel.findAll('fieldset .creation-choice-row')
  expect(rows.map(row => row.get('strong').text())).toEqual(['曲风', '鼓点力度', '速度'])
  expect(rows[2].get('[aria-pressed="true"]').text()).toContain('快速')
  expect(panel.get('.creation-more-toggle').text()).toContain('已选情绪 · 温暖')
  const choose = async (name: string) => {
    const button = panel.findAll('button').find(item => item.text().replace('✓', '').trim() === name)
    expect(button, name).toBeDefined()
    await button!.trigger('click')
  }
  await choose('无鼓')
  await panel.get('.creation-more-toggle').trigger('click')
  expect(panel.get('dialog .creation-choice-row strong').text()).toBe('情绪')
  await choose('架子鼓')
  expect(panel.get('dialog [role="status"]').text()).toContain('无鼓与架子鼓冲突')
  await choose('思念')
  await choose('取消')
  expect(panel.vm.prefs.choices.emotion).toEqual(['warm'])
  await panel.get('.creation-more-toggle').trigger('click')
  await choose('思念')
  await choose('应用设置')
  expect(panel.get('.creation-more-toggle').text()).toContain('温暖、思念')
  await rows[1].get('button').trigger('click')
  expect(panel.vm.prefs.choices.drumIntensity).toEqual([])
  expect(panel.vm.prefs.choices.instruments).toBeUndefined()

  setLocale('en')
  const restored = mountChoices(panel.vm.prefs)
  expect(restored.text()).toContain('Drum intensity')
  expect(restored.text()).toContain('Hard-hitting drums')
  expect(restored.text()).toContain('Mid-tempo')
  expect(restored.get('.creation-more-toggle').text()).toContain('Warm, Longing')
})
