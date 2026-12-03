import assert from 'node:assert/strict'
import test from 'node:test'
import { activityInterval, sessionActivity } from '../src/session-activity.ts'

function fixture() {
  const state = { time: 0, enabled: true, visible: true, renewals: 0, checks: 0, expired: 0, failure: 0 }
  const activity = sessionActivity({
    now: () => state.time, enabled: () => state.enabled, visible: () => state.visible,
    renew: async () => { state.renewals++; if (state.failure) throw { status: state.failure } },
    check: async () => { state.checks++; if (state.failure) throw { status: state.failure } },
    expired: () => { state.expired++; state.enabled = false },
  })
  return { state, activity }
}

test('only renews when there has been recent input and throttles repeated interaction', async () => {
  const { state, activity } = fixture()
  for (let index = 0; index < 100; index++) activity.activity()
  assert.equal(state.renewals, 1)
  await Promise.resolve()
  state.time = activityInterval
  await activity.tick()
  assert.equal(state.renewals, 2)
  await activity.tick()
  assert.equal(state.renewals, 2)
  state.time += activityInterval
  await activity.tick()
  assert.equal(state.checks, 1)
  assert.equal(state.renewals, 2)
})

test('an unattended open tab only checks status and never renews', async () => {
  const { state, activity } = fixture()
  for (let minute = 5; minute <= 8 * 60; minute += 5) {
    state.time = minute * 60_000
    await activity.tick()
  }
  assert.equal(state.renewals, 0)
  assert.equal(state.checks, 96)
})

test('hidden pages do not send requests and stale input cannot renew after returning', async () => {
  const { state, activity } = fixture()
  state.visible = false
  state.time += activityInterval * 2
  activity.activity()
  await activity.tick()
  assert.equal(state.renewals + state.checks, 0)
  state.visible = true
  await activity.tick()
  assert.equal(state.checks, 1)
  assert.equal(state.renewals, 0)
})

test('a recent background check cannot delay renewal when a person returns near idle expiry', async () => {
  const { state, activity } = fixture()
  state.time = 8 * 3600_000 - 2 * 60_000
  await activity.tick()
  assert.equal(state.checks, 1)
  state.time += 60_000
  activity.activity()
  await Promise.resolve()
  assert.equal(state.renewals, 1)
})

test('a new operation after a long pause checks the server immediately and cannot revive expiration', async () => {
  const { state, activity } = fixture()
  state.time = 8 * 3600_000
  state.failure = 401
  activity.activity()
  await Promise.resolve()
  assert.equal(state.renewals, 1)
  assert.equal(state.expired, 1)
  state.time += activityInterval
  activity.activity()
  await activity.tick()
  assert.equal(state.renewals, 1)
})

test('network failures do not log out or retry keepalive indefinitely without fresh input', async () => {
  const { state, activity } = fixture()
  state.failure = 503
  activity.activity()
  await Promise.resolve()
  state.time = activityInterval
  await activity.tick()
  state.time += activityInterval
  await activity.tick()
  assert.equal(state.expired, 0)
  assert.equal(state.renewals, 1)
  assert.equal(state.checks, 2)
})

test('cleanup stops all activity and polling', async () => {
  const { state, activity } = fixture()
  activity.dispose()
  state.time = activityInterval
  activity.activity()
  await activity.tick()
  assert.equal(state.renewals + state.checks, 0)
})
