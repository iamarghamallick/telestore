package com.argha.telestore.service;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;
import static org.springframework.http.HttpStatus.*;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.data.domain.Sort.Direction;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import com.argha.telestore.entity.Folder;
import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.MediaType;
import com.argha.telestore.entity.SharedActivity;
import com.argha.telestore.entity.Sharing;
import com.argha.telestore.entity.Sharing.*;
import com.argha.telestore.entity.User;
import com.argha.telestore.service.impl.MediaServiceImpl;

@Service
public class SharingService {
    private final MongoTemplate db;
    private final DriveTransactions transactions;
    private final MediaServiceImpl media;
    private final EmailService email;
    private final String frontend;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public SharingService(MongoTemplate db, DriveTransactions transactions, MediaServiceImpl media,
            EmailService email, Clock clock, @Value("${frontend.host-url}") String frontend) {
        this.db = db;
        this.transactions = transactions;
        this.media = media;
        this.email = email;
        this.frontend = frontend;
        this.clock = clock;
        for (Class<?> type : List.of(Folder.class, Media.class)) {
            db.indexOps(type).createIndex(new Index().on("sharing.people.userId", Direction.ASC).sparse());
            db.indexOps(type).createIndex(new Index().on("sharing.link.token", Direction.ASC).sparse());
        }
    }

    // Shared responses never include Telegram pointers, unrelated ancestors, link tokens or recipient lists.
    public record Item(String kind, String id, String name, String owner, Role role, Instant sharedAt,
            Instant updatedAt, Long size, String mimeType, String extension, MediaType mediaType,
            boolean starred, Instant lastOpenedAt) {
        Item withActivity(SharedActivity entry) {
            if (entry == null) return this;
            return new Item(kind, id, name, owner, role, sharedAt, updatedAt, size, mimeType, extension,
                    mediaType, entry.starred(), entry.lastOpenedAt());
        }
    }
    public record Listing(Item current, List<Item> items) {}
    public record GrantResult(Sharing sharing, boolean notificationFailed) {}
    public record Download(String filename, byte[] content) {}

    private record Resource(String kind, String id, String owner, String parent, String name,
                            Sharing sharing, Instant updatedAt, Media file) {
        static Resource of(Folder folder) {
            return new Resource("folder", folder.getId(), folder.getUserId(), folder.getParentFolderId(),
                    folder.getName(), Objects.requireNonNullElse(folder.getSharing(), Sharing.RESTRICTED),
                    folder.getUpdatedAt(), null);
        }
        static Resource of(Media file) {
            return new Resource("file", file.getId(), file.getUserId(), file.getFolderId(),
                    file.getFilename(), Objects.requireNonNullElse(file.getSharing(), Sharing.RESTRICTED),
                    file.getUpdatedAt(), file);
        }
        Class<?> type() { return file == null ? Folder.class : Media.class; }
        Item item(String ownerName, Role role, Instant sharedAt) {
            return new Item(kind, id, name, ownerName, role, sharedAt, updatedAt, file == null ? null : file.getSize(),
                    file == null ? null : file.getMimeType(), file == null ? null : file.getExtension(),
                    file == null ? null : file.getMediaType(), false, null);
        }
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(NOT_FOUND, "This item is unavailable or you no longer have access.");
    }

    private Resource find(String kind, Query query) {
        query.addCriteria(where("trashId").is(null));
        if ("folder".equals(kind)) {
            Folder folder = db.findOne(query, Folder.class);
            if (folder != null) return Resource.of(folder);
        } else if ("file".equals(kind)) {
            Media file = db.findOne(query, Media.class);
            if (file != null && file.getEncryption()==null) return Resource.of(file);
        }
        throw missing();
    }

    private Resource owned(String owner, String kind, String id) {
        return find(kind, query(where("_id").is(id).and("userId").is(owner)));
    }

    public Sharing settings(String owner, String kind, String id) {
        return owned(owner, kind, id).sharing();
    }

    private Sharing change(String owner, String kind, String id, UnaryOperator<Sharing> edit) {
        return transactions.write(() -> {
            Resource item = owned(owner, kind, id);
            Sharing updated = edit.apply(item.sharing());
            update(item, new Update().set("sharing", updated));
            return updated;
        });
    }

    private void update(Resource item, Update update) {
        var active = query(where("_id").is(item.id()).and("userId").is(item.owner()).and("trashId").is(null));
        if (db.updateFirst(active, update, item.type()).getMatchedCount() != 1) throw missing();
    }

