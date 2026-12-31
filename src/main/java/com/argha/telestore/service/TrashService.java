package com.argha.telestore.service;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.argha.telestore.entity.Folder;
import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.TrashEntry;
import com.argha.telestore.repository.FolderRepository;
import com.argha.telestore.repository.MediaRepository;
import com.argha.telestore.service.impl.TelegramServiceImpl;

@Service
public class TrashService {
    private static final Duration RETENTION = Duration.ofDays(30);
    private final MongoTemplate db;
    private final DriveTransactions transactions;
    private final FolderRepository folders;
    private final MediaRepository files;
    private final TelegramServiceImpl telegram;
    private final Clock clock;

    public TrashService(MongoTemplate db, DriveTransactions transactions, FolderRepository folders,
            MediaRepository files, TelegramServiceImpl telegram, Clock clock) {
        this.db = db;
        this.transactions = transactions;
        this.folders = folders;
        this.files = files;
        this.telegram = telegram;
        this.clock = clock;
    }

    public record Restored(String name, String parentId) {}

    public List<TrashEntry> list(String userId) {
        // The TTL monitor runs asynchronously. Never offer expired entries for restore.
        return db.find(available(userId).with(Sort.by(Sort.Direction.DESC, "deletedAt", "_id")), TrashEntry.class);
    }

    public void moveFile(String userId, String id) {
        transactions.write(() -> {
            Media file = files.findByUserIdAndIdAndTrashIdIsNull(userId, id).orElseThrow(TrashService::missing);
            TrashEntry entry = entry(userId, file.getId(), "file", file.getFilename(), file.getFolderId(), file.getSize());
            Query active = query(where("userId").is(userId).and("_id").is(file.getId()).and("trashId").is(null));
            if (db.updateFirst(active, mark(entry), Media.class).getMatchedCount() != 1) throw missing();
            return db.insert(entry);
        });
    }

    public void moveFolder(String userId, String id) {
        transactions.write(() -> {
            Folder root = folders.findByUserIdAndIdAndTrashIdIsNull(userId, id).orElseThrow(TrashService::missing);
            TrashEntry entry = entry(userId, root.getId(), "folder", root.getName(), root.getParentFolderId(), null);
            Set<String> ids = subtree(userId, root.getId());
            Query tree = query(where("userId").is(userId).and("trashId").is(null).and("_id").in(ids));
            if (db.updateMulti(tree, mark(entry), Folder.class).getMatchedCount() != ids.size()) throw missing();
            Query contents = query(where("userId").is(userId).and("trashId").is(null).and("folderId").in(ids));
            db.updateMulti(contents, mark(entry), Media.class);
            return db.insert(entry);
        });
    }

    private Set<String> subtree(String userId, String root) {
        Query active = query(where("userId").is(userId).and("trashId").is(null));
        active.fields().include("_id", "parentFolderId");
        var children = new HashMap<String, List<String>>();
        for (Folder folder : db.find(active, Folder.class)) {
            children.computeIfAbsent(folder.getParentFolderId(), key -> new ArrayList<>()).add(folder.getId());
        }
        var pending = new ArrayDeque<String>();
        var ids = new HashSet<String>();
        pending.add(root);
        while (!pending.isEmpty()) {
            String current = pending.remove();
            if (ids.add(current)) pending.addAll(children.getOrDefault(current, List.of()));
        }
        return ids;
    }

    public Restored restore(String userId, String id) {
        return transactions.write(() -> {
            TrashEntry entry = claim(userId, id);
            // A separately trashed parent may already have been permanently removed.
            String parent = transactions.touchParent(userId, entry.parentId()) ? entry.parentId() : null;
            String name = entry.name();
            boolean folder = entry.kind().equals("folder");
            Update root = new Update().set(folder ? "parentFolderId" : "folderId", parent);
            if (folder) {
                for (int n = 1; folders.existsByUserIdAndParentFolderIdAndNameAndTrashIdIsNull(userId, parent, name); n++) {
                    name = entry.name() + (n == 1 ? " (restored)" : " (restored " + n + ")");
                }
                root.set("name", name);
            }
            Query target = batch(userId, id).addCriteria(where("_id").is(entry.itemId()));
            if (db.updateFirst(target, root, folder ? Folder.class : Media.class).getMatchedCount() != 1)
                throw missing();

            Update clear = new Update().unset("trashId").unset("trashExpiresAt");
            if (folder) db.updateMulti(batch(userId, id), clear, Folder.class);
            db.updateMulti(batch(userId, id), clear, Media.class);
            return new Restored(name, parent);
        });
    }

    public void deleteForever(String userId, String id) {
        List<Media> recent = transactions.write(() -> {
            TrashEntry entry = claim(userId, id);
            // Only recent messages are eligible for removal through Telegram's Bot API.
            Query eligible = batch(userId, id).addCriteria(where("createdAt").gt(clock.instant().minus(Duration.ofDays(2))));
            eligible.fields().include("media.chatId", "media.messageId", "additionalParts.chatId", "additionalParts.messageId");
            List<Media> candidates = new java.util.ArrayList<>(db.find(eligible, Media.class));
            Query encrypted = batch(userId,id).addCriteria(where("encryption").ne(null));
            encrypted.fields().include("_id");
            var files = db.find(encrypted, Media.class).stream().map(Media::getId).toList();
            var history = EncryptedHistory.purge(db,userId,files);
            if (!history.isEmpty()) candidates.add(Media.builder().additionalParts(history).build());
            if (entry.kind().equals("folder")) {
                var folders = db.find(batch(userId,id), Folder.class).stream().map(Folder::getId).toList();
                db.remove(query(where("owner").is(userId).and("folders").in(folders)),EncryptedHistory.Event.class);
            }
            db.remove(batch(userId, id), Media.class);
            if (entry.kind().equals("folder")) db.remove(batch(userId, id), Folder.class);
            return candidates;
        });
        // An aborted database transaction must never delete the underlying messages.
        telegram.removeMessages(recent);
    }

    private TrashEntry entry(String userId, String itemId, String kind, String name, String parent, Long size) {
        Instant deleted = clock.instant();
        return new TrashEntry(UUID.randomUUID().toString(), userId, itemId, kind, name, parent,
                size, deleted, deleted.plus(RETENTION));
    }

    private Update mark(TrashEntry entry) {
        return new Update().set("trashId", entry.id()).set("trashExpiresAt", entry.expiresAt());
    }

    private Query available(String userId) {
        return query(where("userId").is(userId).and("expiresAt").gt(clock.instant()));
    }

    private TrashEntry claim(String userId, String id) {
        TrashEntry entry = db.findAndRemove(available(userId).addCriteria(where("_id").is(id)), TrashEntry.class);
        if (entry == null) throw missing();
        return entry;
    }

    private Query batch(String userId, String id) {
        return query(where("userId").is(userId).and("trashId").is(id));
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Item no longer available");
    }
}
