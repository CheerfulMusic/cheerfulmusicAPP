import { afterEach, describe, expect, it, vi } from 'vitest'
import { applePayGuidance, currentPaymentEnvironment, customMemberPack, exceedsCustomPaymentLimit, paymentEnvironment, readRechargePreference, recommendedPayment, saveRechargePreference } from '../src/modules/identity/model/recharge-experience'
import type { StripePaymentMethod } from '../src/modules/identity/model/stripe-payment-methods'

const iphone='Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Version/18.0 Mobile/15E148 Safari/604.1'
const safari='Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 Version/18.0 Safari/605.1.15'
const chrome='Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 Chrome/145.0.0.0 Safari/537.36'
const offer={id:'standard-USD',title:'300 Credits',amount:25.9,currency:'USD',credits:300}
const methods=(): StripePaymentMethod[] => (['card','apple_pay','wechat_pay'] as const).map(id=>({
  id,enabled:true,reason:'',currencies:['USD'],currencyOptions:[{currency:'USD',enabled:true,reason:''}],packages:[offer],requiresCompatibleDevice:id==='apple_pay',
}))
afterEach(()=>vi.unstubAllGlobals())

it('quotes member credits from whole cents exactly across the supported storage range',()=>{
  for (const [input,credits] of [['1','7'],['1.03','7'],['1.04','8'],['12.99','99'],['13','100'],
    ['13.01','100'],['26.00','200'],['9999999999999999.99','76923076923076923']]) {
    expect(customMemberPack(input!, 'paypal')?.credits).toBe(credits)
  }
  for(const input of ['0','0.99','-1','1e3','1.005','NaN','10000000000000000']) {
    expect(customMemberPack(input,'card')).toBeUndefined()
  }
  let carry = 0, total = 0
  for (let i=0; i<13; i++) {
    const quote=customMemberPack('1.00','card',carry)!
    carry=quote.remainingCents
    total+=Number(quote.credits)
  }
  expect([total,carry]).toEqual([100,0])
  expect(customMemberPack('9999999999999999.99','paypal',12)).toMatchObject({
    credits:'76923076923076923',remainingCents:12,id:'member-pack-v1-999999999999999999-r12-USD',
  })
})

describe('payment recommendations and browser guidance',()=>{
  it('explains the Mac Chrome scan path even if a wallet API is exposed',()=>{
    const environment=paymentEnvironment({userAgent:chrome,canMakePayments:true})
    expect(environment.appleFlow).toBe('scan')
    expect(recommendedPayment(environment,methods(),true,[offer])).toBe('card')
    const text=applePayGuidance(environment,false)
    expect(text.title).toContain('扫码')
    expect(text.detail).toContain('相机')
    expect(text.detail).toContain('iOS 18')
    expect(text.detail).toContain('不要使用微信扫一扫')
  })
  it.each([iphone,safari])('recommends native Apple Pay only after a positive capability result: %s',userAgent=>{
    expect(recommendedPayment(paymentEnvironment({userAgent,canMakePayments:true}),methods(),true,[offer])).toBe('apple_pay')
    expect(recommendedPayment(paymentEnvironment({userAgent,canMakePayments:false}),methods(),true,[offer])).toBe('card')
    expect(recommendedPayment(paymentEnvironment({userAgent}),methods(),true,[offer])).toBe('card')
  })
  it('recognizes an iPad using a desktop Safari user agent',()=>{
    const environment=paymentEnvironment({userAgent:safari,platform:'MacIntel',maxTouchPoints:5,canMakePayments:true})
    expect(environment.appleFlow).toBe('device')
    expect(applePayGuidance(environment,true).detail).not.toContain('iOS 18')
  })
  it('prefers an enabled WeChat quote in WeChat and respects closed server gates',()=>{
    const environment=paymentEnvironment({userAgent:iphone+' MicroMessenger/8.0',canMakePayments:true})
    expect(recommendedPayment(environment,methods(),true,[offer])).toBe('wechat_pay')
    const unavailable=methods().map(method=>({...method,enabled:false}))
    expect(recommendedPayment(environment,unavailable,true,[offer])).toBe('paypal')
    expect(recommendedPayment(environment,unavailable,false,[offer])).toBeUndefined()
  })
  it('does not recommend a wallet without an available server offer',()=>{
    const options=methods();options[1]!.packages=[]
    expect(recommendedPayment(paymentEnvironment({userAgent:iphone,canMakePayments:true}),options,false,[])).toBe('card')
  })
  it('keeps checkout usable when browser wallet queries throw',()=>{
    vi.stubGlobal('window',{ApplePaySession:{canMakePayments(){throw new Error('blocked')}}})
    vi.stubGlobal('navigator',{userAgent:safari,platform:'MacIntel',maxTouchPoints:0})
    expect(currentPaymentEnvironment()).toMatchObject({appleFlow:'mac',nativeApplePay:false})
  })
  it.each([['Mozilla/5.0 (Linux; Android 15) Chrome/145 Mobile Safari/537.36','other'],['','other'],['Mozilla/5.0 (Windows NT 10.0; Win64; x64) Edg/145.0','scan']])('uses conservative guidance for %s',(userAgent,flow)=>{
    expect(paymentEnvironment({userAgent,canMakePayments:true})).toMatchObject({appleFlow:flow,nativeApplePay:false})
  })
})

describe('owner-scoped selection recovery',()=>{
  it('retains identifiers and credit choice, with no stored payment amount',()=>{
    const data=new Map<string,string>();const storage={getItem:(key:string)=>data.get(key)??null,setItem:(key:string,value:string)=>{data.set(key,value)}}
    saveRechargePreference(storage,'owner-one',{method:'apple_pay',currency:'USD',credits:100})
    expect(readRechargePreference(storage,'owner-one')).toEqual({method:'apple_pay',currency:'USD',credits:100})
    expect(readRechargePreference(storage,'owner-two')).toBeUndefined()
    expect([...data.values()][0]).not.toContain('amount')
  })
  it.each(['{','null','{"version":1,"method":"bad","currency":"USD","credits":300}','{"version":1,"method":"card","currency":"XXX","credits":300}','{"version":1,"method":"card","currency":"USD","credits":1}','{"version":2,"method":"card","currency":"USD","credits":300}'])('ignores invalid or expired-shape saved state: %s',value=>{
    expect(readRechargePreference({getItem:()=>value},'owner')).toBeUndefined()
  })
  it('treats denied browser storage as optional',()=>{
    expect(readRechargePreference({getItem(){throw new Error('denied')}},'owner')).toBeUndefined()
    expect(()=>saveRechargePreference({setItem(){throw new Error('denied')}},'owner',{method:'card',currency:'USD',credits:300})).not.toThrow()
  })
})

it('compares published payment method limits to the cent, beyond Number precision', () => {
  const max = '99999999999999999'
  expect(exceedsCustomPaymentLimit('99999999999999998',max)).toBe(false)
  expect(exceedsCustomPaymentLimit(max,max)).toBe(false)
  expect(exceedsCustomPaymentLimit('100000000000000000',max)).toBe(true)
  expect(exceedsCustomPaymentLimit('99999999',99999999)).toBe(false)
  expect(exceedsCustomPaymentLimit('100000000',99999999)).toBe(true)
})
