<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { DistributionLyrics, OperationsClient } from './model'
import { RequestError } from './client'

const props = defineProps<{ client: OperationsClient; orderId: string; submission: number }>()
const emit = defineEmits<{ expired: [] }>()
const state = ref<DistributionLyrics>()
const loading = ref(false)
const error = ref('')
const refresh = ref(0)
let sequence = 0
const pending = computed(() => ['PREPARING', 'FETCHING'].includes(state.value?.status ?? ''))

function failed(cause: unknown) {
  if (cause instanceof RequestError && cause.status === 401) emit('expired')
  else error.value = cause instanceof Error ? cause.message : '暂时无法读取时间轴歌词'
}

watch(() => [props.client, props.orderId, props.submission, refresh.value] as const,
  ([client, id, submission], _previous, onCleanup) => {
    const turn = ++sequence
    let timer: ReturnType<typeof setTimeout> | undefined
    let polls = 0
    let disposed = false
    state.value = undefined
    error.value = ''
    loading.value = !!client.distributionLyrics
    onCleanup(() => { disposed = true; sequence++; clearTimeout(timer) })
    async function load() {
      if (!client.distributionLyrics) return
      try {
        const result = await client.distributionLyrics(id, submission)
        if (disposed || turn !== sequence) return
        state.value = result
        if (['PREPARING', 'FETCHING'].includes(result.status) && ++polls < 60) timer = setTimeout(load, 3000)
      } catch (cause) {
        if (!disposed && turn === sequence) failed(cause)
      } finally {
        if (!disposed && turn === sequence) loading.value = false
      }
    }
    void load()
  }, { immediate: true })

async function prepare() {
  if (loading.value || !props.client.prepareDistributionLyrics) return
  const turn = sequence
  loading.value = true
  error.value = ''
  try {
    const result = await props.client.prepareDistributionLyrics(props.orderId, props.submission)
    if (turn === sequence) { state.value = result; refresh.value++ }
  } catch (cause) {
    if (turn === sequence) failed(cause)
  } finally {
    if (turn === sequence) loading.value = false
  }
}
</script>

<template>
  <a v-if="state?.status === 'READY' && state.downloadUrl" class="button" :href="state.downloadUrl" download>下载时间轴歌词 TXT</a>
  <template v-else>
    <button class="button" disabled>下载时间轴歌词 TXT</button>
    <span class="quiet" role="status">{{ loading ? '正在读取歌词状态…' : pending ? '时间轴歌词准备中…' : state?.status === 'UNKNOWN' ? '时间轴状态待确认' : '暂无时间轴' }}</span>
  </template>
  <button v-if="state?.canPrepare && client.prepareDistributionLyrics" class="button" :disabled="loading" @click="prepare">准备时间轴</button>
  <button v-if="client.distributionLyrics && !loading && (pending || error || state?.status !== 'READY')" class="button" @click="refresh++">刷新歌词状态</button>
  <span v-if="error" class="error" role="alert">{{ error }}</span>
</template>
