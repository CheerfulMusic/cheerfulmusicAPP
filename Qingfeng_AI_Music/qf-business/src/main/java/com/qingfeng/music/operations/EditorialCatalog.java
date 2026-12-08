package com.qingfeng.music.operations;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface EditorialCatalog {
    enum Source { SAMPLE, PUBLIC_RELEASE, UPLOADED, EVENT }

    enum Jump { SONG, URL }

    record Banner(UUID desktopImage, UUID mobileImage, Jump jump, String url, Instant startsAt, Instant endsAt) {
        public boolean visibleAt(Instant now) {
            return (startsAt == null || !now.isBefore(startsAt)) && (endsAt == null || now.isBefore(endsAt));
        }

        public boolean uses(UUID id) { return id.equals(desktopImage) || id.equals(mobileImage); }
    }

    record TrackRef(Source source, String id, long version, String group, String artwork, Banner banner,
                    String displayTitle, UUID coverImage) {
        public TrackRef(Source source, String id, long version) { this(source, id, version, null, null, null); }
        public TrackRef(Source source, String id, long version, String group, String artwork, Banner banner) {
            this(source, id, version, group, artwork, banner, null, null);
        }
    }

    record Counts(long plays, long likes) {}

    record Track(TrackRef ref, String title, String artist, String audio, String cover,
                 String artistId, String coverVersion, String genre, String lyrics, Counts counts) {
        public Track(TrackRef ref, String title, String artist, String audio, String cover,
                     String artistId, String coverVersion, String genre, String lyrics) {
            this(ref, title, artist, audio, cover, artistId, coverVersion, genre, lyrics, null);
        }
        public Track(TrackRef ref, String title, String artist, String audio, String cover,
                     String artistId, String coverVersion, String genre) {
            this(ref, title, artist, audio, cover, artistId, coverVersion, genre, null);
        }

        public Track withCounts(Counts counts) {
            return new Track(ref, title, artist, audio, cover, artistId, coverVersion, genre, lyrics, counts);
        }
    }

    List<Track> search(String query);
    Optional<Track> find(TrackRef ref);
}
