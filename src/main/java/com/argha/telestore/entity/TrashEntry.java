package com.argha.telestore.entity;

import java.time.Instant;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

// One entry per deletion, even for a whole folder tree. Re-trashing creates a new ID.
@Document("trash")
public record TrashEntry(@Id String id, String userId, String itemId, String kind, String name,
                         String parentId, Long size, Instant deletedAt, Instant expiresAt) {
}
