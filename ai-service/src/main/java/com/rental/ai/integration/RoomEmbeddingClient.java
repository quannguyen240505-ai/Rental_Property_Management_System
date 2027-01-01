package com.rental.ai.integration;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.rental.ai.exception.AiException;
import com.rental.ai.util.RoomJson;
import com.rental.ai.util.RoomText;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;

@Component
public class RoomEmbeddingClient {
    public static final int DIMENSION = 384;
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private final RoomHttp http;
    private final String worker;
    private final String modelVersion;

    RoomEmbeddingClient(RoomHttp http, @Value("${app.ai.embedding-worker-url}") String worker,
            @Value("${app.ai.rooms.model-version}") String modelVersion) {
        this.http = http;
        this.worker = worker;
        if (modelVersion.isBlank() || modelVersion.length() > 192) throw new IllegalStateException("Invalid room model version");
        this.modelVersion = modelVersion;
    }

    public String modelVersion() { return modelVersion; }

    public List<Double> passage(RoomText room) {
        return embed(Map.of("type", "passage", "title", room.title(), "code", room.code(),
                "propertyName", room.propertyName(), "address", room.address(), "description", room.description()), false);
    }

    public List<Double> query(String text) {
        return embed(Map.of("type", "query", "text", text), true);
    }

    private List<Double> embed(Map<String, String> payload, boolean query) {
        try {
            URI endpoint = RoomHttp.workerBaseUrl(worker).resolve("/embed-room");
            var request = HttpRequest.newBuilder(endpoint).timeout(TIMEOUT).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(RoomJson.MAPPER.writeValueAsString(payload))).build();
            var response = http.exchange(request, 32768, TIMEOUT);
            if (query && response.statusCode() == 422) {
                throw new AiException(HttpStatus.BAD_REQUEST, "ROOM_SEARCH_INVALID_QUERY", "Truy vấn vượt giới hạn embedding.");
            }
            if (response.statusCode() != 200) throw unavailable();
            var json = RoomJson.MAPPER.readTree(response.body());
            if (json == null || !modelVersion.equals(json.path("modelVersion").asText(""))
                    || !json.path("dimension").isIntegralNumber() || json.path("dimension").intValue() != DIMENSION) {
                throw unavailable();
            }
            var values = json.path("embedding");
            if (!values.isArray() || values.size() != DIMENSION) throw unavailable();
            var vector = new ArrayList<Double>(DIMENSION);
            for (var value : values) {
                if (!value.isNumber()) throw unavailable();
                vector.add(value.doubleValue());
            }
            if (!isUnitVector(vector)) throw unavailable();
            return List.copyOf(vector);
        } catch (RoomHttp.TransportFailure | JacksonException | IllegalArgumentException ex) {
            throw unavailable();
        }
    }

    public static boolean isUnitVector(List<Double> vector) {
        if (vector.size() != DIMENSION) return false;
        double normSquared = 0;
        for (Double value : vector) {
            if (value == null || !Double.isFinite(value)) return false;
            normSquared += value * value;
        }
        return Math.abs(normSquared - 1.0) <= 0.0001;
    }

    private static AiException unavailable() {
        return new AiException(HttpStatus.SERVICE_UNAVAILABLE, "ROOM_EMBEDDING_UNAVAILABLE",
                "Embedding phòng không khả dụng hoặc không khớp phiên bản mô hình.");
    }
}
