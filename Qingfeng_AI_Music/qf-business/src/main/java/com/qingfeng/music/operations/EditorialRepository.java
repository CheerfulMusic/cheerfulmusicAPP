package com.qingfeng.music.operations;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

public interface EditorialRepository {
    <T> T edit(String key, Function<EditorialService.Placement, T> change);
    List<EditorialService.Placement> list();
    Optional<EditorialService.Release> release(String key, long version);
    Optional<EditorialService.Release> request(String key, UUID requestId);
    List<EditorialService.Release> history(String key, int page);
    void save(EditorialService.Placement placement);
    void insert(EditorialService.Release release);
    void insertBanner(UUID id, String actor, Instant uploadedAt, byte[] image);
    boolean hasBanner(UUID id);
    Optional<byte[]> banner(UUID id);
}
