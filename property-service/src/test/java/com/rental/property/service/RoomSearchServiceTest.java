package com.rental.property.service;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.rental.property.dto.request.RoomSearchRequest;
import com.rental.property.dto.response.RoomSearchResponse.Mode;
import com.rental.property.integration.RoomSemanticClient;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RoomSearchServiceTest {
    private final RoomSearchCatalog catalog = mock(RoomSearchCatalog.class);
    private final RoomSemanticClient semantic = mock(RoomSemanticClient.class);
    private final RoomSearchService search = new RoomSearchService(catalog, semantic, new RoomRankFusion(0.7, 0.3, 60));
    private final RoomSearchRequest query = RoomSearchRequest.parse("gác", null, null, null, null, null, null);

    @Test void emptyQueryOnlyBrowsesAndEmptyEligibilitySkipsAi() {
        var empty = RoomSearchRequest.parse("\u00a0 \t", null, null, null, null, null, null);
        search.search(empty);
        verify(catalog).browse(argThat(plan -> empty.equals(plan.request()) && plan.browse()));
        when(catalog.scan(any(RoomQueryParser.Plan.class), eq(1000))).thenReturn(new RoomSearchCatalog.Scan(List.of(), false, List.of()));
        var response = search.search(query);
        assertThat(response.searchMode()).isEqualTo(Mode.KEYWORD);
        assertThat(response.items()).isEmpty();
        verify(catalog, never()).finish(any(), any(), any());
        verifyNoInteractions(semantic);
    }

    @Test void overLimitUsesKeywordMatchesAndDoesNotCallAi() {
        var room = UUID.randomUUID();
        when(catalog.scan(any(RoomQueryParser.Plan.class), eq(1000))).thenReturn(new RoomSearchCatalog.Scan(List.of(), true,
                List.of(new RoomKeywordRanking.Match(room, 12, false))));
        search.search(query);
        verify(catalog).finish(argThat(plan -> query.equals(plan.request())), eq(Mode.KEYWORD), argThat(list -> list.size() == 1 && list.getFirst().id().equals(room)));
        verifyNoInteractions(semantic);
    }

    @Test void successfulEmptyAiIsHybridButUnavailableAiIsKeyword() {
        var room = UUID.randomUUID();
        when(catalog.scan(any(RoomQueryParser.Plan.class), eq(1000))).thenReturn(new RoomSearchCatalog.Scan(List.of(room), false, List.of()));
        when(semantic.search("gác", List.of(room))).thenReturn(Optional.of(List.of()), Optional.empty());
        assertThat(search.search(query).searchMode()).isEqualTo(Mode.HYBRID);
        assertThat(search.search(query).searchMode()).isEqualTo(Mode.KEYWORD);
        verify(catalog, never()).finish(any(), any(), any());
    }

    @Test void doesNotUseAiWhenPropertyCannotReadAuthoritativeData() {
        when(catalog.scan(any(RoomQueryParser.Plan.class), eq(1000))).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("fixture"));
        assertThatThrownBy(() -> search.search(query))
                .isInstanceOf(org.springframework.dao.DataAccessResourceFailureException.class);
        verifyNoInteractions(semantic);
    }

    @Test void enforcesUnicodeCodePointLimit() {
        String allowed = "🛏".repeat(200);
        assertThat(RoomSearchRequest.parse(allowed, null, null, null, null, null, null).query()).isEqualTo(allowed);
    }
}
