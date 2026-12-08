import { ensureCreator, requestJson } from '../../../shared/http/api-client'
export interface CreditEntry {
  id:string;kind:string;status:string;amount:number;charged:number;returned:number;
  createdAt:string;returnedAt:string|null;workId:string|null;workTitle:string|null;workDeleted:boolean
}
export interface CreditHistory {
  balance:number;summary:{charged:number;returned:number;spent:number};items:CreditEntry[];
  total:number;page:number;pageSize:number
}
export async function loadCreditHistory(filters:{from:string;to:string;scope:string;kind:string;state:string;page:number}) {
  await ensureCreator()
  const params = new URLSearchParams({...filters,page:String(filters.page)})
  return requestJson<CreditHistory>('app/credits/history?'+params)
}
