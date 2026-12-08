import { readonly, ref } from 'vue'
const open = ref(false)
export const browserDownloadOpen = readonly(open)
const link = ref('')
export const browserDownloadLink = readonly(link)
export function needsExternalDownloadBrowser(): boolean {
  return /MicroMessenger|WindowsWechat|MacWechat|\bWeChat\/|Instagram|FBAN|FBAV|FB_IAB|BytedanceWebview|musical_ly|TikTok|Line\/|QQ\//i.test(navigator.userAgent)
}
export function showBrowserDownloadHelp(url: string) { link.value = url; open.value = true }
export function closeBrowserDownloadHelp() { open.value = false; link.value = '' }