    public GrantResult grant(String owner, String kind, String id, String address, Role role, boolean notifyPeople) {
        owned(owner, kind, id);
        var match = where("email").regex("^" + Pattern.quote(address.trim()) + "$", "i").and("emailVerified").is(true);
        List<User> recipients = db.find(query(match).limit(2), User.class);
        if (recipients.size() != 1)
            throw new ResponseStatusException(BAD_REQUEST, "Enter the email of a verified TeleStore account.");
        User user = recipients.getFirst();
        if (owner.equals(user.getId())) throw new ResponseStatusException(BAD_REQUEST, "You already own this item.");
        Sharing result = change(owner, kind, id, old -> {
            var people = new ArrayList<>(old.people());
            Person previous = old.recipient(user.getId());
            people.remove(previous);
            people.add(new Person(user.getId(), user.getEmail(), role,
                    previous == null ? clock.instant() : previous.sharedAt()));
            return new Sharing(people, old.link());
        });
        if (notifyPeople) {
            try {
                email.sendShareEmail(user.getEmail(), "A TeleStore user shared a " + kind + " with you.\n\n"
                        + "Sign in to open Shared with me.\n" + frontend + "/drive/shared");
            } catch (RuntimeException ex) {
                // Access has already committed. Never send email inside a retryable transaction.
                return new GrantResult(result, true);
            }
        }
        return new GrantResult(result, false);
    }

    public Sharing revoke(String owner, String kind, String id, String recipient) {
        return change(owner, kind, id, old -> new Sharing(old.people().stream()
                .filter(p -> !p.userId().equals(recipient)).toList(), old.link()));
    }

    public Sharing link(String owner, String kind, String id, Role role) {
        return change(owner, kind, id, old -> {
            if (role == null) return new Sharing(old.people(), null);
            String token;
            if (old.link() != null) token = old.link().token();
            else {
                byte[] bytes = new byte[32];
                random.nextBytes(bytes);
                token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            }
            return new Sharing(old.people(), new Link(token, role));
        });
    }

    private String ownerName(String owner) {
        User user = db.findById(owner, User.class);
        return user != null && user.getName() != null ? user.getName() : "TeleStore user";
    }

    private record Access(Resource item, Role role) {}

    // Resolve the current tree on each request. Moving an item out of a shared folder
    // revokes inherited access. A public link never borrows the signed-in user's grants.
    private Access resolve(String user, String token, String kind, String id, boolean write) {
        Resource target = find(kind, query(where("_id").is(id)));
        return resolve(user, token, target, write, idOfParent -> owned(target.owner(), "folder", idOfParent));
    }

    private Access resolve(String user, String token, Resource target, boolean write,
            Function<String, Resource> parent) {
        Resource cursor = target;
        Role effective = null;
        var visited = new HashSet<String>();
        var path = new ArrayList<Resource>();
        while (true) {
            if (write) path.add(cursor);
            Sharing acl = cursor.sharing();
            if (token != null) {
                if (acl.link() != null && acl.link().token().equals(token)) {
                    effective = acl.link().role();
                    break;
                }
            } else if (user != null) {
                Person person = acl.recipient(user);
                if (person != null) effective = person.role();
                if (effective == Role.EDITOR) break;
            }
            if (cursor.parent() == null) break;
            if (!visited.add(cursor.parent())) throw missing();
            cursor = parent.apply(cursor.parent());
            if (cursor == null || !target.owner().equals(cursor.owner())) throw missing();
        }
        if (effective == null) throw missing();
        if (write && (user == null || effective != Role.EDITOR)) throw forbidden();
        // Touch the authorization path inside the write transaction. A concurrent move,
        // revocation or trash operation forces a retry with fresh permissions.
        for (Resource node : path) update(node, new Update().inc("accessRevision", 1));
        return new Access(target, effective);
    }

    private static ResponseStatusException forbidden() {
        return new ResponseStatusException(FORBIDDEN, "Editor access is required.");
    }

    public void star(String user, String kind, String id, boolean starred) {
        record(user, kind, id, new Update().set("starred", starred));
    }

    public void opened(String user, String kind, String id) {
        record(user, kind, id, new Update().max("lastOpenedAt", clock.instant()).setOnInsert("starred", false));
    }

    private void record(String user, String kind, String id, Update change) {
        // A viewer can change their own preferences. Neither the owner's document
        // nor its modification date is written. A public link alone is insufficient.
        resolve(user, null, kind, id, false);
        var key = SharedActivity.key(user, kind, id);
        db.upsert(query(where("_id").is(key)), change.setOnInsert("userId", user)
                .setOnInsert("kind", kind).setOnInsert("itemId", id), SharedActivity.class);
    }

