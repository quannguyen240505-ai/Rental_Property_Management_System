package com.rental.billing;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import com.rental.billing.controller.BillingExceptionHandler;
import com.rental.billing.controller.OnlinePaymentApplicationInternalController;
import com.rental.billing.controller.PaymentReservationInternalController;
import com.rental.billing.service.InvoicePaymentReservationService;
import com.rental.billing.service.InvoicePaymentReservationService.Reservation;
import com.rental.billing.service.InvoicePaymentReservationService.Request;
import com.rental.billing.service.InvoicePaymentReservationService.Status;
import com.rental.billing.service.InvoicePaymentReservationService.TerminalStatus;
import com.rental.billing.service.InvoicePaymentReservationService.VerifiedClosure;
import com.rental.billing.service.OnlineInvoicePaymentService;
import com.rental.billing.service.OnlineInvoicePaymentService.Ack;
import com.rental.billing.service.OnlineInvoicePaymentService.Decision;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class PaymentInternalApiControllerTest {
    private static final UUID TX = UUID.fromString("10000000-0000-4000-8000-000000000001");
    private static final UUID INVOICE = UUID.fromString("20000000-0000-4000-8000-000000000002");
    private static final UUID TENANT = UUID.fromString("30000000-0000-4000-8000-000000000003");
    private static final UUID RESERVATION = UUID.fromString("40000000-0000-4000-8000-000000000004");
    private static final UUID EVENT = UUID.fromString("50000000-0000-4000-8000-000000000005");
    private InvoicePaymentReservationService reservations;
    private OnlineInvoicePaymentService online;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        reservations = org.mockito.Mockito.mock(InvoicePaymentReservationService.class);
        online = org.mockito.Mockito.mock(OnlineInvoicePaymentService.class);
        mvc = MockMvcBuilders.standaloneSetup(new PaymentReservationInternalController(reservations),
                        new OnlinePaymentApplicationInternalController(online))
                .setControllerAdvice(new BillingExceptionHandler()).build();
    }

    @Test
    void reserveUsesPathTransactionIdAndValidatesRequiredFields() throws Exception {
        when(reservations.reserve(any())).thenReturn(reservation(Status.RESERVED));
        mvc.perform(put("/internal/payment-reservations/{id}", TX).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"invoiceId":"%s","tenantUserId":"%s","amount":1000,"currency":"VND"}
                                """.formatted(INVOICE, TENANT)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.request.paymentTransactionId").value(TX.toString()));
        verify(reservations).reserve(new Request(INVOICE, TX, TENANT, 1000, "VND"));

        mvc.perform(put("/internal/payment-reservations/{id}", TX).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"invoiceId":"%s","tenantUserId":"%s","amount":0,"currency":"USD"}
                                """.formatted(INVOICE, TENANT)))
                .andExpect(status().isBadRequest());
        verify(reservations, org.mockito.Mockito.times(1)).reserve(any());
    }

    @Test
    void lookupPrepareAndReleaseMapToExistingReservationService() throws Exception {
        when(reservations.find(TX)).thenReturn(Optional.of(reservation(Status.RESERVED)));
        mvc.perform(get("/internal/payment-reservations/{id}", TX)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESERVED"));
        when(reservations.find(TX)).thenReturn(Optional.empty());
        mvc.perform(get("/internal/payment-reservations/{id}", TX)).andExpect(status().isNotFound());

        when(reservations.prepareCheckout(TX, RESERVATION)).thenReturn(reservation(Status.CHECKOUT_STARTED));
        mvc.perform(post("/internal/payment-reservations/{id}/prepare", TX).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reservationId":"%s"}
                                """.formatted(RESERVATION)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CHECKOUT_STARTED"));
        verify(reservations).prepareCheckout(TX, RESERVATION);

        when(reservations.releaseAfterVerifiedClosure(any(), any(), any())).thenReturn(reservation(Status.RELEASED));
        mvc.perform(post("/internal/payment-reservations/{id}/release", TX).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reservationId":"%s","paymentTransactionId":"%s","status":"CANCELLED",
                                 "amountReceived":0,"evidenceReference":"verified-inquiry:case-17"}
                                """.formatted(RESERVATION, TX)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RELEASED"));
        verify(reservations).releaseAfterVerifiedClosure(TX, RESERVATION,
                new VerifiedClosure(TX, TerminalStatus.CANCELLED, 0, "verified-inquiry:case-17"));
    }

    @Test
    void releaseRequiresZeroFundsEvidenceAndMapsServiceConflicts() throws Exception {
        mvc.perform(post("/internal/payment-reservations/{id}/release", TX).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reservationId":"%s","paymentTransactionId":"%s","status":"FAILED",
                                 "amountReceived":1,"evidenceReference":"attempt-timeout"}
                                """.formatted(RESERVATION, TX)))
                .andExpect(status().isBadRequest());
        verify(reservations, never()).releaseAfterVerifiedClosure(any(), any(), any());

        when(reservations.releaseAfterVerifiedClosure(any(), any(), any()))
                .thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                        "ZERO_FUNDS_EVIDENCE_REQUIRED"));
        mvc.perform(post("/internal/payment-reservations/{id}/release", TX).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reservationId":"%s","paymentTransactionId":"%s","status":"EXPIRED",
                                 "amountReceived":0,"evidenceReference":"provider-order-not-found"}
                                """.formatted(RESERVATION, TX)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("ZERO_FUNDS_EVIDENCE_REQUIRED"));
    }

    @Test
    void applyReturnsAckOnlyForAppliedDecisionAndAckLookupIsReadOnly() throws Exception {
        Ack ack = new Ack(EVENT, TX, UUID.randomUUID(), INVOICE, RESERVATION, 1000, "VND", LocalDateTime.now());
        var body = """
                {"eventId":"%s","eventType":"PaymentSucceeded","schemaVersion":1,
                 "paymentTransactionId":"%s","invoiceId":"%s","propertyId":"60000000-0000-4000-8000-000000000006",
                 "reservationId":"%s","amount":1000,"currency":"VND","provider":"PAYOS","orderCode":123,
                 "paymentLinkId":"0123456789abcdef0123456789abcdef","providerReference":"ref-123",
                 "verifiedAt":"2026-12-11T00:00:00Z"}
                """.formatted(EVENT, TX, INVOICE, RESERVATION);
        when(online.applyVerified(any())).thenReturn(new Decision(ack, null));
        mvc.perform(post("/internal/online-payment-applications").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.eventId").value(EVENT.toString()))
                .andExpect(jsonPath("$.appliedAmount").value(1000));
        when(online.findAck(EVENT)).thenReturn(Optional.of(ack));
        mvc.perform(get("/internal/online-payment-applications/{id}", EVENT)).andExpect(status().isOk())
                .andExpect(jsonPath("$.applicationId").value(ack.applicationId().toString()));
        verify(online).findAck(EVENT);
    }

    @Test
    void applyConflictNeverReturnsAckAndMissingAckIsNotFound() throws Exception {
        String body = """
                {"eventId":"%s","eventType":"PaymentSucceeded","schemaVersion":1,
                 "paymentTransactionId":"%s","invoiceId":"%s","propertyId":"60000000-0000-4000-8000-000000000006",
                 "reservationId":"%s","amount":1000,"currency":"VND","provider":"PAYOS","orderCode":123,
                 "paymentLinkId":"0123456789abcdef0123456789abcdef","providerReference":"ref-123",
                 "verifiedAt":"2026-12-11T00:00:00Z"}
                """.formatted(EVENT, TX, INVOICE, RESERVATION);
        when(online.applyVerified(any())).thenReturn(new Decision(null, "RESERVATION_NOT_READY"));
        mvc.perform(post("/internal/online-payment-applications").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("RESERVATION_NOT_READY"))
                .andExpect(jsonPath("$.eventId").doesNotExist());
        when(online.findAck(EVENT)).thenReturn(Optional.empty());
        mvc.perform(get("/internal/online-payment-applications/{id}", EVENT)).andExpect(status().isNotFound());
        verify(online).applyVerified(any());
    }

    private Reservation reservation(Status status) {
        return new Reservation(RESERVATION, new Request(INVOICE, TX, TENANT, 1000, "VND"), status,
                LocalDateTime.now(), null, null);
    }
}
