package com.rental.property.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.rental.property.dto.response.RoomSearchRow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class RoomSearchOfflineParityTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Path QA = Path.of("..", "scripts", "qa", "phase_4_1_room_search");
    private final RoomRankFusion fusion = new RoomRankFusion(0.7, 0.3, 60);

    @Test
    void matchesHandCheckedSharedCasesForNormalizationScoresAndFusion() throws Exception {
        var fixture = read(QA.resolve("tests/parity_cases.json"));
        var rooms = nodes(fixture.path("rooms")).stream().map(RoomSearchOfflineParityTest::projection).toList();
        var ids = rooms.stream().map(RoomSearchRow::roomId).toList();
        for (var item : fixture.path("cases")) {
            String query = item.path("query").asString();
            var keywords = keywords(query, rooms);
            assertThat(keywords).as(query).extracting(RoomKeywordRanking.Match::roomId)
                    .containsExactlyElementsOf(indices(item.path("keyword_ids"), ids));
            assertThat(keywords).as(query).extracting(RoomKeywordRanking.Match::score)
                    .containsExactlyElementsOf(nodes(item.path("keyword_scores")).stream().map(JsonNode::intValue).toList());
            assertThat(fusion.rank(keywords, indices(item.path("semantic"), ids))).as(query)
                    .extracting(RoomRankFusion.Ranked::id).containsExactlyElementsOf(indices(item.path("fusion"), ids));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "ROOM_SEARCH_PHASE41_RAW", matches = ".+")
    void matchesAllOfflineKeywordAndRrfOutputsForBothFilterViews() throws Exception {
        var raw = read(Path.of(System.getenv("ROOM_SEARCH_PHASE41_RAW")));
        var queries = read(QA.resolve("fixtures/queries.json"));
        var rooms = nodes(read(QA.resolve("fixtures/rooms.json")).path("rooms"));
        assertThat(queries.size()).isEqualTo(100);
        assertThat(raw.path("runs").size()).isEqualTo(queries.size());
        int verified = 0;
        for (var query : queries) {
            String queryId = query.path("id").asString();
            for (String view : List.of("raw", "oracle")) {
                String context = queryId + "/" + view;
                var expected = raw.path("runs").path(queryId).path(view);
                assertThat(expected.isObject()).as(context).isTrue();
                var filters = expected.path("hard_filters");
                for (String field : List.of("property", "max_rent", "min_area")) {
                    JsonNode required = "oracle".equals(view)
                            ? nodes(query.path("mandatory")).stream()
                                    .filter(condition -> field.equals(condition.path("type").asString()))
                                    .map(condition -> condition.path("value")).findFirst().orElse(null)
                            : null;
                    assertThat(filters.get(field)).as(context + " " + field).isEqualTo(required);
                }
                var eligible = rooms.stream().filter(room -> eligible(room, filters))
                        .map(RoomSearchOfflineParityTest::projection).toList();
                var eligibleIds = eligible.stream().map(RoomSearchRow::roomId).toList();
                assertThat(eligibleIds).as(context)
                        .containsExactlyElementsOf(nodes(expected.path("eligible_ids")).stream()
                                .map(value -> UUID.fromString(value.asString())).toList());

                var keywords = keywords(query.path("text").asString(), eligible);
                assertThat(keywords).as(context).hasSize(expected.path("keyword").size());
                for (int i = 0; i < keywords.size(); i++) {
                    var expectedRow = expected.path("keyword").get(i);
                    var actual = keywords.get(i);
                    assertThat(actual.roomId()).as(context).isEqualTo(uuid(expectedRow));
                    assertThat(actual.score()).as(context).isEqualTo(expectedRow.path("score").intValue());
                    assertThat(actual.exactCode()).as(context).isEqualTo(expectedRow.path("exact").asBoolean());
                }
                var semantic = nodes(expected.path("semantic"));
                var semanticIds = semantic.stream().map(RoomSearchOfflineParityTest::uuid).toList();
                assertThat(semanticIds).as(context).doesNotHaveDuplicates();
                assertThat(semanticIds.size()).as(context).isLessThanOrEqualTo(30);
                assertThat(eligibleIds).containsAll(semanticIds);
                for (var item : semantic) {
                    assertThat(item.path("score").doubleValue()).as(context).isBetween(0.905, 1.0);
                }

                var results = fusion.rank(keywords, semanticIds);
                assertThat(results).as(context).hasSize(expected.path("hybrid").size());
                for (int i = 0; i < results.size(); i++) {
                    var expectedRow = expected.path("hybrid").get(i);
                    var actual = results.get(i);
                    assertThat(actual.id()).as(context).isEqualTo(uuid(expectedRow));
                    assertThat(actual.score()).as(context).isCloseTo(expectedRow.path("score").doubleValue(), within(1e-12));
                    assertThat(actual.exactCode()).as(context).isEqualTo(expectedRow.path("exact").asBoolean());
                }
                verified++;
            }
        }
        assertThat(verified).isEqualTo(200);
    }

    private static List<RoomKeywordRanking.Match> keywords(String query, List<RoomSearchRow> rooms) {
        var ranker = new RoomKeywordRanking(query);
        return rooms.stream().map(ranker::match).filter(Objects::nonNull)
                .sorted(RoomKeywordRanking.ORDER).toList();
    }

    private static boolean eligible(JsonNode room, JsonNode filters) {
        return room.path("published").asBoolean() && "AVAILABLE".equals(room.path("status").asString())
                && (!filters.has("property") || room.path("property_key").asString().equals(filters.path("property").asString()))
                && room.path("monthly_rent").longValue() <= filters.path("max_rent").asLong(Long.MAX_VALUE)
                && room.path("area").intValue() >= filters.path("min_area").asInt(0);
    }

    private static RoomSearchRow projection(JsonNode row) {
        return new RoomSearchRow(uuid(row), row.path("code").asString(), row.path("title").asString(),
                row.path("description").isNull() ? null : row.path("description").asString(),
                row.path("property_name").asString(), row.path("address").asString());
    }

    private static UUID uuid(JsonNode row) {
        return UUID.fromString(row.path("id").asString());
    }

    private static List<UUID> indices(JsonNode array, List<UUID> ids) {
        return nodes(array).stream().map(index -> ids.get(index.intValue())).toList();
    }

    private static List<JsonNode> nodes(JsonNode array) {
        var result = new ArrayList<JsonNode>();
        array.forEach(result::add);
        return result;
    }

    private static JsonNode read(Path path) throws Exception {
        return JSON.readTree(Files.readString(path));
    }
}