    private Listing personalized(String user, Item current, List<Item> items) {
        var keys = new ArrayList<String>();
        if (current != null) keys.add(SharedActivity.key(user, current.kind(), current.id()));
        for (Item item : items) keys.add(SharedActivity.key(user, item.kind(), item.id()));
        if (keys.isEmpty()) return new Listing(current, items);
        var entries = new HashMap<String, SharedActivity>();
        db.find(query(where("_id").in(keys).and("userId").is(user)), SharedActivity.class)
                .forEach(entry -> entries.put(entry.id(), entry));
        Function<Item, Item> decorate = item ->
                item.withActivity(entries.get(SharedActivity.key(user, item.kind(), item.id())));
        return new Listing(current == null ? null : decorate.apply(current), items.stream().map(decorate).toList());
    }

    public Listing saved(String user, String section) {
        Query q = query(where("userId").is(user)).addCriteria(LibraryService.filter(section));
        boolean recent = "recent".equals(section);
        if (recent) q.with(Sort.by(Direction.DESC, "lastOpenedAt", "_id"));
        var items = new ArrayList<Item>();
        var names = new HashMap<String, String>();
        var folders = new HashMap<String, Resource>();
        // Resolve only referenced files and their paths. Filter unavailable entries
        // before applying the limit, so old revocations cannot crowd out Recent.
        try (var stream = db.stream(q, SharedActivity.class)) {
            var cursor = stream.iterator();
            while (cursor.hasNext() && (!recent || items.size() < 60)) {
                var batch = new ArrayList<SharedActivity>();
                var folderIds = new ArrayList<String>();
                var fileIds = new ArrayList<String>();
                while (cursor.hasNext() && batch.size() < 100) {
                    var entry = cursor.next();
                    batch.add(entry);
                    ("folder".equals(entry.kind()) ? folderIds : fileIds).add(entry.itemId());
                }
                var files = new HashMap<String, Resource>();
                if (!folderIds.isEmpty()) db.find(query(where("_id").in(folderIds).and("trashId").is(null)), Folder.class)
                        .forEach(folder -> folders.put(folder.getId(), Resource.of(folder)));
                if (!fileIds.isEmpty()) db.find(query(where("_id").in(fileIds).and("trashId").is(null)), Media.class)
                        .forEach(file -> files.put(file.getId(), Resource.of(file)));
                for (var entry : batch) {
                    Resource item = ("folder".equals(entry.kind()) ? folders : files).get(entry.itemId());
                    if (item == null) continue;
                    try {
                        var access = resolve(user, null, item, false, parentId ->
                                folders.computeIfAbsent(parentId, id -> owned(item.owner(), "folder", id)));
                        String name = names.computeIfAbsent(item.owner(), this::ownerName);
                        items.add(item.item(name, access.role(), null).withActivity(entry));
                        if (recent && items.size() == 60) break;
                    } catch (ResponseStatusException ex) {
                        if (ex.getStatusCode() != NOT_FOUND) throw ex;
                    }
                }
            }
        }
        if (!recent) items.sort(Comparator.comparing(Item::name, String.CASE_INSENSITIVE_ORDER));
        return new Listing(null, items);
    }

    public Listing received(String user) {
        var names = new HashMap<String, String>();
        var roots = new ArrayList<Resource>();
        Query invited = query(where("sharing.people.userId").is(user).and("trashId").is(null));
        db.find(invited, Folder.class).forEach(f -> roots.add(Resource.of(f)));
        db.find(invited, Media.class).forEach(f -> roots.add(Resource.of(f)));
        var items = roots.stream().map(resource -> {
            Person person = resource.sharing().recipient(user);
            Role role = person.role();
            if (role == Role.VIEWER && resource.parent() != null)
                role = resolve(user, null, resource.kind(), resource.id(), false).role();
            return resource.item(names.computeIfAbsent(resource.owner(), this::ownerName), role, person.sharedAt());
        }).sorted(Comparator.comparing(Item::sharedAt).reversed()).toList();
        return personalized(user, null, items);
    }

