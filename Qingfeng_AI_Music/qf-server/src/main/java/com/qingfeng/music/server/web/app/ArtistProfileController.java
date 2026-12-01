package com.qingfeng.music.server.web.app;

import com.qingfeng.music.server.artist.ArtistProfileService;
import com.qingfeng.music.server.artist.ArtistProfileService.MyProfile;
import com.qingfeng.music.server.artist.ArtistProfileService.Release;
import com.qingfeng.music.server.artist.ArtistProfileService.ReleaseSelection;
import com.qingfeng.music.server.moderation.ImageModerationWorkflow;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.moderation.TextReviewWorkflow;
import java.util.List;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile({"mysql", "test"})
@RequestMapping("/api/app/artist-profile")
public class ArtistProfileController {
    private final ArtistProfileService profiles;
    private final ImageModerationWorkflow images;
    private final TextReviewWorkflow texts;

    public ArtistProfileController(ArtistProfileService profiles, ImageModerationWorkflow images, TextReviewWorkflow texts) {
        this.profiles = profiles;
        this.images = images;
        this.texts = texts;
    }

    public record Visibility(@NotNull Boolean published) {}
    public record SongRequest(@NotBlank @Size(max = 36) String assetId, @Size(max = 36) String coverId,
                              @NotBlank @Size(max = 100) String title) {}
    public record PublicationRequest(@NotBlank @Size(max = 36) String assetId, @Size(max = 36) String coverId,
                                     @NotBlank @Size(max = 100) String title, @Size(max = 30) String stageName) {}
    public record DiscoverRequest(@NotNull @Positive Long version) {}

    @GetMapping
    public ResponseEntity<MyProfile> mine(@AuthenticationPrincipal CreatorPrincipal principal) {
        return noStore(profiles.mine(account(principal)));
    }

    @GetMapping("/text-reviews")
    public ResponseEntity<List<TextReviewWorkflow.OwnerReview>> reviews(@AuthenticationPrincipal CreatorPrincipal principal) {
        return noStore(texts.profileStatus(account(principal)));
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<MyProfile> save(@AuthenticationPrincipal CreatorPrincipal principal,
            @RequestParam String stageName, @RequestParam String tagline,
            @RequestParam(defaultValue = "false") boolean removeAvatar,
            @RequestParam(required = false) MultipartFile avatar,
            @RequestParam(defaultValue = "false") boolean removeCover,
            @RequestParam(required = false) MultipartFile cover,
            @RequestParam(required = false) String featuredReleaseId) {
        return noStore(images.saveProfile(account(principal), stageName, tagline, avatar, removeAvatar,
                cover, removeCover, featuredReleaseId));
    }

    @PutMapping("/visibility")
    public ResponseEntity<MyProfile> visibility(@AuthenticationPrincipal CreatorPrincipal principal,
            @Valid @RequestBody Visibility request) {
        return noStore(profiles.setPublished(account(principal), request.published()));
    }

    @GetMapping("/avatar/{key}")
    public ResponseEntity<byte[]> avatar(@AuthenticationPrincipal CreatorPrincipal principal, @PathVariable String key) {
        return jpeg(profiles.ownerAvatar(account(principal), key));
    }

    @GetMapping("/cover/{key}")
    public ResponseEntity<byte[]> cover(@AuthenticationPrincipal CreatorPrincipal principal, @PathVariable String key) {
        return jpeg(profiles.ownerProfileCover(account(principal), key));
    }

    @GetMapping("/releases/{work}")
    public ResponseEntity<ReleaseSelection> selection(@AuthenticationPrincipal CreatorPrincipal principal,
            @PathVariable String work) {
        return noStore(profiles.selection(account(principal), work));
    }

    @PutMapping("/releases/{work}")
    public ResponseEntity<Release> publish(@AuthenticationPrincipal CreatorPrincipal principal, @PathVariable String work,
            @Valid @RequestBody SongRequest song) {
        return noStore(profiles.publishSong(account(principal), work, song.assetId(), song.coverId(), song.title()));
    }

    @PutMapping("/releases/{work}/publication")
    public ResponseEntity<ReleaseSelection> publishEverywhere(@AuthenticationPrincipal CreatorPrincipal principal,
            @PathVariable String work, @Valid @RequestBody PublicationRequest song) {
        String owner = account(principal);
        profiles.reviewPublicationName(owner, work, song.assetId(), song.stageName());
        return noStore(profiles.publishEverywhere(owner, work, song.assetId(), song.coverId(),
                song.title(), song.stageName()));
    }

    @PostMapping("/releases/{work}/publication")
    public ResponseEntity<ReleaseSelection> completePublication(@AuthenticationPrincipal CreatorPrincipal principal,
            @PathVariable String work) {
        return noStore(profiles.completePublication(account(principal), work));
    }

    @DeleteMapping("/releases/{work}/publication")
    public ResponseEntity<ReleaseSelection> makePrivate(@AuthenticationPrincipal CreatorPrincipal principal,
            @PathVariable String work) {
        return noStore(profiles.makePrivate(account(principal), work));
    }

    @DeleteMapping("/releases/{work}")
    public ResponseEntity<MyProfile> remove(@AuthenticationPrincipal CreatorPrincipal principal, @PathVariable String work) {
        String creator = account(principal);
        profiles.removeSong(creator, work);
        return noStore(profiles.mine(creator));
    }

    @PutMapping("/releases/{work}/discover")
    public ResponseEntity<Release> publishToDiscover(@AuthenticationPrincipal CreatorPrincipal principal,
            @PathVariable String work, @Valid @RequestBody DiscoverRequest request) {
        return noStore(profiles.publishToDiscover(account(principal), work, request.version()));
    }

    @DeleteMapping("/releases/{work}/discover")
    public ResponseEntity<MyProfile> withdrawFromDiscover(@AuthenticationPrincipal CreatorPrincipal principal,
            @PathVariable String work) {
        return noStore(profiles.withdrawFromDiscover(account(principal), work));
    }

    private String account(CreatorPrincipal principal) {
        if (principal == null || !profiles.hasAccount(principal.id())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请先登录音乐账号。");
        }
        return principal.id();
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private static ResponseEntity<byte[]> jpeg(byte[] body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_JPEG).body(body);
    }
}
