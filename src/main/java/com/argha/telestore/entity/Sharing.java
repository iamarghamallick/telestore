package com.argha.telestore.entity;

import java.time.Instant;
import java.util.List;

// Embedded on the resource so that deletion and TTL cleanup remove grants as well.
public record Sharing(List<Person> people, Link link) {
    public enum Role { VIEWER, EDITOR }
    public record Person(String userId, String email, Role role, Instant sharedAt) {}
    public record Link(String token, Role role) {}
    public static final Sharing RESTRICTED = new Sharing(List.of(), null);

    public Person recipient(String userId) {
        return people.stream().filter(p -> p.userId().equals(userId)).findFirst().orElse(null);
    }
}
