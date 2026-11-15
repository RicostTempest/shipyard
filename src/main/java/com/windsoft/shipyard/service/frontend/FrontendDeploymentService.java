package com.windsoft.shipyard.service.frontend;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * @author xiesong
 * @date 2026-07-25
 * @description 前端预发布目录构建、保护文件合并、版本切换与失败回滚服务
 */
@Service
public class FrontendDeploymentService {

    private static final ConcurrentMap<Path, ReentrantLock> DEPLOY_LOCKS = new ConcurrentHashMap<>();

    private final FrontendArchiveValidator archiveValidator;
    private final int backupRetention;

    /**
     * 创建前端部署服务。
     *
     * @param archiveValidator 前端 ZIP 校验器
     * @param backupRetention 成功部署后保留的历史备份数量
     */
    public FrontendDeploymentService(
            FrontendArchiveValidator archiveValidator,
            @Value("${app.frontend.backup-retention:2}") int backupRetention) {
        this.archiveValidator = archiveValidator;
        this.backupRetention = Math.max(1, backupRetention);
    }

    /**
     * 在预发布目录展开 ZIP、初始化或合并保护文件并切换到正式目录。
     * 正式目录缺少根目录 config.js 时视为首次部署，保护文件由 ZIP 初始化；
     * 后续部署继续沿用服务器现有保护文件。
     *
     * @param sourceArchive 上传的前端 ZIP
     * @param targetDirectory 正式部署目录
     * @param preservePaths 服务器保护文件路径
     * @param deploymentId 部署业务编号
     * @param progressListener 进度回调
     * @param outputListener 日志回调
     * @param postDeployAction 目录切换后的后置命令
     * @throws FrontendDeploymentException 校验、切换或回滚失败时抛出
     */
    public void deploy(Path sourceArchive,
                       Path targetDirectory,
                       List<String> preservePaths,
                       String deploymentId,
                       BiConsumer<Integer, String> progressListener,
                       Consumer<String> outputListener,
                       Runnable postDeployAction) {
        Path normalizedTarget = targetDirectory.toAbsolutePath().normalize();
        Path parent = normalizedTarget.getParent();
        Path targetName = normalizedTarget.getFileName();
        if (parent == null || targetName == null) {
            throw new FrontendDeploymentException("前端发布路径不能是文件系统根目录");
        }

        ReentrantLock lock = DEPLOY_LOCKS.computeIfAbsent(normalizedTarget, ignored -> new ReentrantLock());
        if (!lock.tryLock()) {
            throw new FrontendDeploymentException("该前端发布目录已有部署任务，请稍后重试");
        }

        String safeDeploymentId = sanitizeDeploymentId(deploymentId);
        Path staging = parent.resolve("." + targetName + "." + safeDeploymentId + ".staging");
        Path backup = parent.resolve("." + targetName + "." + safeDeploymentId + ".backup");
        Path failed = parent.resolve("." + targetName + "." + safeDeploymentId + ".failed");
        boolean currentMoved = false;
        boolean newVersionActive = false;

        try {
            Files.createDirectories(parent);
            ensureGeneratedPathAbsent(staging);
            ensureGeneratedPathAbsent(backup);
            ensureGeneratedPathAbsent(failed);

            prepareStaging(sourceArchive, normalizedTarget, staging, preservePaths, progressListener, outputListener);

            publishProgress(progressListener, 80, "正在切换前端正式目录");
            if (Files.exists(normalizedTarget)) {
                moveDirectory(normalizedTarget, backup);
                currentMoved = true;
            }
            try {
                moveDirectory(staging, normalizedTarget);
                newVersionActive = true;
            } catch (RuntimeException ex) {
                if (currentMoved) {
                    moveDirectory(backup, normalizedTarget);
                    currentMoved = false;
                }
                throw ex;
            }

            publish(outputListener, "前端目录切换完成: " + normalizedTarget);
            postDeployAction.run();
            cleanupOldBackups(parent, targetName.toString(), outputListener);
        } catch (Exception ex) {
            if (newVersionActive || currentMoved) {
                rollback(normalizedTarget, backup, failed, newVersionActive, currentMoved, outputListener, ex);
            }
            if (ex instanceof FrontendDeploymentException) {
                throw (FrontendDeploymentException) ex;
            }
            throw new FrontendDeploymentException("前端发布失败，已保留原线上版本", safeMessage(ex), ex);
        } finally {
            deleteQuietly(staging, outputListener);
            lock.unlock();
            if (!lock.hasQueuedThreads()) {
                DEPLOY_LOCKS.remove(normalizedTarget, lock);
            }
        }
    }

