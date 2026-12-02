package com.qingfeng.music.server.exception;

import com.qingfeng.music.common.exception.DomainException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

@RestControllerAdvice
public class GlobalExceptionHandler {
    private final io.micrometer.core.instrument.Counter globalBusy;

    public GlobalExceptionHandler(org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> registries) {
        var registry = registries.getIfAvailable();
        globalBusy = registry == null ? null : registry.counter("qingfeng.generation.rejections", "reason", "global_busy");
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ErrorResponse> uploadTooLarge(MaxUploadSizeExceededException error) {
        long maxBytes = error.getMaxUploadSize();
        String message = maxBytes > 0 ? "上传文件不能超过 " + maxBytes / (1024 * 1024) + " MB" : "上传文件或请求体超过大小限制";
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(new ErrorResponse("INVALID_AUDIO_SIZE", message));
    }
    @ExceptionHandler(com.qingfeng.music.server.web.app.CreationQuotes.Required.class)
    public ResponseEntity<?> quoteRequired(com.qingfeng.music.server.web.app.CreationQuotes.Required required) {
        return ResponseEntity.status(428).cacheControl(org.springframework.http.CacheControl.noStore()).body(
                java.util.Map.of("code","CREATION_QUOTE_REQUIRED","message","请确认本次创作报价。","quote",required.offer));
    }

    @ExceptionHandler(DomainException.class)
    public ResponseEntity<ErrorResponse> domain(DomainException error) {
        if ("MEMBERSHIP_REQUIRED".equals(error.code()))
            return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(org.springframework.http.CacheControl.noStore())
                    .body(new ErrorResponse(error.code(),error.getMessage()));
        if ("GLOBAL_GENERATION_BUSY".equals(error.code()) && globalBusy != null) globalBusy.increment();
        HttpStatus status = error.code().endsWith("QUOTA_EXCEEDED") || error.code().endsWith("GENERATION_BUSY") ? HttpStatus.TOO_MANY_REQUESTS : error.code().endsWith("UNAVAILABLE") ? HttpStatus.SERVICE_UNAVAILABLE : error.code().endsWith("NOT_FOUND") ? HttpStatus.NOT_FOUND : error.code().startsWith("INVALID_") ? HttpStatus.BAD_REQUEST : HttpStatus.CONFLICT;
        return ResponseEntity.status(status).body(new ErrorResponse(error.code(), error.getMessage()));
    }
    public record ErrorResponse(String code, String message) {}
}
