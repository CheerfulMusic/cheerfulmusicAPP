import { shareExcerptSeconds } from './song-share-video'

export function browserSongVideoType(): string | undefined {
  if (typeof AudioContext === 'undefined' || typeof MediaRecorder === 'undefined'
    || typeof HTMLCanvasElement.prototype.captureStream !== 'function') return
  return ['video/mp4;codecs=avc1,mp4a.40.2', 'video/mp4;codecs=avc1,mp4a'].find(type => MediaRecorder.isTypeSupported(type))
}

async function loadAudio(context: AudioContext, url: string, signal: AbortSignal) {
  const response = await fetch(url, { signal, credentials: 'same-origin' })
  const limit = 128 * 1024 * 1024
  if (!response.ok || !response.body || Number(response.headers.get('Content-Length')) > limit) {
    await response.body?.cancel()
    throw new Error('Song audio unavailable')
  }
  const reader = response.body.getReader()
  const parts: Uint8Array<ArrayBuffer>[] = []
  let length = 0
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    length += value.byteLength
    if (length > limit) {
      await reader.cancel()
      throw new Error('Song audio too large')
    }
    parts.push(value)
  }
  const declared = Number(response.headers.get('Content-Length'))
  if (declared > 0 && length !== declared) throw new Error('Song audio download incomplete')
  return context.decodeAudioData(await new Blob(parts).arrayBuffer())
}

/** Call from a click so that the browser can activate Web Audio before fetching the song. */
export async function recordBrowserSongVideo(card: Blob, audioUrl: string, startSeconds: number,
  signal: AbortSignal): Promise<{ blob: Blob; start: number }> {
  const mimeType = browserSongVideoType()
  if (!mimeType || signal.aborted) throw new Error('Recording unavailable')
  const context = new AudioContext()
  let stream: MediaStream | undefined
  let recorder: MediaRecorder | undefined
  let repaint: ReturnType<typeof setInterval> | undefined
  let cardUrl: string | undefined
  let abort!: () => void
  const aborted = new Promise<never>((_, reject) => { abort = () => reject(new DOMException('Recording cancelled', 'AbortError')) })
  signal.addEventListener('abort', abort, { once: true })
  try {
    cardUrl = URL.createObjectURL(card)
    const image = new Image()
    image.src = cardUrl
    const [, , audio] = await Promise.race([
      Promise.all([context.resume(), image.decode(), loadAudio(context, audioUrl, signal)]), aborted,
    ])
    const canvas = document.createElement('canvas')
    canvas.width = image.naturalWidth
    canvas.height = image.naturalHeight
    const graphics = canvas.getContext('2d')
    if (!graphics) throw new Error('Share card canvas unavailable')
    const paint = () => graphics.drawImage(image, 0, 0)
    const start = startSeconds >= 0 && startSeconds < audio.duration ? startSeconds : 0
    const source = context.createBufferSource()
    source.buffer = audio
    const destination = context.createMediaStreamDestination()
    source.connect(destination)
    // A silent clock pads short excerpts and stops the recorder on the audio timeline.
    const clock = context.createConstantSource()
    clock.offset.value = 0
    clock.connect(destination)
    paint()
    stream = canvas.captureStream(5)
    for (const track of destination.stream.getAudioTracks()) stream.addTrack(track)
    const recording = new MediaRecorder(stream, { mimeType })
    recorder = recording
    const chunks: Blob[] = []
    const finished = new Promise<Blob>((resolve, reject) => {
      recording.ondataavailable = event => { if (event.data.size) chunks.push(event.data) }
      recording.onerror = () => reject(new Error('Video encoder failed'))
      recording.onstop = () => chunks.length ? resolve(new Blob(chunks, { type: 'video/mp4' })) : reject(new Error('Empty video'))
    })
    const when = context.currentTime
    clock.onended = () => { if (recording.state === 'recording') recording.stop() }
    recording.start()
    paint()
    repaint = setInterval(paint, 200)
    source.start(when, start, shareExcerptSeconds)
    clock.start(when)
    clock.stop(when + shareExcerptSeconds)
    return { blob: await Promise.race([finished, aborted]), start }
  } finally {
    signal.removeEventListener('abort', abort)
    if (cardUrl) URL.revokeObjectURL(cardUrl)
    clearInterval(repaint)
    if (recorder && recorder.state !== 'inactive') recorder.stop()
    for (const track of stream?.getTracks() ?? []) track.stop()
    void context.close().catch(() => undefined)
  }
}
