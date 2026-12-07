<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { RequestError } from './client'
import EditorialSongUpload from './EditorialSongUpload.vue'
import { slotLabel } from './model'
import type { AssetStatus, Employee, LibraryPage, LibrarySong, OperationsClient, SongStorage, Track } from './model'

const props = defineProps<{ employee: Employee; client: OperationsClient; initialSongId?: string }>()
const emit = defineEmits<{ expired: [] }>()
const query = ref('')
const applied = ref('')
const page = ref(0)
const list = ref<LibraryPage>()
const selected = ref<LibrarySong>()
const lyrics = ref('')
const cover = ref<File>()
const coverPreview = ref('')
const storage = ref<SongStorage>()
const audioState = ref<'ready' | 'failed'>()
const showUpload = ref(false)
const uploading = ref(false)
const loading = ref(false)
const opening = ref(false)
const checking = ref(false)
const saving = ref(false)
const error = ref('')
const notice = ref('')
let searchRequest = 0
let detailRequest = 0

const canSave = computed(() => props.employee.canEdit && props.employee.canPublish && !!list.value?.editable)
const dirty = computed(() => !!selected.value && (lyrics.value !== (selected.value.track.lyrics ?? '') || !!cover.value))
const artwork = computed(() => coverPreview.value || (selected.value?.track.coverVersion ? selected.value.track.cover : ''))

const ossLabels: Record<AssetStatus['oss'], string> = {
  AVAILABLE: '对象存在', MISSING: '未找到对象', NOT_CONFIGURED: '未配置', UNAVAILABLE: '暂时无法核验',
}
const cdnLabels: Record<AssetStatus['cdn'], string> = {
  SIGNABLE: '可签发播放地址', NOT_CONFIGURED: '未配置', INVALID_PATH: '存储路径不匹配',
}

function fail(cause: unknown) {
  if (cause instanceof RequestError && cause.status === 401) emit('expired')
  else error.value = cause instanceof Error ? cause.message : '操作失败，请重试。'
}

function setCover(file?: File) {
  if (coverPreview.value) URL.revokeObjectURL(coverPreview.value)
  cover.value = file
  coverPreview.value = file ? URL.createObjectURL(file) : ''
}

function useCover(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  if (!/\.(jpg|jpeg|png)$/i.test(file.name) || !file.size || file.size > 5 * 1024 * 1024) {
    error.value = '请选择 5 MB 以内的 JPG 或 PNG 封面。'
    return
  }
  error.value = ''
  setCover(file)
}

async function load(target: number) {
  const api = props.client.songLibrary
  if (!api) return
  const request = ++searchRequest
  loading.value = true
  error.value = ''
  try {
    const found = await api.search(applied.value, target)
    if (request === searchRequest) {
      list.value = found
      page.value = target
    }
  } catch (cause) {
    if (request === searchRequest) fail(cause)
  } finally {
    if (request === searchRequest) loading.value = false
  }
}

function toggleUpload() {
  if (!showUpload.value && dirty.value && !window.confirm('封面或歌词尚未保存，继续上传新歌曲？')) return
  if (!showUpload.value && dirty.value) {
    lyrics.value = selected.value?.track.lyrics ?? ''
    setCover()
  }
  showUpload.value = !showUpload.value
}

function search() {
  applied.value = query.value.trim()
  void load(0)
}

async function open(id: string, discard = false) {
  const api = props.client.songLibrary
  if (!api || saving.value || (dirty.value && !discard && !window.confirm('封面或歌词尚未保存，继续切换？'))) return
  const request = ++detailRequest
  opening.value = true
  checking.value = false
  storage.value = undefined
  audioState.value = undefined
  error.value = ''
  notice.value = ''
  try {
    const detail = await api.detail(id)
    if (request !== detailRequest) return
    selected.value = detail
    lyrics.value = detail.track.lyrics ?? ''
    setCover()
  } catch (cause) {
    if (request === detailRequest) fail(cause)
  } finally {
    if (request === detailRequest) opening.value = false
  }
}

async function uploaded(track: Track) {
  showUpload.value = false
  query.value = applied.value = ''
  await Promise.all([load(0), open(track.ref.id, true)])
  if (selected.value?.track.ref.id === track.ref.id) notice.value = '已加入素材库，可在各栏目搜索此曲目。'
}

