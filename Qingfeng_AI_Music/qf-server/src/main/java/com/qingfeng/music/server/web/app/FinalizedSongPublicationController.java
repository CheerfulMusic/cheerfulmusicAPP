package com.qingfeng.music.server.web.app;

import com.qingfeng.music.server.artist.FinalizedSongPublication;
import com.qingfeng.music.server.security.CreatorPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile({"mysql", "test"})
@RequestMapping("/api/app/works/{work}/audio")
class FinalizedSongPublicationController {
    private static final String UUID = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";
    private final FinalizedSongPublication publications;

    FinalizedSongPublicationController(FinalizedSongPublication publications) { this.publications = publications; }

    record Request(@Positive int version, @PositiveOrZero long workVersion, @NotBlank @Size(max = 100) String title,
            @NotNull @Pattern(regexp = UUID) String requestId, @Pattern(regexp = UUID) String previousAssetId,
            @Positive Long previousReleaseVersion, @Size(max = 30) String stageName) {}
    record PublicationStatus(FinalizedSongPublication.Status intent) {}

    @PostMapping("/{asset}/finalize-publication")
    ResponseEntity<FinalizedSongPublication.Result> confirm(@AuthenticationPrincipal CreatorPrincipal creator,
            @PathVariable String work, @PathVariable String asset, @Valid @RequestBody Request request) {
        var confirmation = new FinalizedSongPublication.Confirmation(request.requestId(), request.previousAssetId(),
                request.previousReleaseVersion(), request.stageName());
        return noStore(publications.confirm(creator.id(), work, asset, request.version(), request.workVersion(),
                request.title(), confirmation));
    }

    @GetMapping("/finalize-publication")
    ResponseEntity<PublicationStatus> status(@AuthenticationPrincipal CreatorPrincipal creator,
            @PathVariable String work) {
        return noStore(new PublicationStatus(publications.status(creator.id(), work)));
    }

    @DeleteMapping("/finalize-publication/{requestId}")
    ResponseEntity<PublicationStatus> cancel(@AuthenticationPrincipal CreatorPrincipal creator, @PathVariable String work,
            @PathVariable String requestId) {
        if (requestId.matches(UUID)) publications.cancel(creator.id(), work, requestId);
        return noStore(new PublicationStatus(publications.status(creator.id(), work)));
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
