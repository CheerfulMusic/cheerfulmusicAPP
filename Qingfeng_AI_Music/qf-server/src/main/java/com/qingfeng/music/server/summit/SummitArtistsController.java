package com.qingfeng.music.server.summit;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile({"mysql", "test"})
public class SummitArtistsController {
    private final SummitArtists artists;

    public SummitArtistsController(SummitArtists artists) {
        this.artists = artists;
    }

    @GetMapping("/api/public/summit/artists")
    public ResponseEntity<SummitArtists.Page> list(
            @RequestParam(defaultValue = "false") boolean preview,
            @RequestParam(defaultValue = "1") @Min(1) @Max(100000) int page) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(artists.list(preview, page));
    }
}
