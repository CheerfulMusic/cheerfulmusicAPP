import test from 'node:test'
import assert from 'node:assert/strict'
import { currentTask, downloadedFilename, downloadManagedSong, managedSongPath, songDownloadPath } from '../src/song-management.ts'
import type { ManagedSong, SongRecording, SongTask } from '../src/song-management.ts'
const song: ManagedSong = { source: 'WORK', id: 'work', title: '测试歌曲', artist: '', ownerId: 'owner', status: 'PRIVATE', recordings: 2, createdAt: null, cover: '' }
const recording: SongRecording = { id: 'asset', title: '测试歌曲', version: 2, origin: 'GENERATED', contentType: 'audio/mpeg', bytes: 128, duration: 30, createdAt: null, fingerprint: 'a'.repeat(64), audio: '', nativeWav: false }
const task: SongTask = { id: 'task', recording: 'asset', fingerprint: recording.fingerprint, kind: 'WAV', state: 'READY', actor: 'staff', actorName: '运营', processor: 'ffmpeg', error: null, createdAt: '', updatedAt: '' }
test('derivative reuse is scoped to the exact recording and fingerprint', () => {
  assert.equal(currentTask([{ ...task, fingerprint: 'old' }, { ...task, recording: 'other' }, task], recording, 'WAV'), task)
  assert.equal(currentTask([task], { ...recording, fingerprint: 'new' }, 'WAV'), undefined)
  assert.equal(currentTask([task], undefined, 'WAV'), undefined)
})
test('private downloads stay on authenticated administrative endpoints', () => {
  assert.equal(managedSongPath(song), '/songs/WORK/work')
  const original = new URL(songDownloadPath(song, recording, 'MP3'), 'https://local.test')
  assert.equal(original.pathname, '/api/admin/songs/WORK/work/recordings/asset/audio')
  assert.equal(original.searchParams.get('fingerprint'), recording.fingerprint)
  assert.match(songDownloadPath(song, recording, 'WAV', task, true), /tasks\/task\/download\?vocal=true$/)
  assert.match(songDownloadPath(song, recording, 'TIMELINE', { ...task, kind: 'TIMELINE' }), /job=task/)
})
test('download filename handles Chinese RFC5987 names and strips unsafe characters', () => {
  assert.equal(downloadedFilename("attachment; filename*=UTF-8''%E6%B5%8B%E8%AF%95.wav", 'fallback.wav'), '测试.wav')
  assert.equal(downloadedFilename('attachment; filename="../bad.wav"', 'fallback.wav'), '.._bad.wav')
  assert.equal(downloadedFilename("attachment; filename*=UTF-8''%wrong", 'fallback.wav'), 'fallback.wav')
})
test('JSON errors are shown as errors and are never saved as audio files', async () => {
  const previous = globalThis.fetch
  globalThis.fetch = async () => new Response(JSON.stringify({ message: '文件尚未准备完成' }), { status: 409, headers: { 'Content-Type': 'application/json' } })
  try { await assert.rejects(downloadManagedSong('/api/admin/songs/WORK/work/file', 'song.wav'), /文件尚未准备完成/) }
  finally { globalThis.fetch = previous }
})
test('a successful JSON response is also rejected instead of becoming AUDIO.json', async () => {
  const previous = globalThis.fetch
  globalThis.fetch = async () => new Response('{}', { headers: { 'Content-Type': 'application/json' } })
  try { await assert.rejects(downloadManagedSong('/api/admin/songs/WORK/work/file', 'song.wav'), /文件尚未准备好/) }
  finally { globalThis.fetch = previous }
})
test('external file URLs cannot be passed through administrative downloads', async () => {
  await assert.rejects(downloadManagedSong('https://untrusted.test/song.wav', 'song.wav'), /下载地址无效/)
})
