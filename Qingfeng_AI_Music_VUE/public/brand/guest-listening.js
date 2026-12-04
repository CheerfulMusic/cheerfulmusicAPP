(() => {
  const english = document.documentElement.lang.startsWith('en')
  let signedIn = false
  for (const path of ['/api/public/auth/google/status', '/api/public/auth/logto/status']) {
    fetch(path, { credentials: 'same-origin', cache: 'no-store' }).then(r => r.ok ? r.json() : {}).then(result => {
      if (result.authenticated === true) { signedIn = true; for (const audio of document.querySelectorAll('audio')) restore(audio) }
    }).catch(() => {})
  }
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
    if (signedIn) return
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
    if (!signedIn) { event.stopImmediatePropagation(); event.currentTarget.setAttribute('aria-pressed', 'false') }
  }, true)
  for (const audio of document.querySelectorAll('audio')) {
    let source = audio.getAttribute('src')
    audio.addEventListener('loadstart', () => { if (source !== audio.getAttribute('src')) { source = audio.getAttribute('src'); delete audio.dataset.previewLocked; delete audio.dataset.previewResumeTime } })
    audio.addEventListener('timeupdate', () => { if (!signedIn) { audio.loop = false; if (audio.currentTime >= 30) show(audio) } })
    audio.addEventListener('seeking', () => { if (!signedIn && audio.currentTime >= 30) { audio.currentTime = Math.min(30, audio.duration || 30); show(audio) } })
    // Registered before the community queue handler; do not advance past a preview boundary.
    audio.addEventListener('ended', event => { if (!signedIn && audio.duration >= 29.8) { event.stopImmediatePropagation(); show(audio) } })
    audio.addEventListener('play', () => { if (!signedIn && audio.dataset.previewLocked === 'true') show(audio) })
    audio.addEventListener('loadedmetadata', () => restore(audio))
  }
})()
