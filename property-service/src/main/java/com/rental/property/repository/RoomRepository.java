package com.rental.property.repository;

import com.rental.property.dto.response.PublicRoomPropertyOption;
import com.rental.property.dto.response.RoomSearchRow;
import com.rental.property.entity.Room;
import com.rental.property.entity.RoomStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RoomRepository extends JpaRepository<Room, UUID> {
    boolean existsByProperty_IdAndCode(UUID propertyId, String code);
    List<Room> findByProperty_IdOrderByCodeAsc(UUID propertyId);
    List<Room> findByPublishedTrueAndStatusOrderByCodeAsc(RoomStatus status);

    String PUBLIC = "r.published = true and r.status = com.rental.property.entity.RoomStatus.AVAILABLE";
    String SEARCH_FILTERS = PUBLIC + " and (:propertyId is null or p.id = :propertyId)"
            + " and (:maxRent is null or r.monthlyRent <= :maxRent)"
            + " and (:minArea is null or r.areaM2 >= :minArea)";
    String SEARCH_FIELDS = "select new com.rental.property.dto.response.RoomSearchRow"
            + "(r.id, r.code, r.title, r.description, p.name, p.address) from Room r join r.property p";

    @Query(SEARCH_FIELDS + " where " + SEARCH_FILTERS + " order by r.id")
    Slice<RoomSearchRow> scanSearchRooms(UUID propertyId, Long maxRent, BigDecimal minArea, Pageable pageable);

    @Query("select count(r) from Room r join r.property p where " + SEARCH_FILTERS)
    long countSearchRooms(UUID propertyId, Long maxRent, BigDecimal minArea);

    @Query("select r from Room r join fetch r.property p where " + SEARCH_FILTERS)
    List<Room> browseSearchRooms(UUID propertyId, Long maxRent, BigDecimal minArea, Pageable pageable);

    interface CurrentRoom {
        UUID getId();
        Long getMonthlyRent();
    }

    @Query("select r.id as id, r.monthlyRent as monthlyRent"
            + " from Room r join r.property p where " + SEARCH_FILTERS + " and r.id in :ids")
    List<CurrentRoom> validateSearchRooms(UUID propertyId, Long maxRent, BigDecimal minArea, Collection<UUID> ids);

    @Query("select r from Room r join fetch r.property p where " + SEARCH_FILTERS + " and r.id in :ids")
    List<Room> loadSearchCards(UUID propertyId, Long maxRent, BigDecimal minArea, Collection<UUID> ids);

    @Query("select distinct new com.rental.property.dto.response.PublicRoomPropertyOption(p.id, p.name)"
            + " from Room r join r.property p where " + PUBLIC + " order by p.name, p.id")
    List<PublicRoomPropertyOption> findPublicPropertyOptions();

    @Query("select r.id from Room r where r.property.id = :propertyId order by r.id")
    List<UUID> findIdsByPropertyId(@Param("propertyId") UUID propertyId);

    // Shared room mutex for ALL write operations: update, publication, viewing and hold.
    // Must be called inside an active @Transactional method. Read-only queries use findById.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Room r where r.id = :id")
    Optional<Room> findForUpdateById(@Param("id") UUID id);
}
