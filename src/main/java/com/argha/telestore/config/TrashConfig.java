package com.argha.telestore.config;

import java.time.Clock;
import java.time.Duration;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.Sort.Direction;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;

import com.argha.telestore.entity.Folder;
import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.TrashEntry;

@Configuration
public class TrashConfig {
    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    // Install TTL indexes even if Spring's automatic index creation is disabled.
    // Active documents have no expiry date. Restore unsets the TTL field in the same transaction.
    @Bean
    public InitializingBean trashIndexes(MongoTemplate db) {
        return () -> {
            for (Class<?> type : new Class<?>[] { Folder.class, Media.class }) {
                db.indexOps(type).createIndex(new Index().on("trashExpiresAt", Direction.ASC).expire(Duration.ZERO));
                db.indexOps(type).createIndex(new Index().on("userId", Direction.ASC).on("trashId", Direction.ASC));
            }
            db.indexOps(TrashEntry.class).createIndex(new Index().on("expiresAt", Direction.ASC).expire(Duration.ZERO));
            db.indexOps(TrashEntry.class).createIndex(new Index().on("userId", Direction.ASC).on("deletedAt", Direction.DESC));
        };
    }
}
