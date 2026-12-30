package com.rental.billing.controller;

import java.util.UUID;
import com.rental.billing.dto.MeterReadingRequest;
import com.rental.billing.dto.MeterReadingResponse;
import com.rental.billing.service.MeterEvidenceService;
import jakarta.validation.Valid;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/meter-readings")
public class MeterEvidenceController {
    private final MeterEvidenceService evidence;

    public MeterEvidenceController(MeterEvidenceService evidence) {
        this.evidence = evidence;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public MeterReadingResponse create(
            @Valid @RequestPart("reading") MeterReadingRequest reading,
            @RequestPart("image") MultipartFile image, Authentication actor) {
        return evidence.create(reading, image, actor);
    }

    @GetMapping("/evidence/{id}")
    public ResponseEntity<Resource> image(@PathVariable UUID id, Authentication actor) {
        var image = evidence.read(id, actor);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .contentType(image.type())
                .body(image.resource());
    }
}
