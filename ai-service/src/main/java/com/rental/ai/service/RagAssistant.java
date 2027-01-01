package com.rental.ai.service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;

import com.rental.ai.dto.Chunk;
import com.rental.ai.exception.AiException;
import com.rental.ai.integration.GeminiClient;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class RagAssistant {

	static final String INSUFFICIENT_INFORMATION = "Tôi chưa có đủ thông tin trong tài liệu để trả lời câu hỏi này. "
			+ "Bạn có thể hỏi cụ thể hơn hoặc liên hệ chủ trọ " + "hay nhân viên phụ trách để xác nhận.";

	private static final int MAX_CONTEXT_CHARS = 10_000;

	private final Semaphore requests = new Semaphore(2);
	private final RagRetrieval retrieval;
	private final GeminiClient gemini;

	public RagAssistant(RagRetrieval retrieval, GeminiClient gemini) {

		this.retrieval = retrieval;
		this.gemini = gemini;
	}

	public Reply answer(String question) {

		if (!requests.tryAcquire()) {
			throw new AiException(HttpStatus.TOO_MANY_REQUESTS, "AI_BUSY", "Trợ lý đang bận. Vui lòng thử lại.");
		}

		try {
			var context = new ArrayList<Chunk>();

			int remaining = MAX_CONTEXT_CHARS;

			// Truy xuất và giới hạn nội dung context.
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

			// Gemini trả về câu trả lời và ID nguồn hỗ trợ.
			GeminiClient.Generation generation = gemini.generate(question, context);

			// Chỉ lấy những nguồn có thật trong context.
			// Không sử dụng nội dung nguồn do Gemini tự sinh.
			List<Source> sources = context.stream().filter(chunk -> generation.usedChunkIds().contains(chunk.id()))
					.map(chunk -> new Source(chunk.title(), chunk.source(), chunk.id(), chunk.score(), chunk.content()))
					.toList();

			return new Reply(generation.answer(), sources);

		} finally {
			requests.release();
		}
	}

	public record Reply(String answer, List<Source> sources) {
	}

	record Source(String title, String source, String chunkId, double score, String content) {
	}
}