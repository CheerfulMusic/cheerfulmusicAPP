import assert from 'node:assert/strict'
import test from 'node:test'
import { move, placementVersion, slotLabel } from '../src/model.ts'

test('moves a row without changing the original and ignores invalid moves', () => {
  const items = ['a', 'b', 'c']
  assert.deepEqual(move(items, 0, 2), ['b', 'c', 'a'])
  assert.deepEqual(items, ['a', 'b', 'c'])
  assert.deepEqual(move(items, 0, 3), items)
})
test('publishing submits both the draft and current published revisions', () => {
  assert.deepEqual(placementVersion({ key: 'discover.featured', revision: 4, publishedVersion: 2,
    draft: { enabled: true, items: [] } }), { expectedDraftRevision: 4, expectedPublishedVersion: 2 })
  assert.equal(slotLabel('home.trending.electronic'), '首页 · 电子')
})
