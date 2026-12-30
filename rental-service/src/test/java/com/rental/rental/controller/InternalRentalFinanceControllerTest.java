package com.rental.rental.controller;
import com.rental.rental.dto.*;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.exception.FinanceEvidenceUnavailableException;
import com.rental.rental.exception.GlobalExceptionHandler;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.service.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import tools.jackson.databind.json.JsonMapper;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
@ExtendWith(MockitoExtension.class)
class InternalRentalFinanceControllerTest {
    @Mock
    private RentalFinanceQueryService queries;
    @Mock
    private RentalDepositBalanceService balances;
    @Mock
    private RentalDepositHoldService holds;
    @Mock
    private RentalDepositSettlementService settlements;
    @Mock
    private RentalFinanceCompletionService completions;
    private MockMvc mvc;
    private final JsonMapper json =
            JsonMapper.builder().build();
    private final UUID contractId = UUID.randomUUID();
    private final UUID settlementId = UUID.randomUUID();
    private final UUID checkoutId = UUID.randomUUID();
    private final UUID operationId = UUID.randomUUID();
    private final UUID receiptId = UUID.randomUUID();
    private final UUID ackId = UUID.randomUUID();
    private final UUID propertyId = UUID.randomUUID();
    private final UUID roomId = UUID.randomUUID();
    private final UUID tenantUserId = UUID.randomUUID();
    private String base;
    private String holdPath;
    @BeforeEach
    void setup() {
        base = "/internal/contracts/" + contractId;
        holdPath = base + "/deposit-holds/" + settlementId;
        var controller = new InternalRentalFinanceController(
                queries,
                balances,
                holds,
                settlements,
                completions);
        var validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mvc = MockMvcBuilders
                .standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setValidator(validator)
                .build();
    }
    private FinanceOperationAckResponse ack(
            String status,
            Long amount) {
        return new FinanceOperationAckResponse(
                ackId,
                operationId,
                settlementId,
                contractId,
                status,
                amount,
                Instant.parse("2026-12-14T10:00:00Z"));
    }
    private DepositHoldRequest holdRequest() {
        return new DepositHoldRequest(
                operationId,
                checkoutId,
                0L,
                500000L,
                List.of(
                        new DepositHoldRequest.ReceiptAllocation(
                                receiptId,
                                500000L)));
    }
    private DepositApplyRequest applyRequest() {
        return new DepositApplyRequest(
                operationId,
                checkoutId,
                1L,
                200000L,
                100000L,
                200000L,
                List.of("ledger-1"),
                List.of("refund-1"));
    }
    @Test
    void checkoutContextReturnsCorrectJson() throws Exception {
        var response = new CheckoutContextResponse(
                checkoutId,
                contractId,
                roomId,
                propertyId,
                tenantUserId,
                LocalDate.of(2026, 12, 14),
                false,
                "ACTIVE",
                LocalDateTime.of(2026, 12, 14, 17, 0));
        when(queries.checkoutContext(contractId))
                .thenReturn(response);
        mvc.perform(get(base + "/checkout-context"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.checkoutId")
                        .value(checkoutId.toString()))
                .andExpect(jsonPath("$.contractId")
                        .value(contractId.toString()))
                .andExpect(jsonPath("$.roomId")
                        .value(roomId.toString()))
                .andExpect(jsonPath("$.propertyId")
                        .value(propertyId.toString()))
                .andExpect(jsonPath("$.tenantUserId")
                        .value(tenantUserId.toString()))
                .andExpect(jsonPath("$.contractStatus")
                        .value("ACTIVE"))
                .andExpect(jsonPath("$.usedRoomOnCheckoutDate")
                        .value(false));
        verify(queries).checkoutContext(contractId);
    }
    @Test
    void depositBalanceReturnsCorrectJson() throws Exception {
        var response = new DepositBalanceResponse(
                contractId,
                0L,
                "VND",
                1000000L,
                0L,
                0L,
                0L,
                1000000L,
                List.of(
                        new DepositBalanceResponse.ReceiptBalance(
                                receiptId,
                                1000000L,
                                1000000L)));
        when(balances.getBalance(contractId))
                .thenReturn(response);
        mvc.perform(get(base + "/deposit-balance"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currency").value("VND"))
                .andExpect(jsonPath("$.balanceVersion").value(0))
                .andExpect(jsonPath("$.availableAmount")
                        .value(1000000))
                .andExpect(jsonPath("$.receipts[0].sourceReceiptId")
                        .value(receiptId.toString()));
        verify(balances).getBalance(contractId);
    }
    @Test
    void holdBindsRequestAndReturnsDurableAck() throws Exception {
        var request = holdRequest();
        when(holds.hold(
                contractId,
                settlementId,
                request))
                .thenReturn(ack("HELD", 500000L));
        mvc.perform(
                put(holdPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ackId")
                        .value(ackId.toString()))
                .andExpect(jsonPath("$.operationId")
                        .value(operationId.toString()))
                .andExpect(jsonPath("$.status").value("HELD"))
                .andExpect(jsonPath("$.amount").value(500000));
        verify(holds).hold(
                contractId,
                settlementId,
                request);
    }
    @Test
    void applyBindsAllEightContractFields() throws Exception {
        var request = applyRequest();
        when(settlements.apply(
                contractId,
                settlementId,
                request))
                .thenReturn(ack("APPLIED", 500000L));
        mvc.perform(
                post(holdPath + "/apply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPLIED"))
                .andExpect(jsonPath("$.amount").value(500000));
        verify(settlements).apply(
                contractId,
                settlementId,
                request);
    }
    @Test
    void releaseBindsRequestAndReturnsAck() throws Exception {
        var request = new DepositReleaseRequest(
                operationId,
                checkoutId,
                1L);
        when(settlements.release(
                contractId,
                settlementId,
                request))
                .thenReturn(ack("RELEASED", 500000L));
        mvc.perform(
                post(holdPath + "/release")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RELEASED"));
        verify(settlements).release(
                contractId,
                settlementId,
                request);
    }
    @Test
    void financeCompletionBindsSettlementIdFromBody()
            throws Exception {
        var request = new InternalFinanceCompletionRequest(
                operationId,
                checkoutId,
                settlementId);
        var domainRequest = new FinanceCompletionRequest(
                operationId,
                checkoutId);
        when(completions.complete(
                contractId,
                settlementId,
                domainRequest))
                .thenReturn(ack("COMPLETED", null));
        mvc.perform(
                post(base + "/finance-completion")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.settlementId")
                        .value(settlementId.toString()))
                .andExpect(jsonPath("$.status")
                        .value("COMPLETED"));
        verify(completions).complete(
                contractId,
                settlementId,
                domainRequest);
    }
    @Test
    void operationQueryReturnsDurableAck() throws Exception {
        when(queries.operation(
                contractId,
                operationId))
                .thenReturn(ack("HELD", 500000L));
        mvc.perform(get(
                base + "/finance-operations/" + operationId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ackId")
                        .value(ackId.toString()))
                .andExpect(jsonPath("$.operationId")
                        .value(operationId.toString()));
        verify(queries).operation(
                contractId,
                operationId);
    }
    @Test
    void holdRejectsMissingBalanceVersion() throws Exception {
        var body = """
                {
                    "operationId": "%s",
                    "checkoutId": "%s",
                    "amount": 500000,
                    "receipts": [
                        {
                            "sourceReceiptId": "%s",
                            "amount": 500000
                        }
                    ]
                }
                """.formatted(
                        operationId,
                        checkoutId,
                        receiptId);
        mvc.perform(
                put(holdPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(holds);
    }
    @Test
    void holdRejectsInvalidNestedReceipt() throws Exception {
        var body = """
                {
                    "operationId": "%s",
                    "checkoutId": "%s",
                    "expectedBalanceVersion": 0,
                    "amount": 500000,
                    "receipts": [
                        {
                            "sourceReceiptId": "%s",
                            "amount": 0
                        }
                    ]
                }
                """.formatted(
                        operationId,
                        checkoutId,
                        receiptId);
        mvc.perform(
                put(holdPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(holds);
    }
    @Test
    void applyRejectsIncompleteFinancialPayload() throws Exception {
        var body = """
                {
                    "operationId": "%s",
                    "checkoutId": "%s",
                    "expectedBalanceVersion": 1
                }
                """.formatted(
                        operationId,
                        checkoutId);
        mvc.perform(
                post(holdPath + "/apply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(settlements);
    }
    @Test
    void releaseRejectsNegativeVersion() throws Exception {
        var request = new DepositReleaseRequest(
                operationId,
                checkoutId,
                -1L);
        mvc.perform(
                post(holdPath + "/release")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(request)))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(settlements);
    }
    @Test
    void completionRejectsMissingSettlementId() throws Exception {
        var body = """
                {
                    "operationId": "%s",
                    "checkoutId": "%s"
                }
                """.formatted(
                        operationId,
                        checkoutId);
        mvc.perform(
                post(base + "/finance-completion")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(completions);
    }
    @Test
    void invalidContractUuidReturnsBadRequest() throws Exception {
        mvc.perform(get(
                "/internal/contracts/not-a-uuid/deposit-balance"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(balances);
    }
    @Test
    void unknownFinanceOperationReturnsNotFound() throws Exception {
        when(queries.operation(
                contractId,
                operationId))
                .thenThrow(new ResourceNotFoundException(
                        "Finance operation not found"));
        mvc.perform(get(
                base + "/finance-operations/" + operationId))
                .andExpect(status().isNotFound());
        verify(queries).operation(
                contractId,
                operationId);
    }
    @Test
    void conflictingApplyReturns409() throws Exception {
        var request = applyRequest();
        when(settlements.apply(
                contractId,
                settlementId,
                request))
                .thenThrow(new ContractConflictException(
                        "Operation payload mismatch"));
        mvc.perform(
                post(holdPath + "/apply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(request)))
                .andExpect(status().isConflict());
    }
    @Test
    void unavailableFinanceEvidenceReturns503() throws Exception {
        var request = applyRequest();
        when(settlements.apply(
                contractId,
                settlementId,
                request))
                .thenThrow(new FinanceEvidenceUnavailableException(
                        "Finance evidence unavailable"));
        mvc.perform(
                post(holdPath + "/apply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(request)))
                .andExpect(status().isServiceUnavailable());
    }
}
