package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.Collections;
import java.util.zip.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WheelBuildServiceTest {
    @TempDir Path temp;

    private void verifyMirrorBuild(PythonDependencyRepository repo, ImageArtifactStore images, RuntimeCommandRunner runner,
                                   ObjectMapper mapper, PythonDependencyRepository.PackageInfo wheel, byte[] binary,
                                   PythonDependencyRepository.Settings settings) throws Exception {
        settings.setAutoPull(true);
        repo.configure(settings);
        HttpServer mirror = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        String host = "http://127.0.0.1:" + mirror.getAddress().getPort();
        String path = "/files/" + wheel.getFileName();
        byte[] page = ("<a href='" + path + "#sha256=" + wheel.getId() + "'>demo</a>").getBytes(StandardCharsets.UTF_8);
        mirror.createContext("/backup/demo/", exchange -> {
            exchange.sendResponseHeaders(200,page.length);
            try (OutputStream stream = exchange.getResponseBody()) { stream.write(page); }
        });
        mirror.createContext(path, exchange -> {
            exchange.sendResponseHeaders(200,binary.length);
            try (OutputStream stream = exchange.getResponseBody()) { stream.write(binary); }
        });
        mirror.start();
        WheelhouseIndex index = new WheelhouseIndex(repo,host+"/empty/",host+"/backup/");
        WheelBuildService job = new WheelBuildService(repo,index,images,new ProjectResourceStorage(temp.toString()),runner,mapper);
        try {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(data)) {
                entry(zip,"PKG-INFO","Name: client\nVersion: 1.0\n");
                entry(zip,"client.py","answer=1\n");
                entry(zip,"pyproject.toml","[build-system]\nrequires=['demo==1.0','setuptools','wheel']\nbuild-backend='setuptools.build_meta'\n");
                entry(zip,"setup.py","import demo\nfrom setuptools import setup\nsetup(name='client',version='1.0',py_modules=['client'])\n");
            }
            String file = "client-1.0.zip";
            String sha = repo.upload(new MockMultipartFile("file",file,"application/zip",data.toByteArray())).getId();
            assertEquals("client-1.0-py3-none-any.whl",job.build(file,sha,"linux/amd64",true));
            assertNull(repo.findWheel(wheel.getId(),wheel.getFileName()));
        } finally { job.close(); mirror.stop(0); }
    }

    @Test void rejectsUnexpectedTargets() {
        WheelBuildService service = new WheelBuildService(null,null,null,null,null,null);
        assertThrows(IllegalArgumentException.class, () -> service.start("demo-1.zip", "a", "other", true));
        assertThrows(IllegalArgumentException.class, () -> service.start("../demo-1.zip",
                String.join("", Collections.nCopies(64,"a")), "linux/arm64", false));
        service.close();
    }

    private static void entry(ZipOutputStream zip, String name, String contents) throws IOException {
        zip.putNextEntry(new ZipEntry("demo-1.0/" + name));
        zip.write(contents.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    @Test @EnabledIfSystemProperty(named = "wheel.docker", matches = "true")
    void buildOfflineInRuntime() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        PythonDependencyRepository repo = new PythonDependencyRepository(temp.resolve("settings.json").toString(), mapper);
        PythonDependencyRepository.Settings settings = new PythonDependencyRepository.Settings();
        settings.setDirectory(temp.resolve("repo").toString());
        settings.setAutoPull(false);
        repo.configure(settings);
        RuntimeCommandRunner runner = new RuntimeCommandRunner();
        String platform = System.getProperty("wheel.platform","linux/amd64");
        ImageArtifactStore images = new ImageArtifactStore(repo,runner,mapper);
        if (System.getProperty("wheel.testImage") != null) {
            images = mock(ImageArtifactStore.class);
            when(images.resolvePython(PythonBaseImageService.DEFAULT_IMAGE, platform))
                .thenReturn(new DockerRuntimePlatform.NativeImage(System.getProperty("wheel.testImage"),platform));
        }
        WheelBuildService service = new WheelBuildService(repo, null, images, new ProjectResourceStorage(temp.toString()), runner, mapper);
        try {
            for (boolean missing : new boolean[]{true,false}) {
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                try (ZipOutputStream zip = new ZipOutputStream(data)) {
                    entry(zip,"PKG-INFO","Name: demo\nVersion: 1.0\n");
                    entry(zip,"demo.py","x=1\n");
                    entry(zip,"setup.py","from setuptools import setup\nsetup(name='demo',version='1.0',py_modules=['demo'])\n");
                    if (missing) entry(zip,"pyproject.toml","[build-system]\nrequires=['missing-tool>=2']\n");
                }
                String file = "demo-1.0.zip";
                String sha = repo.upload(new MockMultipartFile("file", file, "application/zip", data.toByteArray())).getId();
                if (missing) {
                    assertTrue(assertThrows(IOException.class, () -> service.build(file,sha,platform,true))
                            .getMessage().contains("missing-tool"));
                    repo.delete(sha);
                    continue;
                }
                assertEquals("demo-1.0-py3-none-any.whl",service.build(file,sha,platform,false));
                PythonDependencyRepository.PackageInfo wheel = repo.packages().stream()
                        .filter(p -> "BUILT".equals(p.getOrigin())).findFirst().get();
                assertEquals(Collections.singletonList(sha),wheel.getSourceHashes());
                assertNull(repo.findWheel(wheel.getId(), wheel.getFileName()));
                if ("linux/amd64".equals(platform)) {
                    byte[] binary = Files.readAllBytes(repo.download(wheel.getId()));
                    repo.delete(wheel.getId());
                    verifyMirrorBuild(repo, images, runner, mapper, wheel, binary, settings);
                }
            }
        } finally { service.close(); runner.close(); }
    }
}
