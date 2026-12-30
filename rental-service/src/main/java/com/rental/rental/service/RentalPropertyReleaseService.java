package com.rental.rental.service;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.property.PropertyLifecycleAck;
import com.rental.rental.property.PropertyReleaseRequest;
import com.rental.rental.repository.RentalContractRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.nio.ByteBuffer;
import java.sql.Timestamp;
import java.util.UUID;
import static com.rental.rental.service.RentalFinanceOperationStore.bytes;
@Service
public class RentalPropertyReleaseService {
    private final RentalContractRepository contracts;
    private final RoomActivationLockManager roomLocks;
    private final JdbcTemplate jdbc;
    public RentalPropertyReleaseService(
            RentalContractRepository contracts,
            RoomActivationLockManager roomLocks,
            JdbcTemplate jdbc) {
        this.contracts = contracts;
        this.roomLocks = roomLocks;
        this.jdbc = jdbc;
    }
    public record ReleaseIntent(
            UUID roomId,
            PropertyReleaseRequest request,
            String status
    ) {}
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ReleaseIntent prepare(UUID contractId) {
        var contract = contracts.findByIdForUpdate(contractId)
                .orElseThrow(() ->
                        new ResourceNotFoundException(
                                "Rental contract not found"));
        require(
                contract.getStatus() == ContractStatus.ENDED,
                "Contract finance is not completed"
        );
        roomLocks.lockRoom(contract.getRoomId());
        var release = findRelease(contractId);
        require(
                contract.getRoomId().equals(release.roomId()),
                "Release room identity mismatch"
        );
        Long completion = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM rental_finance_completions c
                JOIN rental_property_release_intents r
                  ON r.finance_operation_id = c.operation_id
                 AND r.contract_id = c.contract_id
                JOIN rental_finance_operations o
                  ON o.operation_id = c.operation_id
                 AND o.contract_id = c.contract_id
                WHERE c.contract_id = ?
                  AND o.operation_type = 'FINANCE_COMPLETION'
                  AND JSON_UNQUOTE(
                        JSON_EXTRACT(o.ack_payload, '$.status')
                      ) = 'COMPLETED'
                """,
                Long.class,
                bytes(contractId)
        );
        require(
                completion != null && completion == 1L,
                "Committed finance completion is missing"
        );
        if ("ACKNOWLEDGED".equals(release.status())) {
            require(
                    release.request().propertyId() != null
                            && release.request().occupancyId() != null,
                    "Acknowledged release identity is incomplete"
            );
            return release;
        }
        var activation = jdbc.query("""
                SELECT property_id, room_id, occupancy_id
                FROM rental_property_activation_intents
                WHERE contract_id = ?
                  AND status = 'ACKNOWLEDGED'
                """,
                (rs, rowNum) -> new OccupancyIdentity(
                        uuid(rs.getBytes("property_id")),
                        uuid(rs.getBytes("room_id")),
                        uuid(rs.getBytes("occupancy_id"))
                ),
                bytes(contractId)
        ).stream().findFirst().orElseThrow(() ->
                new ContractConflictException(
                        "Verified occupancy identity is missing"));
        require(
                activation.roomId().equals(release.roomId()),
                "Activation and release room mismatch"
        );
        if ("PENDING".equals(release.status())) {
            require(
                    activation.propertyId().equals(
                            release.request().propertyId())
                            && activation.occupancyId().equals(
                                    release.request().occupancyId()),
                    "Stored release identity mismatch"
            );
            return release;
        }
        require(
                "AWAITING_OCCUPANCY_IDENTITY".equals(
                        release.status()),
                "Release intent status is invalid"
        );
        int changed = jdbc.update("""
                UPDATE rental_property_release_intents
                SET property_id = ?,
                    occupancy_id = ?,
                    status = 'PENDING'
                WHERE contract_id = ?
                  AND status = 'AWAITING_OCCUPANCY_IDENTITY'
                  AND property_id IS NULL
                  AND occupancy_id IS NULL
                """,
                bytes(activation.propertyId()),
                bytes(activation.occupancyId()),
                bytes(contractId)
        );
        require(
                changed == 1,
                "Release intent changed concurrently"
        );
        return findRelease(contractId);
    }
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void acknowledge(
            UUID contractId,
            PropertyLifecycleAck ack) {
        var contract = contracts.findByIdForUpdate(contractId)
                .orElseThrow(() ->
                        new ResourceNotFoundException(
                                "Rental contract not found"));
        require(
                contract.getStatus() == ContractStatus.ENDED,
                "Contract is not ENDED"
        );
        roomLocks.lockRoom(contract.getRoomId());
        var intent = findRelease(contractId);
        var request = intent.request();
        require(
                ack != null
                        && request.propertyId() != null
                        && request.occupancyId() != null
                        && request.operationId().equals(
                                ack.operationId())
                        && contractId.equals(ack.contractId())
                        && request.propertyId().equals(
                                ack.propertyId())
                        && request.occupancyId().equals(
                                ack.occupancyId())
                        && intent.roomId().equals(
                                ack.roomId())
                        && contract.getRoomId().equals(
                                ack.roomId())
                        && "AVAILABLE".equals(
                                ack.roomStatus())
                        && ack.appliedAt() != null,
                "Invalid Property AVAILABLE ACK"
        );
        if ("ACKNOWLEDGED".equals(intent.status())) {
            return;
        }
        require(
                "PENDING".equals(intent.status()),
                "Release intent is not PENDING"
        );
        int changed = jdbc.update("""
                UPDATE rental_property_release_intents
                SET status = 'ACKNOWLEDGED',
                    acknowledged_at = ?
                WHERE operation_id = ?
                  AND status = 'PENDING'
                """,
                Timestamp.from(ack.appliedAt()),
                bytes(request.operationId())
        );
        require(
                changed == 1,
                "Release acknowledgement changed concurrently"
        );
    }
    private ReleaseIntent findRelease(UUID contractId) {
        return jdbc.query("""
                SELECT operation_id, contract_id, property_id,
                       room_id, occupancy_id, status
                FROM rental_property_release_intents
                WHERE contract_id = ?
                """,
                (rs, rowNum) -> new ReleaseIntent(
                        uuid(rs.getBytes("room_id")),
                        new PropertyReleaseRequest(
                                uuid(rs.getBytes("operation_id")),
                                uuid(rs.getBytes("contract_id")),
                                uuid(rs.getBytes("property_id")),
                                uuid(rs.getBytes("occupancy_id"))
                        ),
                        rs.getString("status")
                ),
                bytes(contractId)
        ).stream().findFirst().orElseThrow(() ->
                new ContractConflictException(
                        "Property release intent not found"));
    }
    private static UUID uuid(byte[] data) {
        if (data == null) {
            return null;
        }
        ByteBuffer buffer = ByteBuffer.wrap(data);
        return new UUID(
                buffer.getLong(),
                buffer.getLong()
        );
    }
    private static void require(
            boolean condition,
            String message) {
        if (!condition) {
            throw new ContractConflictException(message);
        }
    }
    private record OccupancyIdentity(
            UUID propertyId,
            UUID roomId,
            UUID occupancyId
    ) {}
}
