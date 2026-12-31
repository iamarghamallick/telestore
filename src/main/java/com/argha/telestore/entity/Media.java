package com.argha.telestore.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import org.springframework.data.annotation.AccessType;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

@Builder
@Data
@NoArgsConstructor
@AllArgsConstructor
@Document
@AccessType(AccessType.Type.FIELD)
public class Media {

    @Id
    private String id;

    private String userId;

    // Missing on older documents. Explicit false takes precedence over a browser import.
    private Boolean starred;
    private Instant lastOpenedAt;

    private String trashId;
    private Instant trashExpiresAt;

    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    private Sharing sharing;

    @Builder.Default
    private String folderId = null;
    private String filename;
    private MediaType mediaType;
    private String mimeType;
    private Long size;
    private String extension;
    private TelegramMedia media;

    // Absent for standard files. Plaintext names and MIME types never enter this record.
    public record Encryption(String keyId, String fileId, String metadata, String wrappedKey) {}
    private Encryption encryption;

    @com.fasterxml.jackson.annotation.JsonIgnore
    private Boolean standardUpload;

    @com.fasterxml.jackson.annotation.JsonIgnore
    private Instant versionCreated;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String versionAuthor;

    public record EncryptedGrant(String grantId, String recipient, String email, String keyBox,
                                 String bundle, String tokenHash, String ownerBox, String role,
                                 Instant expiresAt, java.util.Map<String,String> members) {}

    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    private java.util.Map<String,String> encryptedAliases;

    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    private java.util.Map<String,String> encryptedFolderKeys;


    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    private java.util.List<EncryptedGrant> encryptedGrants;

    // Removed with its parent. Never inline thumbnails in Drive or sharing responses.
    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    private byte[] encryptedThumbnail;

    // The first part stays in media so single-document Drive records remain compatible.
    @com.fasterxml.jackson.annotation.JsonIgnore
    private java.util.List<TelegramMedia> additionalParts;

    public java.util.stream.Stream<TelegramMedia> documents() {
        return java.util.stream.Stream.concat(java.util.stream.Stream.ofNullable(media),
                additionalParts == null ? java.util.stream.Stream.empty() : additionalParts.stream());
    }

    @CreatedDate
    private Instant createdAt;

    @LastModifiedDate
    private Instant updatedAt;
}
