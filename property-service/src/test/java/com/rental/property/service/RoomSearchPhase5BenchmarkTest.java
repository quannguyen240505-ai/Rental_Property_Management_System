package com.rental.property.service;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.rental.property.dto.request.RoomSearchRequest;
import com.rental.property.dto.response.PublicRoomResponse;
import com.rental.property.dto.response.RoomSearchRow;
import com.rental.property.entity.Property;
import com.rental.property.entity.Room;
import com.rental.property.entity.RoomStatus;
import com.rental.property.integration.RoomSemanticClient;
import com.rental.property.repository.PropertyRepository;
import com.rental.property.repository.RoomRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.SliceImpl;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "ROOM_SEARCH_PHASE5_QA_OUTPUT", matches = ".+")
class RoomSearchPhase5BenchmarkTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Path QA = Path.of("..", "scripts", "qa");
    private static final double THRESHOLD = 0.905;

    private final RoomRankFusion fusion = new RoomRankFusion(0.7, 0.3, 60);
    private final RoomRepository repo = mock(RoomRepository.class);
    private final RoomSemanticClient ai = mock(RoomSemanticClient.class);
    private final RoomSearchService search = new RoomSearchService(
            new RoomSearchCatalog(repo, new RoomService(repo, mock(PropertyRepository.class))), ai, fusion);
    private final Map<UUID, Room> rooms = new LinkedHashMap<>();
    private final Map<String, UUID> propertyKeys = new LinkedHashMap<>();
    private JsonNode activeDense;

    @Test void exportsRealParserRankingAndValidationAgainstFrozenE5Scores() throws Exception {
        Path output = Path.of(System.getenv("ROOM_SEARCH_PHASE5_QA_OUTPUT")).toAbsolutePath().normalize();
        Path previous = output.getParent().resolve("Phase_4_1B_Benchmark");
        var priorRanks = read(output.getParent().resolve("Phase_4_1_Benchmark/raw_rankings.json")).path("runs");
        var frozenMain = read(previous.resolve("dense_main.json")).path("cohorts").path("main").path("queries");
        var frozenConfirmation = read(previous.resolve("dense_confirmation.json"))
                .path("cohorts").path("confirmation").path("queries");
        fixture(read(QA.resolve("phase_4_1_room_search/fixtures/rooms.json")).path("rooms"));
        stubDatabase();

        var results = new ArrayList<Map<String, Object>>();
        var base = read(QA.resolve("phase_4_1_room_search/fixtures/queries.json"));
        for (var query : base) compare(query, query.path("split").asString(), frozenMain, priorRanks, results);
        var confirmation = read(QA.resolve("phase_4_1b_room_search/fixtures/confirmation_queries.json"));
        for (var query : confirmation) compare(query, "confirmation", frozenConfirmation, null, results);
        assertThat(results).hasSize(252);
        Files.createDirectories(output);
        Files.writeString(output.resolve("phase5_java_rankings.json"), JSON.writeValueAsString(results));
    }

    private void compare(JsonNode query, String split, JsonNode dense, JsonNode prior,
                         List<Map<String, Object>> results) {
        String id = query.path("id").asString();
        JsonNode source = dense.path(id);
        activeDense = source.path("all_raw_eligible_scores");
        assertThat(activeDense.isObject()).as(id).isTrue();
        for (String view : List.of("raw", "oracle")) {
            var filters = source.path("views").path(view).path("structured_filters");
            var property = propertyKeys.get(filters.path("property").asString(""));
            var request = RoomSearchRequest.parse(query.path("text").asString(), property == null ? null : property.toString(),
                    filters.path("max_rent").asString(null), filters.path("min_area").asString(null),
                    "RELEVANCE", "0", "50");
            var baseRooms = eligible(property == null, property == null ? List.of() : List.of(property),
                    request.maxRent(), request.minArea());
            assertThat(baseRooms.stream().map(Room::getId)).containsExactlyElementsOf(ids(source.path("views").path(view).path("eligible_ids")));
            var keyword = new RoomKeywordRanking(request.query());
            var matches = baseRooms.stream().map(this::row).map(keyword::match)
                    .filter(java.util.Objects::nonNull).sorted(RoomKeywordRanking.ORDER).toList();
            var before = fusion.rank(matches, semantic(baseRooms.stream().map(Room::getId).toList()))
                    .stream().map(RoomRankFusion.Ranked::id).toList();
            if (prior != null) {
                var original = new ArrayList<UUID>();
                for (var entry : prior.path(id).path(view).path("hybrid")) original.add(UUID.fromString(entry.path("id").asString()));
                assertThat(before).as(id + "/" + view).containsExactlyElementsOf(original);
            }

            var plan = RoomQueryParser.parse(request, repo::findSearchLocations);
            var expected = plan.blocked() ? List.<Room>of() :
                    eligible(plan.propertyIds().isEmpty(), plan.propertyIds(), plan.maxRent(), plan.minArea());
            var after = search.search(request);
            var afterIds = after.items().stream().map(PublicRoomResponse::id).toList();
            assertThat(afterIds).as(id + "/" + view).isSubsetOf(expected.stream().map(Room::getId).toList());
            assertThat(afterIds).allSatisfy(roomId -> {
                var room = rooms.get(roomId);
                assertThat(plan.amenities().accepts(room.getTitle(), room.getDescription())).isTrue();
            });
            assertThat(after.totalElements()).isEqualTo(afterIds.size());

            results.add(Map.of("query_id", id, "split", split, "view", view,
                    "phase3", before, "phase5", afterIds, "search_mode", after.searchMode(),
                    "phase3_eligible", baseRooms.stream().map(Room::getId).toList(),
                    "phase5_eligible", expected.stream().map(Room::getId).toList(),
                    "recognized_amenities", plan.amenities().values(),
                    "structured_blocked", plan.blocked()));
        }
    }

    private void fixture(JsonNode catalog) {
        var properties = new LinkedHashMap<UUID, Property>();
        for (var item : catalog) {
            var propertyId = UUID.fromString(item.path("property_id").asString());
            var property = properties.computeIfAbsent(propertyId, key -> {
                var value = new Property();
                ReflectionTestUtils.setField(value, "id", key);
                value.setName(item.path("property_name").asString());
                value.setAddress(item.path("address").asString());
                return value;
            });
            propertyKeys.put(item.path("property_key").asString(), propertyId);
            var room = new Room();
            var id = UUID.fromString(item.path("id").asString());
            ReflectionTestUtils.setField(room, "id", id);
            room.setProperty(property);
            room.setCode(item.path("code").asString());
            room.setTitle(item.path("title").asString());
            room.setDescription(item.path("description").asString());
            room.setPublished(item.path("published").asBoolean());
            room.setStatus(RoomStatus.valueOf(item.path("status").asString()));
            room.setMonthlyRent(item.path("monthly_rent").asLong());
            room.setAreaM2(item.path("area").decimalValue());
            rooms.put(id, room);
        }
        var locations = properties.values().stream().map(p -> (RoomRepository.SearchLocation) new RoomRepository.SearchLocation() {
            public UUID getId() { return p.getId(); }
            public String getName() { return p.getName(); }
            public String getAddress() { return p.getAddress(); }
        }).toList();
        when(repo.findSearchLocations()).thenReturn(locations);
    }

    private void stubDatabase() {
        when(repo.scanCatalog(anyBoolean(), anyCollection(), any(), any(), any(Pageable.class))).thenAnswer(call -> {
            Pageable page = call.getArgument(4);
            var entries = eligible(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3))
                    .stream().map(this::row).toList();
            return new SliceImpl<>(entries, page, false);
        });
        when(repo.countCatalog(anyBoolean(), anyCollection(), any(), any())).thenAnswer(call ->
                (long) eligible(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3)).size());
        when(repo.browseSearchRooms(anyBoolean(), anyCollection(), any(), any(), any(Pageable.class))).thenAnswer(call ->
                eligible(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3))
                        .stream().sorted(Comparator.comparing(Room::getCode).thenComparing(Room::getId)).toList());
        when(repo.validateSearchRooms(anyBoolean(), anyCollection(), any(), any(), anyCollection())).thenAnswer(call ->
                restricted(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3), call.getArgument(4))
                        .stream().map(r -> (RoomRepository.CurrentRoom) new RoomRepository.CurrentRoom() {
                            public UUID getId() { return r.getId(); }
                            public Long getMonthlyRent() { return r.getMonthlyRent(); }
                            public String getTitle() { return r.getTitle(); }
                            public String getDescription() { return r.getDescription(); }
                        }).toList());
        when(repo.loadSearchCards(anyBoolean(), anyCollection(), any(), any(), anyCollection())).thenAnswer(call ->
                restricted(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3), call.getArgument(4)));
        when(ai.search(anyString(), anyList())).thenAnswer(call -> Optional.of(semantic(call.getArgument(1))));
    }

    private List<Room> restricted(boolean all, Collection<UUID> properties, Long rent, BigDecimal area, Collection<UUID> ids) {
        return eligible(all, properties, rent, area).stream().filter(room -> ids.contains(room.getId())).toList();
    }

    private List<Room> eligible(boolean all, Collection<UUID> properties, Long rent, BigDecimal area) {
        return rooms.values().stream().filter(room -> Boolean.TRUE.equals(room.getPublished()) && room.getStatus() == RoomStatus.AVAILABLE
                && (all || properties.contains(room.getProperty().getId()))
                && (rent == null || room.getMonthlyRent() <= rent)
                && (area == null || room.getAreaM2().compareTo(area) >= 0)).toList();
    }

    private List<UUID> semantic(List<UUID> eligible) {
        assertThat(eligible).allSatisfy(id -> assertThat(activeDense.has(id.toString())).isTrue());
        return eligible.stream().filter(id -> score(id) >= THRESHOLD)
                .sorted(Comparator.<UUID>comparingDouble(this::score).reversed().thenComparing(UUID::toString))
                .limit(30).toList();
    }

    private double score(UUID id) { return activeDense.path(id.toString()).path("normalized").asDouble(); }

    private RoomSearchRow row(Room room) {
        return new RoomSearchRow(room.getId(), room.getCode(), room.getTitle(), room.getDescription(),
                room.getProperty().getName(), room.getProperty().getAddress());
    }

    private static List<UUID> ids(JsonNode array) {
        var result = new ArrayList<UUID>();
        array.forEach(item -> result.add(UUID.fromString(item.asString())));
        return result;
    }

    private static JsonNode read(Path path) throws Exception {
        return JSON.readTree(Files.readString(path));
    }
}
