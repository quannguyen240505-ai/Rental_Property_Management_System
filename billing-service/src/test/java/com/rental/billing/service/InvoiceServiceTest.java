package com.rental.billing.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;

import com.rental.billing.dto.InvoiceLineRequest;
import com.rental.billing.dto.InvoiceRequest;
import com.rental.billing.entity.Invoice;
import com.rental.billing.entity.InvoiceLineType;
import com.rental.billing.entity.InvoiceStatus;
import com.rental.billing.repository.InvoiceLineRepository;
import com.rental.billing.repository.InvoiceRepository;
import com.rental.billing.service.InvoiceService;

class InvoiceServiceTest {

    private InvoiceRepository invoiceRepository;
    private InvoiceLineRepository lineRepository;
    private InvoiceService service;
    private RentalInvoiceSources rentalSources;
    private com.rental.billing.service.InvoiceContractVerifier contractVerifier;

    @BeforeEach
    void setUp() {
        invoiceRepository = mock(InvoiceRepository.class);
        lineRepository = mock(InvoiceLineRepository.class);

        contractVerifier = mock(com.rental.billing.service.InvoiceContractVerifier.class);
        rentalSources = mock(RentalInvoiceSources.class);
        service = new InvoiceService(
                invoiceRepository, lineRepository, contractVerifier, org.mockito.Mockito.mock(com.rental.billing.service.MeterPropertyVerifier.class),
                mock(com.rental.billing.notification.FinanceNotifications.class), rentalSources);
    }

    private Authentication authentication(String role) {
        return new UsernamePasswordAuthenticationToken(
                "11111111-1111-4111-8111-111111111111",
                null,
                List.of(new SimpleGrantedAuthority(role)));
    }

    private InvoiceRequest request() {
        return new InvoiceRequest(
                UUID.fromString(
                        "22222222-2222-4222-8222-222222222222"),
                UUID.fromString(
                        "11111111-1111-4111-8111-111111111111"),
                UUID.fromString(
                        "66666666-6666-4666-8666-666666666666"),
                UUID.fromString(
                        "55555555-5555-4555-8555-555555555555"),
                "2026-11",
                List.of(
                        new InvoiceLineRequest(
                                InvoiceLineType.RENT,
                                "Tiền thuê",
                                BigDecimal.ONE,
                                2000000L),
                        new InvoiceLineRequest(
                                InvoiceLineType.ELECTRICITY,
                                "Tiền điện",
                                new BigDecimal("50"),
                                3500L),
                        new InvoiceLineRequest(
                                InvoiceLineType.WATER,
                                "Tiền nước",
                                new BigDecimal("5"),
                                15000L)));
    }

    @Test
    void ownerCannotCreateLegacyInvoice() {
        var error = assertThrows(ResponseStatusException.class,
                () -> service.create(request(), authentication("ROLE_OWNER")));
        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        assertEquals("LEGACY_INVOICE_CREATION_DISABLED", error.getReason());
        verifyNoInteractions(invoiceRepository, lineRepository, contractVerifier, rentalSources);
    }

    @Test
    void tenantCannotCreateInvoice() {
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> service.create(request(), authentication("ROLE_TENANT"))).getStatusCode());
    }
}