package com.argha.telestore.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.Sort.Direction;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.PartialIndexFilter;
import org.springframework.data.mongodb.core.query.Criteria;

import com.argha.telestore.entity.Folder;
import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.SharedActivity;

@Configuration
public class LibraryConfig {
    @Bean
    public InitializingBean libraryIndexes(MongoTemplate db) {
        return () -> {
            db.indexOps(SharedActivity.class).createIndex(new Index()
                    .on("userId", Direction.ASC).on("starred", Direction.ASC));
            db.indexOps(SharedActivity.class).createIndex(new Index()
                    .on("userId", Direction.ASC).on("lastOpenedAt", Direction.DESC).on("_id", Direction.DESC));
            for (Class<?> type : new Class<?>[] { Folder.class, Media.class }) {
                db.indexOps(type).createIndex(new Index()
                        .on("userId", Direction.ASC).on("trashId", Direction.ASC)
                        .on("lastOpenedAt", Direction.DESC).on("_id", Direction.DESC)
                        .partial(PartialIndexFilter.of(Criteria.where("lastOpenedAt").exists(true))));
                db.indexOps(type).createIndex(new Index()
                        .on("userId", Direction.ASC).on("trashId", Direction.ASC)
                        .on("starred", Direction.ASC)
                        .partial(PartialIndexFilter.of(Criteria.where("starred").is(true))));
            }
        };
    }
}
