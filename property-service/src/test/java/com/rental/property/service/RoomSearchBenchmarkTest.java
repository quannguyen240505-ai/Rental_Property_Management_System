package com.rental.property.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import com.rental.property.dto.response.RoomSearchRow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "ROOM_SEARCH_QA_SEMANTIC_FILE", matches = ".+")
class RoomSearchBenchmarkTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test void comparesFourStrategiesOnIndependentLabeledQueries() throws IOException {
        JsonNode fixture;
        try (var input = getClass().getResourceAsStream("/room-search-benchmark.json")) {
            fixture = JSON.readTree(input);
        }
        var offline = JSON.readTree(Files.readString(Path.of(System.getenv("ROOM_SEARCH_QA_SEMANTIC_FILE"))));
        assertThat(offline.size()).isEqualTo(fixture.path("queries").size());
        var rooms = new LinkedHashMap<UUID, JsonNode>();
        for (var room : fixture.path("rooms")) rooms.put(id(room.path("code").asString()), room);

        var equal = new RoomRankFusion(0.5, 0.5, 60);
        var weighted = new RoomRankFusion(0.7, 0.3, 60);
        var keywordMetrics = new Metrics("keyword-only");
        var semanticMetrics = new Metrics("semantic-only");
        var equalMetrics = new Metrics("RRF 50/50");
        var weightedMetrics = new Metrics("RRF 70/30");
        int index = 0;

        for (var query : fixture.path("queries")) {
            var allowed = rooms.entrySet().stream().filter(entry -> eligible(entry.getValue(), query)).toList();
            var engine = new RoomKeywordRanking(query.path("text").asString());
            var keywords = allowed.stream().map(entry -> {
                var room = entry.getValue();
                return engine.match(new RoomSearchRow(entry.getKey(), room.path("code").asString(), room.path("title").asString(),
                        room.path("description").asString(), room.path("propertyName").asString(), room.path("address").asString()));
            }).filter(java.util.Objects::nonNull).sorted(RoomKeywordRanking.ORDER).toList();
            var semantic = ids(offline.get(index++));
            var expected = ids(query.path("expected"));
            assertThat(allowed.stream().map(java.util.Map.Entry::getKey)).containsAll(semantic).containsAll(expected);
            keywordMetrics.record(expected, keywords.stream().map(RoomKeywordRanking.Match::roomId).toList());
            semanticMetrics.record(expected, semantic);
            equalMetrics.record(expected, equal.rank(keywords, semantic).stream().map(RoomRankFusion.Ranked::id).toList());
            weightedMetrics.record(expected, weighted.rank(keywords, semantic).stream().map(RoomRankFusion.Ranked::id).toList());
        }
        List.of(keywordMetrics, semanticMetrics, equalMetrics, weightedMetrics).forEach(Metrics::print);
    }

    private static boolean eligible(JsonNode room, JsonNode query) {
        return room.path("rent").longValue() <= query.path("maxRent").asLong(Long.MAX_VALUE)
                && room.path("area").longValue() >= query.path("minArea").asLong(0);
    }

    private static List<UUID> ids(JsonNode values) {
        var ids = new ArrayList<UUID>();
        for (var value : values) ids.add(id(value.asString()));
        return ids;
    }

    private static UUID id(String code) {
        return UUID.nameUUIDFromBytes(code.getBytes(StandardCharsets.UTF_8));
    }

    private static final class Metrics {
        final String name;
        int labeled, first, noMatch, falsePositive;
        double recall3, recall5, reciprocalRank;

        Metrics(String name) { this.name = name; }

        void record(List<UUID> expected, List<UUID> ranking) {
            if (expected.isEmpty()) {
                noMatch++;
                if (!ranking.isEmpty()) falsePositive++;
                return;
            }
            labeled++;
            if (!ranking.isEmpty() && expected.contains(ranking.getFirst())) first++;
            recall3 += ranking.stream().limit(3).filter(expected::contains).count() / (double) expected.size();
            recall5 += ranking.stream().limit(5).filter(expected::contains).count() / (double) expected.size();
            for (int i = 0; i < Math.min(5, ranking.size()); i++) {
                if (expected.contains(ranking.get(i))) {
                    reciprocalRank += 1.0 / (i + 1);
                    break;
                }
            }
        }

        void print() {
            System.out.printf(Locale.ROOT, "%s | Top1 %.2f%% | Recall@3 %.2f%% | Recall@5 %.2f%% | MRR@5 %.4f"
                            + " | false-positive %d/%d | labeled %d%n", name, 100.0 * first / labeled, 100 * recall3 / labeled,
                    100 * recall5 / labeled, reciprocalRank / labeled, falsePositive, noMatch, labeled);
        }
    }
}
