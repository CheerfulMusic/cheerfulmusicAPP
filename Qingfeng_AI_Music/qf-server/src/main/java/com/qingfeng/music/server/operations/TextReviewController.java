package com.qingfeng.music.server.operations;

import com.qingfeng.music.server.moderation.TextReviewWorkflow;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile({"mysql", "test"})
@ConditionalOnProperty(name = "qingfeng.operations.enabled", havingValue = "true")
@RequestMapping("/api/admin/text-reviews")
class TextReviewController {
    private final OpsStaff staff;
    private final TextReviewWorkflow texts;

    TextReviewController(OpsStaff staff, TextReviewWorkflow texts) {
        this.staff = staff;
        this.texts = texts;
    }

    record Decision(@NotNull Boolean approve, @Size(max = 300) String note) {}

    @GetMapping
    ResponseEntity<List<TextReviewWorkflow.PendingReview>> pending(Authentication auth) {
        requireReviewer(auth);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(texts.pending());
    }

    @PutMapping("/{id}")
    ResponseEntity<Void> decide(Authentication auth, @PathVariable String id, @Valid @RequestBody Decision decision) {
        var reviewer = requireReviewer(auth);
        if (!decision.approve() && (decision.note() == null || decision.note().isBlank()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "拒绝时请填写原因。");
        texts.decide(id, decision.approve(), reviewer.id(), decision.note());
        return ResponseEntity.noContent().build();
    }

    private OpsStaff.Profile requireReviewer(Authentication auth) {
        var employee = staff.require(auth);
        if (!employee.canReviewImages()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return employee;
    }
}
