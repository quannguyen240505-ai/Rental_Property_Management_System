package com.rental.property.service;

import com.rental.property.entity.Property;
import com.rental.property.entity.Room;
import com.rental.property.entity.RoomStatus;
import com.rental.property.repository.PropertyRepository;
import com.rental.property.repository.RoomRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("mysql-it")
@Transactional
class PropertyRoomLookupMySqlIT {
    @Autowired PropertyRepository properties;
    @Autowired RoomRepository rooms;
    @Autowired PropertyRoomLookupService lookup;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach void verifyDatabase() {
        assertEquals("rental_property_test_db", jdbc.queryForObject("SELECT DATABASE()", String.class));
    }

    private Property property() {
        Property p = new Property();
        p.setName("Room lookup QA");
        p.setAddress("Integration test only");
        return properties.saveAndFlush(p);
    }

    private UUID room(Property p, String code, RoomStatus status, boolean published) {
        Room r = new Room();
        r.setProperty(p);
        r.setCode(code);
        r.setTitle(code);
        r.setMonthlyRent(1000000L);
        r.setStatus(status);
        r.setPublished(published);
        return rooms.saveAndFlush(r).getId();
    }

    @Test void returnsAllRoomStatesAndNeverRoomsFromAnotherProperty() {
        var p = property();
        var other = property();
        var expected = Set.of(
                room(p, "A", RoomStatus.AVAILABLE, true),
                room(p, "B", RoomStatus.RESERVED_PENDING, false),
                room(p, "C", RoomStatus.RESERVED, false),
                room(p, "D", RoomStatus.OCCUPIED, false));
        var unrelated = room(other, "A", RoomStatus.OCCUPIED, false);
        var result = lookup.findRoomIds(p.getId());
        assertEquals(expected.size(), result.size());
        assertEquals(expected, new HashSet<>(result));
        assertFalse(result.contains(unrelated));
    }

    @Test void existingPropertyWithoutRoomsReturnsEmptyArrayData() {
        var empty = property();
        var other = property();
        room(other, "A", RoomStatus.AVAILABLE, false);
        assertEquals(List.of(), lookup.findRoomIds(empty.getId()));
    }
}