async function verifyStorage() {
  const api = props.client.songLibrary
  const song = selected.value
  if (!api || !song || checking.value) return
  const request = detailRequest
  checking.value = true
  error.value = ''
  try {
    const found = await api.storage(song.track.ref.id)
    if (request === detailRequest && selected.value?.revision === song.revision) storage.value = found
  } catch (cause) {
    if (request === detailRequest) fail(cause)
  } finally {
    if (request === detailRequest) checking.value = false
  }
}

async function save() {
  const song = selected.value
  const api = props.client.songLibrary
  if (!song || !api || !dirty.value || saving.value || opening.value || !canSave.value) return
  const published = song.usage.filter(row => row.published).length
  if (published && !window.confirm('保存后，' + published + ' 个已发布栏目会读取这份封面和歌词。继续保存？')) return
  saving.value = true
  error.value = ''
  notice.value = ''
  try {
    const detail = await api.save(song.track.ref.id, song.revision, lyrics.value, cover.value)
    selected.value = detail
    lyrics.value = detail.track.lyrics ?? ''
    if (list.value) list.value.tracks = list.value.tracks.map(row => row.ref.id === detail.track.ref.id ? detail.track : row)
    storage.value = undefined
    setCover()
    notice.value = '素材已保存'
  } catch (cause) { fail(cause) }
  finally { saving.value = false }
}

onMounted(() => { void load(0); if (props.initialSongId && /^[A-Za-z0-9-]{1,80}$/.test(props.initialSongId)) void open(props.initialSongId) })
onBeforeUnmount(() => {
  searchRequest++
  detailRequest++
  setCover()
})
</script>

