package com.rental.ai.service;

import java.util.List;

import com.rental.ai.dto.Chunk;
import com.rental.ai.integration.EmbeddingClient;
import com.rental.ai.repository.Neo4jVectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class RagRetrieval {
    private static final int TOP_K = 5;
    private final EmbeddingClient embeddingClient;
    private final Neo4jVectorStore store;
    private final double minScore;

    RagRetrieval(EmbeddingClient embeddingClient, Neo4jVectorStore store,
            @Value("${app.ai.similarity-threshold}") double minScore) {
        if (!(minScore >= 0 && minScore <= 1)) {
            throw new IllegalArgumentException("AI_SIMILARITY_THRESHOLD must be between 0 and 1");
        }
        this.embeddingClient = embeddingClient;
        this.store = store;
        this.minScore = minScore;
    }

    public List<Chunk> retrieve(String question) {
        return store.findNearest(embeddingClient.embedQuery(question), TOP_K).stream()
                .filter(chunk -> chunk.score() >= minScore && chunk.score() <= 1)
                .limit(TOP_K)
                .toList();
    }
}
