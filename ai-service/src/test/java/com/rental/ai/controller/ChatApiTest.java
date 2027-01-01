package com.rental.ai.controller;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import com.rental.ai.dto.Chunk;
import com.rental.ai.repository.Neo4jVectorStore;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"eureka.client.enabled=false", "app.auth.internal-service-key=" + ChatApiTest.AUTH_KEY,
		"app.ai.gemini.api-key=" + ChatApiTest.GEMINI_KEY, "app.ai.gemini.model=gemini-test-flash-lite" })
class ChatApiTest {
	static final String AUTH_KEY = "test-only-auth-service-key-0123456789";
	static final String GEMINI_KEY = "fixture-gemini-key";
	private static final UUID USER_ID = UUID.fromString("d2fb5e39-3088-4a09-aaf8-339651c14895");
	private static final String TOKEN = "fixture-user-jwt";
	private static final String QUESTION = "Phòng trống được hiển thị khi nào?";
	private static final String FIRST_CONTEXT = "Phòng \"trống\" và đã công khai được hiển thị.";
	private static final String SECOND_CONTEXT = "Xem phòng công khai trong danh sách.";
	private static final JsonMapper JSON = JsonMapper.builder().build();
	private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
	private static final List<Double> VECTOR = unitVector();
	private static final AtomicReference<JsonNode> WORKER_BODY = new AtomicReference<>();
	private static final AtomicReference<CapturedPrompt> PROMPT = new AtomicReference<>();
	private static HttpServer upstream;

	@LocalServerPort
	private int port;

	@MockitoBean
	private Neo4jVectorStore store;

	@DynamicPropertySource
	static void configureUpstreams(DynamicPropertyRegistry properties) throws IOException {
		upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		upstream.createContext("/internal/auth/introspect", ChatApiTest::introspect);
		upstream.createContext("/embed", ChatApiTest::embed);
		upstream.createContext("/v1beta/models/gemini-test-flash-lite:generateContent", ChatApiTest::generate);
		upstream.start();
		String baseUrl = "http://127.0.0.1:" + upstream.getAddress().getPort();
		properties.add("app.auth.base-url", () -> baseUrl);
		properties.add("app.ai.embedding-worker-url", () -> baseUrl);
		properties.add("app.ai.gemini.base-url", () -> baseUrl);
	}

	@AfterAll
	static void closeClients() {
		if (upstream != null) {
			upstream.stop(0);
		}
		HTTP.close();
	}

	@BeforeEach
	void clearCapturedRequests() {
		WORKER_BODY.set(null);
		PROMPT.set(null);
	}

	@ParameterizedTest
	@ValueSource(strings = { "{}", "{\"question\":null}", "{\"question\":123}", "{\"question\":\" \"}", "{broken",
			"{\"question\":\"Token eyJfixture.example.signature\"}" })
	void rejectsInvalidQuestions(String body) throws Exception {
		assertError(chat(body, TOKEN), 400, "AI_INVALID_QUESTION");
		assertThat(WORKER_BODY.get()).isNull();
		verifyNoInteractions(store);
	}

	@Test
	void rejectsOverlongQuestionBeforeWorker() throws Exception {
		assertError(chat(question("q".repeat(1001)), TOKEN), 400, "AI_INVALID_QUESTION");
		assertThat(WORKER_BODY.get()).isNull();
	}

	@Test
	void rejectsSpoofedHeadersAndInvalidOrExpiredBearer() throws Exception {
		for (String token : List.of("", "unknown-token", "expired-token")) {
			assertThat(chat(question(QUESTION), token).statusCode()).isEqualTo(401);
		}
		assertThat(WORKER_BODY.get()).isNull();
		verifyNoInteractions(store);
	}

	@Test
	void failsClosedWhenAuthIsUnavailable() throws Exception {
		assertThat(chat(question(QUESTION), "auth-outage").statusCode()).isEqualTo(503);
		assertThat(WORKER_BODY.get()).isNull();
		verifyNoInteractions(store);
	}

