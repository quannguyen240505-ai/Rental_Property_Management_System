package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.dto.AppliedDepositsResponse.SourceType;
import com.rental.rental.security.AuthIntrospectionClient;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("integration")
@ContextConfiguration(initializers = RentalMySqlTestDataSource.class)
class AppliedContractDepositIT {
    @Autowired ApplyContractDepositService mutations;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @MockitoBean RentalContractAccessService access;
    @MockitoBean PaymentReceiptClient payment;
    @MockitoBean AuthIntrospectionClient auth;

    @ParameterizedTest
    @EnumSource(value = SourceType.class, names = {"HOLD", "TOPUP"})
    void concurrentApplicationsAndLostResponseRetryLeaveOneLedgerRow(SourceType type) throws Exception {
        UUID contract = UUID.randomUUID();
        UUID room = UUID.randomUUID();
        UUID profile = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        UUID hold = UUID.randomUUID();
        UUID receipt = UUID.randomUUID();
        var evidence = new PaymentReceiptClient.Receipt(receipt, hold, room, user,
                5000L, "OWNER_VERIFIED", true, true);
        var barrier = new CyclicBarrier(2);
        if (type == SourceType.HOLD) {
            doAnswer(call -> { barrier.await(10, TimeUnit.SECONDS); return evidence; }).when(payment).verify(receipt);
            when(payment.listHoldReceipts(hold)).thenReturn(List.of(
                    new PaymentReceiptClient.ReceiptMetadata(receipt, "PT-M302", null, hold, room, user)));
            when(payment.listTopupReceipts(contract)).thenReturn(List.of());
        } else {
            doAnswer(call -> { barrier.await(10, TimeUnit.SECONDS); return evidence; })
                    .when(payment).verifyTopup(contract, receipt);
            when(payment.listTopupReceipts(contract)).thenReturn(List.of(
                    new PaymentReceiptClient.ReceiptMetadata(receipt, null, contract, hold, room, user)));
            when(payment.listHoldReceipts(hold)).thenReturn(List.of());
        }
        when(auth.introspect("new-session")).thenReturn(new AuthIntrospectionClient.AuthUser(
                true, UUID.randomUUID().toString(), "fixture", "OWNER", null));
        try {
            jdbc.update("INSERT INTO tenant_profiles (id, user_id, full_name) VALUES (?, ?, 'fixture')",
                    bytes(profile), bytes(user));
            jdbc.update("""
                    INSERT INTO rental_contracts
                      (id, room_id, tenant_profile_id, hold_id, start_date, end_date, rent_amount, deposit_required)
                    VALUES (?, ?, ?, ?, '2026-01-01', '2026-02-01', 10000, 10000)
                    """, bytes(contract), bytes(room), bytes(profile), bytes(hold));
            try (var executor = Executors.newFixedThreadPool(2)) {
                var one = executor.submit(() -> apply(type, contract, receipt));
                var two = executor.submit(() -> apply(type, contract, receipt));
                assertEquals(5000L, one.get(20, TimeUnit.SECONDS));
                assertEquals(5000L, two.get(20, TimeUnit.SECONDS));
            }

            // A client may miss the committed response. A new session reads the persisted receipt.
            mvc.perform(get("/api/contracts/" + contract + "/deposits")
                            .header("Authorization", "Bearer new-session"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.summary.depositApplied").value(5000))
                    .andExpect(jsonPath("$.receipts.length()").value(1))
                    .andExpect(jsonPath("$.receipts[0].receiptId").value(receipt.toString()))
                    .andExpect(jsonPath("$.receipts[0].sourceType").value(type.name()))
                    .andExpect(jsonPath("$.receipts[0].receiptCode")
                            .value(type == SourceType.HOLD ? "PT-M302" : receipt.toString()))
                    .andExpect(jsonPath("$.receipts[0].status").value("APPLIED"));

            // Replaying the same verified evidence does not advance the balance version.
            if (type == SourceType.HOLD) {
                org.mockito.Mockito.doReturn(evidence).when(payment).verify(receipt);
            } else {
                org.mockito.Mockito.doReturn(evidence).when(payment).verifyTopup(contract, receipt);
            }
            assertEquals(5000L, apply(type, contract, receipt));
            assertEquals(1, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM contract_deposits WHERE contract_id = ?", Integer.class, bytes(contract)));
            assertEquals(1L, jdbc.queryForObject(
                    "SELECT balance_version FROM rental_deposit_balances WHERE contract_id = ?", Long.class, bytes(contract)));

            when(payment.listHoldReceipts(hold)).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE));
            when(payment.listTopupReceipts(contract)).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE));
            mvc.perform(get("/api/contracts/" + contract + "/deposits").header("Authorization", "Bearer new-session"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.receipts[0].receiptId").value(receipt.toString()))
                    .andExpect(jsonPath("$.receipts[0].sourceType").value("UNKNOWN"))
                    .andExpect(jsonPath("$.receipts[0].appliedAmount").value(5000));
        } finally {
            jdbc.update("DELETE FROM rental_deposit_balances WHERE contract_id = ?", bytes(contract));
            jdbc.update("DELETE FROM contract_deposits WHERE contract_id = ?", bytes(contract));
            jdbc.update("DELETE FROM rental_contracts WHERE id = ?", bytes(contract));
            jdbc.update("DELETE FROM room_activation_locks WHERE room_id = ?", bytes(room));
            jdbc.update("DELETE FROM tenant_profiles WHERE id = ?", bytes(profile));
        }
    }

    private long apply(SourceType type, UUID contract, UUID receipt) {
        return (type == SourceType.HOLD ? mutations.apply(contract, receipt) : mutations.applyTopup(contract, receipt))
                .depositApplied();
    }

    private byte[] bytes(UUID uuid) {
        return RentalFinanceOperationStore.bytes(uuid);
    }
}
