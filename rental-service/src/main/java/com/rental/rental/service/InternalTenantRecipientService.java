
package com.rental.rental.service;

import com.rental.rental.entity.ContractStatus;
import com.rental.rental.property.InternalPropertyRoomLookup;
import com.rental.rental.repository.RentalContractRepository;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

@Service
public class InternalTenantRecipientService {

    private final InternalPropertyRoomLookup propertyRooms;
    private final RentalContractRepository contracts;

    public InternalTenantRecipientService(
            InternalPropertyRoomLookup propertyRooms,
            RentalContractRepository contracts) {
        this.propertyRooms = propertyRooms;
        this.contracts = contracts;
    }

    @Transactional(readOnly = true)
    public List<UUID> findTenantUserIds(
            UUID propertyId,
            LocalDate asOf) {
        return findTenantUserIds(propertyId, asOf, false);
    }

    @Transactional(readOnly = true)
    public List<UUID> findTenantUserIds(UUID propertyId, LocalDate asOf, boolean eventTimeLookup) {

        if (propertyId == null || asOf == null) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "propertyId and asOf are required");
        }

        // Property must verify which rooms belong
        // to the requested property.
        List<UUID> roomIds =
                propertyRooms.getRoomIds(propertyId);

        if (roomIds == null ||
                roomIds.stream().anyMatch(id -> id == null)) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Invalid Property room lookup response");
        }

        // A valid property can have zero rooms.
        if (roomIds.isEmpty()) {
            return List.of();
        }

        return contracts.findDistinctTenantUserIds(
                        roomIds.stream().distinct().toList(),
                        EnumSet.of(ContractStatus.ACTIVE, ContractStatus.ENDED),
                        asOf, eventTimeLookup)
                .stream()
                .distinct()
                .sorted()
                .toList();
    }
}