<template>
  <header class="page-head">
    <h1>歌曲素材库</h1>
    <button v-if="employee.canEdit && client.uploadSong" type="button" class="button primary" :disabled="uploading || saving"
      @click="toggleUpload">{{ showUpload ? '收起上传' : '上传歌曲' }}</button>
  </header>
  <p v-if="error" class="error" role="alert">{{ error }}</p>
  <p v-if="notice" class="notice" role="status">{{ notice }}</p>
  <section v-if="showUpload && client.uploadSong" class="panel library-upload">
    <div class="panel-head"><h2>上传歌曲</h2></div>
    <EditorialSongUpload :upload="client.uploadSong" submit-label="上传到素材库"
      @uploaded="uploaded" @busy="uploading = $event" @expired="emit('expired')" />
  </section>
  <div class="editor-grid library-grid">
    <section class="panel">
      <form class="tools library-search" @submit.prevent="search">
        <label class="library-search-field">
          <input v-model="query" type="search" maxlength="100" aria-label="搜索歌曲或艺人" placeholder="输入歌名或艺人">
        </label>
        <button class="button" :disabled="loading">搜索</button>
      </form>
      <div class="table-wrap">
        <table>
          <thead><tr><th>歌曲</th><th>艺人</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-for="track in list?.tracks ?? []" :key="track.ref.id" :class="{ 'library-selected': track.ref.id === selected?.track.ref.id }">
              <td><div class="song library-song">
                <img v-if="track.coverVersion" :src="track.cover" loading="lazy" alt="">
                <span v-else class="library-artwork-placeholder" aria-hidden="true">♫</span>
                <strong>{{ track.title }}</strong>
              </div></td>
              <td>{{ track.artist }}</td>
              <td><button type="button" class="plain link" :disabled="opening || saving" @click="open(track.ref.id)">详情</button></td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-if="!list?.tracks.length" class="empty">{{ loading ? '正在读取歌曲…' : '没有找到歌曲' }}</p>
      <div v-if="page || list?.hasMore" class="actions library-pages">
        <button type="button" class="button" :disabled="loading || !page" @click="load(page - 1)">上一页</button>
        <span class="quiet">第 {{ page + 1 }} 页</span>
        <button type="button" class="button" :disabled="loading || !list?.hasMore" @click="load(page + 1)">下一页</button>
      </div>
    </section>
    <section v-if="selected" class="panel library-detail" :aria-busy="opening">
      <div class="panel-head">
        <div class="song library-heading">
          <img v-if="artwork" :src="artwork" alt="歌曲封面">
          <span v-else class="library-artwork-placeholder" aria-hidden="true">♫</span>
          <div><h2>{{ selected.track.title }}</h2><small>{{ selected.track.artist }}</small></div>
        </div>
        <button type="button" class="plain link" :disabled="opening || saving || uploading" @click="open(selected.track.ref.id)">刷新详情</button>
      </div>
      <div class="library-body">
        <section aria-label="试听">
          <audio :key="selected.track.ref.id" :src="selected.track.audio" controls preload="none"
            @canplay="audioState = 'ready'" @error="audioState = 'failed'" />
          <small v-if="audioState" class="quiet" role="status">{{ audioState === 'ready' ? '本次试听音频已加载' : '本次试听加载失败' }}</small>
        </section>
        <form class="library-fields" @submit.prevent="save">
          <label v-if="employee.canEdit && employee.canPublish" class="field">更换封面
            <input type="file" accept=".jpg,.jpeg,.png" :disabled="!canSave || opening || saving || showUpload" @change="useCover">
            <small class="quiet">JPG 或 PNG，最大 5 MB</small>
          </label>
          <button v-if="cover" type="button" class="plain link" :disabled="saving" @click="setCover()">取消更换封面</button>
          <label class="field">歌词
            <textarea v-model="lyrics" rows="6" maxlength="10000" :readonly="!canSave" :disabled="opening || saving || showUpload" />
          </label>
          <small v-if="!list?.editable && list" class="quiet">歌曲素材库表结构待同步。</small>
          <small v-else-if="!canSave" class="quiet">保存封面和歌词需要内容编辑与发布权限。</small>
          <div v-else class="actions">
            <button class="button primary" :disabled="!dirty || opening || saving || showUpload">{{ saving ? '正在保存…' : '保存封面和歌词' }}</button>
          </div>
        </form>
        <section class="library-block">
          <div class="library-block-title">
            <h3>存储状态</h3>
            <button type="button" class="button" :disabled="checking || opening || saving" @click="verifyStorage">
              {{ checking ? '正在核验…' : '核验 OSS 和 CDN' }}
            </button>
          </div>
          <dl v-if="storage" class="library-storage" role="status">
            <dt>音频</dt><dd>OSS {{ ossLabels[storage.audio.oss] }} · CDN {{ cdnLabels[storage.audio.cdn] }}</dd>
            <dt>封面</dt><dd>{{ storage.cover ? 'OSS ' + ossLabels[storage.cover.oss] + ' · CDN ' + cdnLabels[storage.cover.cdn] : '使用默认封面' }}</dd>
          </dl>
          <p class="quiet">{{ storage ? '核验时间 ' + new Date(storage.checkedAt).toLocaleTimeString('zh-CN') : '待核验' }}</p>
        </section>
        <section class="library-block">
          <h3>栏目引用</h3>
          <ul v-if="selected.usage.length" class="library-usage">
            <li v-for="row in selected.usage" :key="row.key">
              <strong>{{ slotLabel(row.key) }}</strong>
              <span v-if="row.draft" class="tag">草稿</span>
              <span v-if="row.published" class="tag paid">已发布 v{{ row.publishedVersion }}</span>
            </li>
          </ul>
          <p v-else class="quiet">这首歌还未被栏目引用。</p>
        </section>
      </div>
    </section>
    <section v-else class="panel empty">{{ opening ? '正在读取歌曲…' : '选择一首歌查看素材详情' }}</section>
  </div>
</template>

<style scoped>
.library-upload { margin-bottom: 18px; }
.library-upload :deep(.track-upload) { padding: 0 16px 16px; }
.library-grid { align-items: start; }
.library-search { padding: 14px 16px; }
.library-search-field { flex: 1; }
.library-search-field input { width: 100%; }
.library-selected { background: var(--wash); }
.library-song img, .library-artwork-placeholder { width: 40px; height: 40px; flex: 0 0 auto; border-radius: 6px; object-fit: cover; }
.library-artwork-placeholder { display: grid; place-items: center; color: var(--accent); background: var(--wash); }
.library-heading img, .library-heading .library-artwork-placeholder { width: 58px; height: 58px; }
.library-body { display: grid; gap: 18px; padding: 0 16px 16px; }
.library-body audio { width: 100%; }
.library-fields { display: grid; gap: 12px; justify-items: start; }
.library-fields .field { width: 100%; }
.library-block { border-top: 1px solid var(--line); padding-top: 14px; }
.library-block-title { display: flex; align-items: center; justify-content: space-between; gap: 10px; }
.library-storage { display: grid; grid-template-columns: max-content 1fr; gap: 8px 12px; }
.library-storage dd { margin: 0; }
.library-usage { display: grid; gap: 10px; list-style: none; padding: 0; }
.library-usage li { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.library-pages { padding: 12px 16px; justify-content: flex-end; }
</style>
