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
import BetaAccessGate from '../modules/beta-access/BetaAccessGate.vue'
import QuickCompletionNotice from '../modules/studio/components/QuickCompletionNotice.vue'
import AnalyticsConsentBanner from '../modules/analytics/components/AnalyticsConsentBanner.vue'
import SeoLanding from './layouts/SeoLanding.vue'
import { t } from '../shared/i18n'
import { homeBrand } from '../shared/i18n/home-seo'
const route = useRoute()
let stopListeningSession: (() => void) | undefined
onMounted(() => { stopListeningSession = installListeningSession() })
onBeforeUnmount(() => stopListeningSession?.())
const discoverSong = computed(() => route.name === 'discover-song')
const musicEvent = computed(() => route.name === 'music-event')
const community = computed(() => route.name === 'artist-home' || route.name === 'discover' || discoverSong.value || musicEvent.value)
const layout = computed(() => platform.kind === 'web' || community.value ? WebLayout : AppLayout)
const publicListening = computed(() =>
  route.name === 'gift' || route.name === 'artist-home' || discoverSong.value || musicEvent.value ||
  (platform.kind === 'web' && route.name === 'discover'))
const standalonePreview = computed(() => import.meta.env.DEV && route.name === 'payment-preview')
const publicPreview = computed(() => platform.kind === 'web' && route.name === 'help')
</script>
<template>
  <RouterView v-if="standalonePreview || route.meta.publicGuide || route.name === 'native-listen'" />
  <BetaAccessGate v-else :public-access="publicListening" :public-preview="publicPreview" :home-brand="route.name === 'home' ? homeBrand(route.path) : undefined" :discover-entry="route.name === 'discover'">
    <template #public-preview="{ openInvite }">
      <SeoLanding :path="route.path">
        <button type="button" class="button" @click="openInvite">{{ t('请输入邀请码') }}</button>
      </SeoLanding>
    </template>
    <component :is="layout">
      <RouterView v-slot="{ Component }">
        <KeepAlive :include="route.name === 'discover' || discoverSong ? 'DiscoverPage' : []"><component :is="Component" /></KeepAlive>
      </RouterView>
    </component>
    <LazyLoginModal />
    <GuestListeningDialog />
    <template v-if="!community"><WelcomeModal /><QuickCompletionNotice /></template>
  </BetaAccessGate>
  <AnalyticsConsentBanner />
  <BrowserDownloadHelp />
  <MusicMembershipDialog v-if="musicAccessNotice" />
</template>
