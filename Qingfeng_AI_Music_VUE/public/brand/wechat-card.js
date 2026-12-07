// Shared by the standalone listener and the Discover song detail.
(() => {
  const entryUrl = location.href.split('#')[0]

  function prepare({ link, imgUrl, friendTitle, timelineTitle, description }, update) {
    const sdk = document.createElement('script')
    sdk.src = 'https://res.wx.qq.com/open/js/jweixin-1.6.0.js'
    let active = true
    let fatal = false
    let stage = 'SDK_LOAD'
    let timer
    const reported = new Set()
    const report = (reason, at, detail = 'UNKNOWN', status, terminal = true) => {
      const key = [reason, at, detail, status].join(':')
      if (!active || reported.has(key)) return
      reported.add(key)
      if (terminal) fatal = true
      clearTimeout(timer)
      update('failed')
      // Report only bounded categories; SDK messages can contain private URLs.
      const query = 'reason=' + reason + '&stage=' + at + '&detail=' + detail
        + (Number.isInteger(status) && status >= 400 && status <= 599 ? '&status=' + status : '')
      fetch('/api/wechat/jssdk-error?' + query, { method: 'POST', keepalive: true }).catch(() => {})
    }
    const deadline = (next, milliseconds) => {
      stage = next
      clearTimeout(timer)
      timer = setTimeout(() => {
        if (!active || fatal || stage !== next) return
        // A slow bridge can still finish; a timeout must not discard its success.
        report(next === 'SDK_LOAD' ? 'SDK_LOAD' : 'CONFIG_FAILED', next, 'TIMEOUT', undefined, false)
      }, milliseconds)
    }
    const failure = (error, at) => {
      const message = String(error?.errMsg || error?.message || '').replace(/[_-]/g, ' ')
      if (/invalid signature/i.test(message)) report('INVALID_SIGNATURE', at, 'INVALID_SIGNATURE')
      else if (/invalid (?:url )?domain/i.test(message)) report('CONFIG_FAILED', at, 'INVALID_DOMAIN')
      else if (/permission|denied/i.test(message)) report('PERMISSION_DENIED', at, 'PERMISSION_DENIED')
      else report('CONFIG_FAILED', at)
    }
    sdk.onerror = () => report('SDK_LOAD', 'SDK_LOAD', 'NETWORK')
    sdk.onload = async () => {
      if (!active || fatal) return
      deadline('SIGNATURE', 15000)
      try {
        const response = await fetch('/api/wechat/jssdk-config?url=' + encodeURIComponent(entryUrl))
        if (!active || fatal) return
        if (!response.ok) { report('CONFIG_FAILED', 'SIGNATURE', 'HTTP_ERROR', response.status); return }
        let config
        try { config = await response.json() }
        catch { report('CONFIG_FAILED', 'SIGNATURE', 'INVALID_RESPONSE'); return }
        if (!active || fatal) return
        const wx = window.wx
        if (!wx || ['config', 'ready', 'error', 'updateAppMessageShareData', 'updateTimelineShareData']
          .some(method => typeof wx[method] !== 'function')) {
          report('SDK_LOAD', 'SDK_LOAD', 'SDK_UNAVAILABLE'); return
        }
        deadline('SDK_CONFIG', 12000)
        wx.ready(() => {
          if (!active || fatal) return
          deadline('SHARE_DATA', 12000)
          const card = { link, imgUrl, fail: error => failure(error, 'SHARE_DATA') }
          const pending = new Set(['friend', 'timeline'])
          const ready = destination => {
            if (!active || fatal || !pending.delete(destination) || pending.size) return
            stage = 'READY'
            clearTimeout(timer)
            update('ready')
          }
          try {
            wx.updateAppMessageShareData({ ...card, title: friendTitle, desc: description, success: () => ready('friend') })
            wx.updateTimelineShareData({ ...card, title: timelineTitle, success: () => ready('timeline') })
          } catch (error) { failure(error, 'SHARE_DATA') }
        })
        wx.error(error => failure(error, 'SDK_CONFIG'))
        wx.config({ ...config, debug: false, jsApiList: ['updateAppMessageShareData', 'updateTimelineShareData'] })
      } catch (error) {
        if (stage === 'SIGNATURE') report('CONFIG_FAILED', stage, 'NETWORK')
        else failure(error, 'SDK_CONFIG')
      }
    }
    deadline('SDK_LOAD', 12000)
    document.head.appendChild(sdk)
    return () => { active = false; clearTimeout(timer); sdk.remove() }
  }

  window.cheerfulWechatCard = { entryUrl, prepare }
})()
