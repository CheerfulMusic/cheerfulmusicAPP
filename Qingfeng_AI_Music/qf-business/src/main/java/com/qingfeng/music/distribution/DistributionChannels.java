package com.qingfeng.music.distribution;

import com.qingfeng.music.common.exception.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

public final class DistributionChannels {
    private static final Pattern EMAIL = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
    public static final int MAX_PRICE_MINOR = 999_999;

    public record Channel(String id, boolean enabled, int priceMinor, String recipient) {}
    public record Settings(long revision, List<Channel> channels, String updatedBy, Instant updatedAt) {
        public Optional<String> recipient(String platform) {
            return channels.stream().filter(channel -> channel.id().equals(platform)).findFirst().map(Channel::recipient);
        }
    }

    public interface Store {
        Optional<Settings> latest();
        boolean save(long expectedRevision, Settings settings, List<Channel> previous);
        boolean canManage(String employee);
    }

    private final Store store;
    private final Clock clock;
    private final Settings defaults;

    public DistributionChannels(Store store, Clock clock, List<Channel> defaults) {
        this.store = store;
        this.clock = clock;
        this.defaults = new Settings(0, List.copyOf(defaults), null, null);
    }

    public Settings current() {
        return store.latest().map(saved -> {
            var ids = new HashSet<>(saved.channels().stream().map(Channel::id).toList());
            var channels = new ArrayList<>(saved.channels());
            defaults.channels().stream().filter(channel -> ids.add(channel.id())).forEach(channels::add);
            return new Settings(saved.revision(), List.copyOf(channels), saved.updatedBy(), saved.updatedAt());
        }).orElse(defaults);
    }

    public boolean canManage(String employee) { return store.canManage(employee); }

    public Settings save(long expectedRevision, List<Channel> changes, String employee) {
        var current = current();
        if (current.revision() != expectedRevision) throw stale();
        if (changes == null || changes.size() != current.channels().size())
            throw invalid("请保留全部现有发行渠道。");
        var remaining = new HashSet<>(current.channels().stream().map(Channel::id).toList());
        var channels = changes.stream().map(channel -> {
            if (channel == null || !remaining.remove(channel.id())) throw invalid("渠道编号无效或重复。");
            if (channel.priceMinor() < 1 || channel.priceMinor() > MAX_PRICE_MINOR) throw invalid("发行单价须在 ¥0.01 至 ¥9999.99 之间。");
            String recipient = channel.recipient() == null ? "" : channel.recipient().strip();
            if (recipient.length() > 320 || recipient.chars().anyMatch(Character::isISOControl)
                    || (!recipient.isEmpty() && !EMAIL.matcher(recipient).matches()))
                throw invalid("请填写有效的投递邮箱。");
            return new Channel(channel.id(), channel.enabled(), channel.priceMinor(), recipient);
        }).toList();
        if (channels.equals(current.channels())) return current;
        var next = new Settings(expectedRevision + 1, channels, employee, clock.instant());
        if (!store.save(expectedRevision, next, current.channels())) throw stale();
        return next;
    }

    public static DomainException stale() {
        return new DomainException("DISTRIBUTION_CHANNEL_CONFLICT", "发行渠道配置已更新，请核对最新渠道和费用。");
    }

    private static DomainException invalid(String message) {
        return new DomainException("INVALID_DISTRIBUTION", message);
    }
}
