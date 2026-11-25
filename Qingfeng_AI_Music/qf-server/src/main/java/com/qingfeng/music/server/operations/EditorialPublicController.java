package com.qingfeng.music.server.operations;

import com.qingfeng.music.operations.EditorialService;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class EditorialPublicController {
    private final ObjectProvider<EditorialService> editorial;

    public EditorialPublicController(ObjectProvider<EditorialService> editorial) { this.editorial = editorial; }

    @GetMapping("/api/public/editorial")
    public ResponseEntity<Map<String, EditorialService.Slot>> list(@RequestParam String surface) {
        if (!"home".equals(surface) && !"discover".equals(surface))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var service = editorial.getIfAvailable();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service == null ? Map.of() : service.published(surface));
    }
}
