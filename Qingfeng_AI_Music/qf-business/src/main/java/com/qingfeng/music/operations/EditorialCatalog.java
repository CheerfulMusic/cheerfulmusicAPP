package com.qingfeng.music.operations;

import java.util.List;
import java.util.Optional;

public interface EditorialCatalog {
    enum Source { SAMPLE, PUBLIC_RELEASE }

    record TrackRef(Source source, String id, long version, String group, String artwork) {
        public TrackRef(Source source, String id, long version) { this(source, id, version, null, null); }
    }

    record Track(TrackRef ref, String title, String artist, String audio, String cover,
                 String artistId, String coverVersion, String genre) {}

    List<Track> search(String query);
    Optional<Track> find(TrackRef ref);
}
