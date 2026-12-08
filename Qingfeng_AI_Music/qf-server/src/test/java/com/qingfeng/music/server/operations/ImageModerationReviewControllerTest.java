package com.qingfeng.music.server.operations;

import com.qingfeng.music.server.moderation.ImageModerationWorkflow;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ImageModerationReviewControllerTest {
    private final OpsStaff staff = mock(OpsStaff.class);
    private final ImageModerationWorkflow images = mock(ImageModerationWorkflow.class);
    private final Authentication auth = mock(Authentication.class);
    private final ImageModerationReviewController controller = new ImageModerationReviewController(staff, images);

    @Test void onlyContentEditorsWithPublishPermissionCanReviewAndPreview() {
        when(staff.require(auth)).thenReturn(new OpsStaff.Profile("staff", "Staff", true, false, true, true));
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class, () -> controller.pending(auth)).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class, () -> controller.preview(auth, "task")).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> controller.decide(auth, "task", new ImageModerationReviewController.Decision(true, null))).getStatusCode());
        verifyNoInteractions(images);
    }

    @Test void flaggedImagesAreNotCachedAndTheDecisionRecordsTheStaffIdentity() {
        when(staff.require(auth)).thenReturn(new OpsStaff.Profile("reviewer", "Reviewer", true, true, false, false));
        byte[] bytes = {1, 2, 3};
        when(images.preview("task")).thenReturn(new ImageModerationWorkflow.Picture(bytes, "image/jpeg"));
        var preview = controller.preview(auth, "task");
        assertEquals("no-store", preview.getHeaders().getCacheControl());
        assertEquals("nosniff", preview.getHeaders().getFirst("X-Content-Type-Options"));
        assertArrayEquals(bytes, preview.getBody());
        assertEquals(HttpStatus.NO_CONTENT,
                controller.decide(auth, "task", new ImageModerationReviewController.Decision(false, "reviewed")).getStatusCode());
        verify(images).decide("task", false, "reviewer", "reviewed");
    }

    @Test void rejectingWithoutUserFacingFeedbackIsNotAllowed() {
        when(staff.require(auth)).thenReturn(new OpsStaff.Profile("reviewer", "Reviewer", true, true, false, false));
        var error=assertThrows(com.qingfeng.music.common.exception.DomainException.class,
                ()->controller.decide(auth,"task",new ImageModerationReviewController.Decision(false,"  ")));
        assertEquals("INVALID_IMAGE_REVIEW_NOTE",error.code());
        verifyNoInteractions(images);
    }
}
