package com.argha.telestore.service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.BulkOperations.BulkMode;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.argha.telestore.entity.Folder;
import com.argha.telestore.entity.Media;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

@Service
public class LibraryService {
    private final MongoTemplate db;
    private final Clock clock;

    public LibraryService(MongoTemplate db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    public static Criteria filter(String section) {
        return switch (section) {
            case "starred" -> where("starred").is(true);
            case "recent" -> where("lastOpenedAt").ne(null);
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown library view");
        };
    }

    private static Query active(String userId) {
        return query(where("userId").is(userId).and("trashId").is(null));
    }

    public List<Folder> folders(String userId, String section) {
        Query q = active(userId).addCriteria(filter(section));
        if ("recent".equals(section)) {
            q.with(Sort.by(Sort.Direction.DESC, "lastOpenedAt", "_id")).limit(60);
        } else {
            q.with(Sort.by("name", "_id"));
        }
        return db.find(q, Folder.class);
    }

    public void star(String userId, String kind, String id, boolean starred) {
        change(userId, kind, id, new Update().set("starred", starred));
    }

    public void opened(String userId, String kind, String id) {
        // Monotonic even if requests arrive at the database out of order.
        change(userId, kind, id, new Update().max("lastOpenedAt", clock.instant()));
    }

    private void change(String userId, String kind, String id, Update update) {
        Class<?> type = switch (kind) {
            case "file" -> Media.class;
            case "folder" -> Folder.class;
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown item type");
        };
        Query q = active(userId).addCriteria(where("_id").is(id));
        if (db.updateFirst(q, update, type).getMatchedCount() == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Item unavailable");
        }
    }

    // Old browsers only kept an ordered list of IDs. Backfill missing fields behind
    // existing history and never undo an explicit unstar, even on a second device.
    public void importLegacy(String userId, String account, List<String> stars, List<String> recent) {
        if (!userId.equals(account)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Account changed");
        }
        backfill(userId, "file:", Media.class, stars, recent);
        backfill(userId, "folder:", Folder.class, stars, recent);
    }

    private void backfill(String userId, String prefix, Class<?> type, List<String> stars, List<String> recent) {
        var ids = stars.stream().filter(key -> key.startsWith(prefix))
                .map(key -> key.substring(prefix.length())).toList();
        if (!ids.isEmpty()) {
            Query missing = active(userId).addCriteria(where("_id").in(ids).and("starred").is(null));
            db.updateMulti(missing, new Update().set("starred", true), type);
        }

        var history = recent.stream().filter(key -> key.startsWith(prefix)).distinct().toList();
        if (history.isEmpty()) return;
        Query oldest = active(userId).addCriteria(filter("recent"))
                .with(Sort.by("lastOpenedAt")).limit(1);
        oldest.fields().include("lastOpenedAt");
        Object first = db.findOne(oldest, type);
        Instant before = first instanceof Folder folder ? folder.getLastOpenedAt()
                : first instanceof Media file ? file.getLastOpenedAt() : clock.instant();
        var batch = db.bulkOps(BulkMode.UNORDERED, type);
        for (String key : history) {
            String id = key.substring(prefix.length());
            before = before.minusMillis(1);
            Query missing = active(userId).addCriteria(where("_id").is(id).and("lastOpenedAt").is(null));
            batch.updateOne(missing, new Update().set("lastOpenedAt", before));
        }
        batch.execute();
    }
}