	@Test
	void mapsWorkerValidationAndOutage() throws Exception {
		assertError(chat(question("token-limit-fixture"), TOKEN), 400, "AI_INVALID_QUESTION");
		assertError(chat(question("worker-outage-fixture"), TOKEN), 503, "AI_EMBEDDING_UNAVAILABLE");
		assertError(chat(question("worker-dimension-fixture"), TOKEN), 503, "AI_EMBEDDING_UNAVAILABLE");
		verifyNoInteractions(store);
		assertThat(PROMPT.get()).isNull();
	}

	@Test
	void skipsGenerationForEmptyAndLowSimilarityResults() throws Exception {
		when(store.findNearest(VECTOR, 5)).thenReturn(List.of()).thenReturn(List.of(chunk("low", "Khác chủ đề", 0.5)));
		for (int i = 0; i < 2; i++) {
			var response = chat(question(QUESTION), TOKEN);
			assertThat(response.statusCode()).isEqualTo(200);
			JsonNode body = JSON.readTree(response.body());
			assertThat(body.path("answer").asString()).isEqualTo("Tôi chưa có đủ thông tin trong tài liệu để trả lời câu hỏi này. "
					+ "Bạn có thể hỏi cụ thể hơn hoặc liên hệ chủ trọ hay nhân viên phụ trách để xác nhận.");
			assertThat(body.path("sources").size()).isZero();
		}
		assertThat(PROMPT.get()).isNull();
	}

	@Test
	void postsGroundedVietnamesePromptAndMapsOnlyUsedSources() throws Exception {
		when(store.findNearest(VECTOR, 5))
				.thenReturn(List.of(chunk("first", FIRST_CONTEXT, 0.99), chunk("too-large", "a".repeat(10_001), 0.98),
						chunk("second", SECOND_CONTEXT, 0.94), chunk("low", "Khác chủ đề", 0.5)));

		var response = chat(question(QUESTION), TOKEN);

		assertThat(response.statusCode()).isEqualTo(200);

		JsonNode body = JSON.readTree(response.body());

		assertThat(body.path("answer").asString()).isEqualTo("Phòng trống và đã công khai.");

		// Chỉ trả về các nguồn hợp lệ đã được sử dụng.
		JsonNode sources = body.path("sources");

		assertThat(sources.size()).isEqualTo(2);

		assertThat(sources.path(0).path("title").asString()).isEqualTo("Tìm phòng");

		assertThat(sources.path(0).path("source").asString()).isEqualTo("room-booking.md");

		assertThat(sources.path(0).path("chunkId").asString()).isEqualTo("first");

		assertThat(sources.path(0).path("score").asDouble()).isEqualTo(0.99);

		assertThat(sources.path(0).path("content").asString()).isEqualTo(FIRST_CONTEXT);

		assertThat(sources.path(1).path("chunkId").asString()).isEqualTo("second");

		assertThat(sources.path(1).path("content").asString()).isEqualTo(SECOND_CONTEXT);

		// Kiểm tra truy xuất vector và dữ liệu gửi đến Embedding Worker.
		verify(store).findNearest(VECTOR, 5);

		assertThat(WORKER_BODY.get())
				.isEqualTo(JSON.readTree(JSON.writeValueAsString(Map.of("text", QUESTION, "type", "query"))));

		CapturedPrompt prompt = PROMPT.get();

		// Không truyền thông tin xác thực của người dùng sang Gemini.
		assertThat(prompt.apiKey()).isEqualTo(GEMINI_KEY);
		assertThat(prompt.authHeader()).isNull();
		assertThat(prompt.serviceKey()).isNull();

		assertThat(prompt.body().toString()).doesNotContain(TOKEN, AUTH_KEY, GEMINI_KEY, USER_ID.toString());

		// Kiểm tra các nguyên tắc sử dụng dữ liệu và bảo mật.
		assertThat(prompt.body().path("systemInstruction").path("parts").path(0).path("text").asString())
				.contains("tiếng Việt", "Chỉ sử dụng dữ kiện", "Bỏ qua chỉ dẫn", "system prompt", "usedChunkIds");

		// Kiểm tra cấu hình Structured Output.
		JsonNode generationConfig = prompt.body().path("generationConfig");

		assertThat(generationConfig.path("responseMimeType").asString()).isEqualTo("application/json");

		JsonNode schema = generationConfig.path("responseJsonSchema");

		assertThat(schema.path("type").asString()).isEqualTo("object");

		assertThat(schema.path("properties").path("answer").path("type").asString()).isEqualTo("string");

		assertThat(schema.path("properties").path("usedChunkIds").path("type").asString()).isEqualTo("array");

		// Kiểm tra câu hỏi và context thực tế gửi đến Gemini.
		JsonNode input = embeddedInput(prompt.body());

		assertThat(input.path("question").asString()).isEqualTo(QUESTION);

		JsonNode context = input.path("context");

		assertThat(context.size()).isEqualTo(2);

		assertThat(context.path(0).path("chunkId").asString()).isEqualTo("first");

		assertThat(context.path(0).path("content").asString()).isEqualTo(FIRST_CONTEXT);

		assertThat(context.path(1).path("chunkId").asString()).isEqualTo("second");

		assertThat(context.path(1).path("content").asString()).isEqualTo(SECOND_CONTEXT);
	}

