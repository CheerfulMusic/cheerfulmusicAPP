import { ApiError, getJson, requestJson } from './api-client'

export type ImageReviewKind = 'PROFILE_AVATAR' | 'PROFILE_COVER' | 'SONG_COVER' | 'DISTRIBUTION_COVER' | 'ALBUM_COVER'
export type ImageReviewStatus = 'APPROVED' | 'PENDING' | 'REJECTED' | 'PROCESSING'
export type ImageReview = {
  id?: string; kind: ImageReviewKind; status: ImageReviewStatus; reasonCode?: string; message?: string;
  canRetry?: boolean; canAppeal?: boolean; reviewNote?: string | null; reviewedAt?: string | null;
  retryAt?: string | null; coverId?: string | null; generated?: boolean;
}

export function readImageReviews(target?: string, cover?: string) {
  const params = new URLSearchParams()
  if (target) params.set('target', target)
  if (cover) params.set('cover', cover)
  const query = params.size ? '?' + params : ''
  return getJson<ImageReview[]>('app/image-reviews' + query)
}

export async function getImageReviews(target?: string) {
  return readImageReviews(target).catch(() => undefined)
}

export const retryImageReview = (id: string) => requestJson<ImageReview>(`app/image-reviews/${encodeURIComponent(id)}/retry`, 'POST', {})
export const appealImageReview = (id: string) => requestJson<ImageReview>(`app/image-reviews/${encodeURIComponent(id)}/appeal`, 'POST', {})

export function imageReviewStatus(error: unknown): ImageReviewStatus | undefined {
  if (!(error instanceof ApiError)) return
  if (error.code === 'IMAGE_REVIEW_PENDING') return 'PENDING'
  if (error.code === 'IMAGE_REVIEW_PROCESSING') return 'PROCESSING'
  if (error.code === 'IMAGE_REVIEW_REJECTED') return 'REJECTED'
}

export function imageReviewMessage(status?: ImageReviewStatus | ImageReview): string {
  if (status && typeof status === 'object') return status.message || imageReviewMessage(status.status)
  if (status === 'PROCESSING') return '图片已保存，正在自动审核。当前图片继续显示。'
  if (status === 'PENDING') return '新图片正在审核，当前图片继续显示。'
  if (status === 'REJECTED') return '图片未通过审核，请更换图片。'
  return ''
}
