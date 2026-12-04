package com.qingfeng.music.server.web.publicapi;

import com.qingfeng.music.server.artist.ArtistProfileService;
import com.qingfeng.music.server.artist.ArtistProfileService.DiscoverPage;
import com.qingfeng.music.server.artist.ArtistProfileService.DiscoverShelves;
import com.qingfeng.music.lyrics.playback.PlaybackLyrics;
import com.qingfeng.music.server.web.AudioResponse;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.RequestHeader;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile({"mysql", "test"})
@RequestMapping("/api/public/discover")
public class DiscoverController {
    private final ArtistProfileService profiles;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.qingfeng.music.server.web.MediaCdnSigner cdn;

    public DiscoverController(ArtistProfileService profiles) {
        this.profiles = profiles;
    }

    @GetMapping
    public ResponseEntity<DiscoverPage> list(
            @RequestParam(defaultValue = "false") boolean featured,
            @RequestParam(defaultValue = "false") boolean popular,
            @RequestParam(defaultValue = "") @Pattern(regexp = "|folk|guofeng|rock|electronic|instrumental|pop|global-pop|jazz-soul|other") String genre,
            @RequestParam(defaultValue = "") @Size(max = 100) String q,
            @RequestParam(defaultValue = "0") @Min(0) @Max(100000) int offset) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(profiles.discover(featured, popular, genre, q, offset));
    }

    @GetMapping(params = "view=shelves")
    public ResponseEntity<DiscoverShelves> shelves() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(profiles.discoverShelves());
    }

    @GetMapping("/songs/{song}/{version}/audio")
    public ResponseEntity<Resource> audio(@PathVariable UUID song, @PathVariable @Positive long version,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String range) {
        return AudioResponse.publicAudio(cdn, () -> profiles.discoverAudioRef(song.toString(), version),
            () -> profiles.discoverAudio(song.toString(), version), range);
    }

    @GetMapping("/songs/{song}/{version}/cover")
    public ResponseEntity<Resource> cover(@PathVariable UUID song, @PathVariable @Positive long version) {
        return AudioResponse.cover(profiles.discoverCover(song.toString(), version));
    }

    @GetMapping("/songs/{song}/{version}/lyrics")
    public ResponseEntity<PlaybackLyrics.Snapshot> lyrics(@PathVariable UUID song, @PathVariable @Positive long version) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(profiles.discoverPlaybackLyrics(song.toString(), version));
    }

    @PostMapping("/songs/{song}/{version}/play")
    public ResponseEntity<Void> play(@PathVariable UUID song, @PathVariable @Positive long version) {
        profiles.recordDiscoverPlay(song.toString(), version);
        return ResponseEntity.noContent().build();
    }
}
