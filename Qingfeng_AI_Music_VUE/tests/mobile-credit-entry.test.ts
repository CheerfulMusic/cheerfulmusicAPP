// @vitest-environment jsdom
import { mount, flushPromises } from '@vue/test-utils'
import { afterEach, expect, it } from 'vitest'
import { createRouter, createMemoryHistory } from 'vue-router'
import MobileCreditEntry from '../src/shared/ui/MobileCreditEntry.vue'
import { setLocale } from '../src/shared/i18n'

afterEach(() => setLocale('zh-CN'))
async function setup(authenticated=true,balance:number|null=181) {
  const router=createRouter({history:createMemoryHistory(),routes:[{path:'/:pathMatch(.*)*',component:{template:'<div/>'}}]})
  await router.push('/create'); await router.isReady()
  return {router,page:mount(MobileCreditEntry,{props:{authenticated,balance},global:{plugins:[router]}})}
}

it('shows the shared balance and navigates the whole capsule to recharge',async()=>{
  const {page,router}=await setup()
  try {
    expect(page.text()).toContain('181'); expect(page.text()).toContain('充值')
    expect(page.get('a').attributes('aria-label')).toContain('181')
    await page.get('a').trigger('click'); await flushPromises()
    expect(router.currentRoute.value.path).toBe('/recharge')
  } finally {page.unmount()}
})

it('retains recharge without leaking an old balance after sign-out or a failed read',async()=>{
  const {page}=await setup()
  try {
    await page.setProps({authenticated:false})
    expect(page.find('.mobile-credit-balance').exists()).toBe(false)
    expect(page.get('a').attributes('href')).toBe('/recharge')
    await page.setProps({authenticated:true,balance:null})
    expect(page.text()).not.toContain('181'); expect(page.text()).toContain('充值')
    await page.setProps({balance:0})
    expect(page.get('strong').text()).toBe('0')
  } finally {page.unmount()}
})

it('shows the complete English balance with a separate unit and recharge action',async()=>{
  setLocale('en')
  const {page}=await setup(true,123456789)
  try {
    expect(page.text()).toContain('Top up'); expect(page.text()).toContain('credits')
    expect(page.get('.mobile-credit-balance strong').text()).toBe('123456789')
    expect(page.get('.mobile-credit-balance > span').text()).toBe('credits')
    expect(page.attributes('aria-label')).toContain('123456789')
    expect(page.attributes('title')).toContain('123456789')
  } finally {page.unmount()}
})
