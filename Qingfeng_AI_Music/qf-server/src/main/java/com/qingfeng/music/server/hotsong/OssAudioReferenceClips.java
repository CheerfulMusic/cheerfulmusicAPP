package com.qingfeng.music.server.hotsong;

import com.aliyun.oss.HttpMethod;
import com.aliyun.oss.OSS;
import com.qingfeng.music.generation.application.AudioReferenceClips;
import com.qingfeng.music.generation.application.port.MusicProvider;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Date;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ConnectionCallback;

public final class OssAudioReferenceClips implements AudioReferenceClips {
    public static final String PREFIX = "qingfeng/generation-reference/";
    private final JdbcTemplate db;
    private final Map<String, Clip> approved;
    private final HotSongReferenceAccess references;
    private final OSS oss;
    private final String bucket;
    private final Clock clock;
    private volatile Boolean schemaReady;

    public OssAudioReferenceClips(JdbcTemplate db, Map<String, Clip> approved, HotSongReferenceAccess references, OSS oss, String bucket, Clock clock) {
        approved.forEach((id, clip) -> {
            if (!HotSongCreationReferences.trackIds().contains(id)
                || !clip.objectKey().matches(PREFIX + id + "/[a-f0-9]{12,64}\\.mp3")
                || !Double.isFinite(clip.weight()) || clip.weight() < 0 || clip.weight() > 1)
                throw new IllegalArgumentException("参考片段配置无效：" + id);
        });
        this.db = db;
        this.approved = Map.copyOf(approved);
        this.references = references;
        this.oss = oss;
        this.bucket = bucket;
        this.clock = clock;
    }

    @Override public Optional<Clip> selected(String trackId) {
        if (trackId == null || oss == null || !approved.containsKey(trackId) || !schemaAvailable()) return Optional.empty();
        return references.reference(trackId).map(reference -> approved.get(trackId));
    }

    @Override public Optional<Clip> frozen(String taskId) {
        if (!schemaAvailable()) return Optional.empty();
        return db.query("SELECT object_key,audio_weight FROM generation_audio_reference WHERE task_id=?",
            (row, i) -> new Clip(row.getString(1), row.getDouble(2)), taskId).stream().findFirst();
    }

    @Override public boolean schemaAvailable() {
        if (schemaReady == null) {
            schemaReady = Boolean.TRUE.equals(db.execute((ConnectionCallback<Boolean>) connection -> {
                try (var tables = connection.getMetaData().getTables(connection.getCatalog(), connection.getSchema(),
                    "generation_audio_reference", new String[]{"TABLE"})) {
                    return tables.next();
                }
            }));
        }
        return schemaReady;
    }

    @Override public void freeze(String taskId, Clip clip) {
        if (!canUse(clip)) throw new com.qingfeng.music.common.exception.DomainException("AUDIO_REFERENCE_UNAVAILABLE", "参考片段已失效，请重新确认。");
        db.update("INSERT INTO generation_audio_reference(task_id,object_key,audio_weight) VALUES(?,?,?)",
            taskId, clip.objectKey(), clip.weight());
    }

    private boolean canUse(Clip clip) {
        String key = clip.objectKey();
        if (key == null || !key.startsWith(PREFIX)) return false;
        int separator = key.indexOf('/', PREFIX.length());
        if (separator < 0) return false;
        String track = key.substring(PREFIX.length(), separator);
        return selected(track).filter(current -> current.objectKey().equals(key)).isPresent();
    }

    @Override public URI sign(Clip clip) {
        try {
            if (canUse(clip) && oss.doesObjectExist(bucket, clip.objectKey())) {
                var expiration = Date.from(clock.instant().plus(Duration.ofHours(1)));
                var signed = oss.generatePresignedUrl(bucket, clip.objectKey(), expiration, HttpMethod.GET).toURI();
                var host = signed.getHost();
                if ("https".equalsIgnoreCase(signed.getScheme()) && host != null
                        && host.matches("[a-z0-9-]+\\.oss-[a-z0-9-]+\\.aliyuncs\\.com") && !host.contains("-internal."))
                    return signed;
            }
        } catch (Exception ignored) {
            // Storage exceptions may contain signed URLs. Only record the stable error code.
        }
        throw new MusicProvider.NotSubmitted("AUDIO_REFERENCE_UNAVAILABLE");
    }
}
