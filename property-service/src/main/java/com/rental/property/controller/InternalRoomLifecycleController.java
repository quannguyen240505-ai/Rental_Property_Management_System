package com.rental.property.controller;

import com.rental.property.dto.request.OccupyRoomRequest;
import com.rental.property.dto.request.ReleaseRoomRequest;
import com.rental.property.dto.response.RoomLifecycleAck;
import com.rental.property.service.RoomLifecycleService;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/internal/rooms")
public class InternalRoomLifecycleController {
    private final RoomLifecycleService service;
    public InternalRoomLifecycleController(RoomLifecycleService service) { this.service = service; }
    @PostMapping("/{roomId}/occupy")
    public RoomLifecycleAck occupy(@PathVariable("roomId") UUID roomId, @RequestBody OccupyRoomRequest request) {
        return service.occupy(roomId,request);
    }
    @PostMapping("/{roomId}/release")
    public RoomLifecycleAck release(@PathVariable("roomId") UUID roomId, @RequestBody ReleaseRoomRequest request) {
        return service.release(roomId,request);
    }
}
