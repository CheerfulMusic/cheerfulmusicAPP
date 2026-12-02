import type { EntitlementGrant, EntitlementOperation } from './model.ts'

export type PendingEntitlement = EntitlementGrant & { ownerId: string; actorId: string }
const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
const plans = ['basic', 'standard', 'premium']
export function readPending(raw: string, actorId: string): PendingEntitlement {
  const value = JSON.parse(raw) as PendingEntitlement
  const input = value?.input
  if (!value || value.actorId !== actorId || !uuid.test(value.requestId) || !uuid.test(value.ownerId)
    || !/^[0-9a-f]{64}$/.test(value.stateKey) || !input || !['OPERATIONS', 'COMPENSATION', 'EVENT', 'OTHER'].includes(input.reason)
    || typeof input.note !== 'string' || !input.note.trim() || input.note.length > 1000
    || !(input.kind === 'CREDITS' && Number.isSafeInteger(input.amount) && input.amount > 0 && input.amount <= 1_000_000 && input.days === 0 && input.plan === null
      || input.kind === 'MEMBERSHIP' && input.amount === 0 && Number.isInteger(input.days) && input.days >= 1 && input.days <= 365 && plans.includes(input.plan ?? '')))
    throw new Error('上次发放的确认信息无法读取，请先让管理员核对发放记录。')
  return value
}

export function confirmedReceipt(receipt: EntitlementOperation, pending: PendingEntitlement): boolean {
  const input = pending.input
  return !!receipt && receipt.requestId === pending.requestId && receipt.actorId === pending.actorId && receipt.ownerId === pending.ownerId
    && receipt.kind === input.kind && receipt.amount === input.amount && receipt.plan === input.plan && receipt.days === input.days
    && receipt.reason === input.reason && receipt.note === input.note
    && Number.isSafeInteger(receipt.balanceBefore) && Number.isSafeInteger(receipt.balanceAfter)
    && typeof receipt.actorName === 'string' && Number.isFinite(Date.parse(receipt.createdAt))
    && (input.kind === 'CREDITS' ? receipt.startsAt === null && receipt.endsAt === null
      : !!receipt.startsAt && !!receipt.endsAt && Date.parse(receipt.startsAt) < Date.parse(receipt.endsAt))
}