    private void prepareStaging(Path sourceArchive,
                                Path currentDirectory,
                                Path staging,
                                List<String> preservePaths,
                                BiConsumer<Integer, String> progressListener,
                                Consumer<String> outputListener) throws IOException {
        List<String> normalizedPreservePaths = archiveValidator.normalizePreservePaths(preservePaths);
        boolean firstDeployment = isFirstDeployment(currentDirectory);
        List<String> filteredPreservePaths = firstDeployment ? Collections.emptyList() : normalizedPreservePaths;
        publishProgress(progressListener, 30, "正在校验前端发布包");
        FrontendArchiveValidator.ArchiveManifest manifest = archiveValidator.validate(sourceArchive, filteredPreservePaths);
        if (firstDeployment) {
            validateFirstDeploymentFiles(manifest, normalizedPreservePaths);
            publish(outputListener, "未发现服务器 config.js，识别为首次部署，将采用 ZIP 内保护文件");
        } else {
            validateProtectedFiles(currentDirectory, normalizedPreservePaths);
        }

        publishProgress(progressListener, 45, "正在展开前端预发布目录");
        Files.createDirectory(staging);
        archiveValidator.extract(sourceArchive, staging, manifest, outputListener);
        if (firstDeployment) {
            publishProgress(progressListener, 60, "首次部署正在初始化服务器保护文件");
            publish(outputListener, "首次部署已采用 ZIP 内保护文件: " + String.join(", ", normalizedPreservePaths));
        } else {
            publishProgress(progressListener, 60, "正在合并服务器保护文件");
            copyProtectedFiles(currentDirectory, staging, normalizedPreservePaths, outputListener);
        }
        validateStagingDirectory(staging);
    }

    /**
     * 仅校验上传的前端 ZIP 是否满足平台安全限制。
     *
     * @param sourceArchive 上传后的 ZIP 路径
     * @throws FrontendDeploymentException ZIP 不合法或超限时抛出
     */
    public void validateArchiveForUpload(Path sourceArchive) {
        archiveValidator.validate(sourceArchive, new ArrayList<>());
    }

    private boolean isFirstDeployment(Path current) {
        return Files.notExists(current.resolve("config.js").normalize());
    }

    private void validateFirstDeploymentFiles(FrontendArchiveValidator.ArchiveManifest manifest,
                                              List<String> preservePaths) {
        Set<String> archiveFiles = new HashSet<>();
        for (FrontendArchiveValidator.ArchiveEntry entry : manifest.getEntries()) {
            if (!entry.isDirectory()) {
                archiveFiles.add(entry.getNormalizedName());
            }
        }
        List<String> missingPaths = preservePaths.stream()
                .filter(path -> !archiveFiles.contains(path))
                .collect(Collectors.toList());
        if (!missingPaths.isEmpty()) {
            throw new FrontendDeploymentException(
                    "首次部署的 ZIP 缺少服务器保护文件: " + String.join(", ", missingPaths)
            );
        }
    }

    private void validateProtectedFiles(Path current, List<String> preservePaths) {
        for (String preservePath : preservePaths) {
            Path source = current.resolve(preservePath).normalize();
            if (!source.startsWith(current) || !Files.isRegularFile(source) || !Files.isReadable(source)) {
                throw new FrontendDeploymentException("服务器保护文件不存在或不可读: " + preservePath);
            }
        }
    }

    private void copyProtectedFiles(Path current,
                                    Path staging,
                                    List<String> preservePaths,
                                    Consumer<String> outputListener) {
        for (String preservePath : preservePaths) {
            Path source = current.resolve(preservePath).normalize();
            Path target = staging.resolve(preservePath).normalize();
            try {
                Files.createDirectories(target.getParent());
                Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
                String sourceDigest = sha256(source);
                String targetDigest = sha256(target);
                if (!sourceDigest.equals(targetDigest)) {
                    throw new FrontendDeploymentException("服务器保护文件复制校验失败: " + preservePath);
                }
                publish(outputListener, "已保留服务器文件: " + preservePath + " (sha256=" + sourceDigest + ")");
            } catch (FrontendDeploymentException ex) {
                throw ex;
            } catch (IOException ex) {
                throw new FrontendDeploymentException("服务器保护文件复制失败: " + preservePath, safeMessage(ex), ex);
            }
        }
    }

