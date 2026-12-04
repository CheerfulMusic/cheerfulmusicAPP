async ({ applicationUrl, timeoutMs }) => {
    // Formal playback uses the actual application URL. No Blob, fetch replacement or fabricated response.
    const audio = new Audio();
    audio.preload = 'auto';
    audio.volume = 0;
    const begin = performance.now();
    let timer;
    try {
        audio.src = applicationUrl;
        await Promise.race([
            audio.play(),
            new Promise((_, reject) => { timer = setTimeout(() => reject(Error('PLAY_TIMEOUT')), timeoutMs); })
        ]);
        while (audio.currentTime < 0.025) {
            if (audio.error) throw Error('MEDIA_DECODE_ERROR');
            if (performance.now() - begin > timeoutMs) throw Error('MEDIA_CLOCK_TIMEOUT');
            await new Promise(resolve => setTimeout(resolve, 5));
        }
        return {
            played_at: new Date().toISOString(),
            media_time: audio.currentTime,
            browser_elapsed_ms: performance.now() - begin,
            source_kind: 'APPLICATION_AUTHORIZED_URL_DIRECT_CHROMIUM_AUDIO',
            source_url: audio.currentSrc
        };
    } finally {
        clearTimeout(timer);
        audio.pause();
        audio.removeAttribute('src');
        audio.load();
    }
}
