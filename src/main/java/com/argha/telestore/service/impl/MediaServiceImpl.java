package com.argha.telestore.service.impl;

import com.argha.telestore.dto.media.UpdateMediaRequest;
import com.argha.telestore.dto.telegram.TelegramFile;
import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.MediaType;
import com.argha.telestore.entity.TelegramMedia;
import com.argha.telestore.exception.FolderNotFoundException;
import com.argha.telestore.repository.MediaRepository;
import com.argha.telestore.service.MediaService;
import com.argha.telestore.service.LibraryService;
import com.argha.telestore.service.TrashService;
import com.argha.telestore.service.DriveTransactions;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;

@Service
public class MediaServiceImpl implements MediaService {

    private final MediaRepository mediaRepo;
    private final MongoTemplate mongoTemplate;
    private final TelegramServiceImpl telegramService;
    private final FolderServiceImpl folderService;
    private final TrashService trash;
    private final DriveTransactions transactions;

    public MediaServiceImpl(MediaRepository mediaRepo, MongoTemplate mongoTemplate, TelegramServiceImpl telegramService,
            FolderServiceImpl folderService, TrashService trash, DriveTransactions transactions) {
        this.trash = trash;
        this.transactions = transactions;
        this.mediaRepo = mediaRepo;
        this.mongoTemplate = mongoTemplate;
        this.telegramService = telegramService;
        this.folderService = folderService;
    }

    public Media upload(String userId, MultipartFile file, String folderId) throws IOException {

        if (!folderService.existFolder(userId, folderId)) throw new FolderNotFoundException("Folder not found");
        Media media = prepareUpload(userId, file, folderId);
        return transactions.write(() -> {
            // An upload that finished after its destination was trashed stays in My Drive.
            media.setFolderId(transactions.touchParent(userId, folderId) ? folderId : null);
            return mediaRepo.save(media);
        });
    }

    // Perform the external upload outside transactions. Shared writes recheck permission
    // in the transaction before attaching the returned file to the owner's drive.
    public Media prepareUpload(String userId, MultipartFile file, String folderId) throws IOException {
        // Keep each new Drive document downloadable through the hosted Bot API.
        int chunk=com.argha.telestore.service.VaultChunks.CHUNK;
        var docs=new java.util.ArrayList<TelegramMedia>();
        // Empty files have metadata but no Telegram document, like empty decrypted files.
        if(file.getSize()>0 && file.getSize()<=20_000_000) docs.add(telegramService.uploadDocument(file));
        else if(file.getSize()>20_000_000) {
            if(file.getSize()>(long)chunk*16384) throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE);
            try(var input=file.getInputStream()) {
                long remaining=file.getSize();
                while(remaining>0) {
                    int size=(int)Math.min(remaining,chunk);
                    byte[] bytes=input.readNBytes(size);
                    if(bytes.length!=size) throw new java.io.EOFException();
                    docs.add(telegramService.uploadBytes("drive.bin",bytes));
                    remaining-=size;
                }
            } catch(IOException | RuntimeException e) {
                telegramService.removeMessages(docs.stream().map(d->Media.builder().media(d).build()).toList());
                throw e;
            }
        }

        Media media = new Media();

        media.setUserId(userId);
        media.setFilename(file.getOriginalFilename());
        media.setFolderId(folderId);
        media.setMimeType(file.getContentType());
        media.setSize(file.getSize());
        media.setExtension(getExtension(file.getOriginalFilename()));
        media.setMediaType(determineMediaType(file.getContentType()));
        if(!docs.isEmpty())media.setMedia(docs.getFirst());
        if(docs.size()>1) media.setAdditionalParts(List.copyOf(docs.subList(1,docs.size())));
        media.setCreatedAt(Instant.now());
        media.setUpdatedAt(Instant.now());

