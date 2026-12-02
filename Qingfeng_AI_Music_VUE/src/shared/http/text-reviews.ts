import { getJson } from './api-client'

export type TextReviewKind = 'ARTIST_NAME' | 'ARTIST_BIO' | 'SONG_DESCRIPTION'
export type TextReview = { kind: TextReviewKind; status: 'APPROVED' | 'PENDING' | 'REJECTED'; note?: string | null }

export function getProfileTextReviews() {
  return getJson<TextReview[]>('app/artist-profile/text-reviews').catch(() => undefined)
}

export function textReviewMessage(review?: TextReview | null) {
  if (review?.status === 'PENDING') return '新内容正在审核，原内容继续显示。'
  if (review?.status === 'REJECTED') return review.note || '内容未通过审核，请修改后重试。'
  return ''
}
