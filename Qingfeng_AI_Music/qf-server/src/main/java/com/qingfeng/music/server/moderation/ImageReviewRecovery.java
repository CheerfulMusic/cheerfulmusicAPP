package com.qingfeng.music.server.moderation;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** API nodes have the review identity; generation workers only stage private candidates. */
@Component
@Profile({"mysql", "test"})
final class ImageReviewRecovery implements SmartLifecycle {
    private final ImageModerationWorkflow images;
    private final TextReviewWorkflow texts;
    private final boolean enabled;
    private final boolean imageEnabled;
    private final boolean textEnabled;
    private ScheduledExecutorService executor;
    private volatile boolean running;

    ImageReviewRecovery(ImageModerationWorkflow images, TextReviewWorkflow texts, Environment env) {
        this.images = images;
        this.texts = texts;
        imageEnabled = env.getProperty("qingfeng.image-review.enabled", Boolean.class, false)
                && env.getProperty("qingfeng.image-review.worker-enabled", Boolean.class,
                    !env.acceptsProfiles(org.springframework.core.env.Profiles.of("test", "sg-reader")));
        textEnabled = texts.enabled() && env.getProperty("qingfeng.text-review.worker-enabled", Boolean.class,
                    !env.acceptsProfiles(org.springframework.core.env.Profiles.of("test", "sg-reader")));
        enabled = imageEnabled || textEnabled;
    }

    public synchronized void start() {
        if (!enabled || running) return;
        executor = Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "image-review-recovery"); thread.setDaemon(true); return thread;
        });
        running = true;
        var nextCleanup = new java.util.concurrent.atomic.AtomicLong();
        executor.scheduleWithFixedDelay(() -> {
            try {
                if (imageEnabled) {
                    if (System.currentTimeMillis() >= nextCleanup.get()) { images.expireCandidates(); nextCleanup.set(System.currentTimeMillis()+60000); }
                    images.processOnce();
                }
            }
            catch (RuntimeException error) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("Image review recovery deferred ({})", error.getClass().getSimpleName());
            }
            try { if (textEnabled) texts.processOnce(); }
            catch (RuntimeException error) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("Text review recovery deferred ({})", error.getClass().getSimpleName());
            }
        }, 15, 5, TimeUnit.SECONDS);
    }

    public synchronized void stop() { running = false; if (executor != null) executor.shutdownNow(); }
    public boolean isRunning() { return running; }
}
