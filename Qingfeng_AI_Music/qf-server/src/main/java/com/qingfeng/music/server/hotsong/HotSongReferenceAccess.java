package com.qingfeng.music.server.hotsong;

import com.qingfeng.music.server.artist.ArtistProfileService;
import java.util.Optional;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

/** Editorial samples have fixed directions. A creator release needs a grant for its exact public version. */
@Service
@Profile({"mysql", "test"})
public class HotSongReferenceAccess {
    private final ArtistProfileService artists;
    private final Environment settings;

    public HotSongReferenceAccess(@Lazy ArtistProfileService artists, Environment settings) {
        this.artists = artists;
        this.settings = settings;
    }

    public Optional<HotSongCreationReferences.Reference> reference(String trackId) {
        if (!HotSongCreationReferences.isPublishedSelection(trackId)) return HotSongCreationReferences.find(trackId);
        Long version = settings.getProperty("qingfeng.generation.audio-reference.approved-release-versions." + trackId, Long.class);
        if (version == null || version < 1) return Optional.empty();
        return artists.catalogSong(trackId, version)
                .filter(song -> HotSongCreationReferences.HOUSE_ARTIST.equals(song.artistId()))
                .map(song -> HotSongCreationReferences.forPublishedSelection(trackId, song.title()));
    }
}
