package com.rental.property.service;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class RoomRankFusion {
    record Ranked(UUID id, double score, boolean exactCode) {}

    private final double semanticWeight;
    private final double keywordWeight;
    private final int k;

    RoomRankFusion(@Value("${property.room-search.semantic-weight}") double semanticWeight,
                   @Value("${property.room-search.keyword-weight}") double keywordWeight,
                   @Value("${property.room-search.rrf-k}") int k) {
        if (!Double.isFinite(semanticWeight) || !Double.isFinite(keywordWeight)
                || semanticWeight <= 0 || keywordWeight <= 0
                || Math.abs(semanticWeight + keywordWeight - 1.0) > 0.000001 || k < 1 || k > 10_000) {
            throw new IllegalStateException("Room search RRF weights must be positive and sum to 1; k must be 1..10000");
        }
        this.semanticWeight = semanticWeight;
        this.keywordWeight = keywordWeight;
        this.k = k;
    }

    List<Ranked> rank(List<RoomKeywordRanking.Match> keywords, List<UUID> semantic) {
        Map<UUID, Ranked> candidates = new HashMap<>();
        var exact = new HashSet<UUID>();
        for (var match : keywords) {
            if (match.exactCode()) exact.add(match.roomId());
        }
        add(candidates, exact, keywords.stream().map(RoomKeywordRanking.Match::roomId).toList(), keywordWeight);
        add(candidates, exact, semantic, semanticWeight);
        return candidates.values().stream()
                .sorted(Comparator.comparing(Ranked::exactCode).reversed()
                        .thenComparing(Comparator.comparingDouble(Ranked::score).reversed())
                        .thenComparing(candidate -> candidate.id().toString()))
                .toList();
    }

    private void add(Map<UUID, Ranked> candidates, Set<UUID> exact, List<UUID> ids, double weight) {
        var seen = new HashSet<UUID>();
        int rank = 0;
        for (UUID id : ids) {
            if (!seen.add(id)) continue;
            double contribution = weight / (k + (long) ++rank);
            candidates.compute(id, (key, current) -> new Ranked(key,
                    (current == null ? 0 : current.score()) + contribution, exact.contains(key)));
        }
    }
}
