package com.rental.property.dto.response;

import java.util.List;

public record RoomSearchResponse(List<PublicRoomResponse> items, int page, int size, long totalElements,
                                 long totalPages, Mode searchMode, boolean reranked) {
    public enum Mode { BROWSE, KEYWORD, HYBRID }
}
