package com.argha.telestore;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.bson.Document;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;
import org.springframework.web.server.ResponseStatusException;

import com.argha.telestore.config.TrashConfig;
import com.argha.telestore.config.LibraryConfig;
import com.argha.telestore.entity.Folder;
import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.TrashEntry;
import com.argha.telestore.entity.User;
import com.argha.telestore.entity.Sharing.Role;
import com.argha.telestore.entity.TelegramMedia;
import com.argha.telestore.service.EmailService;
import com.argha.telestore.service.SharingService;
import com.argha.telestore.service.LibraryService;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import com.argha.telestore.repository.FolderRepository;
import com.argha.telestore.repository.MediaRepository;
import com.argha.telestore.service.DriveTransactions;
import com.argha.telestore.service.TrashService;
import com.argha.telestore.service.impl.FolderServiceImpl;
import com.argha.telestore.service.impl.MediaServiceImpl;
import com.argha.telestore.service.impl.TelegramServiceImpl;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;

// Opt in with the path to a local mongod executable. Never uses the application's URI or credentials.
@EnabledIfEnvironmentVariable(named = "TELESTORE_TEST_MONGOD", matches = ".+")
class TrashIntegrationTest {
    @TempDir
    static Path dir;
    private static Process server;
    private static MongoClient client;
    private MongoTemplate db;
    private FolderServiceImpl folders;
    private MediaServiceImpl files;
    private TrashService trash;
    private TelegramServiceImpl telegram;
    private SharingService shares;
    private LibraryService library;
    private EmailService emails;
    private Instant now;

