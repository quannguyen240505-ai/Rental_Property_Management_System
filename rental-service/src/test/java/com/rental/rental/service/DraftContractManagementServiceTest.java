package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.dto.CancelDraftContractRequest;
import com.rental.rental.dto.RentalContractResponse;
import com.rental.rental.dto.UpdateDraftContractRequest;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.entity.TenantProfile;
import com.rental.rental.repository.RentalContractRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DraftContractManagementServiceTest {

    private RentalContractRepository contractRepository;
    private RentalContractAccessService accessService;
    private RoomActivationLockManager roomLocks;
    private JdbcTemplate jdbc;
    private PaymentReceiptClient paymentReceipts;
    private DraftContractManagementService service;

    private UUID contractId;
    private UUID roomId;
    private UUID tenantId;
    private UUID creationRequestId;
    private RentalContract draft;

    @BeforeEach
    void setUp() {
        contractRepository = mock(RentalContractRepository.class);
        accessService = mock(RentalContractAccessService.class);
        roomLocks = mock(RoomActivationLockManager.class);
        jdbc = mock(JdbcTemplate.class);
        paymentReceipts = mock(PaymentReceiptClient.class);
        service = new DraftContractManagementService(
                contractRepository, accessService, roomLocks, jdbc, paymentReceipts, true);

        authenticateAs("ROLE_OWNER");

        contractId = UUID.randomUUID();
        roomId = UUID.randomUUID();
        tenantId = UUID.randomUUID();
        creationRequestId = UUID.randomUUID();

        TenantProfile tenant = new TenantProfile();
        ReflectionTestUtils.setField(tenant, "id", tenantId);

        draft = new RentalContract();
        ReflectionTestUtils.setField(draft, "id", contractId);
        ReflectionTestUtils.setField(draft, "version", 0L);
        draft.setRoomId(roomId);
        draft.setTenantProfile(tenant);
        draft.setStatus(ContractStatus.DRAFT);
        draft.setStartDate(LocalDate.of(2026, 11, 1));
        draft.setEndDate(LocalDate.of(2027, 5, 1));
        draft.setRentAmount(3_000_000L);
        draft.setDepositRequired(3_000_000L);
        draft.setCreationRequestId(creationRequestId);

        when(contractRepository.findByIdForUpdate(contractId)).thenReturn(Optional.of(draft));
        when(contractRepository.saveAndFlush(any(RentalContract.class))).thenAnswer(inv -> inv.getArgument(0));
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(byte[].class))).thenReturn(0L);
        when(paymentReceipts.listTopupReceipts(contractId)).thenReturn(List.of());
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private void authenticateAs(String role) {
        var auth = new UsernamePasswordAuthenticationToken(
                UUID.randomUUID().toString(), null, List.of(new SimpleGrantedAuthority(role)));
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    @Test
    void editDraft_updatesTermsAndPreservesCreationRequestId() {
        var req = new UpdateDraftContractRequest(
                0L, LocalDate.of(2026, 12, 1), LocalDate.of(2027, 6, 1), 3_500_000L, 4_000_000L);

        RentalContractResponse res = service.editDraft(contractId, req);

        assertEquals(ContractStatus.DRAFT.name(), res.status());
        assertEquals(LocalDate.of(2026, 12, 1), res.startDate());
        assertEquals(LocalDate.of(2027, 6, 1), res.endDate());
        assertEquals(3_500_000L, res.rentAmount());
        assertEquals(4_000_000L, res.depositRequired());
        assertEquals(creationRequestId, res.creationRequestId());
        var order = inOrder(contractRepository, accessService, roomLocks);
        order.verify(contractRepository).findByIdForUpdate(contractId);
        order.verify(accessService).requireContractAccess(draft);
        order.verify(roomLocks).lockRoom(roomId);
        verify(contractRepository).saveAndFlush(draft);
    }

    @Test
    void editDraft_noOpDoesNotSaveOrBump() {
        var req = new UpdateDraftContractRequest(
                0L, LocalDate.of(2026, 11, 1), LocalDate.of(2027, 5, 1), 3_000_000L, 3_000_000L);

        RentalContractResponse res = service.editDraft(contractId, req);

        assertEquals(3_000_000L, res.rentAmount());
        verify(contractRepository, never()).saveAndFlush(any());
    }

    @Test
    void editDraft_invalidDateRangeRejected() {
        var req = new UpdateDraftContractRequest(
                0L, LocalDate.of(2027, 5, 1), LocalDate.of(2026, 11, 1), 3_000_000L, 3_000_000L);

        assertThrows(IllegalArgumentException.class, () -> service.editDraft(contractId, req));
        verify(contractRepository, never()).saveAndFlush(any());
    }

    @Test
    void editDraft_staffRejectedWith403() {
        authenticateAs("ROLE_STAFF");
        var req = new UpdateDraftContractRequest(
                0L, LocalDate.of(2026, 12, 1), LocalDate.of(2027, 6, 1), 3_500_000L, 4_000_000L);

        var ex = assertThrows(ResponseStatusException.class, () -> service.editDraft(contractId, req));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        verifyNoInteractions(contractRepository);
    }

    @Test
    void editDraft_crossOwnerRejectedWith403() {
        doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "Access denied"))
                .when(accessService).requireContractAccess(draft);
        var req = new UpdateDraftContractRequest(
                0L, LocalDate.of(2026, 12, 1), LocalDate.of(2027, 6, 1), 3_500_000L, 4_000_000L);

        var ex = assertThrows(ResponseStatusException.class, () -> service.editDraft(contractId, req));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        verify(contractRepository, never()).saveAndFlush(any());
    }

    @Test
    void editDraft_rejectsVersionMismatch() {
        var req = new UpdateDraftContractRequest(
                2L, LocalDate.of(2026, 12, 1), LocalDate.of(2027, 6, 1), 3_500_000L, 4_000_000L);

        var ex = assertThrows(ResponseStatusException.class, () -> service.editDraft(contractId, req));
        assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
        assertEquals("CONTRACT_VERSION_CONFLICT", ex.getReason());
    }

    @Test
    void editAndCancel_rejectActiveAndEnded() {
        draft.setStatus(ContractStatus.ACTIVE);
        var editReq = new UpdateDraftContractRequest(
                0L, LocalDate.of(2026, 12, 1), LocalDate.of(2027, 6, 1), 3_500_000L, 4_000_000L);
        var cancelReq = new CancelDraftContractRequest(0L);

        assertEquals("DRAFT_ONLY_EDIT_ALLOWED",
                assertThrows(ResponseStatusException.class, () -> service.editDraft(contractId, editReq)).getReason());
        assertEquals("DRAFT_ONLY_CANCEL_ALLOWED",
                assertThrows(ResponseStatusException.class, () -> service.cancelDraft(contractId, cancelReq)).getReason());

        draft.setStatus(ContractStatus.ENDED);
        assertEquals("DRAFT_ONLY_EDIT_ALLOWED",
                assertThrows(ResponseStatusException.class, () -> service.editDraft(contractId, editReq)).getReason());
        assertEquals("DRAFT_ONLY_CANCEL_ALLOWED",
                assertThrows(ResponseStatusException.class, () -> service.cancelDraft(contractId, cancelReq)).getReason());
    }

    @Test
    void editAndCancel_rejectLinkedHold() {
        draft.setHoldId(UUID.randomUUID());
        var editReq = new UpdateDraftContractRequest(
                0L, LocalDate.of(2026, 12, 1), LocalDate.of(2027, 6, 1), 3_500_000L, 4_000_000L);
        var cancelReq = new CancelDraftContractRequest(0L);

        assertEquals("DRAFT_HAS_LINKED_HOLD",
                assertThrows(ResponseStatusException.class, () -> service.editDraft(contractId, editReq)).getReason());
        assertEquals("DRAFT_HAS_LINKED_HOLD",
                assertThrows(ResponseStatusException.class, () -> service.cancelDraft(contractId, cancelReq)).getReason());
    }

    @Test
    void editAndCancel_rejectAppliedDepositAndPendingActivation() {
        when(jdbc.queryForObject(contains("contract_deposits"), eq(Long.class), any(byte[].class))).thenReturn(1L);
        assertEquals("DRAFT_HAS_APPLIED_DEPOSIT",
                assertThrows(ResponseStatusException.class,
                        () -> service.cancelDraft(contractId, new CancelDraftContractRequest(0L))).getReason());

        when(jdbc.queryForObject(contains("contract_deposits"), eq(Long.class), any(byte[].class))).thenReturn(0L);
        when(jdbc.queryForObject(contains("rental_property_activation_intents"), eq(Long.class), any(byte[].class))).thenReturn(1L);
        assertEquals("DRAFT_HAS_PENDING_ACTIVATION",
                assertThrows(ResponseStatusException.class,
                        () -> service.editDraft(contractId, new UpdateDraftContractRequest(
                                0L, LocalDate.of(2026, 12, 1), LocalDate.of(2027, 6, 1), 3_500_000L, 4_000_000L))).getReason());
    }

    @Test
    void editDraft_rejectsConfirmedApplicableFees_whileCancelAllowed() {
        draft.confirmApplicableFees(List.of("ELECTRICITY"), UUID.randomUUID(), LocalDateTime.now());
        var editReq = new UpdateDraftContractRequest(
                0L, LocalDate.of(2026, 12, 1), LocalDate.of(2027, 6, 1), 3_500_000L, 4_000_000L);

        assertEquals("DRAFT_HAS_CONFIRMED_APPLICABLE_FEES",
                assertThrows(ResponseStatusException.class, () -> service.editDraft(contractId, editReq)).getReason());

        RentalContractResponse cancelled = service.cancelDraft(contractId, new CancelDraftContractRequest(0L));
        assertEquals("CANCELLED", cancelled.status());
        assertEquals(creationRequestId, cancelled.creationRequestId());
    }

    @Test
    void cancelDraft_secondAttemptReturnsAlreadyCancelled() {
        RentalContractResponse first = service.cancelDraft(contractId, new CancelDraftContractRequest(0L));
        assertEquals("CANCELLED", first.status());

        var ex = assertThrows(ResponseStatusException.class,
                () -> service.cancelDraft(contractId, new CancelDraftContractRequest(0L)));
        assertEquals("CONTRACT_ALREADY_CANCELLED", ex.getReason());
    }

    @Test
    void editAndCancel_failClosedWhenUnappliedPaymentTopupExistsOrPaymentUnavailable() {
        var unappliedTopup = new PaymentReceiptClient.ReceiptMetadata(
                UUID.randomUUID(), "TOPUP-001", contractId, null, roomId, UUID.randomUUID());
        when(paymentReceipts.listTopupReceipts(contractId)).thenReturn(List.of(unappliedTopup));

        assertEquals("DRAFT_HAS_PAYMENT_TOPUP_RECEIPT",
                assertThrows(ResponseStatusException.class,
                        () -> service.cancelDraft(contractId, new CancelDraftContractRequest(0L))).getReason());
        assertEquals("DRAFT_HAS_PAYMENT_TOPUP_RECEIPT",
                assertThrows(ResponseStatusException.class,
                        () -> service.editDraft(contractId, new UpdateDraftContractRequest(
                                0L, LocalDate.of(2026, 12, 1), LocalDate.of(2027, 6, 1), 3_500_000L, 4_000_000L))).getReason());

        when(paymentReceipts.listTopupReceipts(contractId))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Payment unavailable"));
        var unavailable = assertThrows(ResponseStatusException.class,
                () -> service.cancelDraft(contractId, new CancelDraftContractRequest(0L)));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, unavailable.getStatusCode());
        verify(contractRepository, never()).saveAndFlush(any());
    }

    @Test
    void editAndCancel_blockedWith503WhenFeatureFlagDisabled() {
        var disabledService = new DraftContractManagementService(
                contractRepository, accessService, roomLocks, jdbc, paymentReceipts, false);

        var editEx = assertThrows(ResponseStatusException.class,
                () -> disabledService.editDraft(contractId, new UpdateDraftContractRequest(
                        0L, LocalDate.of(2026, 12, 1), LocalDate.of(2027, 6, 1), 3_500_000L, 4_000_000L)));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, editEx.getStatusCode());
        assertEquals("DRAFT_MANAGEMENT_DISABLED", editEx.getReason());

        var cancelEx = assertThrows(ResponseStatusException.class,
                () -> disabledService.cancelDraft(contractId, new CancelDraftContractRequest(0L)));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, cancelEx.getStatusCode());
        assertEquals("DRAFT_MANAGEMENT_DISABLED", cancelEx.getReason());

        verifyNoInteractions(contractRepository, accessService, roomLocks, jdbc, paymentReceipts);
    }
}
