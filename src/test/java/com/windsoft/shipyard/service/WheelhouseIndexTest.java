package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.windsoft.shipyard.controller.WheelhouseController;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Base64;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 验证 pip 原生索引、外部服务鉴权、回源边界与摘要入库。 */
class WheelhouseIndexTest {
    private static final String ROOT = "/wheelhouse/simple/";
    private static final String PROJECT = ROOT + "demo-pkg/";
    private static final String FILE = "demo_pkg-1.0-py3-none-any.whl";
    private static final String AUTH = "Basic " + Base64.getEncoder().encodeToString("__token__:test".getBytes(StandardCharsets.UTF_8));
    @TempDir Path temp;
    private HttpServer upstream;
    private PythonDependencyRepository repository;
    private WheelhouseIndex index;
    private MockMvc mvc;
    private final AtomicInteger requests = new AtomicInteger();
    private byte[] bytes;
    private String sha;
    private String path;

    @BeforeEach void start() throws Exception {
        repository = new PythonDependencyRepository(temp.resolve("settings.json").toString(), new ObjectMapper());
        configure(false);
        bytes = PythonDependencyRepositoryTest.wheel("Demo.Pkg", "1.0", "value = 1");
        sha = ProjectResourceStorage.hash(Files.write(temp.resolve(FILE), bytes));
        path = PROJECT + sha + "/" + FILE;
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            requests.incrementAndGet();
            String uri = exchange.getRequestURI().getPath();
            String html = "<a href='/w/" + FILE + "#sha256=" + sha + "' data-requires-python='&gt;=3.8'>wheel</a>"
                    + "<a href='/w/demo_pkg-1.0.zip#sha256=" + sha + "'>source</a>"
                    + "<a href='https://other.invalid/demo_pkg-2-py3-none-any.whl#sha256=" + sha + "'>other</a>"
                    + "<a data-yanked href='/w/demo_pkg-3-py3-none-any.whl#sha256=" + sha + "'>yanked</a>";
            if (uri.equals("/simple/")) {
                byte[] catalog = "<a href='a/'>my-demo</a><a href='b/'>Demo_Pkg</a><a href='c/'>demo</a>".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, catalog.length);
                try (OutputStream out = exchange.getResponseBody()) { out.write(catalog); }
                return;
            }
            byte[] body = uri.equals("/simple/demo-pkg/") ? html.getBytes(StandardCharsets.UTF_8) : bytes;
            int status = exchange.getRequestHeaders().containsKey("Authorization") ? 403 :
                    uri.equals("/simple/demo-pkg/") || uri.equals("/w/" + FILE) ? 200 : 404;
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(body); }
        });
        upstream.start();
        index = new WheelhouseIndex(repository, "http://127.0.0.1:" + upstream.getAddress().getPort() + "/simple/");
        mvc = controller("test");
    }

    private MockMvc controller(String token) {
        repository.configurePipAccess(token);
        return MockMvcBuilders.standaloneSetup(new WheelhouseController(repository, index)).build();
    }

    private void configure(boolean online) throws IOException {
        PythonDependencyRepository.Settings settings = new PythonDependencyRepository.Settings();
        settings.setDirectory(temp.resolve("repo").toString());
        settings.setAutoPull(online);
        repository.configure(settings);
    }

    @AfterEach void stop() { upstream.stop(0); }

    @Test void mergesFilesAndPinsVersionAcrossMirrorsWithoutSubstitutingHashes() throws Exception {
        configure(true);
        String host = "http://127.0.0.1:" + upstream.getAddress().getPort();
        String extra = "demo_pkg-2.0-py3-none-any.whl";
        byte[] binary = PythonDependencyRepositoryTest.wheel("Demo.Pkg","2.0","value = 2");
        String digest = ProjectResourceStorage.hash(Files.write(temp.resolve(extra),binary));
        upstream.createContext("/mirror/demo-pkg/", exchange -> {
            byte[] html = ("<a href='/w/" + FILE + "#sha256=" + sha + "'>dup</a>"
                    + "<a href='/extra/" + extra + "#sha256=" + digest + "'>other version</a>").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, html.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(html); }
        });
        upstream.createContext("/extra/", exchange -> {
            exchange.sendResponseHeaders(200, binary.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(binary); }
        });
        upstream.createContext("/down/", exchange -> { exchange.sendResponseHeaders(503,-1); exchange.close(); });
        WheelhouseIndex multi = new WheelhouseIndex(repository,host+"/simple/",host+"/down/,"+host+"/mirror/");
        assertEquals(2, multi.search("demo-pkg").size());
        assertTrue(multi.candidates("demo-pkg","2.0").get("files").toString().contains(extra));
        assertFalse(multi.candidates("demo-pkg","2.0").get("files").toString().contains(FILE));
        assertTrue(multi.links("demo-pkg",true,true).contains(extra));
        multi.collect(extra,digest);
        assertArrayEquals(binary,Files.readAllBytes(repository.download(digest)));
        configure(false);
        assertThrows(IllegalArgumentException.class, () -> multi.candidates("demo-pkg","2.0"));
    }

    @Test void partialNamesRankExactThenPrefixThenSubstringAndRespectOffline() throws Exception {
        configure(true);
        assertEquals(java.util.Arrays.asList("demo", "demo-pkg", "my-demo"), index.suggest("Demo"));
        assertEquals(java.util.Collections.singletonList("demo-pkg"), index.suggest("MO_p"));
        configure(false);
        assertThrows(IllegalArgumentException.class, () -> index.suggest("demo"));
        assertEquals(1, requests.get());
    }

    @Test void sourceOnlyReleaseRequiresVerifiedContentAndNeverAppearsInPip() throws Exception {
        String file = "demo-pkg-2.0.zip";
        assertThrows(IllegalArgumentException.class, () -> index.collectSource(file, sha));
        configure(true);
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(data)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("demo-pkg-2.0/PKG-INFO"));
            zip.write("Name: demo-pkg\nVersion: 2.0\n".getBytes(StandardCharsets.UTF_8));
        }
        String hash = ProjectResourceStorage.hash(Files.write(temp.resolve(file), data.toByteArray()));
        byte[] page = ("<a href='/src/" + file + "#sha256=" + hash + "'>source</a>").getBytes(StandardCharsets.UTF_8);
        upstream.createContext("/simple/demo-pkg/", exchange -> {
            exchange.sendResponseHeaders(200, page.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(page); }
        });
        upstream.createContext("/src/", exchange -> {
            exchange.sendResponseHeaders(200, data.size());
            try (OutputStream out = exchange.getResponseBody()) { data.writeTo(out); }
        });
        assertTrue(index.search("demo-pkg").isEmpty());
        assertEquals("2.0", index.search("demo-pkg", true).get(0).get("sourceVersion"));
        assertThrows(IllegalArgumentException.class, () -> index.collectSource(file, sha));
        index.collectSource(file, hash);
        assertEquals("SDIST", repository.packages().get(0).getType());
        assertEquals("UPSTREAM@" + index.upstreamHost(), repository.packages().get(0).getOrigin());
        assertNull(repository.findWheel(hash, file));
        data.write(1);
        assertThrows(IOException.class, () -> index.collectSource(file, hash));
    }

    @Test void managementHonoursOfflineAndRoundTripsWheelBatch() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> index.search("demo-pkg"));
        assertThrows(IllegalArgumentException.class, () -> index.collect(FILE, sha));
        assertEquals(0, requests.get());
        configure(true);
        assertEquals(FILE, index.search("Demo.Pkg").get(0).get("fileName"));
        index.collect(FILE, sha);
        configure(false);
        assertThrows(IllegalArgumentException.class, () -> index.collect(FILE, sha));
        Path built = Files.write(temp.resolve("other-1.0-py3-none-any.whl"),
                PythonDependencyRepositoryTest.wheel("other", "1.0", "value = 2"));
        String other = repository.ingestCache(built, java.util.Collections.singletonList(sha)).getId();
        WheelhouseTransfer transfer = new WheelhouseTransfer(repository, new ObjectMapper());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        transfer.export(java.util.Arrays.asList(sha, other), out);
        Path archive = Files.write(temp.resolve("wheels.zip"), out.toByteArray());
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(archive.toFile())) {
            assertEquals("UPSTREAM@" + index.upstreamHost(), zip.getEntry("wheels/" + sha + "/" + FILE).getComment());
            assertFalse(new ObjectMapper().readTree(zip.getInputStream(zip.getEntry("shipyard-wheels-v1.json")))
                    .toString().contains("UPSTREAM@"));
        }
        repository.delete(sha);
        repository.delete(other);
        byte[] corrupt = out.toByteArray();
        corrupt[corrupt.length / 2] ^= 1;
        assertThrows(Exception.class, () -> transfer.restore(new ByteArrayInputStream(corrupt)));
        assertTrue(repository.packages().isEmpty());
        assertEquals(2, transfer.restore(new ByteArrayInputStream(out.toByteArray())));
        assertEquals(2, transfer.restore(new ByteArrayInputStream(out.toByteArray())));
        assertEquals(2, repository.packages().size());
        assertEquals("ZIP", repository.packages().stream().filter(p -> sha.equals(p.getId())).findFirst().get().getOrigin());
        assertArrayEquals(bytes, Files.readAllBytes(repository.download(sha)));
        assertNull(repository.findWheel(other, built.getFileName().toString()));
        assertEquals(2, requests.get());
    }

    @Test void disabledAndUnauthorizedRequestsCannotReadOrPull() throws Exception {
        configure(true);
        controller("").perform(get(PROJECT).header("Authorization", AUTH)).andExpect(status().isNotFound());
        repository.configurePipAccess("test");
        mvc.perform(get(ROOT)).andExpect(status().isUnauthorized()).andExpect(header().exists("WWW-Authenticate"));
        mvc.perform(get(path).header("Authorization", "Basic bad")).andExpect(status().isUnauthorized());
        assertEquals(0, requests.get());
    }

    @Test void adminTokenCanBeRotatedAndRevokedWithoutRestart() throws Exception {
        repository.configurePipAccess("");
        String token = (String) repository.managePip("enable").get("token");
        String basic = "Basic " + Base64.getEncoder().encodeToString(("__token__:" + token).getBytes(StandardCharsets.UTF_8));
        mvc.perform(get(ROOT).header("Authorization", basic)).andExpect(status().isOk());
        assertFalse(repository.overview().toString().contains(token));
        assertFalse(new String(Files.readAllBytes(temp.resolve("settings.json.pip")), StandardCharsets.UTF_8).contains(token));
        repository.configurePipAccess("");
        assertEquals(200, repository.pipStatus(basic));
        repository.managePip("rotate");
        mvc.perform(get(ROOT).header("Authorization", basic)).andExpect(status().isUnauthorized());
        repository.managePip("disable");
        repository.configurePipAccess("test");
        mvc.perform(get(ROOT).header("Authorization", AUTH)).andExpect(status().isNotFound());
        assertFalse(repository.managePip("enable").containsKey("token"));
        assertThrows(IllegalArgumentException.class, () -> repository.managePip("rotate"));
        mvc.perform(get(ROOT).header("Authorization", AUTH)).andExpect(status().isOk());
    }

    @Test void offlineAndLocalFirst() throws Exception {
        mvc.perform(get(PROJECT).header("Authorization", AUTH)).andExpect(status().isNotFound());
        mvc.perform(get(path).header("Authorization", AUTH)).andExpect(status().isNotFound());
        mvc.perform(get("/wheelhouse/resolve/simple/demo-pkg/").header("Authorization", AUTH)).andExpect(status().isNotFound());
        repository.upload(new MockMultipartFile("file", FILE, null, bytes));
        configure(true);
        mvc.perform(get(ROOT).header("Authorization", AUTH)).andExpect(content().string(containsString("href=\"demo-pkg/\"")));
        mvc.perform(get(ROOT + "Demo_Pkg").header("Authorization", AUTH)).andExpect(status().isMovedPermanently())
                .andExpect(header().string("Location", "demo-pkg/"));
        mvc.perform(get(PROJECT).header("Authorization", AUTH)).andExpect(status().isOk())
                .andExpect(content().string(containsString(FILE + "#sha256=" + sha)));
        mvc.perform(head(path).header("Authorization", AUTH)).andExpect(status().isOk())
                .andExpect(header().longValue("Content-Length", bytes.length));
        mvc.perform(get(path).header("Authorization", AUTH)).andExpect(content().bytes(bytes));
        assertEquals(0, requests.get());
        mvc.perform(get("/wheelhouse/resolve/simple/demo-pkg/").header("Authorization", AUTH)).andExpect(status().isOk());
        assertEquals(1, requests.get());
    }

    @Test void selectedWheelIsPersistedBeforeDownloadAndSurvivesOffline() throws Exception {
        configure(true);
        mvc.perform(get(PROJECT).header("Authorization", AUTH)).andExpect(status().isOk())
                .andExpect(content().string(containsString("data-requires-python=\"&gt;=3.8\"")))
                .andExpect(content().string(not(containsString(".zip"))))
                .andExpect(content().string(not(containsString("demo_pkg-2"))))
                .andExpect(content().string(not(containsString("demo_pkg-3"))));
        assertTrue(repository.packages().isEmpty());
        mvc.perform(get(path).header("Authorization", AUTH)).andExpect(status().isOk()).andExpect(content().bytes(bytes));
        assertEquals(sha, repository.packages().get(0).getSha256());
        int count = requests.get();
        assertEquals(2, count);
        configure(false);
        mvc.perform(get(path).header("Authorization", AUTH)).andExpect(content().bytes(bytes));
        mvc.perform(get(path.replace("1.0-", "2.0-")).header("Authorization", AUTH)).andExpect(status().isNotFound());
        assertEquals(count, requests.get());
    }

    @Test void corruptUpstreamIsNotServedOrStored() throws Exception {
        configure(true);
        bytes[0] ^= 1;
        mvc.perform(get(path).header("Authorization", AUTH)).andExpect(status().isBadGateway());
        assertTrue(repository.packages().isEmpty());
    }

    @Test void rebuiltBytesNeverHideOriginalOrBlockTheCallingCollector() throws Exception {
        configure(true);
        Files.delete(temp.resolve("repo/cache"));
        Path rebuilt = Files.write(temp.resolve(FILE), PythonDependencyRepositoryTest.wheel("Demo.Pkg", "1.0", "derived"));
        String derived = repository.ingestCache(rebuilt, java.util.Collections.singletonList(sha)).getId();
        assertNull(repository.findWheel(derived, FILE));
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (PythonDependencyRepository.Lease ignored = repository.acquireForWheelCollection()) {
            assertArrayEquals(bytes, Files.readAllBytes(worker.submit(() ->
                    index.wheel("demo-pkg", sha, FILE, true)).get(5, TimeUnit.SECONDS)));
        } finally { worker.shutdownNow(); }
        assertEquals(2, repository.packages().size());
        assertTrue(index.links("demo-pkg", false, false).contains(sha));
        assertFalse(index.links("demo-pkg", false, false).contains(derived));
        repository.delete(derived);
        assertArrayEquals(bytes, Files.readAllBytes(repository.download(sha)));
    }

    @Test void concurrentDownloadsShareOneVerifiedWheel() throws Exception {
        configure(true);
        mvc.perform(get(PROJECT).header("Authorization", AUTH)).andExpect(status().isOk());
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Callable<Path> fetch = () -> index.wheel("demo-pkg", sha, FILE, true);
            Future<Path> first = workers.submit(fetch);
            Future<Path> second = workers.submit(fetch);
            assertArrayEquals(bytes, Files.readAllBytes(first.get(5, TimeUnit.SECONDS)));
            assertEquals(first.get(), second.get(5, TimeUnit.SECONDS));
            assertEquals(2, requests.get());
            assertEquals(0, repository.overview().get("activeTasks"));
        } finally { workers.shutdownNow(); }
    }

    @Test void disablingPullInvalidatesPreviouslyAdvertisedLinks() throws Exception {
        configure(true);
        mvc.perform(get(PROJECT).header("Authorization", AUTH)).andExpect(status().isOk());
        configure(false);
        mvc.perform(get(path).header("Authorization", AUTH)).andExpect(status().isNotFound());
        assertEquals(1, requests.get());
    }
}
