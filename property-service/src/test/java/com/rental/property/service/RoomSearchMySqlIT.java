package com.rental.property.service;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Optional;

import com.rental.property.entity.Property;
import com.rental.property.entity.Room;
import com.rental.property.entity.RoomStatus;
import com.rental.property.integration.RoomSemanticClient;
import com.rental.property.repository.PropertyRepository;
import com.rental.property.repository.RoomRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "ROOM_SEARCH_TEST_ISOLATED_MYSQL", matches = "1")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "eureka.client.enabled=false",
        "spring.datasource.username=root", "spring.datasource.password=",
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=none"
})
class RoomSearchMySqlIT {
    @LocalServerPort int port;
    @Autowired PropertyRepository properties;
    @Autowired RoomRepository rooms;
    @Autowired RoomSearchSnapshotService snapshot;
    @Autowired jakarta.persistence.EntityManagerFactory emf;
    @Autowired javax.sql.DataSource dataSource;

    @DynamicPropertySource
    static void testDatabase(DynamicPropertyRegistry properties) {
        String schema = System.getenv().getOrDefault("ROOM_SEARCH_QA_MYSQL_SCHEMA", "semanticroomqa");
        if (!schema.matches("semanticroomqa(?:_[a-z0-9]{1,30})?")) throw new IllegalArgumentException("Invalid QA schema");
        properties.add("spring.datasource.url", () -> "jdbc:mysql://127.0.0.1:13316/" + schema);
    }
    @MockitoBean RoomSemanticClient semantic;
    private final JsonMapper json = JsonMapper.builder().build();

    @Test void filtersPaginatesAndRevalidatesAfterAnAuthoritativeChange() throws Exception {
        // Refuse any nonempty schema before creating fixture tables. The URL is bound to isolated QA.
        try (var entityManager = emf.createEntityManager()) {
            assertThat(((Number) entityManager.createNativeQuery("""
                    select count(*) from information_schema.tables where table_schema = database()
                    """).getSingleResult()).longValue()).as("Dedicated QA schema must start empty").isZero();
        }
        emf.getSchemaManager().create(true);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V11_1__property_room_gallery.sql")).execute(dataSource);
        var property = property("Minh An QA");
        var other = property("Khu khác QA");
        var a = room(property, "A101", RoomStatus.AVAILABLE, true, 1_500_000L, BigDecimal.valueOf(23));
        var b = room(property, "A102", RoomStatus.AVAILABLE, true, 1_000_000L, BigDecimal.valueOf(21));
        var missingArea = room(property, "A103", RoomStatus.AVAILABLE, true, 750_000L, null);
        var highRent = room(property, "A104", RoomStatus.AVAILABLE, true, 2_500_000L, BigDecimal.valueOf(25));
        var elsewhere = room(other, "B101", RoomStatus.AVAILABLE, true, 1_000_000L, BigDecimal.valueOf(30));
        room(property, "A201", RoomStatus.AVAILABLE, false, 800_000L, BigDecimal.valueOf(32));
        var occupied = room(property, "A301", RoomStatus.OCCUPIED, true, 500_000L, BigDecimal.valueOf(32));
        room(property, "A401", RoomStatus.RESERVED, true, 500_000L, BigDecimal.valueOf(32));

        var all = json.readTree(snapshot.snapshot()).path("rooms");
        assertThat(all).hasSize(5);
        assertThat(all.toString()).contains(a.getId().toString(), missingArea.getId().toString(),
                        highRent.getId().toString(), elsewhere.getId().toString())
                .doesNotContain(occupied.getId().toString(), "private@", "0901234567");

        String catalog = "/api/public/rooms";
        String filters = "propertyId=" + property.getId() + "&maxRent=2000000&minArea=20";
        try (var http = HttpClient.newHttpClient()) {
            var browse = get(http, catalog + "/search?" + filters + "&sort=PRICE_ASC&size=1&page=1");
            assertThat(browse.path("searchMode").asString()).isEqualTo("BROWSE");
            assertThat(browse.path("totalElements").longValue()).isEqualTo(2);
            assertThat(browse.path("totalPages").intValue()).isEqualTo(2);
            assertThat(browse.path("items").get(0).path("id").asString()).isEqualTo(a.getId().toString());
            assertThat(get(http, catalog + "/properties")).hasSize(2);
            assertThat(get(http, catalog + "/" + a.getId()).path("code").asString()).isEqualTo("A101");
            verifyNoInteractions(semantic);

            when(semantic.search(eq("A101"), anyList())).thenAnswer(call -> {
                List<java.util.UUID> ids = call.getArgument(1);
                assertThat(ids).containsExactlyInAnyOrder(a.getId(), b.getId());
                a.setStatus(RoomStatus.RESERVED);
                rooms.saveAndFlush(a);
                return Optional.of(List.of(a.getId(), b.getId()));
            });
            var hybrid = get(http, catalog + "/search?q=A101&" + filters);
            assertThat(hybrid.path("searchMode").asString()).isEqualTo("HYBRID");
            assertThat(hybrid.path("totalElements").longValue()).isOne();
            assertThat(hybrid.path("items").get(0).path("id").asString()).isEqualTo(b.getId().toString());
            assertThat(get(http, catalog + "/search?q=zzzzfixture&" + filters).path("items").isEmpty()).isTrue();
        }
    }

    private Property property(String name) {
        var property = new Property();
        property.setName(name);
        property.setAddress("Quy Nhơn");
        property.setContactPhone("0901234567");
        return properties.saveAndFlush(property);
    }

    private Room room(Property property, String code, RoomStatus status, boolean published, long rent, BigDecimal area) {
        var room = new Room();
        room.setProperty(property);
        room.setCode(code);
        room.setTitle("Phòng có gác");
        room.setDescription("Có máy lạnh\nLiên hệ: private@example.test");
        room.setPublished(published);
        room.setStatus(status);
        room.setAreaM2(area);
        room.setMonthlyRent(rent);
        return rooms.saveAndFlush(room);
    }

    private JsonNode get(HttpClient http, String path) throws Exception {
        var response = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }
}
