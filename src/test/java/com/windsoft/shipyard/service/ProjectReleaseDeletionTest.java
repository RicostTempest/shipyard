package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.ProjectRelease;
import java.nio.file.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * @author xiesong
 * @date 2026-11-19
 * @description 验证版本制品删除的项目归属、文件边界及元数据失败恢复
 */
class ProjectReleaseDeletionTest {
    @TempDir Path temp;
    private DeployConfigService configs;
    private ProjectReleaseRecordService records;
    private ProjectReleaseService service;
    private ProjectResourceStorage storage;
    private TransactionTemplate transaction;
    private ProjectRelease release;

    @BeforeEach
    void setup() throws Exception {
        configs=mock(DeployConfigService.class);
        records=mock(ProjectReleaseRecordService.class);
        transaction=mock(TransactionTemplate.class);
        storage=new ProjectResourceStorage(temp.toString());
        DeployConfig config=new DeployConfig(); config.setId(1L); config.setCode("demo");
        when(configs.requireConfig(1L)).thenReturn(config);
        release=new ProjectRelease(); release.setId(2L); release.setConfigId(1L); release.setVersion("1.0"); release.setFileName("demo-1.zip");
        when(records.getById(2L)).thenReturn(release);
        when(records.removeById(2L)).thenReturn(true);
        when(transaction.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback=invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        service=new ProjectReleaseService(configs,mock(UploadedFileService.class),records,mock(ProjectConsoleService.class),
                mock(ProjectSqlRepositoryService.class),storage,new ObjectMapper(),transaction,mock(DockerImageService.class),mock(CenterCapabilities.class));
    }
    @Test
    void deletesOnlySelectedZipAndRecord() throws Exception {
        Path zip=storage.file("artifact","demo","demo-1.zip"); Files.write(zip,new byte[]{1,2,3});
        Path original=storage.file("artifact","demo","demo.jar"); Files.write(original,new byte[]{4});
        Path other=storage.file("artifact","demo","demo-2.zip"); Files.write(other,new byte[]{5});
        Path sql=storage.file("db/lib","demo","init.sql"); Files.write(sql,new byte[]{6});
        service.delete(1L,2L);
        assertFalse(Files.exists(zip)); assertTrue(Files.exists(original)); assertTrue(Files.exists(other)); assertTrue(Files.exists(sql));
        verify(records).removeById(2L);
        try(Stream<Path> files=Files.list(zip.getParent())) { assertFalse(files.anyMatch(path -> path.getFileName().toString().startsWith(".deleted-release-"))); }
    }
    @Test
    void deletesStaleMetadataWhenZipAlreadyMissing() throws Exception {
        service.delete(1L,2L);
        verify(records).removeById(2L);
    }
    @Test
    void refusesMissingAndForeignProjectVersions() throws Exception {
        when(records.getById(2L)).thenReturn(null);
        assertThrows(IllegalArgumentException.class,()->service.delete(1L,2L));
        release.setConfigId(9L); when(records.getById(2L)).thenReturn(release);
        assertThrows(IllegalArgumentException.class,()->service.delete(1L,2L));
        verify(records,never()).removeById(anyLong());
    }
    @Test
    void refusesUnsafeNamesAndDirectories() throws Exception {
        release.setFileName("../outside.zip");
        assertThrows(IllegalArgumentException.class,()->service.delete(1L,2L));
        release.setFileName("demo-1.zip"); Files.createDirectories(storage.file("artifact","demo",release.getFileName()));
        assertThrows(IllegalArgumentException.class,()->service.delete(1L,2L));
        verify(records,never()).removeById(anyLong());
    }
    @Test
    void restoresZipWhenMetadataDeletionFails() throws Exception {
        Path zip=storage.file("artifact","demo","demo-1.zip"); byte[] content={1,2,3}; Files.write(zip,content);
        when(records.removeById(2L)).thenReturn(false);
        assertThrows(IllegalStateException.class,()->service.delete(1L,2L));
        assertArrayEquals(content,Files.readAllBytes(zip));
    }
    @Test
    void restoresZipWhenTransactionCommitFails() throws Exception {
        Path zip=storage.file("artifact","demo","demo-1.zip"); byte[] content={1,2,3}; Files.write(zip,content);
        doAnswer(invocation -> {
            TransactionCallback<?> callback=invocation.getArgument(0);
            callback.doInTransaction(mock(TransactionStatus.class));
            throw new IllegalStateException("commit failed");
        }).when(transaction).execute(any());
        assertThrows(IllegalStateException.class,()->service.delete(1L,2L));
        assertArrayEquals(content,Files.readAllBytes(zip));
    }
}
