<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { locale } from '../../../shared/i18n'
import { ApiError } from '../../../shared/http/api-client'
import { deleteWork, type LibraryItem } from '../../works/api/works'
import { cancelTask, listTasks, type GenerationTask } from '../../works/api/detail'
import { librarySongTitle } from '../../works/model/song-title'

const props = defineProps<{ item: LibraryItem; action: 'delete' | 'cancel' }>()
const emit = defineEmits<{ close: []; deleted: [id: string]; cancelled: []; open: [id: string] }>()
const tr = (zh: string, en: string) => locale.value === 'en' ? en : zh
const dialog = ref<HTMLDialogElement>(), busy = ref(false), checking = ref(false), error = ref('')
const completed = ref(!!props.item.audioId || props.item.status === 'COMPLETED')
const queued = ref<GenerationTask[]>([])
const submitted = ref(false)
let alive = true
const isDelete = computed(() => props.action === 'delete')
const title = computed(() => isDelete.value ? tr('删除作品？', 'Delete this work?') : tr('取消创作？', 'Cancel creation?'))

function close() { if (!busy.value) emit('close') }
async function checkTasks() {
  checking.value = true
  try {
    const tasks = await listTasks(props.item.work.id)
    if (!alive) return
    queued.value = tasks.filter(task => task.status === 'QUEUED')
    submitted.value = tasks.some(task => ['SUBMITTING', 'RUNNING', 'SAVING', 'SUBMISSION_UNKNOWN'].includes(task.status))
  } catch (cause) {
    if (alive) error.value = cause instanceof Error ? cause.message : tr('无法读取创作状态，请重试。', 'Could not read creation status. Try again.')
  } finally { if (alive) checking.value = false }
}
async function confirm() {
  if (busy.value || checking.value || (!isDelete.value && !queued.value.length)) return
  busy.value = true; error.value = ''
  try {
    if (isDelete.value) {
      await deleteWork(props.item.work.id, completed.value)
      if (alive) emit('deleted', props.item.work.id)
    } else {
      // Only cancel the queued tasks reviewed in this dialog. The server arbitrates dispatch races.
      for (const task of [...queued.value]) {
        if (!alive) return
        const result = await cancelTask(props.item.work.id, task.id)
        if (!alive) return
        if (result.status !== 'CANCELLED') throw new Error(tr('取消结果尚未确认，请刷新进度。', 'Cancellation is not confirmed. Refresh progress.'))
        queued.value = queued.value.filter(row => row.id !== task.id)
      }
      if (alive) emit('cancelled')
    }
  } catch (cause) {
    if (!alive) return
    if (cause instanceof ApiError && cause.code === 'WORK_DELETE_CONFIRMATION_REQUIRED') {
      completed.value = true
      error.value = tr('作品刚刚生成完成，请阅读提示后再次确认删除。', 'This song just finished. Review the warning and confirm deletion again.')
    } else {
      error.value = cause instanceof Error ? cause.message : tr('操作失败，请重试。', 'The action failed. Try again.')
      if (!isDelete.value) await checkTasks()
    }
  } finally { if (alive) busy.value = false }
}
function identityChanged() { alive = false; dialog.value?.close(); emit('close') }
onMounted(() => {
  dialog.value?.showModal()
  window.addEventListener('qingfeng:identity-changed', identityChanged)
  if (!isDelete.value) void checkTasks()
})
onBeforeUnmount(() => { alive = false; dialog.value?.close(); window.removeEventListener('qingfeng:identity-changed', identityChanged) })
</script>

<template>
  <Teleport to="body">
    <dialog ref="dialog" class="shelf-action-dialog" aria-labelledby="shelf-action-title" @cancel.prevent="close">
      <h2 id="shelf-action-title">{{ title }}</h2>
      <p class="action-song-title">{{ librarySongTitle(item) }}</p>
      <p v-if="isDelete && completed" class="action-warning">{{ tr('删除后将无法从作品列表找回，原分享链接也将失效。请先下载需要保留的歌曲。', 'Deleted works cannot be recovered from your library and their share links will stop working. Download any songs you want to keep first.') }}</p>
      <p v-else-if="isDelete">{{ tr('作品将从列表移除。已提交的制作任务可能继续完成，删除不会自动退还积分。', 'This work will be removed from your library. Submitted tasks may still finish; deletion does not automatically refund credits.') }}</p>
      <p v-else-if="checking" role="status">{{ tr('正在核对创作状态…', 'Checking creation status…') }}</p>
      <template v-else>
        <p v-if="queued.length">{{ tr('将取消尚未提交的音乐创作，保留故事、歌词和已有歌曲。', 'Cancel queued music creation and keep your story, lyrics and existing songs.') }}</p>
        <p v-if="submitted || !queued.length">{{ tr('当前没有可撤回的任务，或部分任务已进入处理阶段。已提交的任务暂不支持取消，可查看最新进度。', 'There are no cancellable tasks, or some tasks are already processing. Submitted tasks cannot be cancelled; check their latest progress.') }}</p>
      </template>
      <p v-if="error" class="action-error" role="alert">{{ error }}</p>
      <div class="action-buttons">
        <button type="button" :disabled="busy" autofocus @click="close">{{ tr('返回', 'Back') }}</button>
        <button v-if="!isDelete && !checking && !queued.length" type="button" :disabled="busy" @click="emit('open', item.work.id)">{{ tr('查看进度', 'View progress') }}</button>
        <button v-else class="action-confirm" type="button" :disabled="busy || checking" @click="confirm">{{ busy ? tr('正在处理…', 'Processing…') : isDelete ? tr('确认删除', 'Delete work') : tr('确认取消创作', 'Cancel creation') }}</button>
      </div>
    </dialog>
  </Teleport>
</template>

<style scoped>
.shelf-action-dialog{width:min(460px,calc(100vw - 32px));box-sizing:border-box;max-height:85dvh;overflow:auto;border:1px solid #ddd2ef;border-radius:22px;padding:26px;background:#faf7ff;color:#30263e;box-shadow:0 24px 80px #35234b33}
.shelf-action-dialog::backdrop{background:#20152d66;backdrop-filter:blur(4px)}
h2{margin:0 0 16px;font-size:22px}p{line-height:1.7}.action-song-title{font-weight:650;overflow-wrap:anywhere}.action-warning{padding:14px;border-radius:12px;background:#fff0ed;color:#933e38}.action-error{color:#a63242}
.action-buttons{display:flex;flex-wrap:wrap;justify-content:flex-end;gap:10px;margin-top:24px}.action-buttons button{min-height:44px;padding:10px 18px;border:1px solid #d9cde8;border-radius:12px;background:white;color:#514264;font:inherit;cursor:pointer}.action-buttons .action-confirm{background:#a63650;color:white;border-color:#a63650}.action-buttons button:disabled{opacity:.55;cursor:wait}button:focus-visible{outline:3px solid #9171e4;outline-offset:3px}
</style>
