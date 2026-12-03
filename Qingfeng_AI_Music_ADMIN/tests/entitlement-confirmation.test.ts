import assert from 'node:assert/strict'
import test from 'node:test'
import { confirmedReceipt, readPending, type PendingEntitlement } from '../src/entitlement-confirmation.ts'
import type { EntitlementOperation } from '../src/model.ts'

const pending: PendingEntitlement = { requestId: '11111111-1111-4111-8111-111111111111', ownerId: '22222222-2222-4222-8222-222222222222',
  actorId: 'staff', stateKey: 'a'.repeat(64), input: { kind: 'CREDITS', amount: 100, plan: null, days: 0, reason: 'COMPENSATION', note: '补发积分' } }
const receipt: EntitlementOperation = { requestId: pending.requestId, ownerId: pending.ownerId, actorId: 'staff', actorName: '管理员',
  ...pending.input, balanceBefore: 20, balanceAfter: 120, startsAt: null, endsAt: null, createdAt: '2026-12-03T00:00:00Z' }

test('restores the original operation for the same employee without a new request ID', () => {
  assert.deepEqual(readPending(JSON.stringify(pending), 'staff'), pending)
})
test('rejects another employee and corrupted pending operations', () => {
  for (const value of [{ ...pending, actorId: 'another' }, { ...pending, requestId: 'new' }, { ...pending, stateKey: '' },
    { ...pending, input: { ...pending.input, amount: 0 } }, { ...pending, input: { ...pending.input, days: 7 } }])
    assert.throws(() => readPending(JSON.stringify(value), 'staff'))
})
test('accepts only a complete matching credit receipt', () => {
  assert.equal(confirmedReceipt(receipt, pending), true)
  for (const change of [{ ownerId: 'wrong' }, { actorId: 'wrong' }, { amount: 200 }, { requestId: 'wrong' }, { balanceAfter: NaN }, { createdAt: 'invalid' }, { endsAt: '2026-12-31T00:00:00Z' }])
    assert.equal(confirmedReceipt({ ...receipt, ...change }, pending), false)
})
test('membership confirmation requires the requested duration, no credits and valid dates', () => {
  const gift = { ...pending, input: { ...pending.input, kind: 'MEMBERSHIP' as const, amount: 0, days: 30, plan: 'basic' } }
  const result = { ...receipt, ...gift.input, startsAt: '2026-12-03T00:00:00Z', endsAt: '2027-01-02T00:00:00Z' }
  assert.deepEqual(readPending(JSON.stringify(gift), 'staff'), gift)
  assert.equal(confirmedReceipt(result, gift), true)
  assert.equal(confirmedReceipt({ ...result, amount: 100 }, gift), false)
  assert.equal(confirmedReceipt({ ...result, endsAt: result.startsAt }, gift), false)
})
