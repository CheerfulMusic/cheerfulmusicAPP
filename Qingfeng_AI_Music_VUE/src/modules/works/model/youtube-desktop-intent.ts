/** Tab-local intent only; OAuth tokens remain exclusively on the server. */
export interface YoutubeDesktopContext {
  owner: string; work: string; asset: string; title: string; artist: string; link: string
}
const key = 'qingfeng.youtube.desktop-intent.v1'
const lifetime = 10 * 60_000
export function rememberYoutubeDesktopIntent(context: YoutubeDesktopContext): boolean {
  if (!context.owner) return false
  try { sessionStorage.setItem(key, JSON.stringify({ context, created: Date.now() })); return true }
  catch { return false }
}
export function consumeYoutubeDesktopIntent(context: YoutubeDesktopContext): boolean {
  try {
    const raw = sessionStorage.getItem(key)
    sessionStorage.removeItem(key)
    if (!raw || !context.owner) return false
    const saved = JSON.parse(raw)
    const age = Date.now() - saved.created
    return Number.isFinite(age) && age >= 0 && age < lifetime
      && Object.entries(context).every(([name, value]) => saved.context?.[name] === value)
  } catch { return false }
}
export function clearYoutubeDesktopIntent() {
  try { sessionStorage.removeItem(key) } catch { /* No automatic continuation without tab storage. */ }
}