        return media;
    }

    public List<Media> getAllMedia(String userId) {
        return mediaRepo.findAllByUserIdAndTrashIdIsNull(userId);
    }

    public Media getById(String userId, String id) {
        return mediaRepo.findByUserIdAndIdAndTrashIdIsNull(userId, id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "File not found"));
    }

    public byte[] download(String userId, String mediaId) {

        Media media = getById(userId, mediaId);

        if (media.getEncryption()!=null) throw new ResponseStatusException(HttpStatus.CONFLICT);
        if (media.getAdditionalParts() != null || Long.valueOf(0).equals(media.getSize())) {
            if (media.getSize() > 20_000_000) throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE);
            var out = new java.io.ByteArrayOutputStream();
            try { writeContent(media, out); }
            catch (IOException error) { throw new ResponseStatusException(HttpStatus.BAD_GATEWAY); }
            return out.toByteArray();
        }
        TelegramMedia telegramMedia = media.getMedia();

        if (telegramMedia == null ||
                telegramMedia.getFileId() == null) {

            throw new RuntimeException(
                    "Telegram file information not found");
        }

        // Step 1: Get current file path from Telegram
        TelegramFile telegramFile = telegramService.getFile(
                telegramMedia.getFileId());

        if (telegramFile.getFilePath() == null) {
            throw new RuntimeException(
                    "Telegram file path not found");
        }

        // Step 2: Download actual file
        return telegramService.downloadFile(telegramFile.getFilePath());
    }

    public void writeContent(Media file, java.io.OutputStream output) throws IOException {
        if (file.getEncryption()!=null) throw new ResponseStatusException(HttpStatus.CONFLICT);
        long remaining = file.getSize();
        for (var it = file.documents().iterator(); it.hasNext();) {
            var remote = telegramService.getFile(it.next().getFileId());
            if(file.getAdditionalParts()==null && remaining>20_000_000) {
                while(remaining>0) {
                    int length=(int)Math.min(remaining,com.argha.telestore.service.VaultChunks.CHUNK);
                    output.write(telegramService.downloadPart(remote.getFilePath(),file.getSize()-remaining,length,file.getSize()));
                    remaining-=length;
                }
                continue;
            }
            byte[] data = telegramService.downloadFile(remote.getFilePath());
            if (data == null || data.length > remaining) throw new IOException("Invalid Drive part");
            output.write(data);
            remaining -= data.length;
        }
        if (remaining != 0) throw new IOException("Incomplete Drive file");
    }

    public void deleteFile(String userId, String id) {
        trash.moveFile(userId, id);
    }

    public Media updateMedia(String userId, String id, UpdateMediaRequest request) {
        return transactions.write(() -> update(userId, id, request));
    }

    private Media update(String userId, String id, UpdateMediaRequest request) {
        Media media = getById(userId, id);

        if (request.getFilename() != null) {
            if(media.getEncryption()!=null) throw new ResponseStatusException(HttpStatus.CONFLICT);
            media.setFilename(request.getFilename().concat(".").concat(media.getExtension()));
        }

        String folderId = request.getFolderId();
        transactions.requireParent(userId, folderId);

        media.setFolderId(folderId);
        media.setUpdatedAt(Instant.now());

        Media updatedMedia = mediaRepo.save(media);
        return updatedMedia;
    }

    public Page<Media> searchMedia(
            String userId,
            String q,
            String type,
            String folderId,
            boolean allFolders,
            int page,
            int size,
            String sortBy,
            String sortDir,
            String library) {

        Query query = new Query();

        // IMPORTANT: Only get media belonging to this user
        query.addCriteria(
                Criteria.where("userId")
                        .is(userId).and("trashId").is(null));

        // Search by name
        if (q != null && !q.isBlank()) {
            query.addCriteria(
                    Criteria.where("filename")
                            .regex(Pattern.quote(q), "i"));
        }

        // Filter by type
        if (type != null && !type.isBlank()) {
            query.addCriteria(
                    Criteria.where("mediaType").is(type));
        }

        // Library views span the entire drive, including nested items.
        if (library != null) {
            query.addCriteria(LibraryService.filter(library));
            if ("recent".equals(library)) {
                sortBy = "lastOpenedAt";
                sortDir = "desc";
            }
        } else if (folderId != null && !folderId.isBlank()) {
            query.addCriteria(
                    Criteria.where("folderId").is(folderId));
        } else if (!allFolders) {
            query.addCriteria(
                    Criteria.where("folderId").is(null));
        }

        // Total count before pagination
        long total = mongoTemplate.count(query, Media.class);

        // Sorting
        Sort.Direction direction = sortDir.equalsIgnoreCase("desc")
                ? Sort.Direction.DESC
                : Sort.Direction.ASC;

        query.with(Sort.by(direction, sortBy, "_id"));

        // Pagination
        Pageable pageable = PageRequest.of(page, size);

        query.with(pageable);

        // Fetch encrypted frames and chunk pointers only when a preview or download needs them.
        query.fields().exclude("encryptedThumbnail").exclude("additionalParts").exclude("encryptedGrants").exclude("encryptedAliases");
        List<Media> media = mongoTemplate.find(query, Media.class);

        return new PageImpl<>(
                media,
                pageable,
                total);
    }

    public static String getExtension(String filename) {

        if (filename == null || filename.isBlank()) {
            return "";
        }

        int index = filename.lastIndexOf(".");

        if (index == -1 || index == filename.length() - 1) {
            return "";
        }

        return filename
                .substring(index + 1)
                .toLowerCase();
    }

    public static MediaType determineMediaType(String contentType) {

        if (contentType == null) {
            return MediaType.OTHER;
        }

        if (contentType.startsWith("image/")) {
            return MediaType.IMAGE;
        }

        if (contentType.startsWith("video/")) {
            return MediaType.VIDEO;
        }

        if (contentType.startsWith("audio/")) {
            return MediaType.AUDIO;
        }

        if (contentType.equals("application/pdf")
                || contentType.startsWith("text/")
                || contentType.contains("document")
                || contentType.contains("zip")) {

            return MediaType.DOCUMENT;
        }

        return MediaType.OTHER;
    }
}
