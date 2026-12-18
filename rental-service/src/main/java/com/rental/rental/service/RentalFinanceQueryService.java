package com.rental.rental.service;
import com.rental.rental.dto.CheckoutContextResponse;
import com.rental.rental.dto.FinanceOperationAckResponse;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.repository.CheckoutSettlementRepository;
import com.rental.rental.repository.RentalContractRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.UUID;
import static com.rental.rental.service.RentalFinanceOperationStore.bytes;
@Service
public class RentalFinanceQueryService {
    private final RentalContractRepository contracts;
    private final CheckoutSettlementRepository checkouts;
    private final JdbcTemplate jdbc;
    public RentalFinanceQueryService(
            RentalContractRepository contracts,
            CheckoutSettlementRepository checkouts,
            JdbcTemplate jdbc) {
        this.contracts = contracts;
        this.checkouts = checkouts;
        this.jdbc = jdbc;
    }
    @Transactional(
            readOnly = true,
            isolation = Isolation.REPEATABLE_READ)
    public CheckoutContextResponse checkoutContext(
            UUID contractId) {
        var contract = contracts.findById(contractId)
                .orElseThrow(() ->
                        new ResourceNotFoundException(
                                "Rental contract not found"));
        var checkout = checkouts.findByContract_Id(contractId)
                .orElseThrow(() ->
                        new ResourceNotFoundException(
                                "Checkout handover not found"));
        var occupancy = jdbc.query("""
                SELECT property_id, room_id, tenant_user_id
                FROM rental_property_activation_intents
                WHERE contract_id = ?
                  AND status = 'ACKNOWLEDGED'
                """,
                (rs, rowNum) -> new OccupancyContext(
                        uuid(rs.getBytes("property_id")),
                        uuid(rs.getBytes("room_id")),
                        uuid(rs.getBytes("tenant_user_id"))
                ),
                bytes(contractId)
        ).stream().findFirst().orElseThrow(() ->
                new ContractConflictException(
                        "Verified occupancy identity is missing"));
        UUID tenantUserId =
                contract.getTenantProfile().getUserId();
        if (tenantUserId == null
                || !tenantUserId.equals(
                        occupancy.tenantUserId())
                || !contract.getRoomId().equals(
                        occupancy.roomId())
                || checkout.getUsedRoomOnCheckoutDate() == null
                || checkout.getCreatedAt() == null) {
            throw new ContractConflictException(
                    "Checkout context is incomplete or inconsistent");
        }
        String status = contract.getStatus().name();
        if (!"ACTIVE".equals(status)
                && !"ENDED".equals(status)) {
            throw new ContractConflictException(
                    "Contract is not eligible for finance settlement");
        }
        return new CheckoutContextResponse(
                checkout.getId(),
                contractId,
                contract.getRoomId(),
                occupancy.propertyId(),
                tenantUserId,
                checkout.getCheckoutDate(),
                checkout.getUsedRoomOnCheckoutDate(),
                status,
                checkout.getCreatedAt()
        );
    }
    @Transactional(readOnly = true)
    public FinanceOperationAckResponse operation(
            UUID contractId,
            UUID operationId) {
        return jdbc.query("""
                SELECT ack_id, settlement_id,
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
                WHERE contract_id = ?
                  AND operation_id = ?
                """,
                (rs, rowNum) -> {
                    String amount =
                            rs.getString("ack_amount");
                    return new FinanceOperationAckResponse(
                            uuid(rs.getBytes("ack_id")),
                            operationId,
                            uuid(rs.getBytes("settlement_id")),
                            contractId,
                            rs.getString("ack_status"),
                            amount == null
                                    || "null".equals(amount)
                                    ? null
                                    : Long.valueOf(amount),
                            Instant.parse(
                                    rs.getString("ack_time"))
                    );
                },
                bytes(contractId),
                bytes(operationId)
        ).stream().findFirst().orElseThrow(() ->
                new ResourceNotFoundException(
                        "Finance operation not found"));
    }
    private static UUID uuid(byte[] data) {
        ByteBuffer buffer = ByteBuffer.wrap(data);
        return new UUID(
                buffer.getLong(),
                buffer.getLong()
        );
    }
    private record OccupancyContext(
            UUID propertyId,
            UUID roomId,
            UUID tenantUserId
    ) {}
}
