
package com.rental.billing.controller;

import com.rental.billing.dto.RentalInvoicePeriod;
import com.rental.billing.dto.InvoiceResponse;
import com.rental.billing.service.RentalInvoiceDraftService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/invoices/rental-periods")
class RentalInvoiceController {
    record DraftRequest(@NotNull UUID contractId, @NotNull UUID roomId, @NotNull UUID propertyId,
            @Min(1) @Max(1200) int periodNumber, UUID replacesInvoiceId,
            @Size(max = 100) Set<@NotNull @Pattern(regexp = "[A-Z0-9_]{1,80}") String> applicableFees) {}

    private final RentalInvoiceDraftService service;

    RentalInvoiceController(RentalInvoiceDraftService service) {
        this.service = service;
    }


    @GetMapping
    RentalInvoicePeriod list(@RequestParam UUID contractId, @RequestParam UUID roomId,
            @RequestParam UUID propertyId, @RequestParam int periodNumber, Authentication actor) {
        return service.period(contractId, roomId, propertyId, periodNumber, actor);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    InvoiceResponse create(@Valid @RequestBody DraftRequest request, Authentication actor) {
        return service.create(request.contractId(), request.roomId(), request.propertyId(), request.periodNumber(),
                request.replacesInvoiceId(), request.applicableFees() == null ? Set.of() : request.applicableFees(), actor);
    }
}
