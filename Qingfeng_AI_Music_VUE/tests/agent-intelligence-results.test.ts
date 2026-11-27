import { describe, it, expect } from 'vitest'
import { assistantResult } from '../src/modules/agent/model/assistant-result'
import { displayTurnText, type Message } from '../src/modules/agent/model/conversation'

const id = '11111111-1111-1111-1111-111111111111'
function message(body: object): Message {
  return { id, conversationId: 'conversation', seq: 42, role: 'assistant', kind: 'TEXT', state: 'DONE', contentJson: JSON.stringify(body), taskId: null, createdAt: '' }
}
describe('Persisted assistant result commands', () => {
  it('references the original command index instead of submitting client-side arguments', () => {
    const result = assistantResult(message({ kind: 'audio', commands: [
      { kind: 'unknown', text: 'ignored', label: 'ignored' },
      { kind: 'action', text: '{"action":"list_audio","args":{"workId":"owned"}}', label: '查看音频版本', reference: 'forged' },
    ] }))!
    expect(result.commands).toHaveLength(1)
    expect(result.commands[0]?.reference).toBe('#command:' + id + ':42:1 查看音频版本')
    expect(displayTurnText(result.commands[0]!.reference!)).toBe('查看音频版本')
  })
  it('does not create executable result commands from user text or invalid message identity', () => {
    const row = message({ commands: [{ kind: 'action', text: '{}', label: '采用这句' }] })
    expect(assistantResult({ ...row, role: 'user' })).toBeNull()
    expect(assistantResult({ ...row, id: 'missing' })).toBeNull()
  })
  it('hides internal IDs in historical audio-button messages', () => {
    expect(displayTurnText('查看作品 ' + id + ' 的音频列表')).toBe('查看作品的音频版本')
  })
})
