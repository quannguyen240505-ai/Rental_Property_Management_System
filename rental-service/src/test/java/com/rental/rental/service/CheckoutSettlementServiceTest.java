package com.rental.rental.service;

import com.rental.rental.dto.CheckoutRequest;
import com.rental.rental.entity.*;
import com.rental.rental.exception.*;
import com.rental.rental.repository.*;
import com.rental.rental.access.RentalContractAccessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CheckoutSettlementServiceTest {
    private static final Instant VIETNAM_MIDNIGHT = Instant.parse("2026-12-24T17:00:00Z");

    @Mock RentalContractRepository contracts;
    @Mock ContractDepositRepository deposits;
    @Mock CheckoutSettlementRepository settlements;
    @Mock RentalContractAccessService access;
    CheckoutSettlementService service;
    RentalContract contract;
    UUID id;

    @BeforeEach void setup() {
        service = serviceAt(VIETNAM_MIDNIGHT);
        id = UUID.randomUUID();
        contract = mock(RentalContract.class);
    }
    private CheckoutSettlementService serviceAt(Instant instant) {
        return new CheckoutSettlementService(contracts, deposits, settlements, access,
                Clock.fixed(instant, ZoneOffset.UTC));
    }

    CheckoutRequest request(Boolean used) {
        return new CheckoutRequest(LocalDate.of(2026, 12, 25), "Handover completed", used);
    }
    void validContract() {
        when(contracts.findByIdForUpdate(id)).thenReturn(Optional.of(contract));
        when(contract.getStatus()).thenReturn(ContractStatus.ACTIVE);
        when(contract.getStartDate()).thenReturn(LocalDate.of(2026, 1, 1));
    }
    @Test void recordsHandoverWithoutEndingContractOrSettlingMoney() {
        validContract();
        when(settlements.findByContract_Id(id)).thenReturn(Optional.empty());
        when(settlements.saveAndFlush(any(CheckoutSettlement.class)))
                .thenAnswer(i -> i.getArgument(0));
        when(contract.getId()).thenReturn(id);
        LocalDate checkoutDate = request(true).checkoutDate().minusDays(1);
        var response = service.checkout(id, new CheckoutRequest(checkoutDate, null, true));
        assertEquals(checkoutDate, response.checkoutDate());
        assertEquals("ACTIVE", response.contractStatus());
        assertEquals(Boolean.TRUE, response.usedRoomOnCheckoutDate());
        assertNull(response.appliedDeposit());
        assertNull(response.deductionAmount());
        assertNull(response.refundDue());
        var settlement = ArgumentCaptor.forClass(CheckoutSettlement.class);
        verify(settlements).saveAndFlush(settlement.capture());
        assertEquals(VIETNAM_MIDNIGHT, settlement.getValue().getHandedOverAt());
        verify(contract, never()).setStatus(any());
        verify(contracts, never()).save(any());
        verifyNoInteractions(deposits);
    }
    @Test void rejectsFutureCheckoutBeforeCreatingAnySettlement() {
        validContract();
        var beforeMidnight = serviceAt(VIETNAM_MIDNIGHT.minusNanos(1_000));

        var error = assertThrows(IllegalArgumentException.class,
                () -> beforeMidnight.checkout(id, request(true)));
        assertEquals("Checkout date cannot be in the future", error.getMessage());
        verifyNoInteractions(settlements, deposits);
        verify(contract, never()).setStatus(any());
        verify(contracts, never()).save(any());
    }
    @Test void acceptsNewVietnamDateAtMidnightWhileItIsStillYesterdayInUtc() {
        validContract();
        when(settlements.saveAndFlush(any(CheckoutSettlement.class)))
                .thenAnswer(i -> i.getArgument(0));
        when(contract.getId()).thenReturn(id);

        assertEquals(request(true).checkoutDate(), service.checkout(id, request(true)).checkoutDate());
        var settlement = ArgumentCaptor.forClass(CheckoutSettlement.class);
        verify(settlements).saveAndFlush(settlement.capture());
        assertEquals(VIETNAM_MIDNIGHT, settlement.getValue().getHandedOverAt());
    }

    @Test void recordsCheckoutDayNotUsed() {
        validContract();
        when(settlements.findByContract_Id(id)).thenReturn(Optional.empty());
        when(settlements.saveAndFlush(any(CheckoutSettlement.class)))
                .thenAnswer(i -> i.getArgument(0));
        when(contract.getId()).thenReturn(id);
        assertEquals(Boolean.FALSE, service.checkout(id, request(false)).usedRoomOnCheckoutDate());
    }
    @Test void rejectsDuplicateHandoverWhilePreservingTheOriginalInstant() {
        validContract();
        var existing = new CheckoutSettlement();
        Instant original = VIETNAM_MIDNIGHT.minusSeconds(3600);
        existing.confirmHandover(original);
        when(settlements.findByContract_Id(id)).thenReturn(Optional.of(existing));

        assertThrows(ContractConflictException.class, () -> service.checkout(id, request(true)));
        assertEquals(original, existing.getHandedOverAt());
        verify(settlements, never()).saveAndFlush(any());
    }
    @Test void rejectsMissingContract() {
        when(contracts.findByIdForUpdate(id)).thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class, () -> service.checkout(id, request(true)));
    }
    @Test void rejectsDraftContract() {
        when(contracts.findByIdForUpdate(id)).thenReturn(Optional.of(contract));
        when(contract.getStatus()).thenReturn(ContractStatus.DRAFT);
        assertThrows(ContractConflictException.class, () -> service.checkout(id, request(true)));
    }
    @Test void rejectsCheckoutBeforeContractStart() {
        when(contracts.findByIdForUpdate(id)).thenReturn(Optional.of(contract));
        when(contract.getStatus()).thenReturn(ContractStatus.ACTIVE);
        when(contract.getStartDate()).thenReturn(LocalDate.of(2026, 12, 26));
        assertThrows(IllegalArgumentException.class, () -> service.checkout(id, request(true)));
    }
    @Test void rejectsMissingUsageConfirmation() {
        assertThrows(IllegalArgumentException.class, () -> service.checkout(id, request(null)));
        verifyNoInteractions(contracts);
    }
    @Test void rejectsMissingCheckoutDate() {
        assertThrows(IllegalArgumentException.class,
                () -> service.checkout(id, new CheckoutRequest(null, "x", true)));
    }
}