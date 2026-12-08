package com.qingfeng.music.server.web.app;

import com.qingfeng.music.server.moderation.ImageModerationWorkflow;
import com.qingfeng.music.server.security.CreatorPrincipal;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import jakarta.validation.constraints.Pattern;

@RestController
@Profile({"mysql", "test"})
@RequestMapping("/api/app/image-reviews")
class ImageModerationController {
    private final ImageModerationWorkflow images;

    ImageModerationController(ImageModerationWorkflow images) { this.images = images; }

    @GetMapping
    ResponseEntity<List<ImageModerationWorkflow.OwnerReview>> status(@AuthenticationPrincipal CreatorPrincipal creator,
            @RequestParam(required = false) @Size(max = 36) String target,
            @RequestParam(required = false) @Size(max = 36) String cover) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(images.status(creator.id(), target, cover));
    }

    @PostMapping("/{id}/retry")
    ImageModerationWorkflow.OwnerReview retry(@AuthenticationPrincipal CreatorPrincipal creator,
            @PathVariable @Pattern(regexp="[0-9a-fA-F-]{36}") String id) {
        return images.retry(creator.id(), id);
    }

    @PostMapping("/{id}/appeal")
    ImageModerationWorkflow.OwnerReview appeal(@AuthenticationPrincipal CreatorPrincipal creator,
            @PathVariable @Pattern(regexp="[0-9a-fA-F-]{36}") String id) {
        return images.appeal(creator.id(), id);
    }
}
