package com.argha.telestore.entity;

import java.time.Instant;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

// A private reference, never a grant. No owner metadata or link credentials are copied here.
@Document("sharedActivity")
public record SharedActivity(@Id String id, String userId, String kind, String itemId,
        boolean starred, Instant lastOpenedAt) {
    public static String key(String userId, String kind, String itemId) {
        return userId + ":" + kind + ":" + itemId;
    }
}
