import type { RouterScrollBehavior } from 'vue-router'

export const scrollBehavior: RouterScrollBehavior = (to, from, savedPosition) => {
  if (savedPosition) return savedPosition

  // 首页切换语言时，恢复排版变化前的视口位置。
  if (to.name === 'home' && from.name === 'home'
    && to.path !== from.path && to.hash === from.hash) {
    const position = window.history.state?.homeLanguageScroll
    return position ? { ...position, behavior: 'instant' } : false
  }

  if (to.name === 'music-event' && to.hash.startsWith('#join=')) return { top: 0 }

  // 保存歌词只更新版本参数；不要打断用户当前的滚动和编辑位置。
  if (to.name === 'work-detail' && from.name === 'work-detail'
    && to.path === from.path && to.hash === from.hash) return false
  if (to.name === 'discover' && from.name === 'discover'
    && to.path === from.path && to.hash === from.hash) return false

  if (to.name === 'studio' && from.name === 'studio' && to.hash === from.hash) {
    // A new draft gets its address after startup. Mode changes keep the same document.
    const sameDocument = to.query.work || from.query.work
      ? to.query.work === from.query.work
      : to.query.draft === from.query.draft || !from.query.draft && typeof to.query.draft === 'string'
    if (sameDocument) return false

    const promotion = typeof window === 'undefined' ? undefined : window.history?.state?.studioDraftPromotion
    if (!from.query.work && typeof from.query.draft === 'string' && typeof to.query.work === 'string'
      && promotion?.draft === from.query.draft && promotion.work === to.query.work) return false
  }

  return to.hash
    ? { el: to.hash, top: 100, behavior: window.matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth' }
    : { top: 0 }
}
