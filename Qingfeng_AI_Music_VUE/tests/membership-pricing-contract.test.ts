// @vitest-environment jsdom
import { afterEach, expect, it, vi } from 'vitest'
import { requestJson, resetCreatorSession } from '../src/shared/http/api-client'

afterEach(()=>{vi.unstubAllGlobals();resetCreatorSession()})
const readQuote=(body:unknown)=>{
  vi.stubGlobal('fetch',vi.fn(async()=>new Response(JSON.stringify(body),{status:200,headers:{'Content-Type':'application/json'}})))
  return requestJson('app/stripe/membership/upgrade/quote','POST',{plan:'standard'},30000,{apiBase:'https://fixture.invalid/api',csrf:'fixture'})
}

it('parses a real HTTP tax-inclusive upgrade quote without adding tax to the total',async()=>{
  const quote={amountMinor:1600,baseAmountMinor:1600,taxMinor:267,taxIncluded:true,pending:false}
  await expect(readQuote(quote)).resolves.toEqual(quote)
})

it.each([
  {amountMinor:1600,baseAmountMinor:1600,taxMinor:0,taxIncluded:true,pending:false},
  {amountMinor:1600,baseAmountMinor:1600,taxIncluded:true,pending:true},
  {amountMinor:1920,baseAmountMinor:1600,taxIncluded:false,pending:true},
])('keeps zero-tax and saved pending quotes readable (%j)',async quote=>{
  await expect(readQuote(quote)).resolves.toEqual(quote)
})

it.each([
  {amountMinor:1920,baseAmountMinor:1600,taxMinor:320,taxIncluded:true,pending:false},
  {amountMinor:1600,baseAmountMinor:1600,taxMinor:1601,taxIncluded:true},
  {amountMinor:1600,baseAmountMinor:1600,taxMinor:-1,taxIncluded:true},
  {amountMinor:1600,baseAmountMinor:1600,taxIncluded:true,pending:false},
  {amountMinor:1920,baseAmountMinor:1600,taxMinor:320},
])('rejects an inconsistent or obsolete new-payment quote (%j)',async quote=>{
  await expect(readQuote(quote)).rejects.toMatchObject({code:'INVALID_RESPONSE'})
})
