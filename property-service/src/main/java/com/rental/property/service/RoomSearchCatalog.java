package com.rental.property.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

import com.rental.property.dto.request.RoomSearchRequest;
import com.rental.property.dto.response.PublicRoomPropertyOption;
import com.rental.property.dto.response.PublicRoomResponse;
import com.rental.property.dto.response.RoomSearchResponse;
import com.rental.property.dto.response.RoomSearchResponse.Mode;
import com.rental.property.entity.Room;
import com.rental.property.repository.RoomRepository;
import com.rental.property.repository.RoomRepository.CurrentRoom;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class RoomSearchCatalog {
    static final int SCAN_BATCH = 128;
    private static final int VALIDATE_BATCH = 500;
    private final RoomRepository repository;
    private final RoomService rooms;

    RoomSearchCatalog(RoomRepository repository, RoomService rooms) {
        this.repository = repository;
        this.rooms = rooms;
    }

    record Scan(List<UUID> eligible, boolean exceedsSemanticLimit, List<RoomKeywordRanking.Match> keywords) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Scan scan(RoomSearchRequest request, int semanticLimit) {
        var ranking = new RoomKeywordRanking(request.query());
        var eligible = new ArrayList<UUID>();
        var keywords = new ArrayList<RoomKeywordRanking.Match>();
        boolean oversized = false;
        Pageable page = PageRequest.of(0, SCAN_BATCH);
        do {
            var batch = repository.scanSearchRooms(request.propertyId(), request.maxRent(), request.minArea(), page);
            for (var room : batch) {
                if (!oversized) {
                    if (eligible.size() < semanticLimit) eligible.add(room.roomId());
                    else {
                        oversized = true;
                        eligible.clear();
                    }
                }
                var match = ranking.match(room);
                if (match != null) keywords.add(match);
            }
            page = batch.nextPageable();
        } while (page.isPaged());
        keywords.sort(RoomKeywordRanking.ORDER);
        return new Scan(List.copyOf(eligible), oversized, List.copyOf(keywords));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RoomSearchResponse browse(RoomSearchRequest request) {
        long count = repository.countSearchRooms(request.propertyId(), request.maxRent(), request.minArea());
        List<PublicRoomResponse> items = List.of();
        if (request.offset() < count) {
            if (request.offset() > Integer.MAX_VALUE) throw new RoomSearchRequest.InvalidInput("page");
            Sort sort = switch (request.sort()) {
                case RELEVANCE -> Sort.by("code", "id");
                case PRICE_ASC -> Sort.by(Sort.Order.asc("monthlyRent"), Sort.Order.asc("id"));
                case PRICE_DESC -> Sort.by(Sort.Order.desc("monthlyRent"), Sort.Order.asc("id"));
            };
            items = repository.browseSearchRooms(request.propertyId(), request.maxRent(), request.minArea(),
                            PageRequest.of(request.page(), request.size(), sort))
                    .stream().map(rooms::toPublicResponse).toList();
        }
        return response(request, Mode.BROWSE, count, items);
    }

    // Separate database snapshot from the initial scan. No database transaction spans the AI call.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RoomSearchResponse finish(RoomSearchRequest request, Mode mode, List<RoomRankFusion.Ranked> ranked) {
        var ids = ranked.stream().map(RoomRankFusion.Ranked::id).toList();
        var current = new HashMap<UUID, CurrentRoom>();
        for (int offset = 0; offset < ids.size(); offset += VALIDATE_BATCH) {
            var batch = ids.subList(offset, Math.min(offset + VALIDATE_BATCH, ids.size()));
            for (var row : repository.validateSearchRooms(request.propertyId(), request.maxRent(), request.minArea(), batch)) {
                current.put(row.getId(), row);
            }
        }

        var valid = new ArrayList<>(ids.stream().filter(current::containsKey).toList());
        if (request.sort() != RoomSearchRequest.Order.RELEVANCE) {
            Comparator<UUID> price = Comparator.comparingLong(id -> current.get(id).getMonthlyRent());
            if (request.sort() == RoomSearchRequest.Order.PRICE_DESC) price = price.reversed();
            valid.sort(price.thenComparing(UUID::toString));
        }
        if (request.offset() >= valid.size()) return response(request, mode, valid.size(), List.of());
        int from = (int) request.offset();
        var page = valid.subList(from, (int) Math.min(request.offset() + request.size(), valid.size()));
        var byId = new HashMap<UUID, Room>();
        for (Room room : repository.loadSearchCards(request.propertyId(), request.maxRent(), request.minArea(), page)) {
            byId.put(room.getId(), room);
        }
        return response(request, mode, valid.size(), page.stream().map(byId::get).map(rooms::toPublicResponse).toList());
    }

    @Transactional(readOnly = true)
    public List<PublicRoomPropertyOption> properties() {
        return repository.findPublicPropertyOptions();
    }

    private RoomSearchResponse response(RoomSearchRequest request, Mode mode, long count, List<PublicRoomResponse> items) {
        long pages = count / request.size() + (count % request.size() == 0 ? 0 : 1);
        return new RoomSearchResponse(items, request.page(), request.size(), count, pages, mode, false);
    }
}
