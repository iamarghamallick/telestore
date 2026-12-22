package com.argha.telestore.service.impl;

import com.argha.telestore.dto.telegram.TelegramMessage;
import com.argha.telestore.dto.telegram.TelegramDocument;
import com.argha.telestore.dto.telegram.TelegramFile;
import com.argha.telestore.dto.telegram.TelegramResponse;
import com.argha.telestore.entity.TelegramMedia;
import com.argha.telestore.entity.Media;
import com.argha.telestore.service.TelegramService;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
public class TelegramServiceImpl implements TelegramService {

    private final RestClient telegramClient;
    private final RestClient telegramFileClient;
    private final String chatId;

    public TelegramServiceImpl(@Qualifier("telegramRestClient") RestClient telegramClient,
            @Qualifier("telegramFileClient") RestClient telegramFileClient,
            @Value("${telegram.chat-id}") String chatId) {

        this.telegramClient = telegramClient;
        this.telegramFileClient = telegramFileClient;
        this.chatId = chatId;
    }

    public JsonNode getBotInfo() {
        return telegramClient.get().uri("/getMe").retrieve().body(JsonNode.class);
    }

    // Telegram may retain messages older than 48 hours. Only attempt deletion for messages
    // from our configured storage chat, after the corresponding database deletion commits.
    public void removeMessages(List<Media> candidates) {
        List<Long> ids = candidates.stream().map(Media::getMedia).filter(Objects::nonNull)
                .filter(pointer -> chatId.equals(String.valueOf(pointer.getChatId())))
                .map(TelegramMedia::getMessageId).filter(Objects::nonNull).distinct().toList();
        for (int start = 0; start < ids.size(); start += 100) {
            try {
                telegramClient.post().uri("/deleteMessages")
                        .body(Map.of("chat_id", chatId, "message_ids", ids.subList(start, Math.min(start + 100, ids.size()))))
                        .retrieve().toBodilessEntity();
            } catch (org.springframework.web.client.RestClientException ex) {
                // Avoid logging the request URL, which includes the bot token.
                System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                        "Telegram could not remove a batch of messages after permanent deletion");
            }
        }
    }

    public TelegramMedia uploadDocument(MultipartFile file)
            throws IOException {

        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("File is empty");
        }

        String filename = file.getOriginalFilename();

        if (filename == null || filename.isBlank()) {
            filename = "file";
        }

        byte[] fileBytes = file.getBytes();

        String finalFilename = filename;
        ByteArrayResource resource = new ByteArrayResource(fileBytes) {

            @Override
            public String getFilename() {
                return finalFilename;
            }
        };

        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();

        body.add("chat_id", chatId);
        // Keep the original drive file even when Telegram recognizes the media format.
        body.add("disable_content_type_detection", "true");
        body.add("document", resource);

        TelegramResponse<TelegramMessage> response = telegramClient
                .post()
                .uri("/sendDocument")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(body)
                .retrieve()
                .body(
                        new ParameterizedTypeReference<TelegramResponse<TelegramMessage>>() {
                        });

        if (response == null || !response.isOk() || response.getResult() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Telegram did not confirm the upload.");
        }
        TelegramMessage message = response.getResult();
        TelegramDocument attachment = message.getDocument();
        if (message.getMessageId() == null || attachment == null
                || !StringUtils.hasText(attachment.getFileId())
                || !StringUtils.hasText(attachment.getFileUniqueId())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Telegram returned incomplete file information. The upload could not be saved.");
        }
        return new TelegramMedia(Long.parseLong(chatId), message.getMessageId(),
                attachment.getFileId(), attachment.getFileUniqueId());
    }

    public TelegramFile getFile(String fileId) {

        TelegramResponse<TelegramFile> response = telegramClient
                .get()
                .uri(uriBuilder -> uriBuilder
                        .path("/getFile")
                        .queryParam("file_id", fileId)
                        .build())
                .retrieve()
                .body(
                        new ParameterizedTypeReference<TelegramResponse<TelegramFile>>() {
                        });

        if (response == null || !response.isOk()) {
            throw new RuntimeException(
                    "Failed to get Telegram file information");
        }

        if (response.getResult() == null) {
            throw new RuntimeException(
                    "Telegram returned no file information");
        }

        return response.getResult();
    }

    public byte[] downloadFile(String filePath) {

        return telegramFileClient
                .get()
                .uri("/" + filePath)
                .retrieve()
                .body(byte[].class);
    }
}
