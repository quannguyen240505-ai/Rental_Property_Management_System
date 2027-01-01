package com.rental.property.controller;

import java.util.Map;

import com.rental.property.service.RoomSearchSnapshotService;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class RoomSearchSnapshotController {
    public static final String PATH = "/internal/rooms/search-snapshot";
    private final RoomSearchSnapshotService snapshots;

    public RoomSearchSnapshotController(RoomSearchSnapshotService snapshots) {
        this.snapshots = snapshots;
    }

    @GetMapping(path = PATH, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<byte[]> snapshot() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
                .body(snapshots.snapshot());
    }

    @ExceptionHandler({RoomSearchSnapshotService.Unavailable.class, org.springframework.dao.DataAccessException.class,
            org.springframework.transaction.TransactionException.class})
    ResponseEntity<Map<String, String>> unavailable(RuntimeException error) {
        String code = error instanceof RoomSearchSnapshotService.Unavailable
                ? error.getMessage() : "ROOM_SNAPSHOT_UNAVAILABLE";
        return ResponseEntity.status(503).cacheControl(CacheControl.noStore())
                .body(Map.of("code", code, "message", "Không thể tạo snapshot phòng đầy đủ."));
    }
}
