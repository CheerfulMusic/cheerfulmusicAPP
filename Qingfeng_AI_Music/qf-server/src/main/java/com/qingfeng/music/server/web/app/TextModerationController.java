package com.qingfeng.music.server.web.app;

import com.qingfeng.music.server.moderation.TextReviewWorkflow;
import com.qingfeng.music.server.security.CreatorPrincipal;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile({"mysql", "test"})
@RequestMapping("/api/app/text-reviews")
class TextModerationController {
    private final TextReviewWorkflow texts;
    TextModerationController(TextReviewWorkflow texts) { this.texts = texts; }

    @GetMapping
    ResponseEntity<List<TextReviewWorkflow.OwnerReview>> status(@AuthenticationPrincipal CreatorPrincipal creator,
            @RequestParam(required=false) @Size(max=36) String target,
            @RequestParam(defaultValue="0") @PositiveOrZero long version) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(texts.status(creator.id(), target, version));
    }

    @PostMapping("/{id}/retry")
    TextReviewWorkflow.OwnerReview retry(@AuthenticationPrincipal CreatorPrincipal creator,
            @PathVariable @Pattern(regexp="[0-9a-fA-F-]{36}") String id) { return texts.retry(creator.id(), id); }

    @PostMapping("/{id}/appeal")
    TextReviewWorkflow.OwnerReview appeal(@AuthenticationPrincipal CreatorPrincipal creator,
            @PathVariable @Pattern(regexp="[0-9a-fA-F-]{36}") String id) { return texts.appeal(creator.id(), id); }
}
