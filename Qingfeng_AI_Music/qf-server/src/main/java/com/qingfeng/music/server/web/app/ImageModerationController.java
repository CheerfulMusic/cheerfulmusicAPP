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

@RestController
@Profile({"mysql", "test"})
@RequestMapping("/api/app/image-reviews")
class ImageModerationController {
    private final ImageModerationWorkflow images;

    ImageModerationController(ImageModerationWorkflow images) { this.images = images; }

    @GetMapping
    ResponseEntity<List<ImageModerationWorkflow.OwnerReview>> status(@AuthenticationPrincipal CreatorPrincipal creator,
            @RequestParam(required = false) @Size(max = 36) String target) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(images.status(creator.id(), target));
    }
}
