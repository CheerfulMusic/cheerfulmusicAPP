(() => {
  const byId = id => document.getElementById(id)
  const manual = byId('manual')
  const meta = field => document.querySelector('meta[property="og:' + field + '"]')?.content || ''
  const url = manual.value || meta('url')
  const englishShare = meta('locale') === 'en_US'
  const titleMeta = document.querySelector('meta[property="og:title"]')
  const timelineTitle = titleMeta.dataset.wechatTitle || titleMeta.content
  const wechatUrl = titleMeta.dataset.wechatUrl || url
  const wechatDescription = titleMeta.dataset.wechatDescription || meta('description')
  const friendTitle = titleMeta.dataset.songCredit || timelineTitle
  const wechat = /MicroMessenger|WindowsWechat|MacWechat|\bWeChat\//i.test(navigator.userAgent)
  const windowsWechat = wechat && /Windows NT|WindowsWechat/i.test(navigator.userAgent)
  const tablet = navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1
  const harmonyPc = /\b(?:OpenHarmony|HarmonyOS|ArkWeb)\b/i.test(navigator.userAgent) && /\bPC\b/i.test(navigator.userAgent)
  const mobileWechat = wechat && !windowsWechat && !harmonyPc &&
    (tablet || /Android|iPhone|iPad|iPod|Mobile|Phone|Tablet/i.test(navigator.userAgent))
  const desktopBrowser = !wechat && !tablet && (harmonyPc || !/Android|iPhone|iPad|iPod|Mobile|Phone|Tablet/i.test(navigator.userAgent))
  const shareSheet = byId('share-sheet')
  const sheetBody = shareSheet.querySelector('.sheet-body'), menuGuide = byId('wechat-menu-guide')
  const menuFeedback = byId('wechat-menu-feedback'), closeMenu = byId('close-wechat-menu')
  if (englishShare) {
    byId('wechat-menu-heading').textContent = '① Tap ··· at the top right of WeChat'
    byId('wechat-menu-hint').textContent = 'Tap the menu directly; keep this guide open.'
    closeMenu.textContent = 'Back to song'
  }
  const status = byId('status')
  const guide = byId('wechat-guide'), qr = byId('wechat-qr')
  const desktopButton = byId('wechat')
  if (desktopBrowser && desktopButton) {
    desktopButton.hidden = false
    byId('friend').hidden = true
    byId('timeline').hidden = true
    guide.classList.add('wechat-scan-guide')
  }
  const instruction = byId('channel-instruction'), feedback = byId('wechat-feedback')
  const desktopWechatGuide = wechat && !mobileWechat ? byId('desktop-wechat-guide') : null
  if (desktopWechatGuide) {
    shareSheet.classList.add('desktop-wechat-share')
    if (englishShare) {
      byId('desktop-wechat-heading').textContent = 'Share in WeChat for desktop'
      byId('desktop-wechat-location').textContent = 'Start at the top right of the WeChat window.'
      byId('desktop-wechat-open-menu').textContent = 'Click'
    }
  }
  const launch = byId('open-desktop-wechat'), handoffStatus = byId('handoff-status'), handoffLink = byId('handoff-link')
  const desktopDraft = byId('desktop-draft'), copyDraft = byId('copy-draft'), format = byId('friend-format')
  const handoffLabel = desktopDraft?.querySelector('label[for="handoff-link"]')
  const handoff = desktopDraft && typeof window.cheerfulWechat?.draft === 'function' ? window.cheerfulWechat : undefined
  const friendData = { title: friendTitle, url: wechatUrl, text: wechatDescription }
  const timelineData = { ...friendData, title: timelineTitle }
  const clientMode = destination => !wechat && !desktopBrowser && handoff?.mode(destination) === 'client'
  const timelineHint = byId('timeline-menu-hint')
  const clientHint = handoff?.isWindows ? '发网页卡片' : '打开微信'
  if (clientMode('friend')) {
    format.textContent = clientHint
    handoffLink.onfocus = () => handoffLink.select()
    if (handoff.isWindows) {
      if (handoffLabel) handoffLabel.textContent = '歌曲页地址'
      if (copyDraft) copyDraft.textContent = '复制到电脑微信打开'
      if (launch) launch.textContent = '打开电脑微信'
    }
  }
  if (clientMode('timeline') && timelineHint) {
    timelineHint.textContent = clientHint
    timelineHint.hidden = false
  }
  if (wechat && timelineHint) {
    format.textContent = windowsWechat ? '微信菜单转发' : '右上角菜单发送'
    if (windowsWechat) timelineHint.textContent = '微信菜单发表'
    timelineHint.hidden = false
  }
  let selected = '', sdkState = 'loading', qrRequest = 0, copyRequest = 0
  const artwork = document.getElementById('artwork') || document.querySelector('img')
  for (const img of [artwork, document.querySelector('.share-card-art img, .share-track img')].filter(Boolean)) {
    img.addEventListener('error', () => { img.src = '/brand/share-default-cover.png' }, { once: true })
  }
  const system = byId('system-share')
  system.hidden = wechat || !navigator.share
  system.onclick = async () => {
    const request = qrRequest
    status.textContent = ''
    try { await navigator.share({ title: titleMeta.content, url, text: meta('description') }) }
    catch (error) {
      if (error?.name !== 'AbortError' && request === qrRequest && shareSheet.hasAttribute('open')) {
        status.textContent = englishShare ? 'System sharing is unavailable. You can copy the link.' : '系统分享暂不可用，可复制链接。'
      }
    }
  }
  function sdkFeedback() {
    // Windows WeChat can build a card from the page metadata even if JS-SDK setup fails.
    if (wechat && !windowsWechat && selected) {
      const message = sdkState === 'failed'
        ? (englishShare ? 'The song card could not be prepared. Try again later or use a music poster.' : '歌曲卡片暂时无法准备，可稍后重试或使用音乐海报。')
        : sdkState === 'loading' ? (englishShare ? 'Preparing your song card…' : '正在准备歌曲卡片…') : ''
      feedback.textContent = message
      menuFeedback.textContent = message
    }
  }
  function resetDestination() {
    qrRequest++
    selected = ''
    menuGuide.hidden = true
    sheetBody.hidden = false
    shareSheet.classList.remove('wechat-menu-guiding')
    shareSheet.setAttribute('aria-labelledby', 'share-heading')
    menuFeedback.textContent = ''
    guide.hidden = true
    if (desktopWechatGuide) desktopWechatGuide.hidden = true
    qr.hidden = true
    qr.removeAttribute('src')
    byId('friend').setAttribute('aria-pressed', 'false')
    byId('timeline').setAttribute('aria-pressed', 'false')
    desktopButton?.setAttribute('aria-pressed', 'false')
    feedback.textContent = ''
    instruction.textContent = ''
    if (desktopDraft) {
      handoffStatus.textContent = ''
      desktopDraft.hidden = true
      launch.hidden = true
    }
  }
  function showHandoffAddress(visible) {
    handoffLink.hidden = !visible
    if (handoffLabel) handoffLabel.hidden = !visible
  }
  function showFeedback(result, request) {
    if (!result || request !== qrRequest || !shareSheet.hasAttribute('open')) return
    handoffStatus.textContent = result.message
    if (handoff.isWindows && result.clipboard) showHandoffAddress(result.clipboard === 'manual')
    if (result.clipboard === 'manual') { handoffLink.focus(); handoffLink.select() }
  }
  if (copyDraft) copyDraft.onclick = () => {
    if (!clientMode(selected)) return
    const request = qrRequest
    const data = selected === 'friend' ? friendData : timelineData
    void handoff.copyDraft(data, selected).then(result => showFeedback(result, request))
  }
  async function choose(destination, userClicked) {
    resetDestination()
    if (desktopBrowser && desktopButton) destination = 'wechat'
    const request = qrRequest
    selected = destination
    byId(destination).setAttribute('aria-pressed', 'true')
    byId('poster-preview').hidden = true
    byId('more-share').open = false
    manual.hidden = true
    status.textContent = ''
    guide.hidden = false
    const friend = destination === 'friend'
    const menuItem = friend ? '发送给朋友' : '分享到朋友圈'
    if (wechat) {
      const desktopMenuItem = friend && windowsWechat ? '转发…' : menuItem
      if (desktopWechatGuide) {
        const englishMenuItem = friend ? (windowsWechat ? 'Forward…' : 'Send to Chat') : 'Share to Moments'
        byId('desktop-wechat-menu-item').textContent = englishShare
          ? 'Choose “' + englishMenuItem + '”'
          : '选「' + desktopMenuItem + '」'
        byId('desktop-wechat-confirm').textContent = englishShare
          ? (friend ? 'Choose a chat or group' : 'Confirm and post')
          : (friend ? '选好友或群聊' : '确认发表')
        desktopWechatGuide.hidden = false
        desktopWechatGuide.focus()
      } else if (mobileWechat) {
        byId('wechat-menu-destination').textContent = englishShare
          ? '② Choose “' + (destination === 'friend' ? 'Send to Chat' : 'Share to Moments') + '”'
          : '② 选择「' + menuItem + '」'
        sheetBody.hidden = true
        menuGuide.hidden = false
        shareSheet.classList.add('wechat-menu-guiding')
        shareSheet.setAttribute('aria-labelledby', 'wechat-menu-heading')
        closeMenu.focus({ preventScroll: true })
      } else {
        instruction.textContent = windowsWechat
          ? '在微信浏览器的「…」菜单选择「' + desktopMenuItem + '」，即可发送网页卡片。'
          : '点微信右上角「…」，选择「' + menuItem + '」。'
      }
      sdkFeedback()
      return
    }
    const canOpenClient = clientMode(destination)
    const windowsHandoff = canOpenClient && handoff.isWindows
    if (canOpenClient) {
      const data = destination === 'friend' ? friendData : timelineData
      handoffLink.value = handoff.draft(data, destination)
      if (windowsHandoff) showHandoffAddress(false)
      desktopDraft.hidden = false
      launch.hidden = false
      if (userClicked) void handoff.open(destination, data).then(result => showFeedback(result, request))
    }
    instruction.textContent = desktopBrowser ? (englishShare
      ? 'Scan the QR code with WeChat, then tap … and choose Send to Chat or Share to Moments.'
      : '用手机微信扫描二维码，再点右上角「…」，选择「发送给朋友」或「分享到朋友圈」。')
      : windowsHandoff ? handoff.windowsInstruction
      : '用微信扫一扫打开歌曲，再点右上角「…」选择「' + menuItem + '」即可分享歌曲卡片。'
    feedback.textContent = englishShare ? 'Generating QR code…' : '正在生成二维码…'
    try {
      const renderer = await import('/brand/song-poster.js')
      const data = await renderer.wechatShareQr(desktopBrowser ? url : wechatUrl, desktopBrowser ? undefined : destination)
      if (request !== qrRequest) return
      qr.src = data
      qr.hidden = false
      feedback.textContent = windowsHandoff ? '也可用手机微信扫码打开歌曲。'
        : desktopBrowser ? '' : '同一部手机上可截图，再从微信扫一扫的相册打开。'
    } catch {
      if (request === qrRequest) feedback.textContent = englishShare ? 'The QR code could not be generated. Try again.' : '二维码暂时无法生成，请重试。'
    }
  }
  // The player previews destinations from the URL hash with a synthetic click.
  byId('friend').onclick = event => choose('friend', event.isTrusted)
  byId('timeline').onclick = event => choose('timeline', event.isTrusted)
  if (desktopButton && desktopBrowser) desktopButton.onclick = event => choose('wechat', event.isTrusted)
  shareSheet.addEventListener('song-share-open', () => {
    byId('more-share').open = false
    if (mobileWechat) void choose('timeline', false)
    else resetDestination()
  })
  const cardHost = byId('wechat-self-card')
  if (!wechat && cardHost) byId('open-share').addEventListener('click', async () => {
    try {
      const { mountWechatSelfCard } = await import('/brand/wechat-self-card.js')
      mountWechatSelfCard(cardHost, new URL(wechatUrl).pathname)
    } catch { /* Other share methods remain available while the optional module is unavailable. */ }
  }, { once: true })
  byId('poster').addEventListener('click', resetDestination)
  byId('more-share').addEventListener('toggle', () => { if (byId('more-share').open) resetDestination() })
  async function copy() {
    const request = ++copyRequest
    const destination = qrRequest
    let copied = false
    try {
      await navigator.clipboard.writeText(url)
      copied = true
    } catch { /* The embedded browser may only allow legacy or manual copying. */ }
    if (request !== copyRequest || destination !== qrRequest || !shareSheet.hasAttribute('open')) return
    if (!copied) {
      manual.hidden = false
      manual.focus({ preventScroll: true })
      manual.select()
      manual.setSelectionRange(0, manual.value.length)
      try { copied = document.execCommand?.('copy') === true }
      catch { /* Keep the complete address selected for manual copying. */ }
    }
    if (copied) {
      const copyButton = byId('copy')
      if (document.activeElement === manual) copyButton.focus({ preventScroll: true })
      manual.hidden = true
      status.textContent = englishShare ? 'Link copied.' : '链接已复制，可粘贴到微信中打开。'
    } else {
      status.textContent = englishShare ? 'Select and copy the link manually.' : '请复制选中的歌曲链接，在微信中打开。'
    }
  }
  byId('copy').onclick = copy
  closeMenu.onclick = () => byId('close-share').click()
  byId('close-share').addEventListener('click', resetDestination)
  shareSheet.addEventListener('close', resetDestination)
  shareSheet.addEventListener('cancel', resetDestination)
  shareSheet.addEventListener('keydown', event => {
    if (!menuGuide.hidden && event.key === 'Tab') {
      event.preventDefault()
      closeMenu.focus({ preventScroll: true })
    }
    if (!menuGuide.hidden && event.key === 'Escape' && typeof shareSheet.showModal !== 'function') {
      event.preventDefault()
      closeMenu.click()
    }
  })
  shareSheet.addEventListener('click', event => {
    if (!menuGuide.hidden && (event.target === menuGuide || event.target === shareSheet)) closeMenu.click()
  })
  const audio = document.querySelector('audio')
  let playCounted = false
  audio.addEventListener('playing', () => {
    if (playCounted) return
    playCounted = true
    const endpoint = new URL('play', audio.src)
    fetch(endpoint, { method: 'POST', mode: 'same-origin', credentials: 'omit', keepalive: true }).catch(() => {})
  })
  audio.addEventListener('ended', () => { playCounted = false })
  if (!wechat) return
  const cardShare = window.cheerfulWechatCard
  if (!cardShare) { sdkState = 'failed'; sdkFeedback(); return }
  const socialImage = document.querySelector('meta[property="og:image"]')
  cardShare.prepare({ link: wechatUrl, imgUrl: socialImage.dataset.wechatImage || socialImage.content, friendTitle, timelineTitle,
    description: wechatDescription }, state => {
    sdkState = state
    sdkFeedback()
  })
})()
