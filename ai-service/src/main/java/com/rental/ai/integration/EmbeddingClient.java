package com.rental.ai.integration;

import java.time.Duration;
import java.util.List;

import com.rental.ai.exception.AiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Component
public class EmbeddingClient {
    private static final int DIMENSION = 384;
    private final RestClient worker;

    EmbeddingClient(@Value("${app.ai.embedding-worker-url}") String workerUrl) {
        worker = TimedRestClient.builder(workerUrl, Duration.ofSeconds(8)).build();
    }

    public List<Double> embedQuery(String question) {
        EmbeddingResponse result;
        try {
            result = worker.post().uri("/embed").contentType(MediaType.APPLICATION_JSON)
                    .body(new EmbeddingRequest(question, "query")).retrieve()
                    .onStatus(status -> status.value() == 422, (request, response) -> {
                        throw new AiException(HttpStatus.BAD_REQUEST, "AI_INVALID_QUESTION",
                                "Câu hỏi không hợp lệ hoặc vượt quá 512 token tính cả tiền tố và token đặc biệt.");
                    })
                    .body(EmbeddingResponse.class);
        } catch (RestClientException error) {
            throw unavailable();
        }
        if (result == null || result.dimension() != DIMENSION || result.embedding() == null
                || result.embedding().size() != DIMENSION
                || result.embedding().stream().anyMatch(value -> value == null || !Double.isFinite(value))) {
            throw unavailable();
        }
        return result.embedding();
    }

    private static AiException unavailable() {
        return new AiException(HttpStatus.SERVICE_UNAVAILABLE, "AI_EMBEDDING_UNAVAILABLE",
                "Dịch vụ embedding hiện không khả dụng.");
    }

    private record EmbeddingRequest(String text, String type) {}

    private record EmbeddingResponse(int dimension, List<Double> embedding) {}
}