    private void validateStagingDirectory(Path staging) {
        try (Stream<Path> paths = Files.walk(staging)) {
            boolean hasFile = paths.anyMatch(Files::isRegularFile);
            if (!hasFile) {
                throw new FrontendDeploymentException("前端预发布目录中没有可部署文件");
            }
        } catch (FrontendDeploymentException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new FrontendDeploymentException("无法校验前端预发布目录", safeMessage(ex), ex);
        }
    }

    private void rollback(Path target,
                          Path backup,
                          Path failed,
                          boolean newVersionActive,
                          boolean currentMoved,
                          Consumer<String> outputListener,
                          Exception originalException) {
        try {
            if (newVersionActive && Files.exists(target)) {
                moveDirectory(target, failed);
            }
            if (currentMoved && Files.exists(backup)) {
                moveDirectory(backup, target);
            }
            deleteQuietly(failed, outputListener);
            publish(outputListener, "前端发布失败，已自动恢复上一版本");
        } catch (Exception rollbackException) {
            String detail = "deployError=" + safeMessage(originalException)
                    + ", rollbackError=" + safeMessage(rollbackException)
                    + ", backup=" + backup
                    + ", failed=" + failed;
            throw new FrontendDeploymentException("前端发布失败且自动回滚失败，需要人工处理", detail, rollbackException);
        }
    }

    private void cleanupOldBackups(Path parent, String targetName, Consumer<String> outputListener) {
        String prefix = "." + targetName + ".";
        try (Stream<Path> children = Files.list(parent)) {
            List<Path> backups = children
                    .filter(path -> {
                        String name = path.getFileName().toString();
                        return name.startsWith(prefix) && name.endsWith(".backup") && Files.isDirectory(path);
                    })
                    .sorted(Comparator.comparingLong(this::lastModified).reversed())
                    .collect(Collectors.toList());
            for (int i = backupRetention; i < backups.size(); i++) {
                deleteRecursively(backups.get(i));
            }
        } catch (Exception ex) {
            publish(outputListener, "历史备份清理失败，不影响本次发布: " + safeMessage(ex));
        }
    }

    private void ensureGeneratedPathAbsent(Path path) {
        if (Files.exists(path)) {
            throw new FrontendDeploymentException("检测到同名部署临时目录，请先人工核查: " + path);
        }
    }

    private void moveDirectory(Path source, Path target) {
        try {
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(source, target);
            }
        } catch (IOException ex) {
            throw new FrontendDeploymentException("前端发布目录切换失败", "source=" + source + ", target=" + target + ", error=" + safeMessage(ex), ex);
        }
    }

    private String sha256(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(path)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                }
            }
            StringBuilder hex = new StringBuilder();
            for (byte value : digest.digest()) {
                hex.append(String.format(Locale.ROOT, "%02x", value));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not supported", ex);
        }
    }

    private long lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException ex) {
            return Long.MIN_VALUE;
        }
    }

    private void deleteQuietly(Path path, Consumer<String> outputListener) {
        if (!Files.exists(path)) {
            return;
        }
        try {
            deleteRecursively(path);
        } catch (IOException ex) {
            publish(outputListener, "临时目录清理失败，请人工核查: " + path);
        }
    }

    private void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            List<Path> targets = paths.sorted(Comparator.reverseOrder()).collect(Collectors.toList());
            for (Path target : targets) {
                Files.deleteIfExists(target);
            }
        }
    }

    private String sanitizeDeploymentId(String deploymentId) {
        String value = deploymentId == null ? "unknown" : deploymentId.replaceAll("[^A-Za-z0-9_-]", "");
        return value.isEmpty() ? "unknown" : value;
    }

    private void publishProgress(BiConsumer<Integer, String> listener, int progress, String message) {
        if (listener != null) {
            listener.accept(progress, message);
        }
    }

    private void publish(Consumer<String> listener, String message) {
        if (listener != null) {
            listener.accept(message);
        }
    }

    private String safeMessage(Throwable throwable) {
        if (throwable == null || throwable.getMessage() == null || throwable.getMessage().trim().isEmpty()) {
            return throwable == null ? "未知错误" : throwable.getClass().getSimpleName();
        }
        return throwable.getMessage();
    }
}
