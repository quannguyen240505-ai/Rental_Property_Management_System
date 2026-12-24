package com.rental.rental.service;
import com.rental.rental.dto.FinanceOperationAckResponse;
import com.rental.rental.exception.ContractConflictException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class RentalFinanceOperationStore {
    private final JdbcTemplate jdbc;
    public RentalFinanceOperationStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
    public Optional<FinanceOperationAckResponse> replay(
            UUID operationId,
            UUID contractId,
            UUID settlementId,
            String operationType,
            String requestHash) {
        return jdbc.query("""
                SELECT contract_id, settlement_id,
                       operation_type, request_hash, ack_id,
                       JSON_UNQUOTE(
                           JSON_EXTRACT(ack_payload, '$.status')
                       ) AS ack_status,
                       JSON_UNQUOTE(
                           JSON_EXTRACT(ack_payload, '$.amount')
                       ) AS ack_amount,
                       JSON_UNQUOTE(
                           JSON_EXTRACT(ack_payload, '$.committedAt')
                       ) AS ack_time
                FROM rental_finance_operations
                WHERE operation_id = ?
                """,
                (rs, rowNum) -> {
                    if (!contractId.equals(uuid(rs.getBytes("contract_id")))
                            || !settlementId.equals(uuid(rs.getBytes("settlement_id")))
                            || !operationType.equals(rs.getString("operation_type"))
                            || !requestHash.equals(rs.getString("request_hash"))) {
                        throw new ContractConflictException(
                                "Operation ID already used with different request"
                        );
                    }
                    String amount = rs.getString("ack_amount");
                    return new FinanceOperationAckResponse(
                            uuid(rs.getBytes("ack_id")),
                            operationId,
                            settlementId,
                            contractId,
                            rs.getString("ack_status"),
                            amount == null || "null".equals(amount)
                                    ? null : Long.valueOf(amount),
                            Instant.parse(rs.getString("ack_time"))
                    );
                },
                bytes(operationId)
        ).stream().findFirst();
    }
    public FinanceOperationAckResponse save(
            UUID operationId,
            UUID contractId,
            UUID settlementId,
            String operationType,
            String requestHash,
            String status,
            Long amount) {
        UUID ackId = UUID.randomUUID();
        Instant committedAt = Instant.now()
                .truncatedTo(ChronoUnit.MICROS);
        try {
            jdbc.update("""
                    INSERT INTO rental_finance_operations
                    (operation_id, contract_id, settlement_id,
                     ack_id, operation_type, request_hash,
                     ack_payload, committed_at)
                    VALUES (?, ?, ?, ?, ?, ?,
                        JSON_OBJECT(
                            'ackId', ?,
                            'operationId', ?,
                            'settlementId', ?,
                            'contractId', ?,
                            'status', ?,
                            'amount', ?,
                            'committedAt', ?
                        ),
                        UTC_TIMESTAMP(6)
                    )
                    """,
                    bytes(operationId),
                    bytes(contractId),
                    bytes(settlementId),
                    bytes(ackId),
                    operationType,
                    requestHash,
                    ackId.toString(),
                    operationId.toString(),
                    settlementId.toString(),
                    contractId.toString(),
                    status,
                    amount,
                    committedAt.toString()
            );
        } catch (DuplicateKeyException ex) {
            throw new ContractConflictException(
                    "Finance operation already exists; retry the original request"
            );
        }
        return new FinanceOperationAckResponse(
                ackId, operationId, settlementId,
                contractId, status, amount, committedAt
        );
    }
    public static byte[] bytes(UUID id) {
        return ByteBuffer.allocate(16)
                .putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits())
                .array();
    }
    private static UUID uuid(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        return new UUID(buffer.getLong(), buffer.getLong());
    }
    public static String hash(String canonicalPayload) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(canonicalPayload.getBytes(
                                    StandardCharsets.UTF_8))
            );
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
