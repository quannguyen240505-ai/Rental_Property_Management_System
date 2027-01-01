package com.rental.ai.controller;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;

import com.rental.ai.exception.AiException;
import com.rental.ai.service.RoomSearchService;
import com.rental.ai.util.RoomJson;
import com.rental.ai.util.RoomText;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

@RestController
public class RoomSearchController {
    public static final String SEARCH = "/internal/ai/rooms/search";
    public static final String RERANK = "/internal/ai/rooms/rerank";
    private static final int MAX_REQUEST_BYTES = 64 * 1024;
    private final RoomSearchService service;

    RoomSearchController(RoomSearchService service) { this.service = service; }

    record Reply(List<RoomSearchService.Match> matches) {}
    record Error(String code, String message) {}

    @PostMapping(path = SEARCH, consumes = MediaType.APPLICATION_JSON_VALUE)
    Reply search(HttpServletRequest request) {
        var body = read(request);
        String query = body.path("query").asText("").strip();
        var ids = body.path("eligibleRoomIds");
        var top = body.path("topK");
        if (body.size() != 3 || !body.path("query").isString() || query.isEmpty()
                || query.codePointCount(0, query.length()) > 200
                || !ids.isArray() || ids.size() > 1000
                || !top.isIntegralNumber() || !top.canConvertToInt() || top.intValue() < 1 || top.intValue() > 50) {
            throw invalid();
        }
        var eligible = new LinkedHashSet<String>();
        for (var value : ids) {
            String id = value.isString() ? RoomText.canonicalId(value.asString()) : null;
            if (id == null || !eligible.add(id)) throw invalid();
        }
        if (eligible.isEmpty()) return new Reply(List.of());
        return new Reply(service.search(query, List.copyOf(eligible), top.intValue()));
    }

    @PostMapping(RERANK)
    Reply rerank() {
        throw new AiException(HttpStatus.NOT_IMPLEMENTED, "ROOM_RERANK_NOT_IMPLEMENTED", "Chưa triển khai xếp hạng lại phòng.");
    }

    private JsonNode read(HttpServletRequest request) {
        if (request.getContentLengthLong() > MAX_REQUEST_BYTES) throw tooLarge();
        try {
            byte[] data = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
            if (data.length > MAX_REQUEST_BYTES) throw tooLarge();
            var body = RoomJson.MAPPER.readTree(data);
            if (body == null || !body.isObject()) throw invalid();
            return body;
        } catch (IOException | JacksonException ex) {
            throw invalid();
        }
    }

    private static AiException invalid() {
        return new AiException(HttpStatus.BAD_REQUEST, "ROOM_SEARCH_INVALID_REQUEST",
                "Cần truy vấn 1–200 ký tự, tối đa 1.000 UUID phòng duy nhất và topK từ 1 đến 50.");
    }

    private static AiException tooLarge() {
        return new AiException(HttpStatus.PAYLOAD_TOO_LARGE, "ROOM_SEARCH_REQUEST_TOO_LARGE", "Yêu cầu vượt 64 KiB.");
    }

    @ExceptionHandler(AiException.class)
    ResponseEntity<Error> error(AiException error) {
        return ResponseEntity.status(error.status()).body(new Error(error.code(), error.getMessage()));
    }
}
