type JobState = 'PENDING' | 'READY' | 'RATE_LIMITED'

export interface ShareVideoJob {
  owner: string
  context: string
  startMillis: number
  id: string
  state: JobState
  savedAt: number
}

const jobs = new Map<string, ShareVideoJob>()
const lifetime = 5 * 60_000
const limit = 8
let activeOwner = ''

function key(owner: string, context: string, startMillis: number) {
  return JSON.stringify([owner, context, startMillis])
}

function prune(owner: string) {
  if (activeOwner && activeOwner !== owner) jobs.clear()
  activeOwner = owner
  const now = Date.now()
  for (const [id, job] of jobs) if (now - job.savedAt >= lifetime) jobs.delete(id)
}

export function cachedShareVideoJob(owner: string, context: string, startMillis: number): ShareVideoJob | undefined {
  if (!owner || !context) return
  prune(owner)
  return jobs.get(key(owner, context, startMillis))
}

export function rememberShareVideoJob(owner: string, context: string, startMillis: number, id: string, state: JobState) {
  if (!owner || !context || (state !== 'RATE_LIMITED' && !/^[a-f0-9]{64}$/.test(id))) return
  prune(owner)
  const cacheKey = key(owner, context, startMillis)
  if (state === 'RATE_LIMITED' && jobs.get(cacheKey)?.state === state) return
  jobs.delete(cacheKey)
  jobs.set(cacheKey, { owner, context, startMillis, id, state, savedAt: Date.now() })
  while (jobs.size > limit) jobs.delete(jobs.keys().next().value!)
}

export function forgetShareVideoJob(owner: string, context: string, startMillis: number) {
  if (!owner || !context) return
  prune(owner)
  jobs.delete(key(owner, context, startMillis))
}

export function clearShareVideoJobs() {
  jobs.clear()
  activeOwner = ''
}
