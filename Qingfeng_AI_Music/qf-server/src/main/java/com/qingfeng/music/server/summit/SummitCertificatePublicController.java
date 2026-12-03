package com.qingfeng.music.server.summit;

import com.qingfeng.music.server.artist.ArtistProfileService;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile({"mysql", "test"})
public class SummitCertificatePublicController {
    private final SummitCertificates certificates;
    private final ArtistProfileService artists;

    public SummitCertificatePublicController(SummitCertificates certificates, ArtistProfileService artists) {
        this.certificates = certificates;
        this.artists = artists;
    }

    public record Result(SummitCertificates.PublicCertificate certificate) {}

    @GetMapping("/api/public/artists/{artist}/summit-certificate")
    public ResponseEntity<Result> certificate(@PathVariable String artist) {
        artists.publishedProfile(artist);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Result(certificates.publicCertificate(artist)));
    }
}
