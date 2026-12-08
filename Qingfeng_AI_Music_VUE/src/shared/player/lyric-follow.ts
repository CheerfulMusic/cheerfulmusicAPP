import { nextTick, onBeforeUnmount, onMounted, ref, watch, type Ref } from 'vue'

/** Shared by the song detail and both player layouts. Scroll only the lyric viewport. */
export function useLyricFollow(viewport: Ref<HTMLElement | undefined>, anchor: () => number, enabled: () => boolean) {
  const following = ref(true)
  let timer: ReturnType<typeof setTimeout> | undefined, disposed = false
  async function center(smooth = true) {
    await nextTick()
    const body = viewport.value
    if (disposed || !body || !following.value || !enabled()) return
    const row = body.querySelector<HTMLElement>(`[data-line="${anchor()}"]`)
    if (!row) return
    const top = body.scrollTop + row.getBoundingClientRect().top - body.getBoundingClientRect().top - body.clientHeight / 2 + row.offsetHeight / 2
    body.scrollTo({ top: Math.max(0, top), behavior: smooth && !window.matchMedia('(prefers-reduced-motion: reduce)').matches ? 'smooth' : 'instant' })
  }
  function resume(smooth = true) {
    clearTimeout(timer); following.value = true
    void center(smooth)
  }
  function manualScroll() {
    if (!enabled()) return
    following.value = false; clearTimeout(timer)
    timer = setTimeout(() => resume(), 6000)
  }
  function visible() { if (document.visibilityState === 'visible') resume(false) }
  watch([anchor, enabled], () => {
    if (!enabled()) clearTimeout(timer)
    else if (following.value) void center()
  })
  onMounted(() => document.addEventListener('visibilitychange', visible))
  onBeforeUnmount(() => { disposed = true; clearTimeout(timer); document.removeEventListener('visibilitychange', visible) })
  return { following, center, resume, manualScroll }
}
