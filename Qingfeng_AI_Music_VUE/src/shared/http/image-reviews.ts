import { ApiError, getJson } from './api-client'

export type ImageReviewKind = 'PROFILE_AVATAR' | 'PROFILE_COVER' | 'SONG_COVER' | 'DISTRIBUTION_COVER'
export type ImageReviewStatus = 'APPROVED' | 'PENDING' | 'REJECTED' | 'PROCESSING'
type ImageReview = { kind: ImageReviewKind; status: ImageReviewStatus }

export async function getImageReviews(target?: string) {
  const query = target ? '?' + new URLSearchParams({ target }) : ''
  return getJson<ImageReview[]>('app/image-reviews' + query).catch(() => undefined)
}

export function imageReviewStatus(error: unknown): ImageReviewStatus | undefined {
  if (!(error instanceof ApiError)) return
  if (error.code === 'IMAGE_REVIEW_PENDING') return 'PENDING'
  if (error.code === 'IMAGE_REVIEW_REJECTED') return 'REJECTED'
}

export function imageReviewMessage(status?: ImageReviewStatus) {
  if (status === 'PENDING') return '新图片正在审核，当前图片继续显示。'
  if (status === 'REJECTED') return '图片未通过审核，请更换图片。'
  return ''
}
