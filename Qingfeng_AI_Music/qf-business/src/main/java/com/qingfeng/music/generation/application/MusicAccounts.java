package com.qingfeng.music.generation.application;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.generation.application.port.MusicProvider;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The selected queue is stored in generation_task.provider before the first external call. */
public final class MusicAccounts {
    public static final String ACE = "ace-music";
    private static final String SUNO = "kie-suno";
    private static final String VOCAL = SectionEditingService.VOCAL_ADJUSTMENT_QUEUE;
    private final MusicProvider primary;
    private final Map<String, MusicProvider> extra;
    private final Set<String> drainOnly;
    private final java.util.function.Supplier<Set<String>> cooling;

    public MusicAccounts(MusicProvider primary, Map<String, MusicProvider> extra, Set<String> drainOnly) {
        this(primary,extra,drainOnly,Set::of);
    }

    public MusicAccounts(MusicProvider primary, Map<String,MusicProvider> extra, Set<String> drainOnly,
                         java.util.function.Supplier<Set<String>> cooling) {
        this.cooling = cooling;
        this.primary = primary;
        this.extra = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(extra));
        this.drainOnly = Set.copyOf(drainOnly);
    }

    public static MusicAccounts of(MusicProvider provider) {
        if (provider instanceof ResilientMusicProvider resilient && resilient.accounts() != null)
            return resilient.accounts();
        return new MusicAccounts(provider, Map.of(), Set.of());
    }

    public static String musicQueue(String queue) {
        if (queue != null && (queue.equals(VOCAL) || queue.startsWith(VOCAL + ":")))
            return SUNO + queue.substring(VOCAL.length());
        return queue;
    }

    public static String vocalQueue(String musicQueue) {
        if (SUNO.equals(musicQueue) || musicQueue.startsWith(SUNO + ":"))
            return VOCAL + musicQueue.substring(SUNO.length());
        return VOCAL;
    }

    public static boolean isSuno(String queue) {
        String music = musicQueue(queue);
        return SUNO.equals(music) || music != null && music.startsWith(SUNO + ":");
    }

    public boolean pooled(){return !extra.isEmpty();}
    public Set<String> coolingQueues(){return pooled() ? cooling.get() : Set.of();}

    public List<String> queues() {
        var result = new ArrayList<String>();
        result.add(primary.name());
        result.addAll(extra.keySet());
        return List.copyOf(result);
    }

    public MusicProvider provider(String queue) {
        String name = musicQueue(queue);
        if (primary.name().equals(name)) return primary;
        var provider = extra.get(name);
        if (provider == null) throw unavailable();
        return provider;
    }

    public void checkAdmission() {
        choose(0, newSongQueues());
    }

    public String select(String taskId) {
        return choose(taskId.hashCode(), newSongQueues());
    }

    private List<String> newSongQueues() {
        boolean aceDefault = ACE.equals(primary.name());
        return queues().stream().filter(queue -> ACE.equals(queue) == aceDefault).toList();
    }

    private List<String> referenceQueues() {
        return queues().stream().filter(queue -> !drainOnly.contains(queue))
            .filter(queue -> provider(queue).isConfigured() && provider(queue).supportsAudioReference()).toList();
    }

    public boolean supportsAudioReference() { return !referenceQueues().isEmpty(); }

    public String selectWithAudioReference(String taskId) {
        var available = referenceQueues();
        if (available.isEmpty())
            throw new DomainException("AUDIO_REFERENCE_UNAVAILABLE", "参考音频服务暂不可用，可以取消勾选后重新生成。");
        return choose(taskId.hashCode(), available);
    }

    private String choose(int hash, List<String> names) {
        if (extra.isEmpty() && drainOnly.isEmpty()) {
            primary.checkAdmission();
            return primary.name();
        }
        Set<String> unavailable = cooling.get();
        int start = Math.floorMod(hash, names.size());
        for (int offset = 0; offset < names.size(); offset++) {
            String name = names.get((start + offset) % names.size());
            if (drainOnly.contains(name) || unavailable.contains(name)) continue;
            try {
                provider(name).checkAdmission();
                return name;
            } catch (DomainException cooling) {
                if (!"MUSIC_PROVIDER_COOLDOWN_UNAVAILABLE".equals(cooling.code())) throw cooling;
            }
        }
        if (names.stream().anyMatch(name->!drainOnly.contains(name)))
            throw new DomainException("MUSIC_PROVIDER_COOLDOWN_UNAVAILABLE","音乐账号正在恢复，稍后可继续创作。");
        throw unavailable();
    }

    public void checkSourceAdmission(String queue) {
        String name = musicQueue(queue);
        if (drainOnly.contains(name) || cooling.get().contains(name)) throw unavailable();
        provider(name).checkAdmission();
    }

    private static DomainException unavailable() {
        return new DomainException("MUSIC_PROVIDER_UNAVAILABLE", "音乐生成账号暂时不可用，请稍后再试。");
    }
}
