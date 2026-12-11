package com.rental.rental.service;

import com.rental.rental.dto.CheckoutRequest;
import com.rental.rental.entity.*;
import com.rental.rental.exception.*;
import com.rental.rental.repository.*;
import com.rental.rental.access.RentalContractAccessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CheckoutSettlementServiceTest {
    @Mock RentalContractRepository contracts;
    @Mock ContractDepositRepository deposits;
    @Mock CheckoutSettlementRepository settlements;
    @Mock RentalContractAccessService access;
    CheckoutSettlementService service;
    RentalContract contract;
    UUID id;

    @BeforeEach void setup() {
        service = new CheckoutSettlementService(contracts, deposits, settlements, access);
        id = UUID.randomUUID();
        contract = mock(RentalContract.class);
    }
    CheckoutRequest request(Boolean used) {
        return new CheckoutRequest(LocalDate.of(2027, 1, 20), "Handover completed", used);
    }
    void validContract() {
        when(contracts.findByIdForUpdate(id)).thenReturn(Optional.of(contract));
        when(contract.getStatus()).thenReturn(ContractStatus.ACTIVE);
        when(contract.getStartDate()).thenReturn(LocalDate.of(2027, 1, 1));
    }
    @Test void recordsHandoverWithoutEndingContractOrSettlingMoney() {
        validContract();
        when(settlements.findByContract_Id(id)).thenReturn(Optional.empty());
        when(settlements.saveAndFlush(any(CheckoutSettlement.class)))
                .thenAnswer(i -> i.getArgument(0));
        when(contract.getId()).thenReturn(id);
        var response = service.checkout(id, request(true));
        assertEquals("ACTIVE", response.contractStatus());
        assertEquals(Boolean.TRUE, response.usedRoomOnCheckoutDate());
        assertNull(response.appliedDeposit());
        assertNull(response.deductionAmount());
        assertNull(response.refundDue());
        verify(contract, never()).setStatus(any());
        verify(contracts, never()).save(any());
        verifyNoInteractions(deposits);
    }
    @Test void recordsCheckoutDayNotUsed() {
        validContract();
        when(settlements.findByContract_Id(id)).thenReturn(Optional.empty());
        when(settlements.saveAndFlush(any(CheckoutSettlement.class)))
                .thenAnswer(i -> i.getArgument(0));
        when(contract.getId()).thenReturn(id);
        assertEquals(Boolean.FALSE, service.checkout(id, request(false)).usedRoomOnCheckoutDate());
    }
    @Test void rejectsDuplicateHandoverWhileContractActive() {
        validContract();
        when(settlements.findByContract_Id(id)).thenReturn(Optional.of(new CheckoutSettlement()));
        assertThrows(ContractConflictException.class, () -> service.checkout(id, request(true)));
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
        when(contract.getStartDate()).thenReturn(LocalDate.of(2027, 2, 1));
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