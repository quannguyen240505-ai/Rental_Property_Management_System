
package com.rental.billing.controller;

import com.rental.billing.dto.RentalMeter;
import com.rental.billing.service.RentalMeterService;
import jakarta.validation.Valid;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/meter-readings")
class RentalMeterController {
    private final RentalMeterService meters;

    RentalMeterController(RentalMeterService meters) {
        this.meters = meters;
    }

    @GetMapping("/boundaries")
    RentalMeter.RoomMeters list(@RequestParam UUID roomId, @RequestParam UUID propertyId,
            @RequestParam(required = false) LocalDate boundaryDate, Authentication actor) {
        return meters.list(roomId, propertyId, boundaryDate, actor);
    }

    @PostMapping("/meters")
    @ResponseStatus(HttpStatus.CREATED)
    RentalMeter.Meter register(@Valid @RequestBody RentalMeter.Register request, Authentication actor) {
        return meters.register(request, actor);
    }

    @PostMapping(path = "/boundaries", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    RentalMeter.Reading record(@Valid @RequestPart("reading") RentalMeter.Measure request,
            @RequestPart("image") MultipartFile image, Authentication actor) {
        return meters.record(request, image, actor);
    }

    @PostMapping("/boundaries/{id}/decision")
    RentalMeter.Reading decide(@PathVariable UUID id, @RequestParam UUID roomId, @RequestParam UUID propertyId,
            @Valid @RequestBody RentalMeter.Decision decision, Authentication actor) {
        return meters.decide(roomId, propertyId, id, decision, actor);
    }
}
