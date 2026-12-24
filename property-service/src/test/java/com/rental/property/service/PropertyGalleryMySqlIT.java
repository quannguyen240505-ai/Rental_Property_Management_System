package com.rental.property.service;

import com.rental.property.dto.GalleryPhoto;
import com.rental.property.dto.request.*;
import com.rental.property.entity.RoomStatus;
import java.util.List;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("mysql-it")
class PropertyGalleryMySqlIT {
    @Autowired JdbcTemplate jdbc;
    @Autowired PropertyService properties;
    @Autowired RoomService rooms;
    @Autowired com.rental.property.repository.RoomRepository roomRepo;
    @BeforeEach void guard() {
        String expected;
        if ("true".equals(System.getenv("GITHUB_ACTIONS"))) {
            expected = "rental_property_test_db";
        } else {
            expected = System.getenv("GALLERY_TEST_DB");
            assertNotNull(expected);
            assertTrue(expected.matches("rental_property_gallery_it_[0-9]{14}"));
        }
        assertEquals(expected,jdbc.queryForObject("SELECT DATABASE()",String.class));
    }
    private CreatePropertyRequest propertyRequest(String name,List<GalleryPhoto> photos){return new CreatePropertyRequest(name,"Integration test only",null,null,photos);}
    private CreateRoomRequest roomRequest(java.util.UUID property,List<GalleryPhoto> photos){return new CreateRoomRequest(property,"A101","Room",null,1,java.math.BigDecimal.valueOf(22),1000000L,photos);}
    private UpdateRoomRequest update(String title,List<GalleryPhoto> photos){return new UpdateRoomRequest("A101",title,null,1,java.math.BigDecimal.valueOf(22),1000000L,photos);}
    @Test void propertyCoverStoredAndPreservedOnEdit() throws Exception {
        var p=properties.createProperty(propertyRequest("Gallery cover",List.of(GalleryImageCodecTest.jpeg("OVERVIEW",500,350))));
        assertNotNull(p.coverPhoto());assertEquals("OVERVIEW",p.coverPhoto().kind());
        assertNotNull(properties.getPropertyById(p.id()).coverPhoto());
        var u=properties.updateProperty(p.id(),propertyRequest("Renamed",null));
        assertEquals("Renamed",u.name());assertEquals(p.coverPhoto(),u.coverPhoto());
        assertEquals(0L,u.roomCount().longValue());
        assertNull(properties.updateProperty(p.id(),propertyRequest("Renamed",List.of())).coverPhoto());
    }
    @Test void invalidPhotoRollsBackCreationAndExistingUpdate() throws Exception {
        long count=jdbc.queryForObject("SELECT COUNT(*) FROM properties",Long.class);
        assertThrows(ResponseStatusException.class,()->properties.createProperty(propertyRequest("Must roll back",List.of(new GalleryPhoto("OVERVIEW","bad")))));
        assertEquals(count,jdbc.queryForObject("SELECT COUNT(*) FROM properties",Long.class).longValue());
        var p=properties.createProperty(propertyRequest("Original",List.of(GalleryImageCodecTest.jpeg("OVERVIEW",500,350))));
        assertThrows(ResponseStatusException.class,()->properties.updateProperty(p.id(),propertyRequest("Bad update",List.of(new GalleryPhoto("OVERVIEW","bad")))));
        var current=properties.getPropertyById(p.id());assertEquals("Original",current.name());assertEquals(p.coverPhoto(),current.coverPhoto());
    }
    @Test void roomPhotosPersistentOrderedAndNotExposedUntilPublished() throws Exception {
        var p=properties.createProperty(propertyRequest("Room gallery",null));
        var r=rooms.createRoom(roomRequest(p.id(),List.of(GalleryImageCodecTest.jpeg("ROOM",900,600),GalleryImageCodecTest.jpeg("BATHROOM",700,900))));
        assertFalse(r.published());assertEquals(RoomStatus.AVAILABLE,r.status());
        assertEquals(List.of("ROOM","BATHROOM"),rooms.getRoomById(r.id()).photos().stream().map(GalleryPhoto::kind).toList());
        assertNull(rooms.getRoomsByPropertyId(p.id()).getFirst().photos());
        assertThrows(ResponseStatusException.class,()->rooms.getPublicRoomById(r.id()));
        rooms.setRoomPublished(r.id(),true);
        var pub=rooms.getPublicRoomById(r.id());assertNotNull(pub.coverPhoto());assertEquals(2,pub.photos().size());
        var publicRow=rooms.getPublicRooms().stream().filter(x->x.id().equals(r.id())).findFirst().orElseThrow();
        assertNotNull(publicRow.coverPhoto());assertNull(publicRow.photos());
        var current=properties.getPropertyById(p.id());assertEquals(1L,current.roomCount().longValue());assertEquals(1L,current.availableCount().longValue());assertEquals(1L,current.publicCount().longValue());
        rooms.setRoomPublished(r.id(),false);assertThrows(ResponseStatusException.class,()->rooms.getPublicRoomById(r.id()));
        rooms.setRoomPublished(r.id(),true);var entity=roomRepo.findById(r.id()).orElseThrow();entity.setStatus(RoomStatus.OCCUPIED);roomRepo.saveAndFlush(entity);
        assertThrows(ResponseStatusException.class,()->rooms.getPublicRoomById(r.id()));
    }
    @Test void roomEditPreservesStatusAndGalleryUnlessExplicitReplacement() throws Exception {
        var p=properties.createProperty(propertyRequest("Room edit",null));
        var r=rooms.createRoom(roomRequest(p.id(),List.of(GalleryImageCodecTest.jpeg("ROOM",900,600))));
        rooms.setRoomPublished(r.id(),true);
        var changed=rooms.updateRoom(r.id(),update("Renamed",null));assertEquals(r.photos(),changed.photos());assertTrue(changed.published());assertEquals(RoomStatus.AVAILABLE,changed.status());
        assertThrows(ResponseStatusException.class,()->rooms.updateRoom(r.id(),update("Invalid",List.of(new GalleryPhoto("ROOM","bad")))));
        var preserved=rooms.getRoomById(r.id());assertEquals("Renamed",preserved.title());assertEquals(r.photos(),preserved.photos());
        assertTrue(rooms.updateRoom(r.id(),update("Renamed",List.of())).photos().isEmpty());
    }
    @Test void ownerSummaryUsesActualAssignmentRows() {
        var p=properties.createProperty(propertyRequest("Staff scope",null));
        var staff=java.util.UUID.randomUUID();var assignment=java.util.UUID.randomUUID();
        jdbc.update("INSERT INTO staff_property_assignments(id,staff_id,property_id) VALUES(UUID_TO_BIN(?),UUID_TO_BIN(?),UUID_TO_BIN(?))",assignment.toString(),staff.toString(),p.id().toString());
        assertEquals(List.of(staff),properties.getPropertyById(p.id()).assignedStaffIds());
        jdbc.update("DELETE FROM staff_property_assignments WHERE id=UUID_TO_BIN(?)",assignment.toString());
        assertTrue(properties.getPropertyById(p.id()).assignedStaffIds().isEmpty());
    }
}
