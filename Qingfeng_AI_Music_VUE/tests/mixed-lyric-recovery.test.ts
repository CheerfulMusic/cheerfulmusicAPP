import {expect,it} from 'vitest'
import {ApiError} from '../src/shared/http/api-client'
import {lyricFailureMessage,lyricNeedsOriginalCheck} from '../src/modules/works/model/lyric-recovery'

it('shows the final bilingual failure and refund message without leaving the request in unknown state',()=>{
  const code='LYRICS_MIXED_LANGUAGE_MISMATCH'
  expect(lyricFailureMessage(code)).toContain('积分会退回')
  expect(lyricNeedsOriginalCheck(new ApiError('不合格',409,code))).toBe(false)
})
