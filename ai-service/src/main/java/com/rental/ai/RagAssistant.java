package com.rental.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
class RagAssistant {
    static final String INSUFFICIENT_INFORMATION = "Tôi chưa có đủ thông tin trong tài liệu để trả lời câu hỏi này.";
    private static final int MAX_CONTEXT_CHARS = 10_000;
    private final Semaphore requests = new Semaphore(2);
    private final RagRetrieval retrieval;
    private final GeminiClient gemini;

    RagAssistant(RagRetrieval retrieval, GeminiClient gemini) {
        this.retrieval = retrieval;
        this.gemini = gemini;
    }

    Reply answer(String question) {
        if (!requests.tryAcquire()) {
            throw new AiException(HttpStatus.TOO_MANY_REQUESTS, "AI_BUSY", "Trợ lý đang bận. Vui lòng thử lại.");
        }
        try {
            var context = new ArrayList<Neo4jVectorStore.Chunk>();
            int remaining = MAX_CONTEXT_CHARS;
            for (var chunk : retrieval.retrieve(question)) {
                int length = chunk.content().length();
                if (!chunk.content().isBlank() && length <= remaining) {
                    context.add(chunk);
                    remaining -= length;
                }
            }
            if (context.isEmpty()) {
                return new Reply(INSUFFICIENT_INFORMATION, List.of());
            }

            String answer = gemini.generate(question, context);
            List<Source> sources = context.stream()
                    .map(chunk -> new Source(chunk.title(), chunk.source(), chunk.id(), chunk.score())).toList();
            return new Reply(answer, sources);
        } finally {
            requests.release();
        }
    }

    record Reply(String answer, List<Source> sources) {}

    record Source(String title, String source, String chunkId, double score) {}
}
