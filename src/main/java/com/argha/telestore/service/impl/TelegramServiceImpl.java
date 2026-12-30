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
    @org.springframework.beans.factory.annotation.Value("${telegram.local-files-root:}")
    private String localRoot = "";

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
        List<Long> ids = candidates.stream().flatMap(Media::documents).filter(Objects::nonNull)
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

    // The batch API skips missing messages. A vault move needs per-message confirmation.
    public boolean deleteOriginal(Long chat, Long message) {
        if (chat == null || message == null || !chatId.equals(chat.toString())) return false;
        try {
            JsonNode reply = telegramClient.post().uri("/deleteMessage")
                    .body(Map.of("chat_id", chatId, "message_id", message))
                    .retrieve().body(JsonNode.class);
            return reply != null && reply.path("ok").asBoolean() && reply.path("result").asBoolean();
        } catch (org.springframework.web.client.RestClientException ex) {
            // The URL includes a bot token. Keep the cleanup record and never log the URL.
            return false;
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

        return uploadBytes(filename,file.getBytes());
    }

    public TelegramMedia uploadBytes(String filename,byte[] fileBytes) {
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

    // A storage gateway may ignore Range. Skip on its stream without buffering the entire document.
    public byte[] downloadPart(String path,long offset,int length,long total) {
        if(!localRoot.isBlank() && java.nio.file.Path.of(path).isAbsolute())
            return localBytes(path,offset,length,total);
        long end=offset+length-1;
        return telegramFileClient.get().uri("/"+path)
                .header("Range","bytes="+offset+"-"+end)
                .exchange((request,response)->{
                    int status=response.getStatusCode().value();
                    var input=response.getBody();
                    if(status==206) {
                        String expected="bytes "+offset+"-"+end+"/"+total;
                        if(!expected.equals(response.getHeaders().getFirst("Content-Range")))
                            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
                    } else if(status==200) {
                        long actual=response.getHeaders().getContentLength();
                        if(actual>=0 && actual!=total) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
                        input.skipNBytes(offset);
                    } else throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
                    byte[] result=input.readNBytes(length);
                    if(result.length!=length || ((status==206 || end+1==total) && input.read()!=-1))
                        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
                    return result;
                });
    }

    private byte[] localBytes(String path,long offset,int length,long total) {
        try {
            var root=java.nio.file.Path.of(localRoot).toRealPath();
            var file=java.nio.file.Path.of(path).toRealPath();
            if(!file.startsWith(root) || !java.nio.file.Files.isRegularFile(file))
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
            try(var input=java.nio.channels.FileChannel.open(file,java.nio.file.StandardOpenOption.READ)) {
                if(total>=0 && input.size()!=total) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
                if(length<0) {
                    if(input.size()>20_000_000) throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE);
                    length=(int)input.size();
                }
                input.position(offset);
                var data=java.nio.ByteBuffer.allocate(length);
                while(data.hasRemaining()) if(input.read(data)<0) throw new java.io.EOFException();
                return data.array();
            }
        } catch(IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        }
    }

    public byte[] downloadFile(String filePath) {
        if(!localRoot.isBlank() && java.nio.file.Path.of(filePath).isAbsolute())
            return localBytes(filePath,0,-1,-1);

        return telegramFileClient
                .get()
                .uri("/" + filePath)
                .retrieve()
                .body(byte[].class);
    }
}
