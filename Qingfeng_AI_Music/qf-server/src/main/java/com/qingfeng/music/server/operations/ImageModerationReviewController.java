package com.qingfeng.music.server.operations;

import com.qingfeng.music.server.moderation.ImageModerationWorkflow;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile({"mysql", "test"})
@ConditionalOnProperty(name = "qingfeng.operations.enabled", havingValue = "true")
@RequestMapping("/api/admin/image-reviews")
class ImageModerationReviewController {
    private final OpsStaff staff;
    private final ImageModerationWorkflow images;

    ImageModerationReviewController(OpsStaff staff, ImageModerationWorkflow images) {
        this.staff = staff;
        this.images = images;
    }

    record Decision(@NotNull Boolean approve, @Size(max = 300) String note) {}

    @GetMapping
    ResponseEntity<List<ImageModerationWorkflow.Review>> pending(Authentication auth) {
        requireReviewer(auth);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(images.pending(40));
    }

    @GetMapping("/{id}/preview")
    ResponseEntity<byte[]> preview(Authentication auth, @PathVariable String id) {
        requireReviewer(auth);
        var image = images.preview(id);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.parseMediaType(image.mediaType())).body(image.bytes());
    }

    @PutMapping("/{id}")
    ResponseEntity<Void> decide(Authentication auth, @PathVariable String id, @Valid @RequestBody Decision decision) {
        var reviewer = requireReviewer(auth);
        if (Boolean.FALSE.equals(decision.approve()) && (decision.note() == null || decision.note().isBlank()))
            throw new com.qingfeng.music.common.exception.DomainException("INVALID_IMAGE_REVIEW_NOTE", "拒绝时请填写给用户的复核说明。");
        images.decide(id, decision.approve(), reviewer.id(), decision.note());
        return ResponseEntity.noContent().build();
    }

    private OpsStaff.Profile requireReviewer(Authentication auth) {
        var employee = staff.require(auth);
        if (!employee.canReviewImages()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return employee;
    }
}
