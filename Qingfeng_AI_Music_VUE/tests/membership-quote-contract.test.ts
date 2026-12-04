import { expect, it } from 'vitest'
import { validResponse } from '../src/shared/http/response-contracts'
const path='app/stripe/membership/upgrade/quote'
it.each([
  {amountMinor:1600,baseAmountMinor:1600,taxMinor:267,taxIncluded:true},
  {amountMinor:1600,baseAmountMinor:1600,taxMinor:0,taxIncluded:true},
  {amountMinor:1600,baseAmountMinor:1600,taxIncluded:true,pending:true},
  {amountMinor:1920,baseAmountMinor:1600,taxMinor:320,taxIncluded:false},
])('decodes an authenticated upgrade quote without adding included tax twice: %j',quote=>{
  expect(validResponse(path,'POST',quote)).toBe(true)
})
it.each([
  {amountMinor:1920,baseAmountMinor:1600,taxMinor:320,taxIncluded:true},
  {amountMinor:1600,baseAmountMinor:1600,taxMinor:-1,taxIncluded:true},
  {amountMinor:1600,baseAmountMinor:1600,taxMinor:1601,taxIncluded:true},
  {amountMinor:1600,baseAmountMinor:1600,taxMinor:1.2,taxIncluded:true},
  {amountMinor:'1600',baseAmountMinor:1600,taxMinor:0,taxIncluded:true},
  {amountMinor:1600,baseAmountMinor:1600,taxMinor:267},
])('rejects inconsistent or invalid upgrade amounts: %j',quote=>{
  expect(validResponse(path,'POST',quote)).toBe(false)
})
