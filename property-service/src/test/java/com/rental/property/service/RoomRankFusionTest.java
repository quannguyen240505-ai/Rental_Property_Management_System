package com.rental.property.service;

import java.util.List;
import java.util.UUID;

import com.rental.property.dto.response.RoomSearchRow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.*;

class RoomRankFusionTest {
    private static final UUID FIRST = UUID.fromString("10000000-0000-4000-8000-000000000001");
    private static final UUID SECOND = UUID.fromString("10000000-0000-4000-8000-000000000002");
    private static final UUID THIRD = UUID.fromString("10000000-0000-4000-8000-000000000003");

    @Test void preservesBothListsAndAddsOnlyRankContributions() {
        var fusion = new RoomRankFusion(0.7, 0.3, 60);
        var ranked = fusion.rank(List.of(keyword(SECOND, false), keyword(THIRD, false)), List.of(FIRST, SECOND));
        assertThat(ranked).extracting(RoomRankFusion.Ranked::id).containsExactly(SECOND, FIRST, THIRD);
        assertThat(ranked.get(0).score()).isCloseTo(0.7 / 62 + 0.3 / 61, within(1e-12));
        assertThat(ranked.get(1).score()).isCloseTo(0.7 / 61, within(1e-12));
        assertThat(ranked.get(2).score()).isCloseTo(0.3 / 62, within(1e-12));
    }

    @Test void deduplicatesBeforeRankingAndPrioritizesExactCode() {
        var fusion = new RoomRankFusion(0.7, 0.3, 60);
        var ranked = fusion.rank(List.of(keyword(THIRD, false), keyword(THIRD, false), keyword(FIRST, true)),
                List.of(SECOND, SECOND, THIRD));
        assertThat(ranked).extracting(RoomRankFusion.Ranked::id).containsExactly(FIRST, THIRD, SECOND);
        assertThat(ranked.getFirst().score()).isCloseTo(0.3 / 62, within(1e-12));
        assertThat(fusion.rank(List.of(), List.of())).isEmpty();
    }

    @Test void tiesUseCanonicalId() {
        var fusion = new RoomRankFusion(0.5, 0.5, 60);
        assertThat(fusion.rank(List.of(keyword(SECOND, false)), List.of(FIRST)))
                .extracting(RoomRankFusion.Ranked::id).containsExactly(FIRST, SECOND);
    }

    @ParameterizedTest
    @CsvSource({"NaN,0.3,60", "Infinity,0.3,60", "1,0,60", "0.8,0.3,60", "0.7,0.3,0", "0.7,0.3,10001"})
    void rejectsInvalidConfiguration(double semantic, double keyword, int k) {
        assertThatThrownBy(() -> new RoomRankFusion(semantic, keyword, k)).isInstanceOf(IllegalStateException.class);
    }

    @Test void keywordNormalizesVietnameseAndPrefersTitlePhraseWithoutInventingMatches() {
        var title = new RoomSearchRow(FIRST, "Đ-101", "Điều hòa mới", null, "Khu Minh An", "Quy Nhơn");
        var description = new RoomSearchRow(SECOND, "B102", "Phòng phổ thông", "Có điều hòa mới", "Khu Minh An", null);
        var noEvidence = new RoomSearchRow(THIRD, "C301", "Phòng phổ thông", "Có điều khoản mới", "Khu khác", null);
        var phrase = new RoomKeywordRanking("  DIEU   HÒA ");
        assertThat(phrase.match(title).score()).isGreaterThan(phrase.match(description).score());
        assertThat(new RoomKeywordRanking("hoa").match(noEvidence)).isNull();
        assertThat(new RoomKeywordRanking("d-101").match(title).exactCode()).isTrue();
        assertThat(new RoomKeywordRanking("phòng có wifi").match(title)).isNull();
    }

    private static RoomKeywordRanking.Match keyword(UUID id, boolean exact) {
        return new RoomKeywordRanking.Match(id, 100, exact);
    }
}
