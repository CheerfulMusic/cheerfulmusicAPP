import { computed, ref, watch } from 'vue'
import { usePlayer } from './store'

/** Preview range input locally; only a committed change may seek the audio. */
export function useSeekProgress(position: () => number) {
  const player = usePlayer()
  const draft = ref<number | null>(null)
  const time = computed(() => draft.value ?? position())
  let pointer = false
  function cancel() { draft.value = null; pointer = false }
  function commit() {
    if (draft.value !== null) player.seek(draft.value)
    cancel()
  }
  // WebKit may blur a focused range during pointerdown, before its change event.
  function blur() { if (!pointer) cancel() }
  function pointerDown() { pointer = true }
  function pointerUp() { pointer = false }
  watch([() => player.current?.id, () => player.current?.audio], cancel, { flush: 'sync' })
  return { draft, time, commit, cancel, blur, pointerDown, pointerUp }
}
