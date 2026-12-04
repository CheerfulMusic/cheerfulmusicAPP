(() => {
  const english = document.documentElement.lang.startsWith('en')
  let signedIn = null
  function identify() {
    return fetch('/api/public/listening/status', { credentials: 'same-origin', cache: 'no-store' })
      .then(r => { if (!r.ok) throw new Error('Listening status unavailable'); return r.json() }).then(result => {
        if (typeof result.authenticated !== 'boolean') throw new Error('Invalid listening status')
        const previous = signedIn
        signedIn = result.authenticated
        for (const audio of document.querySelectorAll('audio')) {
          if (previous !== null && previous !== signedIn) {
            const source = audio.getAttribute('src'), position = signedIn ? Math.min(30, audio.currentTime) : 0
            audio.pause(); audio.removeAttribute('src'); audio.load()
            delete audio.dataset.previewLocked; delete audio.dataset.previewResumeTime
            if (source) {
              audio.addEventListener('loadedmetadata', () => { if (signedIn) audio.currentTime = Math.min(position, audio.duration) }, { once: true })
              audio.setAttribute('src', source)
            }
          }
          if (signedIn) restore(audio)
          else if (audio.currentTime >= 29.8 && audio.ended) show(audio)
        }
      }).catch(() => {})
  }
  void identify()
  document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'visible') void identify() })
  const dialog = document.createElement('dialog')
  dialog.setAttribute('aria-label', english ? 'Sign in to continue' : '登录后继续听歌')
  dialog.className = 'guest-listening-dialog'
  const title = document.createElement('h2'), message = document.createElement('p'), login = document.createElement('a'), close = document.createElement('button')
  title.textContent = english ? 'Sign in or register to hear the full song' : '登录或注册，继续听完整歌曲'
  message.textContent = english ? 'You have heard the first 30 seconds.' : '已试听这首歌的前 30 秒。'
  login.textContent = english ? 'Sign in / Register' : '登录 / 注册'
  login.href = '/?listeningReturn=' + encodeURIComponent(location.pathname.replace(/\/x-player$/, ''))
  login.target = '_top'
  login.className = 'guest-listening-login'
  close.textContent = english ? 'Not now' : '暂时不了'
  close.onclick = () => dialog.close()
  dialog.append(title, message, login, close); document.body.append(dialog)
  function show(audio) {
    if (signedIn !== false) return
    audio.pause(); audio.loop = false
    if (audio.dataset.previewLocked !== 'true') audio.dataset.previewResumeTime = String(Math.min(30, audio.currentTime))
    audio.dataset.previewLocked = 'true'
    try { sessionStorage.setItem('qingfeng:standalone-listening-resume', JSON.stringify({ page: location.pathname, source: audio.getAttribute('src'), time: Number(audio.dataset.previewResumeTime), at: Date.now() })) } catch { /* optional */ }
    if (!dialog.open) dialog.showModal()
  }
  function restore(audio) {
    let saved
    try { saved = JSON.parse(sessionStorage.getItem('qingfeng:standalone-listening-resume') || 'null') } catch { /* optional */ }
    if (signedIn && audio.readyState >= 1 && saved?.page === location.pathname && saved.source === audio.getAttribute('src') && Number.isFinite(saved.time) && saved.time >= 0 && Date.now() - saved.at < 30 * 60_000) {
      audio.currentTime = Math.min(30, saved.time, audio.duration); sessionStorage.removeItem('qingfeng:standalone-listening-resume')
    }
  }
  document.getElementById('repeat')?.addEventListener('click', event => {
    if (signedIn !== true) { event.stopImmediatePropagation(); event.currentTarget.setAttribute('aria-pressed', 'false') }
  }, true)
  for (const audio of document.querySelectorAll('audio')) {
    let source = audio.getAttribute('src')
    audio.addEventListener('loadstart', () => { if (source !== audio.getAttribute('src')) { source = audio.getAttribute('src'); delete audio.dataset.previewLocked; delete audio.dataset.previewResumeTime } })
    audio.addEventListener('timeupdate', () => { if (signedIn === false) { audio.loop = false; if (audio.currentTime >= 30) show(audio) } })
    audio.addEventListener('seeking', () => { if (signedIn === false && audio.currentTime >= 30) { audio.currentTime = Math.min(30, audio.duration || 30); show(audio) } })
    // Registered before the community queue handler; do not advance past a preview boundary.
    audio.addEventListener('ended', event => {
      if (signedIn !== true && audio.duration >= 29.8 && (signedIn === false || audio.duration <= 30)) {
        event.stopImmediatePropagation(); show(audio)
        if (signedIn === null) void identify()
      }
    })
    audio.addEventListener('play', () => { if (signedIn === false && audio.dataset.previewLocked === 'true') show(audio) })
    audio.addEventListener('loadedmetadata', () => restore(audio))
  }
})()
