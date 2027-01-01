package com.rental.ai.controller;

import java.util.Set;
import java.util.regex.Pattern;

import com.rental.ai.exception.AiException;
import com.rental.ai.service.RagAssistant;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
public class ChatController {
    public static final String CHAT_PATH = "/api/ai/chat";
    public static final String DOCUMENTS_PATH = "/api/ai/documents";
    private static final MediaType MARKDOWN = MediaType.parseMediaType("text/markdown;charset=UTF-8");
    private static final Set<String> DOWNLOADABLE_DOCUMENTS = Set.of(
            "rental-regulations.md", "room-booking.md", "rental-contract.md", "billing-and-payment.md",
            "system-user-guide.md", "property-information.md", "pricing-and-fees.md", "tenant-support.md");
    private static final int MAX_QUESTION_LENGTH = 1000;
    private static final Pattern JWT_OR_GOOGLE_KEY = Pattern.compile(
            "eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+|AIza[A-Za-z0-9_-]{35}");
    private final RagAssistant assistant;

    public ChatController(RagAssistant assistant) {
        this.assistant = assistant;
    }

    @PostMapping(path = CHAT_PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
    RagAssistant.Reply chat(@RequestBody JsonNode request) {
        var value = request.path("question");
        String question = value.isString() ? value.asString() : "";
        if (question.isBlank() || question.length() > MAX_QUESTION_LENGTH) {
            throw invalidQuestion();
        }
        if (JWT_OR_GOOGLE_KEY.matcher(question).find()) {
            throw new AiException(HttpStatus.BAD_REQUEST, "AI_INVALID_QUESTION",
                    "Hãy bỏ token hoặc khóa API khỏi nội dung câu hỏi.");
        }
        return assistant.answer(question.strip());
    }

    @GetMapping(DOCUMENTS_PATH)
    ResponseEntity<Resource> downloadDocument(@RequestParam("name") String name) {
        if (!DOWNLOADABLE_DOCUMENTS.contains(name)) {
            throw documentNotFound();
        }
        Resource document = new ClassPathResource("knowledge-base/" + name);
        if (!document.exists()) {
            throw documentNotFound();
        }

        return ResponseEntity.ok().contentType(MARKDOWN)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString())
                .body(document);
    }

    private static AiException documentNotFound() {
        return new AiException(HttpStatus.NOT_FOUND, "AI_DOCUMENT_NOT_FOUND", "Không tìm thấy tài liệu để tải.");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ErrorResponse> invalidRequest() {
        return error(invalidQuestion());
    }

    private static AiException invalidQuestion() {
        return new AiException(HttpStatus.BAD_REQUEST, "AI_INVALID_QUESTION",
                "Câu hỏi phải là văn bản có nội dung và tối đa 1.000 ký tự.");
    }

    @ExceptionHandler(AiException.class)
    ResponseEntity<ErrorResponse> error(AiException error) {
        return ResponseEntity.status(error.status()).body(new ErrorResponse(error.code(), error.getMessage()));
    }

    record ErrorResponse(String code, String message) {}
}
