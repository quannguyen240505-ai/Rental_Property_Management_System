package com.rental.property.service;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.rental.property.dto.request.RoomSearchRequest;
import com.rental.property.dto.response.PublicRoomPropertyOption;
import com.rental.property.dto.response.RoomSearchResponse;
import com.rental.property.dto.response.RoomSearchResponse.Mode;
import com.rental.property.integration.RoomSemanticClient;
import org.springframework.stereotype.Service;

@Service
public class RoomSearchService {
    private final RoomSearchCatalog catalog;
    private final RoomSemanticClient semantics;
    private final RoomRankFusion fusion;

    RoomSearchService(RoomSearchCatalog catalog, RoomSemanticClient semantics, RoomRankFusion fusion) {
        this.catalog = catalog;
        this.semantics = semantics;
        this.fusion = fusion;
    }

    public RoomSearchResponse search(RoomSearchRequest request) {
        var plan = RoomQueryParser.parse(request, catalog::locations);
        if (plan.blocked()) return empty(request, Mode.KEYWORD);
        if (plan.browse()) return catalog.browse(plan);
        var scan = catalog.scan(plan, RoomSemanticClient.MAX_ELIGIBLE);
        if (!scan.exceedsSemanticLimit() && scan.eligible().isEmpty()) return empty(request, Mode.KEYWORD);
        Optional<List<UUID>> matches = scan.exceedsSemanticLimit() ? Optional.empty()
                : semantics.search(request.query(), scan.eligible());
        Mode mode = matches.isPresent() ? Mode.HYBRID : Mode.KEYWORD;
        var ranked = fusion.rank(scan.keywords(), matches.orElseGet(List::of));
        return ranked.isEmpty() ? empty(request, mode) : catalog.finish(plan, mode, ranked);
    }

    private static RoomSearchResponse empty(RoomSearchRequest request, Mode mode) {
        return new RoomSearchResponse(List.of(), request.page(), request.size(), 0, 0, mode, false);
    }

    public List<PublicRoomPropertyOption> properties() {
        return catalog.properties();
    }
}
