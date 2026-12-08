import { readonly, ref } from 'vue'

const open = ref(false)
const googleLink = ref(false)
export const loginDialogOpen = readonly(open)
export const loginDialogGoogleLink = readonly(googleLink)
export function showLoginDialog() {
  googleLink.value = false
  open.value = true
}

export function showGoogleLinkDialog() {
  googleLink.value = true
  open.value = true
}

export function hideLoginDialog() {
  open.value = false
  googleLink.value = false
}
