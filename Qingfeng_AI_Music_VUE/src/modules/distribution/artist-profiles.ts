export const MAX_ARTIST_PROFILE_URL_LENGTH = 2048

export function artistProfileLink(value: string | undefined | null) {
  const candidate = value?.trim() ?? ''
  if (candidate.length > MAX_ARTIST_PROFILE_URL_LENGTH || !/^https?:\/\//i.test(candidate)) return ''
  try {
    const url = new URL(candidate)
    return url.username || url.password || !url.hostname ? '' : url.href
  } catch { return '' }
}
