package com.argha.telestore;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import com.argha.telestore.entity.TelegramMedia;
import com.argha.telestore.service.impl.TelegramServiceImpl;

class TelegramUploadTest {
    private MockRestServiceServer server;
    private TelegramServiceImpl telegram;

    @BeforeEach
    void setUp() {
        var builder = RestClient.builder().baseUrl("https://telegram.test");
        server = MockRestServiceServer.bindTo(builder).build();
        var client = builder.build();
        telegram = new TelegramServiceImpl(client, client, "-1001234567890");
    }

    @ParameterizedTest
    @CsvSource({
        "audio,track.2026.mp3,audio/mpeg",
        "video,clip.2026.mp4,video/mp4",
        "document,clip.2026.mp4,video/mp4",
        "document,track.2026.mp3,audio/mpeg",
        "document,notes.pdf,application/pdf"
    })
    void readsUploadFileIds(String field, String name, String type) throws Exception {
        String response = """
                {"ok":true,"result":{"message_id":321,"date":1700000000,
                  "chat":{"id":-1001234567890},"%s":{"file_id":"original","file_unique_id":"unique",
                  "file_name":"%s","mime_type":"%s","duration":45,"file_size":3,
                  "thumbnail":{"file_id":"thumbnail","file_unique_id":"thumb"}}}}
                """.formatted(field, name, type);
        server.expect(requestTo("https://telegram.test/sendDocument")).andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(response, MediaType.APPLICATION_JSON));

        var result = telegram.uploadDocument(new MockMultipartFile("file", name, type, new byte[]{1, 2, 3}));
        assertEquals(new TelegramMedia(-1001234567890L, 321L, "original", "unique"), result);
        server.verify();
    }

    @Test
    void asksTelegramToKeepTheOriginalDocument() throws Exception {
        server.expect(requestTo("https://telegram.test/sendDocument"))
                .andExpect(request -> {
                    String body = ((MockClientHttpRequest) request).getBodyAsString();
                    assertTrue(body.contains("name=\"document\"; filename=\"movie.mp4\""));
                    assertTrue(body.contains("name=\"disable_content_type_detection\""));
                    assertTrue(body.contains("\r\n\r\ntrue\r\n"));
                })
                .andRespond(withSuccess("""
                        {"ok":true,"result":{"message_id":2,"document":{"file_id":"stored","file_unique_id":"u"}}}
                        """, MediaType.APPLICATION_JSON));
        telegram.uploadDocument(new MockMultipartFile("file", "movie.mp4", "video/mp4", new byte[]{1}));
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"message_id\":123}",
        "{\"message_id\":123,\"audio\":{\"file_id\":\"  \",\"file_unique_id\":\"u\"}}",
        "{\"message_id\":123,\"video\":{\"file_id\":\"id\"}}",
        "{\"document\":{\"file_id\":\"id\",\"file_unique_id\":\"u\"}}"
    })
    void rejectsIncompletePointers(String result) {
        server.expect(requestTo("https://telegram.test/sendDocument"))
                .andRespond(withSuccess("{\"ok\":true,\"result\":" + result + "}", MediaType.APPLICATION_JSON));
        var file = new MockMultipartFile("file", "track.mp3", "audio/mpeg", new byte[]{1});
        var error = assertThrows(ResponseStatusException.class, () -> telegram.uploadDocument(file));
        assertEquals(HttpStatus.BAD_GATEWAY, error.getStatusCode());
        server.verify();
    }
}