    public Listing browse(String user, String token, String folderId) {
        Access access;
        if (folderId != null) {
            access = resolve(user, token, "folder", folderId, false);
        } else {
            if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) throw missing();
            Query link = query(where("sharing.link.token").is(token).and("trashId").is(null));
            Folder folder = db.findOne(link, Folder.class);
            if (folder == null) {
                Media file = db.findOne(link, Media.class);
                if (file == null) throw missing();
                Item item = Resource.of(file).item(ownerName(file.getUserId()), file.getSharing().link().role(), null);
                return new Listing(item, List.of(item));
            }
            access = new Access(Resource.of(folder), folder.getSharing().link().role());
        }
        Resource parent = access.item();
        String name = ownerName(parent.owner());
        var children = new ArrayList<Resource>();
        db.find(query(where("userId").is(parent.owner()).and("trashId").is(null)
                .and("parentFolderId").is(parent.id())), Folder.class).forEach(f -> children.add(Resource.of(f)));
        db.find(query(where("userId").is(parent.owner()).and("trashId").is(null)
                .and("folderId").is(parent.id()).and("encryption").is(null)), Media.class).forEach(f -> children.add(Resource.of(f)));
        var items = children.stream().map(child -> {
            Person direct = token == null ? child.sharing().recipient(user) : null;
            Role role = direct != null && direct.role() == Role.EDITOR ? Role.EDITOR : access.role();
            return child.item(name, role, null);
        }).toList();
        Item current = parent.item(name, access.role(), null);
        return token == null ? personalized(user, current, items) : new Listing(current, items);
    }

    public void stream(String user, String token, String id, jakarta.servlet.http.HttpServletResponse response)
            throws IOException {
        Resource resource = resolve(user, token, "file", id, false).item();
        Media file = resource.file();
        response.setHeader("Content-Disposition", org.springframework.http.ContentDisposition.attachment()
                .filename(file.getFilename().replaceAll("[\\p{Cntrl}]", "_"), java.nio.charset.StandardCharsets.UTF_8)
                .build().toString());
        response.setContentType("application/octet-stream");
        response.setContentLengthLong(file.getSize());
        media.writeContent(file, response.getOutputStream());
    }

    public Download download(String user, String token, String id) {
        Resource file = resolve(user, token, "file", id, false).item();
        return new Download(file.name(), media.download(file.owner(), file.id()));
    }

    public void rename(String user, String token, String kind, String id, String name) {
        transactions.write(() -> {
            Resource target = resolve(user, token, kind, id, true).item();
            String value = clean(name);
            if (target.file() == null) checkName(target.owner(), target.parent(), value, target.id());
            update(target, new Update().set(target.file() == null ? "name" : "filename", value)
                    .set("updatedAt", clock.instant()));
            return null;
        });
    }

    private String clean(String name) {
        if (name == null || name.isBlank() || name.length() > 255 || name.matches("(?s).*[\\p{Cntrl}/\\\\].*"))
            throw new ResponseStatusException(BAD_REQUEST, "Enter a valid name without slashes.");
        return name.trim();
    }

    private void checkName(String owner, String parent, String name, String exclude) {
        var match = where("userId").is(owner).and("parentFolderId").is(parent)
                .and("name").is(name).and("trashId").is(null);
        if (exclude != null) match.and("_id").ne(exclude);
        if (db.exists(query(match), Folder.class)) throw new ResponseStatusException(CONFLICT, "Folder name already in use.");
    }

    public void create(String user, String token, String id, String name) {
        transactions.write(() -> {
            Resource parent = resolve(user, token, "folder", id, true).item();
            String value = clean(name);
            checkName(parent.owner(), parent.id(), value, null);
            Folder folder = new Folder();
            folder.setUserId(parent.owner());
            folder.setParentFolderId(parent.id());
            folder.setName(value);
            folder.setCreatedAt(clock.instant());
            folder.setUpdatedAt(clock.instant());
            return db.insert(folder);
        });
    }

    public void upload(String user, String token, String kind, String id, MultipartFile source) throws IOException {
        Access access = resolve(user, token, kind, id, false);
        if (user == null || access.role() != Role.EDITOR) throw forbidden();
        Resource original = access.item();
        String name = clean(source.getOriginalFilename());
        if (original.file() != null) {
            String ext = original.file().getExtension();
            if (ext != null && !ext.isBlank() && !name.toLowerCase(java.util.Locale.ROOT).endsWith("." + ext.toLowerCase(java.util.Locale.ROOT)))
                throw new ResponseStatusException(BAD_REQUEST, "Choose a file with the same extension.");
        }
        Media uploaded = media.prepareUpload(original.owner(), source, original.id());
        transactions.write(() -> {
            Resource target = resolve(user, token, kind, id, true).item();
            if (target.file() == null) {
                uploaded.setFilename(name);
                db.insert(uploaded);
            } else {
                update(target, new Update().set("media", uploaded.getMedia()).set("additionalParts",uploaded.getAdditionalParts()).set("size", uploaded.getSize())
                        .set("mediaType", uploaded.getMediaType()).set("mimeType", uploaded.getMimeType())
                        .set("extension", uploaded.getExtension()).set("updatedAt", clock.instant()));
            }
            return null;
        });
    }
}