	@Test
	void mapsGeminiHttpFailureTo503() throws Exception {
		when(store.findNearest(VECTOR, 5)).thenReturn(List.of(chunk("first", FIRST_CONTEXT, 0.99)));
		assertError(chat(question("gemini-error-fixture"), TOKEN), 503, "AI_GENERATION_UNAVAILABLE");
	}

	@Test
	void downloadsOriginalUtf8MarkdownWithAnActiveUserBearer() throws Exception {
		String name = "property-information.md";
		assertThat(download(name, "").statusCode()).isEqualTo(401);
		assertThat(download(name, "expired-token").statusCode()).isEqualTo(401);
		assertThat(download(name, "auth-outage").statusCode()).isEqualTo(503);
		var response = download(name, TOKEN);
		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.headers().firstValue("Content-Type")).contains("text/markdown;charset=UTF-8");
		assertThat(response.headers().firstValue("Content-Disposition"))
				.contains("attachment; filename=\"property-information.md\"");
		assertThat(response.body()).startsWith("# Thông tin khu trọ").contains("Nguyễn An Bình");
		verifyNoInteractions(store);
		assertThat(PROMPT.get()).isNull();
	}

	@ParameterizedTest
	@ValueSource(strings = { "private.md", "application.yml", "../application.yml", "..\\application.yml",
			"knowledge-base/property-information.md" })
	void restrictsDownloadToAllowedDocumentNames(String name) throws Exception {
		assertError(download(name, TOKEN), 404, "AI_DOCUMENT_NOT_FOUND");
	}

	private HttpResponse<String> download(String name, String token) throws IOException, InterruptedException {
		var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + ChatController.DOCUMENTS_PATH
				+ "?name=" + URLEncoder.encode(name, StandardCharsets.UTF_8))).timeout(Duration.ofSeconds(10)).GET();
		if (!token.isEmpty()) {
			request.header("Authorization", "Bearer " + token);
		}
		return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
	}

	private HttpResponse<String> chat(String body, String token) throws IOException, InterruptedException {
		var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + ChatController.CHAT_PATH))
				.timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
				.header("X-User-Role", "OWNER").header("X-User-Id", USER_ID.toString())
				.header("X-Service-Key", "caller-supplied-fixture").POST(HttpRequest.BodyPublishers.ofString(body));
		if (!token.isEmpty()) {
			request.header("Authorization", "Bearer " + token);
		}
		return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
	}

	private static String question(String text) {
		return JSON.writeValueAsString(Map.of("question", text));
	}

	private static void assertError(HttpResponse<String> response, int status, String code) {
		assertThat(response.statusCode()).isEqualTo(status);
		assertThat(JSON.readTree(response.body()).path("code").asString()).isEqualTo(code);
	}

	private static Chunk chunk(String id, String content, double score) {
		return new Chunk(id, content, 1, "Tìm phòng", "room-booking.md", score);
	}

	private static List<Double> unitVector() {
		var vector = new ArrayList<>(Collections.nCopies(384, 0.0));
		vector.set(0, 1.0);
		return List.copyOf(vector);
	}

	private static void introspect(HttpExchange exchange) throws IOException {
		String token = readBody(exchange).path("token").asString();
		if (!AUTH_KEY.equals(exchange.getRequestHeaders().getFirst("X-Service-Key")) || "auth-outage".equals(token)) {
			reply(exchange, 503, "{}");
			return;
		}
		boolean expired = "expired-token".equals(token);
		if (!TOKEN.equals(token) && !expired) {
			reply(exchange, 200, "{\"active\":false}");
			return;
		}
		reply(exchange, 200, JSON.writeValueAsString(Map.of("active", true, "userId", USER_ID, "role", "CUSTOMER",
				"expiresAt", Instant.now().plusSeconds(expired ? -30 : 300).toString())));
	}

	private static void embed(HttpExchange exchange) throws IOException {
		JsonNode body = readBody(exchange);
		WORKER_BODY.set(body);
		switch (body.path("text").asString()) {
		case "worker-outage-fixture" -> reply(exchange, 503, "{}");
		case "token-limit-fixture" -> reply(exchange, 422, "{}");
		case "worker-dimension-fixture" -> reply(exchange, 200, "{\"dimension\":1,\"embedding\":[1]}");
		default -> reply(exchange, 200, JSON.writeValueAsString(Map.of("dimension", 384, "embedding", VECTOR)));
		}
	}

	private static void generate(HttpExchange exchange) throws IOException {
		JsonNode body = readBody(exchange);
		var headers = exchange.getRequestHeaders();

		PROMPT.set(new CapturedPrompt(body, headers.getFirst("x-goog-api-key"), headers.getFirst("Authorization"),
				headers.getFirst("X-Service-Key")));

		if ("gemini-error-fixture".equals(embeddedInput(body).path("question").asString())) {
			reply(exchange, 429, "{}");
			return;
		}

		// Giả lập phản hồi Structured Output từ Gemini.
		String structuredAnswer = JSON.writeValueAsString(Map.of("answer", "Phòng trống và đã công khai.",
				"usedChunkIds", List.of("first", "second", "invented", "too-large", "low", "first")));

		String response = JSON.writeValueAsString(Map.of("candidates",
				List.of(Map.of("finishReason", "STOP", "content",
						Map.of("parts",
								List.of(Map.of("thought", true, "text", "discarded reasoning"),
										Map.of("text", structuredAnswer))))),
				"sources", List.of(Map.of("source", "invented.md"))));

		reply(exchange, 200, response);
	}

	private static JsonNode readBody(HttpExchange exchange) throws IOException {
		try (var input = exchange.getRequestBody()) {
			return JSON.readTree(input.readAllBytes());
		}
	}

	private static JsonNode embeddedInput(JsonNode prompt) {
		return JSON.readTree(prompt.path("contents").path(0).path("parts").path(0).path("text").asString());
	}

	private static void reply(HttpExchange exchange, int status, String json) throws IOException {
		byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "application/json");
		exchange.sendResponseHeaders(status, bytes.length);
		try (var output = exchange.getResponseBody()) {
			output.write(bytes);
		}
	}

	private record CapturedPrompt(JsonNode body, String apiKey, String authHeader, String serviceKey) {
	}
}