    @BeforeAll
    static void start() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        String host = "127.0.0.1:" + port;
        server = new ProcessBuilder(System.getenv("TELESTORE_TEST_MONGOD"), "--dbpath", dir.toString(),
                "--port", String.valueOf(port), "--bind_ip", "127.0.0.1", "--replSet", "trashTests",
                "--wiredTigerCacheSizeGB", "0.25", "--setParameter", "ttlMonitorSleepSecs=1")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        try (MongoClient bootstrap = MongoClients.create("mongodb://" + host + "/?directConnection=true")) {
            var config = new Document("_id", "trashTests")
                    .append("members", List.of(new Document("_id", 0).append("host", host)));
            bootstrap.getDatabase("admin").runCommand(new Document("replSetInitiate", config));
        }
        client = MongoClients.create("mongodb://" + host + "/?replicaSet=trashTests");
    }

    @AfterAll
    static void stop() throws Exception {
        try {
            if (client != null && server.isAlive()) {
                // Release WiredTiger's file handles before JUnit cleans up the temporary directory.
                client.getDatabase("admin").runCommand(new Document("shutdown", 1)
                        .append("force", true).append("timeoutSecs", 1));
            }
        } catch (com.mongodb.MongoSocketException disconnected) {
            // Shutdown closes the socket before returning a reply.
        } finally {
            if (client != null) client.close();
            if (server != null && !server.waitFor(15, TimeUnit.SECONDS))
                server.destroyForcibly().waitFor();
        }
    }

    @BeforeEach
    void setup(TestInfo info) throws Exception {
        db = new MongoTemplate(client, info.getTestMethod().orElseThrow().getName());
        new TrashConfig().trashIndexes(db).afterPropertiesSet();
        new LibraryConfig().libraryIndexes(db).afterPropertiesSet();
        now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        library = new LibraryService(db, Clock.fixed(now, ZoneOffset.UTC));
        var repo = new MongoRepositoryFactory(db);
        var folderRepo = repo.getRepository(FolderRepository.class);
        var fileRepo = repo.getRepository(MediaRepository.class);
        var transactions = new DriveTransactions(db);
        telegram = mock(TelegramServiceImpl.class);
        trash = new TrashService(db, transactions, folderRepo, fileRepo, telegram, Clock.fixed(now, ZoneOffset.UTC));
        folders = new FolderServiceImpl(folderRepo, trash, transactions);
        files = new MediaServiceImpl(fileRepo, db, telegram, folders, trash, transactions);
        emails = mock(EmailService.class);
        shares = new SharingService(db, transactions, files, emails, Clock.fixed(now, ZoneOffset.UTC), "https://example.test");
        for (String id : List.of("alice", "bob", "carol")) {
            User account = new User();
            account.setId(id);
            account.setName(id);
            account.setEmail(id + "@example.test");
            account.setEmailVerified(true);
            db.insert(account);
        }
    }

    private Folder folder(String name, String parent) {
        Folder folder = new Folder();
        folder.setUserId("alice");
        folder.setName(name);
        folder.setParentFolderId(parent);
        return db.insert(folder);
    }

    private Media file(String owner, String parent) {
        return db.insert(Media.builder().userId(owner).folderId(parent).filename("notes.txt")
                .size(123L).createdAt(now).build());
    }

    private List<Media> visible() {
        return files.searchMedia("alice", null, null, null, true, 0, 100, "createdAt", "desc", null).getContent();
    }

    @Test
    void mp3AndMp4UploadsReachMongoAndDownloadUsingOriginalIds() throws Exception {
        String folderId = folder("Media", null).getId();
        var repository = new MongoRepositoryFactory(db).getRepository(MediaRepository.class);
        byte[] bytes = {1, 2, 3};
        for (String ext : List.of("mp3", "mp4")) {
            boolean audio = ext.equals("mp3");
            String field = audio ? "audio" : "video";
            String mime = audio ? "audio/mpeg" : "video/mp4";
            String filename = "take.2026." + ext;
            String path = "files/file." + ext;
            String parent = audio ? null : folderId;
            var builder = RestClient.builder().baseUrl("https://telegram.test");
            var server = MockRestServiceServer.bindTo(builder).build();
            var client = builder.build();
            var transport = new TelegramServiceImpl(client, client, "-1001234567890");
            var uploads = new MediaServiceImpl(repository, db, transport, folders, trash, new DriveTransactions(db));

            server.expect(requestTo("https://telegram.test/sendDocument"))
                    .andRespond(withSuccess("""
                            {"ok":true,"result":{"message_id":42,"%s":{"file_id":"original-%s",
                                "file_unique_id":"unique-%s","duration":30,"mime_type":"%s"}}}
                            """.formatted(field, ext, ext, mime), org.springframework.http.MediaType.APPLICATION_JSON));
            server.expect(requestTo("https://telegram.test/getFile?file_id=original-" + ext))
                    .andRespond(withSuccess("""
                            {"ok":true,"result":{"file_path":"%s"}}
                            """.formatted(path), org.springframework.http.MediaType.APPLICATION_JSON));
            server.expect(requestTo("https://telegram.test/" + path))
                    .andRespond(withSuccess(bytes, org.springframework.http.MediaType.APPLICATION_OCTET_STREAM));

            var source = new MockMultipartFile("file", filename, mime, bytes);
            Media uploaded = uploads.upload("alice", source, parent);
            Media saved = files.getById("alice", uploaded.getId());
            assertEquals(filename, saved.getFilename());
            assertEquals(ext, saved.getExtension());
            assertEquals(mime, saved.getMimeType());
            assertEquals(audio ? "AUDIO" : "VIDEO", saved.getMediaType().name());
            assertEquals(parent, saved.getFolderId());
            assertEquals(new TelegramMedia(-1001234567890L, 42L, "original-" + ext, "unique-" + ext), saved.getMedia());
            assertArrayEquals(bytes, uploads.download("alice", saved.getId()));
            server.verify();
        }
        assertEquals(2, visible().size());
    }

    @Test
    void libraryIsPrivateAndSurvivesTrashRestore() {
        String parent = folder("Projects", null).getId();
        String child = folder("Design", parent).getId();
        String id = file("alice", child).getId();
        String other = file("bob", null).getId();
        library.star("alice", "file", id, true);
        library.star("alice", "file", id, true);
        library.star("alice", "folder", child, true);
        library.opened("alice", "folder", child);
        library.opened("alice", "file", id);
        library.star("bob", "file", other, true);

        var secondDevice = new LibraryService(db, Clock.systemUTC());
        assertEquals(List.of(child), secondDevice.folders("alice", "starred").stream().map(Folder::getId).toList());
        assertTrue(secondDevice.folders("bob", "recent").isEmpty());
        assertEquals(List.of(id), libraryFiles("starred"));
        assertEquals(List.of(id), libraryFiles("recent"));
        assertThrows(ResponseStatusException.class, () -> secondDevice.star("bob", "file", id, false));
        assertThrows(ResponseStatusException.class, () -> secondDevice.opened("bob", "folder", child));
        assertThrows(ResponseStatusException.class, () -> secondDevice.opened("alice", "folder", id));
        assertThrows(ResponseStatusException.class, () -> libraryFiles("unknown"));

        folders.deleteFolder("alice", parent);
        assertTrue(libraryFiles("starred").isEmpty());
        assertTrue(secondDevice.folders("alice", "recent").isEmpty());
        assertThrows(ResponseStatusException.class, () -> secondDevice.star("alice", "folder", child, false));
        assertThrows(ResponseStatusException.class, () -> secondDevice.opened("alice", "file", id));
        trash.restore("alice", trash.list("alice").getFirst().id());
        assertEquals(List.of(id), libraryFiles("recent"));
        assertEquals(child, library.folders("alice", "starred").getFirst().getId());
        secondDevice.star("alice", "file", id, false);
        assertTrue(libraryFiles("starred").isEmpty());
        assertEquals(List.of(id), libraryFiles("recent"));
    }

    private List<String> libraryFiles(String section) {
        return files.searchMedia("alice", null, null, null, false, 0, 20, "filename", "asc", section)
                .map(Media::getId).getContent();
    }

    @Test
    void recentUsesServerTimeAndMergesEachBrowsersHistoryOnlyOnce() {
        String parent = folder("Old", null).getId();
        String first = file("alice", null).getId();
        String second = file("alice", parent).getId();
        String third = file("alice", null).getId();
        String other = file("bob", null).getId();
        library.opened("alice", "file", third);
        List<String> legacy = List.of("file:" + first, "folder:" + parent, "file:" + second,
                "file:" + third, "file:" + other);
        assertThrows(ResponseStatusException.class, () -> library.importLegacy("bob", "alice", legacy, legacy));
        library.importLegacy("alice", "alice", legacy, legacy);
        assertEquals(List.of(third, first, second), libraryFiles("recent"));
        assertEquals(parent, library.folders("alice", "starred").getFirst().getId());
        assertEquals(parent, library.folders("alice", "recent").getFirst().getId());
        assertNull(files.getById("bob", other).getStarred());
        assertNull(files.getById("bob", other).getLastOpenedAt());
        library.star("alice", "file", first, false);
        library.star("alice", "folder", parent, false);
        var later = new LibraryService(db, Clock.fixed(now.plusSeconds(1), ZoneOffset.UTC));
        later.opened("alice", "file", second);
        library.opened("alice", "file", second);
        later.importLegacy("alice", "alice", legacy, legacy);
        assertEquals(List.of(second, third, first), libraryFiles("recent"));
        assertEquals(now.plusSeconds(1), files.getById("alice", second).getLastOpenedAt());
        assertFalse(libraryFiles("starred").contains(first));
        assertTrue(library.folders("alice", "starred").isEmpty());
        var page = files.searchMedia("alice", "notes", null, null, false, 1, 1, "size", "asc", "recent");
        assertEquals(3, page.getTotalElements());
        assertEquals(third, page.getContent().getFirst().getId());
    }

    @Test
    void sharedStarsAndHistoryBelongOnlyToTheRecipient() {
        String id = file("alice", null).getId();
        shares.grant("alice", "file", id, "bob@example.test", Role.VIEWER, false);
        shares.grant("alice", "file", id, "carol@example.test", Role.EDITOR, false);
        library.opened("alice", "file", id);
        library.star("alice", "file", id, true);
        var before = shares.received("bob").items().getFirst();
        assertFalse(before.starred());
        assertNull(before.lastOpenedAt());
        shares.star("bob", "file", id, true);
        shares.star("bob", "file", id, true);
        assertTrue(shares.saved("bob", "recent").items().isEmpty());
        shares.opened("bob", "file", id);
        var otherDevice = new SharingService(db, new DriveTransactions(db), files, emails,
                Clock.fixed(now.plusSeconds(5), ZoneOffset.UTC), "https://example.test");
        var saved = otherDevice.saved("bob", "starred").items();
        assertEquals(1, saved.size());
        assertEquals(id, saved.getFirst().id());
        assertEquals(Role.VIEWER, saved.getFirst().role());
        assertEquals(now, saved.getFirst().lastOpenedAt());
        assertTrue(otherDevice.received("bob").items().getFirst().starred());
        assertTrue(shares.saved("carol", "starred").items().isEmpty());
        assertNull(shares.received("carol").items().getFirst().lastOpenedAt());
        otherDevice.opened("carol", "file", id);
        shares.opened("carol", "file", id);
        assertEquals(now.plusSeconds(5), shares.saved("carol", "recent").items().getFirst().lastOpenedAt());
        otherDevice.star("bob", "file", id, false);
        assertTrue(shares.saved("bob", "starred").items().isEmpty());
        assertFalse(shares.saved("bob", "recent").items().getFirst().starred());
        assertTrue(files.getById("alice", id).getStarred());
        assertEquals(now, files.getById("alice", id).getLastOpenedAt());
        assertThrows(ResponseStatusException.class, () -> shares.star("alice", "file", id, true));
        assertThrows(ResponseStatusException.class, () -> shares.saved("bob", "invalid"));

        String token = shares.link("alice", "file", id, Role.EDITOR).link().token();
        assertNull(shares.browse(null, token, null).current().lastOpenedAt());
        assertFalse(shares.browse(null, token, null).current().starred());
        shares.revoke("alice", "file", id, "bob");
        assertThrows(ResponseStatusException.class, () -> shares.opened("bob", "file", id));
        assertThrows(ResponseStatusException.class, () -> shares.star("bob", "file", id, true));
        assertTrue(shares.saved("bob", "recent").items().isEmpty());
        assertEquals(1, shares.saved("carol", "recent").items().size());
    }

    @Test
    void sharedLibraryRechecksAncestryTrashAndEffectiveRole() {
        String root = folder("Project", null).getId();
        String nested = folder("Design", root).getId();
        String id = file("alice", nested).getId();
        shares.grant("alice", "folder", root, "bob@example.test", Role.EDITOR, false);
        shares.star("bob", "folder", nested, true);
        shares.star("bob", "file", id, true);
        shares.opened("bob", "folder", nested);
        var later = new SharingService(db, new DriveTransactions(db), files, emails,
                Clock.fixed(now.plusSeconds(2), ZoneOffset.UTC), "https://example.test");
        later.opened("bob", "file", id);
        later.opened("bob", "file", id);
        assertEquals(List.of(id, nested), shares.saved("bob", "recent").items().stream()
                .map(SharingService.Item::id).toList());
        assertTrue(shares.browse("bob", null, root).items().getFirst().starred());
        assertTrue(shares.browse("bob", null, nested).current().starred());
        assertTrue(shares.browse("bob", null, nested).items().getFirst().starred());
        assertTrue(library.folders("alice", "starred").isEmpty());
        assertTrue(libraryFiles("recent").isEmpty());
        assertThrows(ResponseStatusException.class, () -> shares.star("carol", "folder", nested, true));
        assertThrows(ResponseStatusException.class, () -> shares.opened("bob", "file", nested));
        shares.grant("alice", "file", id, "bob@example.test", Role.VIEWER, false);
        assertEquals(Role.EDITOR, shares.saved("bob", "recent").items().getFirst().role());
        shares.rename("bob", null, "folder", nested, "Art");
        assertEquals("Art", shares.saved("bob", "starred").items().getFirst().name());
        folders.deleteFolder("alice", root);
        assertTrue(shares.saved("bob", "recent").items().isEmpty());
        assertTrue(shares.saved("bob", "starred").items().isEmpty());
        assertThrows(ResponseStatusException.class, () -> shares.opened("bob", "folder", nested));
        trash.restore("alice", trash.list("alice").getFirst().id());
        assertEquals(2, shares.saved("bob", "starred").items().size());
        db.updateFirst(org.springframework.data.mongodb.core.query.Query.query(
                org.springframework.data.mongodb.core.query.Criteria.where("_id").is(nested)),
                new org.springframework.data.mongodb.core.query.Update().unset("parentFolderId"), Folder.class);
        var remaining = shares.saved("bob", "starred").items();
        assertEquals(1, remaining.size());
        assertEquals(Role.VIEWER, remaining.getFirst().role());
        assertEquals(id, remaining.getFirst().id());
        assertThrows(ResponseStatusException.class, () -> shares.star("bob", "folder", nested, false));
        shares.revoke("alice", "file", id, "bob");
        assertTrue(shares.saved("bob", "recent").items().isEmpty());
        assertTrue(shares.saved("bob", "starred").items().isEmpty());
    }

    @Test
    void directShares() throws Exception {
        String id = file("alice", null).getId();
        assertThrows(ResponseStatusException.class, () -> shares.grant("alice","file", id, "alice@example.test", Role.VIEWER, false));
        assertThrows(ResponseStatusException.class, () -> shares.grant("alice","file", id, "unknown@example.test", Role.VIEWER, false));
        shares.grant("alice", "file", id, "BOB@example.test", Role.VIEWER, true);
        verify(emails).sendShareEmail(eq("bob@example.test"), contains("/drive/shared"));
        assertEquals(Role.VIEWER, shares.received("bob").items().getFirst().role());
        assertTrue(shares.received("carol").items().isEmpty());
        assertThrows(ResponseStatusException.class, () -> shares.settings("bob","file",id));
        assertThrows(ResponseStatusException.class, () -> shares.revoke("bob","file",id,"bob"));
        assertThrows(ResponseStatusException.class, () -> shares.link("bob","file",id,Role.EDITOR));
        assertThrows(ResponseStatusException.class, () -> shares.rename("bob",null,"file",id,"bad.txt"));
        assertThrows(ResponseStatusException.class, () -> shares.download("carol",null,id));
        var source = new MockMultipartFile("file", "notes.txt", "text/plain", new byte[]{1,2,3});
        assertThrows(ResponseStatusException.class, () -> shares.upload("bob",null,"file",id,source));
        verifyNoInteractions(telegram);
        shares.grant("alice","file",id,"bob@example.test",Role.EDITOR,false);
        assertEquals(1, shares.received("bob").items().size());
        shares.rename("bob",null,"file",id,"new.txt");
        when(telegram.uploadDocument(source)).thenReturn(new TelegramMedia(1L,2L,"stored","unique"));
        shares.upload("bob",null,"file",id,source);
        assertEquals("new.txt", files.getById("alice",id).getFilename());
        assertEquals(3L, files.getById("alice",id).getSize());
        var remote = new com.argha.telestore.dto.telegram.TelegramFile();
        remote.setFilePath("documents/test");
        when(telegram.getFile("stored")).thenReturn(remote);
        when(telegram.downloadFile("documents/test")).thenReturn(new byte[]{1,2,3});
        assertArrayEquals(new byte[]{1,2,3}, shares.download("bob", null, id).content());
        String token = shares.link("alice","file",id,Role.VIEWER).link().token();
        assertArrayEquals(new byte[]{1,2,3}, shares.download(null, token, id).content());
        doThrow(new IllegalStateException()).when(emails).sendShareEmail(eq("carol@example.test"),anyString());
        assertTrue(shares.grant("alice","file",id,"carol@example.test",Role.VIEWER,true).notificationFailed());
        assertEquals(1,shares.received("carol").items().size());
        assertThrows(ResponseStatusException.class, () -> files.getById("bob",id));
        shares.revoke("alice","file",id,"bob");
        assertTrue(shares.received("bob").items().isEmpty());
        assertThrows(ResponseStatusException.class, () -> shares.rename("bob",null,"file",id,"no.txt"));
    }

    @Test
    void inheritedAccess() throws Exception {
        String root = folder("A", null).getId();
        String sub = folder("B", root).getId();
        String id = file("alice", sub).getId();
        shares.grant("alice", "folder", root, "bob@example.test", Role.EDITOR, false);
        assertEquals(Role.EDITOR, shares.browse("bob",null,sub).items().getFirst().role());
        shares.create("bob", null, sub, "Created");
        assertEquals(1, folders.getChildFolders("alice", sub).size());
        shares.rename("bob",null,"file",id,"renamed.txt");
        assertEquals(sub, files.getById("alice",id).getFolderId());
        var source = new MockMultipartFile("file", "extra.txt", "text/plain", new byte[]{1,2});
        when(telegram.uploadDocument(source)).thenReturn(new TelegramMedia(1L,2L,"stored","unique"));
        shares.upload("bob",null,"folder",sub,source);
        assertEquals(2, files.getAllMedia("alice").size());
        assertTrue(files.getAllMedia("bob").isEmpty());
        shares.grant("alice","file",id,"bob@example.test",Role.VIEWER,false);
        shares.revoke("alice","folder",root,"bob");
        assertThrows(ResponseStatusException.class, () -> shares.browse("bob",null,sub));
        assertThrows(ResponseStatusException.class, () -> shares.rename("bob",null,"file",id,"no.txt"));
        assertEquals(Role.VIEWER, shares.received("bob").items().getFirst().role());
        folders.deleteFolder("alice",root);
        assertTrue(shares.received("bob").items().isEmpty());
    }

    @Test
    void linksRespectScopeAndRevocation() throws Exception {
        String root = folder("A", null).getId();
        String sub = folder("B", root).getId();
        String outside = folder("private",null).getId();
        String id = file("alice",sub).getId();
        String token = shares.link("alice","folder",root,Role.VIEWER).link().token();
        assertEquals(root,shares.browse(null,token,null).current().id());
        assertEquals(id,shares.browse(null,token,sub).items().getFirst().id());
        assertThrows(ResponseStatusException.class, () -> shares.browse(null,token,outside));
        assertThrows(ResponseStatusException.class, () -> shares.rename("bob",token,"file",id,"no.txt"));
        assertEquals(token,shares.link("alice","folder",root,Role.EDITOR).link().token());
        assertThrows(ResponseStatusException.class, () -> shares.rename(null,token,"file",id,"no.txt"));
        shares.rename("bob",token,"file",id,"yes.txt");
        var mapper = new tools.jackson.databind.ObjectMapper();
        assertFalse(mapper.writeValueAsString(folders.getFolder("alice",root)).contains(token));
        assertFalse(mapper.writeValueAsString(shares.browse(null,token,null)).contains(token));
        var moved = folders.getFolder("alice",sub);
        moved.setParentFolderId(outside);
        db.save(moved);
        assertThrows(ResponseStatusException.class, () -> shares.browse(null,token,sub));
        assertThrows(ResponseStatusException.class, () -> shares.download(null,token,id));
        shares.link("alice","folder",root,null);
        assertThrows(ResponseStatusException.class, () -> shares.browse(null,token,null));
        assertNotEquals(token,shares.link("alice","folder",root,Role.VIEWER).link().token());
        String fileToken = shares.link("alice","file",id,Role.VIEWER).link().token();
        assertEquals(id,shares.browse(null,fileToken,null).current().id());
        assertThrows(ResponseStatusException.class, () -> shares.browse(null,fileToken,sub));
        files.deleteFile("alice",id);
        assertThrows(ResponseStatusException.class, () -> shares.browse(null,fileToken,null));
    }

    @Test
    void nestedRestore() {
        String root = folder("A", null).getId();
        String sub = folder("B", root).getId();
        Media child = file("alice", sub);
        Media earlier = file("alice", root);
        Media other = file("bob", sub);
        files.deleteFile("alice", earlier.getId());
        folders.deleteFolder("alice", root);
        assertEquals(2, trash.list("alice").size());
        assertTrue(folders.getAllFolders("alice").isEmpty());
        assertTrue(visible().isEmpty());
        assertThrows(ResponseStatusException.class, () -> files.download("alice", child.getId()));
        verifyNoInteractions(telegram);
        assertNotNull(files.getById("bob", other.getId()));
        TrashEntry group = trash.list("alice").stream().filter(e -> e.kind().equals("folder")).findFirst().orElseThrow();
        assertEquals(now.plus(Duration.ofDays(30)), group.expiresAt());
        assertEquals(group.expiresAt(), db.findById(child.getId(), Media.class).getTrashExpiresAt());
        assertTrue(trash.list("bob").isEmpty());
        assertThrows(ResponseStatusException.class, () -> trash.restore("bob", group.id()));
        assertThrows(ResponseStatusException.class, () -> trash.deleteForever("bob", group.id()));
        folder("A", null);
        assertEquals("A (restored)", trash.restore("alice", group.id()).name());
        assertEquals(root, folders.getFolder("alice", sub).getParentFolderId());
        assertEquals(sub, files.getById("alice", child.getId()).getFolderId());
        assertNull(db.findById(child.getId(), Media.class).getTrashExpiresAt());
        assertEquals(1, visible().size());
        assertEquals(earlier.getId(), trash.list("alice").getFirst().itemId());
    }

    @Test
    void purgeAndFallback() {
        String parent = folder("A", null).getId();
        String child = folder("B", parent).getId();
        Media saved = file("alice", child);
        Media removed = file("alice", child);
        files.deleteFile("alice", saved.getId());
        String savedId = trash.list("alice").getFirst().id();
        folders.deleteFolder("alice", parent);
        String batch = trash.list("alice").stream().filter(t -> t.kind().equals("folder")).findFirst().orElseThrow().id();
        trash.deleteForever("alice", batch);
        assertNull(db.findById(parent, Folder.class));
        assertNull(db.findById(child, Folder.class));
        assertNull(db.findById(removed.getId(), Media.class));
        verify(telegram).removeMessages(argThat(items -> items.size() == 1 && items.getFirst().getId().equals(removed.getId())));
        assertNull(trash.restore("alice", savedId).parentId());
        assertNull(files.getById("alice", saved.getId()).getFolderId());
        files.deleteFile("alice", saved.getId());
        assertThrows(ResponseStatusException.class, () -> trash.deleteForever("alice", savedId));
        String newId = trash.list("alice").getFirst().id();
        trash.deleteForever("alice", newId);
        assertNull(db.findById(saved.getId(), Media.class));
        assertTrue(trash.list("alice").isEmpty());
    }

    @Test
    void deadlineIsEnforcedBeforeTtlCleanup() {
        String id = file("alice", null).getId();
        files.deleteFile("alice", id);
        var entry = trash.list("alice").getFirst();
        var repo = new MongoRepositoryFactory(db);
        var expired = new TrashService(db, new DriveTransactions(db), repo.getRepository(FolderRepository.class),
                repo.getRepository(MediaRepository.class), telegram, Clock.fixed(entry.expiresAt(), ZoneOffset.UTC));
        assertTrue(expired.list("alice").isEmpty());
        assertThrows(ResponseStatusException.class, () -> expired.restore("alice", entry.id()));
        assertNotNull(db.findById(id, Media.class));
    }

    @Test
    void expiry() throws Exception {
        var repo = new MongoRepositoryFactory(db);
        var transactions = new DriveTransactions(db);
        var past = new TrashService(db, transactions, repo.getRepository(FolderRepository.class),
                repo.getRepository(MediaRepository.class), telegram, Clock.fixed(now.minus(Duration.ofDays(30)), ZoneOffset.UTC));
        String folder = folder("expired", null).getId();
        String child = file("alice", folder).getId();
        String keep = file("alice", null).getId();
        past.moveFolder("alice", folder);
        assertTrue(trash.list("alice").isEmpty());
        for (int n = 0; n < 100 && (db.findById(folder, Folder.class) != null
                || db.findById(child, Media.class) != null || !db.findAll(TrashEntry.class).isEmpty()); n++) {
            Thread.sleep(150);
        }
        assertNull(db.findById(folder, Folder.class));
        assertNull(db.findById(child, Media.class));
        assertTrue(db.findAll(TrashEntry.class).isEmpty());
        assertNotNull(files.getById("alice", keep));
    }
}
