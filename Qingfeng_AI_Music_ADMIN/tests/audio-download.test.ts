import assert from 'node:assert/strict'
import test from 'node:test'
import { AudioDownloadError, fetchAudioDownload } from '../src/audio-download.ts'

const fetchResponse = (response: Response): typeof fetch => async () => response
const wav = new Uint8Array(48)
wav.set(new TextEncoder().encode('RIFF'), 0)
wav.set(new TextEncoder().encode('WAVE'), 8)

test('downloads verified WAV bytes with the requested version and an audio filename', async () => {
  let requested = ''
  const result = await fetchAudioDownload('/api/admin/distribution/orders/id/files/AUDIO?submission=7', 'wav', '没关系之前-v1',
    async (url, options) => {
      requested = String(url)
      assert.equal(options?.credentials, 'same-origin')
      return new Response(wav, { headers: { 'Content-Type': 'audio/wav' } })
    })
  assert.equal(requested, '/api/admin/distribution/orders/id/files/AUDIO?submission=7&download=true&format=wav')
  assert.equal(result.filename, '没关系之前-v1.wav')
  assert.deepEqual(new Uint8Array(await result.blob.arrayBuffer()), wav)
})

test('surfaces missing encoder JSON instead of returning a downloadable file', async () => {
  await assert.rejects(fetchAudioDownload('/AUDIO?submission=1', 'wav', 'song', fetchResponse(new Response(
    JSON.stringify({ code: 'AUDIO_ENCODER_UNAVAILABLE', message: '服务器音频转换服务尚未就绪' }),
    { status: 503, headers: { 'Content-Type': 'application/json' } },
  ))), error => error instanceof AudioDownloadError && error.status === 503 && error.message === '服务器音频转换服务尚未就绪')
})

test('rejects old server errors, JSON successes, HTML login pages and disguised invalid audio', async () => {
  for (const response of [
    new Response('{"status":503}', { status: 503, headers: { 'Content-Type': 'application/json' } }),
    new Response('{"error":"unavailable"}', { headers: { 'Content-Type': 'application/json' } }),
    new Response('<html>Login</html>', { headers: { 'Content-Type': 'text/html' } }),
    new Response(new Uint8Array(100), { headers: { 'Content-Type': 'audio/wav' } }),
    new Response('', { headers: { 'Content-Type': 'audio/wav' } }),
    new Response(wav, { status: 206, headers: { 'Content-Type': 'audio/wav' } }),
  ]) await assert.rejects(fetchAudioDownload('/AUDIO', 'wav', 'song', fetchResponse(response)), AudioDownloadError)
})

test('preserves MP3 downloads and blocks a different format returned for WAV', async () => {
  const mp3 = new Uint8Array([73, 68, 51, 0, 0, 0])
  const response = () => new Response(mp3, { headers: { 'Content-Type': 'audio/mpeg' } })
  assert.equal((await fetchAudioDownload('/AUDIO', 'mp3', 'song', fetchResponse(response()))).filename, 'song.mp3')
  await assert.rejects(fetchAudioDownload('/AUDIO', 'wav', 'song', fetchResponse(response())), AudioDownloadError)
})

test('preserves login expiry and reports interrupted downloads without saving data', async () => {
  await assert.rejects(fetchAudioDownload('/AUDIO', 'wav', 'song', fetchResponse(new Response('', { status: 401 }))),
    error => error instanceof AudioDownloadError && error.status === 401)
  await assert.rejects(fetchAudioDownload('/AUDIO', 'wav', 'song', async () => { throw new TypeError('network') }),
    error => error instanceof AudioDownloadError && error.status === 0)
})
