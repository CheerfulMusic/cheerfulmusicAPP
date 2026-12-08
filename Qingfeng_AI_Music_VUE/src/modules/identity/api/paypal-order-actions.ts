import { currentCreatorId, requestJson } from '../../../shared/http/api-client'
import type { Order } from '../model/order-history'

type Action = 'resume' | 'close' | 'capture' | 'check'
type Result = Omit<Order, 'status' | 'provider'> & {
  status: Order['status'] | 'CHECKOUT' | 'APPROVED'
  checkoutUrl?: string
}

export async function paypalOrderAction(owner: string, orderId: string, action: Action): Promise<Result> {
  if (!owner || currentCreatorId() !== owner) throw new Error('Account changed')
  const path = `app/paypal/orders/${encodeURIComponent(orderId)}`
  const result = await requestJson<Result>(action === 'check' ? path : `${path}/${action}`,
    action === 'check' ? 'GET' : 'POST', undefined, action === 'resume' ? 60000 : 30000)
  if (currentCreatorId() !== owner || result.orderId !== orderId) throw new Error('Account or order changed')
  return result
}
