package com.windsoft.shipyard.controller;

import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.DeployHistory;
import com.windsoft.shipyard.entity.UploadedFile;
import com.windsoft.shipyard.service.CenterCapabilities;
import com.windsoft.shipyard.service.DeployConfigService;
import com.windsoft.shipyard.service.DeployHistoryService;
import com.windsoft.shipyard.service.PlatformUpdateSettingsService;
import com.windsoft.shipyard.service.UploadedFileService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.stream.Collectors;

/**
 * @author xiesong
 * @date 2025/11/13
 * @description 界面初始化
 */
@Controller
@RequiredArgsConstructor
public class MainController {

    private static final DateTimeFormatter DISPLAY_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final CenterCapabilities center;
    private final DeployConfigService configService;
    private final UploadedFileService fileService;
    private final DeployHistoryService historyService;

    /**
     * 打开 Vue 3 控制台，不进行服务端模板渲染。
     * @return 控制台静态入口
     */
    @GetMapping({"/", "/console", "/console/"})
    public String console() {
        return "forward:/console/index.html";
    }

    /**
     * 加载首页数据并隐藏平台自身更新的内部部署配置。
     *
     * @param model 首页模板数据模型
     * @return 首页模板名称
     */
    @GetMapping("/legacy")
    public String index(Model model) {
        model.addAttribute("canEditProjectSettings", center.hasFullAccess());
        List<DeployConfig> configs = configService.getAllConfigs().stream()
                .filter(config -> !PlatformUpdateSettingsService.CONFIG_CODE.equals(config.getCode()))
                .collect(Collectors.toList());
        List<UploadedFile> files = fileService.getRecentFiles(20);
        List<UploadedFile> recentFiles = fileService.getRecentFiles(10);
        List<DeployHistory> deployments = historyService.getRecentDeployments(10);

        applyUploadTimeText(files);
        applyUploadTimeText(recentFiles);

        configs.forEach(config -> {
            List<UploadedFile> configFiles = fileService.getFilesByConfigId(config.getId(), 5);
            applyUploadTimeText(configFiles);
            config.setFileCount(configFiles.size());
            config.setTotalFileSize(configFiles.stream().mapToLong(UploadedFile::getSize).sum());
            config.setTotalFileSizeText(fileService.getFileSizeFormatted(config.getTotalFileSize()));
            List<DeployHistory> latestDeployments = historyService.getDeploymentsByConfigId(config.getId(), 1);
            config.setDeployHistoryCount(historyService.countDeploymentsByConfigId(config.getId()));
            if (!configFiles.isEmpty()) {
                config.setLatestFileId(configFiles.get(0).getId());
                config.setLatestFileName(configFiles.get(0).getName());
                config.setLatestFileUploadTime(configFiles.get(0).getUploadTime());
                config.setLatestFileUploadTimeText(formatDateTime(configFiles.get(0).getUploadTime()));
            }
            if (!latestDeployments.isEmpty()) {
                DeployHistory latestDeployment = latestDeployments.get(0);
                config.setLatestDeployTime(latestDeployment.getDeployTime());
                config.setLatestDeployTimeText(latestDeployment.getDeployTimeText());
            } else {
                config.setLatestDeployTimeText("暂无发布");
            }
        });

        // 获取系统资源使用情况
        String cpuUsage = getCpuUsage();
        String memoryUsage = getMemoryUsage();
        String diskUsage = getDiskUsage();

        model.addAttribute("configs", configs);
        model.addAttribute("files", files);
        model.addAttribute("recentFiles", recentFiles);
        model.addAttribute("deployments", deployments);
        model.addAttribute("cpuUsage", cpuUsage);
        model.addAttribute("memoryUsage", memoryUsage);
        model.addAttribute("diskUsage", diskUsage);

        return "index";
    }

    private void applyUploadTimeText(List<UploadedFile> files) {
        files.forEach(file -> file.setUploadTimeText(formatDateTime(file.getUploadTime())));
    }

    private String formatDateTime(LocalDateTime dateTime) {
        return dateTime == null ? "" : DISPLAY_TIME_FORMATTER.format(dateTime);
    }

    private String getCpuUsage() {
        try {
            OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
            double systemLoad = osBean.getSystemLoadAverage();
            int processors = osBean.getAvailableProcessors();

            if (systemLoad >= 0) {
                double cpuUsage = (systemLoad / processors) * 100;
                return String.format("%.2f", Math.min(cpuUsage, 100.0)) + "%";
            }
        } catch (Exception e) {
            // ignore
        }
        return "N/A";
    }

    private String getMemoryUsage() {
        try {
            Runtime runtime = Runtime.getRuntime();
            long totalMemory = runtime.totalMemory();
            long freeMemory = runtime.freeMemory();
            long usedMemory = totalMemory - freeMemory;
            double memoryUsage = ((double) usedMemory / totalMemory) * 100;
            return String.format("%.2f", memoryUsage) + "%";
        } catch (Exception e) {
            // ignore
        }
        return "N/A";
    }

    private String getDiskUsage() {
        try {
            File root = new File("/");
            long totalSpace = root.getTotalSpace();
            long freeSpace = root.getFreeSpace();
            long usedSpace = totalSpace - freeSpace;

            if (totalSpace > 0) {
                double diskUsage = ((double) usedSpace / totalSpace) * 100;
                return String.format("%.2f", diskUsage) + "%";
            }
        } catch (Exception e) {
            // ignore
        }
        return "N/A";
    }
}
