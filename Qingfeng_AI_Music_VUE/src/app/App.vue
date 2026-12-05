<script setup lang="ts">
import BrowserDownloadHelp from '../shared/BrowserDownloadHelp.vue'
import MusicMembershipDialog from '../shared/identity/MusicMembershipDialog.vue'
import { musicAccessNotice } from '../shared/identity/music-membership'
import { computed, onMounted, onBeforeUnmount } from 'vue'
import { installListeningSession } from '../shared/player/listening-session'
import { useRoute } from 'vue-router'
import { platform } from '../platform'
import WebLayout from './layouts/PremiumWebLayout.vue'
import AppLayout from './layouts/AppLayout.vue'
import WelcomeModal from '../modules/identity/components/WelcomeModal.vue'
import LazyLoginModal from '../modules/identity/components/LazyLoginModal.vue'
import GuestListeningDialog from '../shared/player/GuestListeningDialog.vue'
import QuickCompletionNotice from '../modules/studio/components/QuickCompletionNotice.vue'
import AnalyticsConsentBanner from '../modules/analytics/components/AnalyticsConsentBanner.vue'
const route = useRoute()
let stopListeningSession: (() => void) | undefined
onMounted(() => { stopListeningSession = installListeningSession() })
onBeforeUnmount(() => stopListeningSession?.())
const discoverSong = computed(() => route.name === 'discover-song')
const musicEvent = computed(() => route.name === 'music-event')
const community = computed(() => route.name === 'artist-home' || route.name === 'discover' || discoverSong.value || musicEvent.value)
const layout = computed(() => platform.kind === 'web' || community.value ? WebLayout : AppLayout)
const standalonePreview = computed(() => import.meta.env.DEV && route.name === 'payment-preview')
</script>
<template>
  <RouterView v-if="standalonePreview || route.meta.publicGuide || route.name === 'native-listen'" />
  <template v-else>
    <component :is="layout">
      <RouterView v-slot="{ Component }">
        <KeepAlive :include="route.name === 'discover' || discoverSong ? 'DiscoverPage' : []"><component :is="Component" /></KeepAlive>
      </RouterView>
    </component>
    <LazyLoginModal />
    <GuestListeningDialog />
    <template v-if="!community"><WelcomeModal /><QuickCompletionNotice /></template>
  </template>
  <AnalyticsConsentBanner />
  <BrowserDownloadHelp />
  <MusicMembershipDialog v-if="musicAccessNotice" />
</template>
