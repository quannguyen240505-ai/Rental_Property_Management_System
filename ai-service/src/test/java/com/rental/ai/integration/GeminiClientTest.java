package com.rental.ai.integration;

import java.net.SocketTimeoutException;
import java.util.List;

import com.rental.ai.controller.ChatController;
import com.rental.ai.dto.Chunk;
import com.rental.ai.exception.AiException;
import com.rental.ai.service.RagAssistant;
import com.rental.ai.service.RagRetrieval;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class GeminiClientTest {
    private static final String MODEL = "gemini-test-flash-lite";
    private static final List<Chunk> CONTEXT = List.of(
            new Chunk("fixture", "Phòng đã công khai.", 1, "Tìm phòng", "room-booking.md", 0.98));
    private final RestClient.Builder http = RestClient.builder().baseUrl("http://gemini.test.invalid");
    private final MockRestServiceServer upstream = MockRestServiceServer.bindTo(http).build();

    @Test
    void reportsMissingKeyOrModelWithoutSendingRequest() {
        assertUnavailable(new GeminiClient(JsonMapper.builder().build(), http.build(), " ", MODEL),
                "AI_GENERATION_NOT_CONFIGURED");
        assertUnavailable(new GeminiClient(JsonMapper.builder().build(), http.build(), "fixture-key", ""),
                "AI_GENERATION_NOT_CONFIGURED");
        upstream.verify();
    }

    @Test
    void chatReturns503ForRelevantContextWithoutGeminiKey() throws Exception {
        String question = "Xem phòng ở đâu?";
        var retrieval = mock(RagRetrieval.class);
        when(retrieval.retrieve(question)).thenReturn(CONTEXT);
        var gemini = new GeminiClient(JsonMapper.builder().build(), http.build(), "", MODEL);
        var controller = new ChatController(new RagAssistant(retrieval, gemini));

        MockMvcBuilders.standaloneSetup(controller).build()
                .perform(post(ChatController.CHAT_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"Xem phòng ở đâu?\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AI_GENERATION_NOT_CONFIGURED"));
        upstream.verify();
    }

    @Test
    void mapsGeminiTimeoutTo503() {
        upstream.expect(requestTo("http://gemini.test.invalid/v1beta/models/" + MODEL + ":generateContent"))
                .andRespond(withException(new SocketTimeoutException("fixture timeout")));
        assertUnavailable(new GeminiClient(JsonMapper.builder().build(), http.build(), "fixture-key", MODEL),
                "AI_GENERATION_UNAVAILABLE");
        upstream.verify();
    }

    private static void assertUnavailable(GeminiClient client, String code) {
        assertThatThrownBy(() -> client.generate("Xem phòng ở đâu?", CONTEXT))
                .isInstanceOfSatisfying(AiException.class, error -> {
                    assertThat(error.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(error.code()).isEqualTo(code);
                });
    }
}
