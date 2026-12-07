(() => {
  const cover = document.querySelector('.song-card img')
  cover.addEventListener('error', () => { cover.src = '/brand/share-default-cover.png' }, { once: true })

  const english = document.documentElement.lang === 'en'
  const status = document.getElementById('wechat-card-status')
  function show(message) {
    status.textContent = message
    status.hidden = !message
  }
  const agent = navigator.userAgent
  if (!/MicroMessenger|WindowsWechat|MacWechat|\bWeChat\//i.test(agent)) {
    show(english ? 'Open this page with WeChat Scan to share the card.' : '请用微信扫一扫打开此页并完成分享。')
    return
  }
  const windowsWechat = /Windows NT|WindowsWechat/i.test(agent)
  const tablet = navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1
  const harmonyPc = /\b(?:OpenHarmony|HarmonyOS|ArkWeb)\b/i.test(agent) && /\bPC\b/i.test(agent)
  const mobile = !windowsWechat && !harmonyPc && (tablet || /Android|iPhone|iPad|iPod|Mobile|Phone|Tablet/i.test(agent))
  const guide = document.getElementById('wechat-menu-guide')
  const instruction = document.getElementById('wechat-share-instruction')
  if (mobile && guide && instruction) {
    guide.hidden = false
    instruction.hidden = true
    document.body.classList.add('wechat-menu-guiding')
  }
  const meta = key => document.querySelector(`meta[property="og:${key}"]`).content
  const failure = english ? 'The cover could not be prepared. Refresh to try again.' : '封面暂未准备好，可以刷新后重试。'
  if (!window.cheerfulWechatCard) { show(failure); return }
  show(english ? 'Preparing the song card…' : '正在准备歌曲卡片…')
  window.cheerfulWechatCard.prepare({ link: meta('url'), imgUrl: meta('image'), friendTitle: meta('title'),
    timelineTitle: document.querySelector('main').dataset.timelineTitle, description: meta('description') },
  state => show(state === 'failed' ? failure : ''))
})()
