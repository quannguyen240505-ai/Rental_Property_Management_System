package com.rental.property.controller;

import java.util.List;
import java.util.Map;

import com.rental.property.dto.request.RoomSearchRequest;
import com.rental.property.dto.response.PublicRoomPropertyOption;
import com.rental.property.dto.response.RoomSearchResponse;
import com.rental.property.service.RoomSearchService;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/public/rooms")
public class PublicRoomSearchController {
    private final RoomSearchService search;

    public PublicRoomSearchController(RoomSearchService search) {
        this.search = search;
    }

    @GetMapping("/search")
    public ResponseEntity<RoomSearchResponse> search(@RequestParam(required = false) String q,
            @RequestParam(required = false) String propertyId, @RequestParam(required = false) String maxRent,
            @RequestParam(required = false) String minArea, @RequestParam(required = false) String sort,
            @RequestParam(required = false) String page, @RequestParam(required = false) String size) {
        var request = RoomSearchRequest.parse(q, propertyId, maxRent, minArea, sort, page, size);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(search.search(request));
    }

    @GetMapping("/properties")
    public List<PublicRoomPropertyOption> properties() {
        return search.properties();
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<Map<String, String>> unavailable() {
        return ResponseEntity.status(503).cacheControl(CacheControl.noStore())
                .body(Map.of("code", "ROOM_SEARCH_CATALOG_UNAVAILABLE", "message", "Không thể tải danh sách phòng."));
    }

    @ExceptionHandler(RoomSearchRequest.InvalidInput.class)
    ResponseEntity<Map<String, String>> invalid(RoomSearchRequest.InvalidInput error) {
        return ResponseEntity.badRequest().body(Map.of("code", "INVALID_ROOM_SEARCH",
                "message", "Tham số tìm phòng không hợp lệ: " + error.getMessage()));
    }
}
