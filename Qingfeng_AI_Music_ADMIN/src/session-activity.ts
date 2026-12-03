export const sessionExpiredEvent = 'qf-admin-session-expired'
export const activityInterval = 5 * 60_000

type Options = {
  enabled: () => boolean
  visible: () => boolean
  renew: () => Promise<unknown>
  check: () => Promise<unknown>
  expired: () => void
  now?: () => number
}

/** Only fresh human input can cause renewal. Background status checks never renew. */
export function sessionActivity(options: Options) {
  const now = options.now ?? Date.now
  let lastCheck = now()
  let lastRenewal = Number.NEGATIVE_INFINITY
  let lastInput: number | undefined
  let inFlight = false
  let disposed = false
  async function tick() {
    const time = now()
    if (disposed || inFlight || !options.enabled() || !options.visible()) return
    const input = lastInput
    const renew = input !== undefined && time - input <= activityInterval && time - lastRenewal >= activityInterval
    if (!renew && time - lastCheck < activityInterval) return
    lastInput = undefined
    lastCheck = time
    if (renew) lastRenewal = time
    inFlight = true
    try { await (renew ? options.renew() : options.check()) }
    catch (cause) {
      if (!disposed && (cause as { status?: number })?.status === 401) options.expired()
      // A lost renewal response must not cause an indefinite stream of keepalives.
    } finally { inFlight = false }
  }
  return {
    activity() {
      if (disposed || !options.enabled() || !options.visible()) return
      lastInput = now()
      void tick()
    },
    tick,
    dispose() { disposed = true; lastInput = undefined },
  }
}

export function watchSessionActivity(options: Omit<Options, 'visible'>) {
  const activity = sessionActivity({ ...options, visible: () => document.visibilityState === 'visible' })
  const input = (event: Event) => { if (event.isTrusted) activity.activity() }
  const events = ['pointerdown', 'keydown', 'input', 'wheel', 'touchstart']
  for (const name of events) window.addEventListener(name, input, { capture: true, passive: true })
  const timer = window.setInterval(() => { void activity.tick() }, 60_000)
  const visible = () => { void activity.tick() }
  document.addEventListener('visibilitychange', visible)
  return () => {
    activity.dispose()
    clearInterval(timer)
    for (const name of events) window.removeEventListener(name, input, true)
    document.removeEventListener('visibilitychange', visible)
  }
}
