package com.rental.rental.service;
import com.rental.rental.dto.DepositBalanceResponse;
import com.rental.rental.entity.ContractDeposit;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.repository.ContractDepositRepository;
import com.rental.rental.repository.RentalContractRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
@Service
public class RentalDepositBalanceService {
    private final RentalContractRepository contracts;
    private final ContractDepositRepository deposits;
    private final JdbcTemplate jdbc;
    public RentalDepositBalanceService(
            RentalContractRepository contracts,
            ContractDepositRepository deposits,
            JdbcTemplate jdbc
    ) {
        this.contracts = contracts;
        this.deposits = deposits;
        this.jdbc = jdbc;
    }
    @Transactional(readOnly = true)
    public DepositBalanceResponse getBalance(UUID contractId) {
        if (contractId == null) {
            throw new IllegalArgumentException("Contract ID is required");
        }
        if (!contracts.existsById(contractId)) {
            throw new ResourceNotFoundException("Contract not found");
        }
        byte[] contractBytes = uuidBytes(contractId);
        List<long[]> balanceRows = jdbc.query(
                """
                SELECT balance_version, consumed_amount, refunded_amount
                FROM rental_deposit_balances
                WHERE contract_id = ?
                """,
                (rs, rowNum) -> new long[] {
                        rs.getLong("balance_version"),
                        rs.getLong("consumed_amount"),
                        rs.getLong("refunded_amount")
                },
                contractBytes
        );
        long version = 0L;
        long consumed = 0L;
        long refunded = 0L;
        if (!balanceRows.isEmpty()) {
            long[] row = balanceRows.get(0);
            version = row[0];
            consumed = row[1];
            refunded = row[2];
        }
        Long heldValue = jdbc.queryForObject(
                """
                SELECT COALESCE(SUM(amount), 0)
                FROM rental_deposit_holds
                WHERE contract_id = ?
                  AND status = 'HELD'
                """,
                Long.class,
                contractBytes
        );
        long held = heldValue == null ? 0L : heldValue;
        List<DepositBalanceResponse.ReceiptBalance> receipts =
                new ArrayList<>();
        long applied = 0L;
        for (ContractDeposit deposit :
                deposits.findByContract_IdOrderByCreatedAtAsc(contractId)) {
            long amount = deposit.getAppliedAmount();
            applied = Math.addExact(applied, amount);
            Long allocatedValue = jdbc.queryForObject(
                    """
                    SELECT COALESCE(SUM(hr.amount), 0)
                    FROM rental_deposit_hold_receipts hr
                    JOIN rental_deposit_holds h
                      ON h.id = hr.hold_id
                    WHERE hr.deposit_id = ?
                      AND h.status IN ('HELD', 'APPLIED')
                    """,
                    Long.class,
                    uuidBytes(deposit.getId())
            );
            long allocated = allocatedValue == null
                    ? 0L : allocatedValue;
            long remaining = Math.subtractExact(amount, allocated);
            if (remaining < 0) {
                throw new IllegalStateException(
                        "Receipt allocation exceeds applied amount"
                );
            }
            receipts.add(new DepositBalanceResponse.ReceiptBalance(
                    deposit.getSourceReceiptId(),
                    amount,
                    remaining
            ));
        }
        long available = Math.subtractExact(
                Math.subtractExact(
                        Math.subtractExact(applied, held),
                        consumed
                ),
                refunded
        );
        if (available < 0) {
            throw new IllegalStateException(
                    "Invalid negative deposit balance"
            );
        }
        return new DepositBalanceResponse(
                contractId,
                version,
                "VND",
                applied,
                held,
                consumed,
                refunded,
                available,
                List.copyOf(receipts)
        );
    }
    private static byte[] uuidBytes(UUID id) {
        return ByteBuffer.allocate(16)
                .putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits())
                .array();
    }
}