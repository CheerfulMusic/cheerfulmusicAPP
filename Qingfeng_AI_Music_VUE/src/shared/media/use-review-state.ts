import { onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'

/** Shared by image and text notices; never allow a late response to cross targets. */
export function useReviewState<T extends { id?: string; status: string }>(options: {
  read: () => Promise<T | undefined>; key: () => unknown; refresh: () => unknown;
  changed: (review: T) => void; failure: string; fallback?: () => string | undefined;
  seed?: () => T | undefined;
}) {
  const review = shallowRef<T>(), error = ref(''), busy = ref(false), waiting = ref(false)
  let timer: ReturnType<typeof setTimeout> | undefined, turn = 0, disposed = false, queued = false, until = Date.now() + 300000
  function follow() {
    clearTimeout(timer)
    if (disposed || document.visibilityState === 'hidden') return
    if (!error.value && !['PENDING', 'PROCESSING'].includes(review.value?.status || options.fallback?.() || '')) return
    if (Date.now() >= until) { waiting.value = true; return }
    timer = setTimeout(() => { void load(false) }, error.value ? 15000 : 5000)
  }
  async function load(reset = true) {
    if (disposed) return
    if (busy.value) { queued ||= reset; return }
    if (reset) { until = Date.now() + 300000; waiting.value = false }
    const current = turn
    busy.value = true
    try {
      const next = await options.read()
      if (disposed || current !== turn) return
      error.value = ''
      if (next && JSON.stringify(next) !== JSON.stringify(review.value)) { review.value = next; options.changed(next) }
      else if (!next) review.value = undefined
    } catch { if (current === turn && !disposed) error.value = options.failure }
    finally { finish(current) }
  }
  function finish(current: number) {
    if (current !== turn || disposed) return
    busy.value = false
    if (queued) { queued = false; void load() } else follow()
  }
  async function act(action: (id: string) => Promise<T>) {
    const id = review.value?.id, current = turn
    if (!id || busy.value) return
    busy.value = true; error.value = ''; clearTimeout(timer)
    try {
      const next = await action(id)
      if (current !== turn || disposed) return
      review.value = next; options.changed(next); until = Date.now() + 300000; waiting.value = false
    } catch (cause) { if (current === turn && !disposed) error.value = cause instanceof Error ? cause.message : '操作暂未完成，请刷新核对。' }
    finally { finish(current) }
  }
  function visible() { if (document.visibilityState === 'visible') void load(); else clearTimeout(timer) }
  function reset() {
    turn++; clearTimeout(timer); busy.value = false; queued = false; review.value = options.seed?.(); error.value = ''
    if (review.value) options.changed(review.value)
    void load()
  }
  watch(options.key, reset, { immediate: true })
  if (options.seed) watch(options.seed, value => { if (JSON.stringify(value) !== JSON.stringify(review.value)) reset() })
  watch(options.refresh, () => { void load() })
  onMounted(() => document.addEventListener('visibilitychange', visible))
  onBeforeUnmount(() => { disposed = true; turn++; clearTimeout(timer); document.removeEventListener('visibilitychange', visible) })
  return { review, error, busy, waiting, load, act }
}
