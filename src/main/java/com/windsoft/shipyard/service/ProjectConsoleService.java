package com.windsoft.shipyard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.windsoft.shipyard.dto.ProjectConsoleSettings;
import com.windsoft.shipyard.dto.ProjectConsoleSettings.*;
import com.windsoft.shipyard.entity.DeployConfig;
import com.windsoft.shipyard.entity.DeployConfig.DeployType;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import javax.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * @author xiesong
 * @date 2026-11-17
 * @description 项目工作目录、脚本上传安装、参数环境注入和脱敏 JSON 导出
 */
@Service
public class ProjectConsoleService {
    private static final String CONFIG_MESSAGE_1 = "服务配置版本无效";
    private static final String CONFIG_MESSAGE_2 = "Java 与 Python 工作目录不能相同或相互包含";
    private static final String RUNTIME_CUSTOM = "CUSTOM";
    private static final String RUNTIME_JAVA = "JAVA";
    private static final String RUNTIME_PYTHON = "PYTHON";
    private static final String CONFIG_MESSAGE_6 = "运行环境无效";
    private static final String CONFIG_MESSAGE_7 = "参数最多100项";
    private static final int MAX_PARAMETERS = 100;
    private static final int MAX_ENV_FILE_BYTES = 256 * 1024;
    private static final String CONFIG_MESSAGE_10 = "请将服务发布机制切换为资源包 + 启动脚本";
    private static final String SOURCE_DIRECTORY = "sources";
    private static final String CONFIG_MESSAGE_12 = "服务部署目标须设为所选工作目录的 sources 子目录";
    private static final String CONFIG_MESSAGE_13 = "脚本须为1至256KB文本文件";
    private static final int MAX_SCRIPT_BYTES = 262144;
    private static final String CONFIG_MESSAGE_15 = "脚本须使用 UTF-8 文本";
    private static final char CONFIG_MESSAGE_16 = '\ufffd';
    private static final String CONFIG_MESSAGE_17 = "已有脚本不会被覆盖，请先通过文件管理备份并移除旧文件";
    private static final String LOGS_DIRECTORY = "logs";
    private static final String RUN_DIRECTORY = "run";
    private static final String RUNTIME_VALUE = "runtime/";
    private static final String SHIPYARD_ARTIFACT_VALUE = "SHIPYARD_ARTIFACT";
    private static final String CONFIG_MESSAGE_22 = "服务部署目标须为当前工作目录的 sources 子目录，且不能为链接";
    private static final String CONFIG_MESSAGE_23 = "参数值不能包含空字符，且最长8192字符";
    private static final int MAX_PARAMETER_LENGTH = 8192;
    private static final int MAX_LOG_PATH_LENGTH = 2048;
    private static final String CONFIG_MESSAGE_25 = "工作目录不得为符号链接或文件系统根目录";
    private static final String CONFIG_MESSAGE_26 = "工作目录必须是服务器已有的绝对目录";
    private static final String CONFIG_MESSAGE_27 = "请先设置已有的绝对工作目录";
    private static final String CONFIG_MESSAGE_28 = "请选择 Java 或 Python 环境";
    private static final String CONFIG_MESSAGE_29 = "脚本不存在或为链接";
    private static final String CONFIG_MESSAGE_30 = "脚本目录不能是链接";
    private static final String JAVA_SCRIPT = "shipyard-java-start.sh";
    private static final String LEGACY_JAVA_SCRIPT = "start-java.sh";
    private static final String LEGACY_PYTHON_SCRIPT = "start-python-container.sh";
    private static final String CONFIG_MESSAGE_32 = "脚本名称与运行环境不匹配";
    private static final String PYTHON_HELPER = "runtime-tools.py";
    private static final String PYTHON_SCRIPT = "shipyard-python-start.sh";
    private static final String POSIX_VIEW = "posix";
    private static final String PRIVATE_FILE_MODE = "rw-------";

    private final ConsoleRelationalStore store;private final ObjectMapper mapper;private final DeployConfigService configs;
    @org.springframework.beans.factory.annotation.Autowired
    private PythonDependencyRepository dependencyRepository;
    @org.springframework.beans.factory.annotation.Autowired
    private PlatformTransactionManager transactionManager;
    @Value("${app.resource-root:${user.dir}}")
    private String resourceRoot;
    private ProjectConsoleSettings settings=new ProjectConsoleSettings();
    private static final Set<String> RESERVED=new HashSet<>(Arrays.asList("PATH","BASH_ENV","ENV","SHELLOPTS","BASHOPTS","CDPATH","IFS","JAVA_TOOL_OPTIONS","JDK_JAVA_OPTIONS","_JAVA_OPTIONS","LD_PRELOAD","LD_LIBRARY_PATH","PYTHONPATH","PYTHONHOME","JAVA_HOME","JAVA_BIN"));
    /** 创建项目扩展配置服务。
     * @param store 数据库事务存储
     * @param mapper JSON 转换器
     * @param configs 已有项目服务
     */
    public ProjectConsoleService(ConsoleRelationalStore store,ObjectMapper mapper,DeployConfigService configs) { this.store=store;this.mapper=mapper;this.configs=configs; }
    /** 加载扩展配置，损坏时拒绝启动，不覆盖已有配置。 */
    @PostConstruct
    public synchronized void load() {
        settings=store.loadProjectSettings();
        if(settings==null || settings.getVersion()!=1 || settings.getProjects()==null) { throw new IllegalStateException(CONFIG_MESSAGE_1); }
        for (String runtime : Arrays.asList(RUNTIME_JAVA, RUNTIME_PYTHON)) {
            String directory = RUNTIME_JAVA.equals(runtime) ? settings.getJavaRoot() : settings.getPythonRoot();
            if (directory == null || directory.trim().isEmpty()) continue;
            try { ensureBuiltinScripts(runtime, root(directory)); }
            catch (IOException | IllegalArgumentException ex) {
                org.slf4j.LoggerFactory.getLogger(ProjectConsoleService.class).warn("启动时同步 {} 内置脚本失败，发布前将重试: {}", runtime, ex.getMessage());
            }
        }
    }
    /** 查询发布工作根目录。
     * @return 不含项目秘密的目录配置
     */
    public synchronized ProjectConsoleSettings roots() { ProjectConsoleSettings s=new ProjectConsoleSettings();s.setJavaRoot(settings.getJavaRoot());s.setPythonRoot(settings.getPythonRoot());return s; }
    /** 保存已有工作目录并同步当前版本内置脚本，旧文件先备份。
     * @param input 根目录设置
     * @return 已保存的目录
     * @throws IllegalArgumentException 路径不存在、为链接或两个目录重叠
     */
    public synchronized ProjectConsoleSettings roots(ProjectConsoleSettings input) {
        ProjectConsoleSettings checked = validateRoots(input);
        Path java=Paths.get(checked.getJavaRoot()),python=Paths.get(checked.getPythonRoot());
        try {
            ensureBuiltinScripts("JAVA", java);
            ensureBuiltinScripts("PYTHON", python);
        } catch (IOException ex) {
            throw new IllegalArgumentException("内置启动脚本展开失败，请检查目录权限", ex);
        }
        ProjectConsoleSettings next=copy();next.setJavaRoot(java.toString());next.setPythonRoot(python.toString());save(next);return roots();
    }
    /** 校验目标发布目录，不写目录或配置。
     * @param input 待应用的路径
     * @return 通过验证的绝对路径
     * @throws IllegalArgumentException 路径不存在、为链接或目录重叠
     */
    public ProjectConsoleSettings validateRoots(ProjectConsoleSettings input) {
        Path java = root(input.getJavaRoot()), python = root(input.getPythonRoot());
        if (java.startsWith(python) || python.startsWith(java)) throw new IllegalArgumentException(CONFIG_MESSAGE_2);
        ProjectConsoleSettings checked = new ProjectConsoleSettings();
        checked.setJavaRoot(java.toString());
        checked.setPythonRoot(python.toString());
        return checked;
    }
    /** 检查用户填写的目录，不创建目录或同步脚本。
     * @param input Java 与 Python 的目标目录
     * @return 尚不存在的规范化绝对路径
     * @throws IllegalArgumentException 路径不合法、无法访问或两个目录重叠
     */
    public List<String> missingRoots(ProjectConsoleSettings input) {
        List<String> missing = new ArrayList<>();
        for (Path directory : requestedRoots(input)) {
            if (!missingParents(directory).isEmpty()) missing.add(directory.toString());
        }
        return missing;
    }

    /** 保存工作目录，先检查两条路径及用户确认，再补齐缺失的目录层级。
     * @param input Java 与 Python 的目标目录
     * @param confirmedDirectories 用户确认创建的规范化绝对路径
     * @return 已保存的目录
     * @throws IllegalArgumentException 路径无效、缺失目录未经确认或创建失败
     */
    public synchronized ProjectConsoleSettings roots(ProjectConsoleSettings input, Set<String> confirmedDirectories) {
        List<Path> directories = requestedRoots(input);
        Set<Path> directoriesToCreate = new LinkedHashSet<>();
        for (Path directory : directories) {
            List<Path> missing = missingParents(directory);
            if (!missing.isEmpty() && (confirmedDirectories == null || !confirmedDirectories.contains(directory.toString()))) {
                throw new IllegalArgumentException("工作目录不存在，请确认创建后再保存：" + directory);
            }
            directoriesToCreate.addAll(missing);
        }
        try {
            for (Path directory : directoriesToCreate) {
                existingDirectory(directory.getParent());
                try {
                    Files.createDirectory(directory);
                } catch (FileAlreadyExistsException ex) {
                    existingDirectory(directory);
                }
            }
        } catch (IOException | SecurityException ex) {
            throw new IllegalArgumentException("无法创建工作目录，请检查路径和目录权限后重试", ex);
        }
        ProjectConsoleSettings normalized = new ProjectConsoleSettings();
        normalized.setJavaRoot(directories.get(0).toString());
        normalized.setPythonRoot(directories.get(1).toString());
        return roots(normalized);
    }

    private static List<Path> requestedRoots(ProjectConsoleSettings input) {
        Path java = requestedRoot(input.getJavaRoot());
        Path python = requestedRoot(input.getPythonRoot());
        if (java.startsWith(python) || python.startsWith(java)) throw new IllegalArgumentException(CONFIG_MESSAGE_2);
        return Arrays.asList(java, python);
    }

    private static Path requestedRoot(String value) {
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException("请填写 Java 与 Python 的部署目录");
        Path path = Paths.get(value.trim()).normalize();
        if (!path.isAbsolute()) throw new IllegalArgumentException("请输入服务器上的绝对路径：" + value);
        if (path.getParent() == null) throw new IllegalArgumentException(CONFIG_MESSAGE_25);
        return path;
    }

    private static List<Path> missingParents(Path directory) {
        List<Path> missing = new ArrayList<>();
        Path current = directory;
        try {
            while (current != null) {
                try {
                    existingDirectory(current);
                    Collections.reverse(missing);
                    return missing;
                } catch (NoSuchFileException ex) {
                    missing.add(current);
                    current = current.getParent();
                }
            }
        } catch (IOException | SecurityException ex) {
            throw new IllegalArgumentException("工作目录无法访问：" + directory, ex);
        }
        throw new IllegalArgumentException("无法访问工作目录所在的文件系统：" + directory);
    }

    private static void existingDirectory(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attributes.isSymbolicLink() || !path.toRealPath().equals(path)) {
            throw new IllegalArgumentException("工作目录及其上级目录不能是链接：" + path);
        }
        if (!attributes.isDirectory()) throw new IllegalArgumentException("路径被同名文件占用：" + path);
    }

    /** 查询项目参数；敏感值不回传。
     * @param id 项目主键
     * @return 脱敏项目参数
     */
    public synchronized ProjectProfile profile(Long id) { return masked(raw(configs.requireConfig(id).getId().toString())); }
    /** 保存参数与启动脚本选择，分别保留未填写的敏感默认值和服务值。
     * @param id 项目主键
     * @param input 参数和脚本
     * @return 脱敏配置
     * @throws IllegalArgumentException 参数、脚本或运行类型无效
     */
    public synchronized ProjectProfile profile(Long id,ProjectProfile input) {
        DeployConfig config=configs.requireConfig(id);ProjectProfile previous=raw(config.getId().toString());
        if(!Arrays.asList(RUNTIME_JAVA,RUNTIME_PYTHON,RUNTIME_CUSTOM).contains(input.getRuntime())) { throw new IllegalArgumentException(CONFIG_MESSAGE_6); }
        if(input.getParameters()==null || input.getParameters().size()>MAX_PARAMETERS) { throw new IllegalArgumentException(CONFIG_MESSAGE_7); }
        Set<String> names=new HashSet<>();for(Parameter p:input.getParameters()) {
            if(p==null) { throw new IllegalArgumentException("参数不能为 null"); }
            if(p.getName()==null || !p.getName().matches("[A-Z][A-Z0-9_]{0,63}") || RESERVED.contains(p.getName()) || p.getName().startsWith("SHIPYARD_") || !names.add(p.getName())) { throw new IllegalArgumentException("参数名必须唯一且使用大写环境变量格式，不得覆盖保留变量"); }
            if(sensitiveName(p.getName())) { p.setSecret(true); }
            if (p.isSecret()) {
                Parameter old = previous.getParameters().stream()
                        .filter(parameter -> p.getName().equals(parameter.getName()) && sensitive(parameter))
                        .findFirst().orElse(null);
                if (old != null) {
                    if (p.getDefaultValue() == null || p.getDefaultValue().isEmpty()) {
                        p.setDefaultValue(old.getDefaultValue());
                    }
                    if (p.getValue() == null) {
                        p.setValue(old.getValue());
                    }
                }
            }
            validateValue(p.getDefaultValue());validateValue(p.getValue());if(p.isRequired() && effective(p).isEmpty()) { throw new IllegalArgumentException("必填参数为空: "+p.getName()); }
        }
        applyFixedProfile(DeployType.fromCode(config.getDeployType()), input);
        if(input.getScript()==null) { input.setScript(""); }
        input.setScript(canonicalScript(input.getRuntime(), input.getScript()));
        if(!input.getScript().isEmpty()) {
            if(!DeployType.fromCode(config.getDeployType()).capturesScriptRuntime()) { throw new IllegalArgumentException(CONFIG_MESSAGE_10); }
            scriptPath(input.getRuntime(),input.getScript(),true);
        }
        ProjectConsoleSettings next=copy();next.getProjects().put(config.getId().toString(),input);save(next);return masked(input);
    }

    /**
     * 导入 dotenv 文件并合并到当前服务参数；敏感参数只通过脱敏结果返回。
     *
     * @param id 服务配置主键
     * @param file dotenv 文件，支持 KEY=value、export KEY=value 及单引号或双引号值
     * @return 导入后的脱敏服务参数
     * @throws IOException 文件读取或 UTF-8 解码失败
     * @throws IllegalArgumentException 文件过大、格式无效、参数名受保护或重复
     */
    public synchronized ProjectProfile importEnv(Long id, MultipartFile file) throws IOException {
        configs.requireConfig(id);
        Map<String, String> values = readEnv(file);
        ProjectProfile imported = mapper.convertValue(raw(String.valueOf(id)), ProjectProfile.class);
        mergeParameters(imported, values);
        return profile(id, imported);
    }

    /**
     * 将用户提交的 dotenv 文件解析为参数草稿，不读取或修改服务配置。
     * @param file 用户选择的 UTF-8 参数文件
     * @return 可在当前表格中编辑的导入参数
     * @throws IOException 读取或解码失败
     * @throws IllegalArgumentException 文件格式、参数数量或值无效
     */
    public List<Parameter> previewEnv(MultipartFile file) throws IOException {
        return previewParameters(readEnv(file));
    }

    /** 按 dotenv 语法解析文本，不读取或修改服务配置。
     * @param text 粘贴或从服务器文件读取的文本
     * @return 可编辑的服务参数草稿
     * @throws IOException 文本解码失败
     * @throws IllegalArgumentException 内容为空、过大或参数不合法
     */
    public List<Parameter> previewEnvText(String text) throws IOException {
        if (text == null || text.length() > MAX_ENV_FILE_BYTES || text.trim().isEmpty()) {
            throw new IllegalArgumentException("参数文本为空或超过 256 KiB");
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_ENV_FILE_BYTES) throw new IllegalArgumentException("参数文本超过 256 KiB");
        return previewParameters(parseEnv(bytes));
    }

    private List<Parameter> previewParameters(Map<String, String> values) {
        if (values.size() > MAX_PARAMETERS) throw new IllegalArgumentException(CONFIG_MESSAGE_7);
        values.values().forEach(this::validateValue);
        ProjectProfile draft = new ProjectProfile();
        mergeParameters(draft, values);
        return draft.getParameters();
    }

    private Map<String, String> readEnv(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty() || file.getSize() > MAX_ENV_FILE_BYTES) {
            throw new IllegalArgumentException(".env 文件为空或超过 256 KiB");
        }
        return parseEnv(file.getBytes());
    }

    /**
     * 在同一事务内保存服务启动机制和可选参数草稿，并派生平台托管路径。
     * @param config 待保存的服务配置，内置脚本服务可指定资源包匹配规则
     * @param parameterFile 可选 dotenv 文件内容，兼容旧客户端
     * @param input 可选参数和启动脚本配置
     * @return 已保存的服务配置
     * @throws IllegalArgumentException 工作目录、脚本或参数无效
     */
    public synchronized DeployConfig saveConfiguredService(DeployConfig config, String parameterFile, ProjectProfile input) {
        DeployType type = DeployType.fromCode(config.getDeployType());
        if (!type.isBuiltinScript() && type != DeployType.FREE_SCRIPT && type != DeployType.DOCKER_COMMAND
                && parameterFile == null && input == null) return configs.saveConfig(config);
        Map<String, String> imported = Collections.emptyMap();
        if (parameterFile != null) {
            byte[] bytes = parameterFile.getBytes(StandardCharsets.UTF_8);
            if (bytes.length == 0 || bytes.length > MAX_ENV_FILE_BYTES) {
                throw new IllegalArgumentException(".env 文件为空或超过 256 KiB");
            }
            try {
                imported = parseEnv(bytes);
            } catch (IOException ex) {
                throw new IllegalArgumentException("无法读取 .env 文件", ex);
            }
        }
        ProjectProfile profile = input != null ? input : config.getId() == null ? new ProjectProfile()
                : mapper.convertValue(raw(String.valueOf(config.getId())), ProjectProfile.class);
        applyFixedProfile(type, profile);
        if (type.isBuiltinScript()) {
            boolean java = type == DeployType.JAVA_SCRIPT;
            Path work = root(java ? settings.getJavaRoot() : settings.getPythonRoot());
            try {
                ensureBuiltinScripts(profile.getRuntime(), work);
            } catch (IOException ex) {
                throw new IllegalArgumentException("无法安装平台启动脚本", ex);
            }
            scriptPath(profile.getRuntime(), profile.getScript(), true);
            Path source = work.resolve(SOURCE_DIRECTORY);
            if (Files.isSymbolicLink(source)) throw new IllegalArgumentException(CONFIG_MESSAGE_22);
            config.setDeployPath(source.toString());
            config.setWorkingDirectory("");
            config.setCommand("");
            config.setCommandExecutor("BASH");
            if (config.getFilePattern() == null || config.getFilePattern().trim().isEmpty()) {
                config.setFilePattern(java ? DeployConfigService.UNBOUND_JAVA_PATTERN
                        : DeployConfigService.UNBOUND_PYTHON_PATTERN);
            }
        } else if (type == DeployType.DOCKER_COMMAND) {
            config.setDeployPath(Paths.get(resourceRoot).toAbsolutePath().normalize().resolve("artifact")
                    .resolve(config.getCode()).toString());
            config.setWorkingDirectory("");
            config.setFilePattern("(?!)");
        }
        if (!imported.isEmpty()) {
            if (profile.getParameters() == null || profile.getParameters().stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("参数列表或参数不能为 null");
            }
            mergeParameters(profile, imported);
        }
        ProjectConsoleSettings previous = settings;
        try {
            return new TransactionTemplate(transactionManager).execute(status -> {
                DeployConfig saved = configs.saveConfig(config);
                profile(saved.getId(), profile);
                return saved;
            });
        } catch (RuntimeException ex) {
            settings = previous;
            throw ex;
        }
    }

    private void applyFixedProfile(DeployType type, ProjectProfile profile) {
        if (type.isBuiltinScript()) {
            boolean java = type == DeployType.JAVA_SCRIPT;
            profile.setRuntime(java ? RUNTIME_JAVA : RUNTIME_PYTHON);
            profile.setScript(java ? JAVA_SCRIPT : PYTHON_SCRIPT);
        } else if (type == DeployType.FREE_SCRIPT || type == DeployType.DOCKER_COMMAND) {
            profile.setRuntime(RUNTIME_CUSTOM);
            profile.setScript("");
        }
    }

    /**
     * 读取传给业务容器的服务参数，不把参数应用到 Docker CLI 进程。
     * @param configId 服务配置主键
     * @return 按参数名排序的业务容器环境变量
     */
    public synchronized Map<String, String> dockerEnvironment(Long configId) {
        Map<String, String> values = new TreeMap<>();
        raw(String.valueOf(configId)).getParameters().stream()
                .filter(parameter -> !"PROJECT_LOG_PATH".equals(parameter.getName()))
                .forEach(parameter -> values.put(parameter.getName(), effective(parameter)));
        return values;
    }

    private void mergeParameters(ProjectProfile imported, Map<String, String> values) {
        Map<String, Parameter> existing = new LinkedHashMap<>();
        for (Parameter parameter : imported.getParameters()) existing.put(parameter.getName(), parameter);
        for (Map.Entry<String, String> entry : values.entrySet()) {
            Parameter parameter = existing.get(entry.getKey());
            if (parameter == null) {
                parameter = new Parameter();
                parameter.setName(entry.getKey());
                parameter.setLabel(entry.getKey());
                parameter.setDefaultValue("");
                parameter.setRequired(false);
                parameter.setSecret(sensitiveName(entry.getKey()));
                imported.getParameters().add(parameter);
                existing.put(entry.getKey(), parameter);
            }
            parameter.setValue(entry.getValue().isEmpty() && parameter.isSecret() ? null : entry.getValue());
        }
    }

    /**
     * 更新现有参数的服务值，未提交的参数和敏感空值保留原值。
     * @param id 项目主键
     * @param updates 按参数名匹配的值，参数定义以当前存储为准
     * @return 更新后脱敏的项目参数
     * @throws IllegalArgumentException 包含未知或重复参数、非法值，或将必填参数置空
     */
    public synchronized ProjectProfile updateParameterValues(Long id, List<Parameter> updates) {
        String key = configs.requireConfig(id).getId().toString();
        if (updates == null || updates.size() > MAX_PARAMETERS) {
            throw new IllegalArgumentException(CONFIG_MESSAGE_7);
        }
        ProjectProfile updated = mapper.convertValue(raw(key), ProjectProfile.class);
        Map<String, Parameter> existing = new HashMap<>();
        for (Parameter parameter : updated.getParameters()) existing.put(parameter.getName(), parameter);
        Set<String> seen = new HashSet<>();
        boolean changed = false;
        for (Parameter update : updates) {
            Parameter parameter = update == null ? null : existing.get(update.getName());
            if (parameter == null || !seen.add(update.getName())) {
                throw new IllegalArgumentException("只能更新已有参数，每个参数只能提交一次");
            }
            String value = update.getValue();
            if ((value == null && sensitive(parameter)) || Objects.equals(value, parameter.getValue())) continue;
            validateValue(value);
            parameter.setValue(value);
            if (parameter.isRequired() && effective(parameter).isEmpty()) {
                throw new IllegalArgumentException("必填参数为空: " + parameter.getName());
            }
            changed = true;
        }
        if (changed) {
            ProjectConsoleSettings next = copy();
            next.getProjects().put(key, updated);
            save(next);
        }
        return masked(updated);
    }
    /**
     * 保存项目之前，校验待保存的部署设置与已选启动脚本的工作目录是否一致。
     *
     * @param config 尚未写入数据库的项目配置
     * @throws IllegalArgumentException 发布机制、部署路径或工作目录不符合启动脚本要求
     */
    public synchronized void validateConfiguration(DeployConfig config) {
        DeployType type = DeployType.fromCode(config.getDeployType());
        if (type == DeployType.FREE_SCRIPT || type == DeployType.DOCKER_COMMAND || type.isBuiltinScript()) return;
        if (config.getId() == null) { return; }
        ProjectProfile profile = raw(config.getId().toString());
        if (profile.getScript().isEmpty()) { return; }
        if (!type.capturesScriptRuntime()) {
            throw new IllegalArgumentException(CONFIG_MESSAGE_10);
        }
        Path work = root(RUNTIME_JAVA.equals(profile.getRuntime()) ? settings.getJavaRoot() : settings.getPythonRoot());
        Path expected = work.resolve(SOURCE_DIRECTORY);
        Path target = Paths.get(config.getDeployPath()).toAbsolutePath().normalize();
        if (!target.equals(expected)) {
            throw new IllegalArgumentException(CONFIG_MESSAGE_12 + "：" + expected);
        }
        if (Files.isSymbolicLink(target)) {
            throw new IllegalArgumentException(CONFIG_MESSAGE_22 + "：" + expected);
        }
    }
    /** 上传固定名称脚本，不执行；文件原子写入选定工作目录的 scripts 下。
     * @param runtime JAVA 或 PYTHON
     * @param file 文本脚本
     * @return 保存的文件名
     * @throws IOException 读取上传内容失败
     * @throws IllegalArgumentException 名称、大小或内容不合法
     */
    public synchronized String upload(String runtime,MultipartFile file) throws IOException {
        if(file.getSize()>MAX_SCRIPT_BYTES || file.isEmpty()) { throw new IllegalArgumentException(CONFIG_MESSAGE_13); }
        String name=file.getOriginalFilename();validateScriptName(runtime,name);
        byte[] data=file.getBytes();String text=new String(data,StandardCharsets.UTF_8).replace("\r\n","\n");if(text.indexOf(0)>=0 || text.indexOf(CONFIG_MESSAGE_16)>=0) { throw new IllegalArgumentException(CONFIG_MESSAGE_15); }
        Path target=scriptPath(runtime,name,false);if(Files.exists(target,LinkOption.NOFOLLOW_LINKS)) { throw new IllegalArgumentException(CONFIG_MESSAGE_17); }
        Files.write(target,text.getBytes(StandardCharsets.UTF_8),StandardOpenOption.CREATE_NEW);restrict(target);return name;
    }
    /** 安装当前版本内置脚本，同名旧文件先备份，自定义名称的脚本保留。
     * @param runtime 运行环境
     * @return 安装的脚本名称
     * @throws IOException 资源读取失败
     */
    public synchronized List<String> install(String runtime) throws IOException {
        if (!RUNTIME_JAVA.equals(runtime) && !RUNTIME_PYTHON.equals(runtime)) throw new IllegalArgumentException(CONFIG_MESSAGE_28);
        List<String> names="JAVA".equals(runtime) ? Collections.singletonList(JAVA_SCRIPT) : Arrays.asList(PYTHON_SCRIPT,PYTHON_HELPER,"dependency-bundle.py");
        Path work=root("JAVA".equals(runtime) ? settings.getJavaRoot() : settings.getPythonRoot());
        for(String dir:Arrays.asList(SOURCE_DIRECTORY,RUN_DIRECTORY,LOGS_DIRECTORY)) { Path child=work.resolve(dir);if(Files.isSymbolicLink(child)) { throw new IllegalArgumentException("工作子目录不能为链接"); }Files.createDirectories(child); }
        ensureBuiltinScripts(runtime, work);
        return names;
    }
    /** 为脚本注入环境参数，不拼接值为 shell 代码。
     * @param id 项目主键
     * @param artifact 已复制到发布目录的资源包
     * @return 仅当前进程使用的环境变量，Python 项目应用已配置的依赖仓库策略
     */
    public synchronized Map<String,String> environment(Long id,Path artifact) {
        return environment(id, artifact, null);
    }

    /**
     * 构建启动环境，并按已登记制品的依赖模式选择内置 Python 运行环境。
     * 共享 Wheel 收集继承仓库联网策略，已填写的服务值可覆盖该策略。
     * @param id 项目主键
     * @param artifact 已复制到发布目录的资源包
     * @param dependencyMode 已登记的包内依赖模式，空值表示沿用共享仓库策略
     * @return 仅当前发布或启动进程使用的环境变量
     */
    public synchronized Map<String,String> environment(Long id, Path artifact, String dependencyMode) {
        DeployConfig c=configs.requireConfig(id);ProjectProfile p=raw(c.getId().toString());Map<String,String> env=new LinkedHashMap<>();
        for(Parameter v:p.getParameters()) { if (!"PROJECT_LOG_PATH".equals(v.getName())) { env.put(v.getName(),effective(v)); } }
        try { env.put("SHIPYARD_PARAMETER_NAMES",mapper.writeValueAsString(env.keySet())); } catch(com.fasterxml.jackson.core.JsonProcessingException ex) { throw new IllegalStateException("参数名序列化失败",ex); }
        synchronizeSelectedBuiltin(p);
        if (RUNTIME_PYTHON.equals(p.getRuntime())) {
            boolean builtin = PYTHON_SCRIPT.equals(p.getScript());
            boolean bundled = builtin && dependencyMode != null;
            if (builtin) {
                env.put("SHIPYARD_DEPENDENCY_MODE", bundled ? dependencyMode : "");
                String projectOnline = p.getParameters().stream()
                        .filter(parameter -> "PYTHON_ONLINE".equals(parameter.getName()))
                        .map(Parameter::getValue)
                        .filter(Objects::nonNull)
                        .findFirst().orElse("");
                env.put("SHIPYARD_DEPENDENCY_PROJECT_ONLINE", projectOnline);
            }
            if (!bundled && dependencyRepository != null && dependencyRepository.configured()) {
                dependencyRepository.applyEnvironment(env);
            }
        }
        if (RUNTIME_JAVA.equals(p.getRuntime())) {
            File source = new org.springframework.boot.system.ApplicationHome(com.windsoft.shipyard.ShipyardApplication.class).getSource();
            if (source != null && source.isFile()) env.put("SHIPYARD_JAVA_SUPPORT_JAR", source.getAbsolutePath());
            else env.put("SHIPYARD_JAVA_SUPPORT_CLASSPATH", System.getProperty("java.class.path"));
        }
        env.put("SHIPYARD_PROJECT_CODE",c.getCode());env.put("SHIPYARD_JAVA_ROOT",settings.getJavaRoot());env.put("SHIPYARD_PYTHON_ROOT",settings.getPythonRoot());if(artifact!=null) { env.put(SHIPYARD_ARTIFACT_VALUE,artifact.toAbsolutePath().toString()); }return env;
    }
    /** 生成仅包含已验证脚本路径的 Bash 命令。
     * @param id 项目主键
     * @return 未配置时为空的命令
     */
    public synchronized String command(Long id) { ProjectProfile p=raw(configs.requireConfig(id).getId().toString());if(p.getScript().isEmpty()) { return ""; }synchronizeSelectedBuiltin(p);validateTarget(id);return "bash '"+scriptPath(p.getRuntime(),p.getScript(),true).toString().replace("'","'\"'\"'")+"'"; }
    /**
     * 解析项目实际工作空间；内置环境使用各项目 run 目录，自定义使用命令工作目录。
     * @param id 项目主键
     * @return 服务器绝对工作空间路径
     * @throws IllegalArgumentException 项目路径未配置或格式无效
     */
    public synchronized String workspace(Long id) {
        DeployConfig config = configs.requireConfig(id);
        ProjectProfile project = raw(id.toString());
        String base = "JAVA".equals(project.getRuntime()) ? settings.getJavaRoot()
                : "PYTHON".equals(project.getRuntime()) ? settings.getPythonRoot() : "";
        if (base != null && !base.trim().isEmpty() && !project.getScript().isEmpty()) {
            return Paths.get(base).resolve("run").resolve(config.getCode()).toAbsolutePath().normalize().toString();
        }
        String directory = config.getWorkingDirectory();
        if (directory == null || directory.trim().isEmpty()) { directory = config.getDeployPath(); }
        if (directory == null || directory.trim().isEmpty() || !Paths.get(directory).isAbsolute()) {
            throw new IllegalArgumentException("请先配置服务器上的服务工作目录");
        }
        return Paths.get(directory).normalize().toString();
    }

    /**
     * 读取独立配置的项目日志路径，复用关系型项目参数表。
     * @param id 项目主键
     * @return 未绑定时为空字符串
     */
    public synchronized String logFile(Long id) {
        configs.requireConfig(id);
        return raw(id.toString()).getParameters().stream().filter(p -> "PROJECT_LOG_PATH".equals(p.getName()))
                .map(this::effective).findFirst().orElse("");
    }

    /**
     * 保存日志文件绑定，不更改实例关联、业务进程或其他项目参数。
     * @param id 项目主键
     * @param value 服务器绝对日志路径；空值解除文件绑定
     * @return 已保存日志路径
     * @throws IllegalArgumentException 路径格式无效或参数数量超过上限
     */
    public synchronized String logFile(Long id, String value) {
        configs.requireConfig(id);
        String path = value == null ? "" : value.trim();
        validateValue(path);
        boolean invalidPath = path.length() > MAX_LOG_PATH_LENGTH || !path.isEmpty() && !Paths.get(path).isAbsolute();
        if (invalidPath) {
            throw new IllegalArgumentException("日志文件必须是服务器绝对路径，最长 2048 字符");
        }
        ProjectConsoleSettings next = copy();
        ProjectProfile project = next.getProjects().computeIfAbsent(id.toString(), key -> new ProjectProfile());
        project.getParameters().removeIf(p -> "PROJECT_LOG_PATH".equals(p.getName()));
        if (!path.isEmpty()) {
            if (project.getParameters().size() >= MAX_PARAMETERS) { throw new IllegalArgumentException(CONFIG_MESSAGE_7); }
            Parameter parameter = new Parameter();
            parameter.setName("PROJECT_LOG_PATH"); parameter.setLabel("运行日志文件"); parameter.setValue(path);
            project.getParameters().add(parameter);
        }
        save(next);
        return path;
    }

    /** 导出可移植项目描述，不包含密码参数值、资源包或账号。
     * @param id 项目主键
     * @return 版本化脱敏数据；全托管项目包含供目标平台展开时使用的源工作空间标记
     */
    public synchronized Map<String,Object> export(Long id) {
        DeployConfig config = configs.requireConfig(id);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("format", "shipyard-project");
        result.put("version", 1);
        result.put("code", config.getCode());
        result.put("name", config.getName());
        result.put("filePattern", config.getFilePattern());
        result.put("deployPath", config.getDeployPath());
        result.put("command", config.getCommand());
        result.put("commandExecutor", config.getCommandExecutor());
        result.put("workingDirectory", config.getWorkingDirectory());
        result.put("compatibilityDeployType", config.getDeployType());
        result.put("preservePaths", config.getFrontendPreservePaths());
        result.put("profile", profile(id));
        ProjectWorkspaceMigration.mark(result, settings, mapper);
        return result;
    }
    /**
     * 导入参数定义；重复导入保留本机同名参数值和默认值，移除源中已删除的参数。
     * 仅保存配置，不验证或运行目标机器的启动脚本，允许导入后补充敏感必填值。
     * @param id 已保存项目主键
     * @param input 发布包中的运行配置
     * @param merge 是否保留同名本机参数
     * @return 脱敏合并结果
     * @throws IllegalArgumentException 参数定义、运行类型或脚本名无效
     */
    public synchronized ProjectProfile importProfile(Long id, ProjectProfile input, boolean merge) {
        DeployConfig config = configs.requireConfig(id);
        ProjectProfile imported = prepareImportProfile(merge ? id : null, input);
        applyFixedProfile(DeployType.fromCode(config.getDeployType()), imported);
        ProjectConsoleSettings next = copy(); next.getProjects().put(id.toString(), imported); save(next);
        return masked(imported);
    }

    synchronized ProjectProfile previewImportProfile(Long id, ProjectProfile input) {
        return masked(prepareImportProfile(id, input));
    }

    private ProjectProfile prepareImportProfile(Long mergeId, ProjectProfile input) {
        if (input == null || input.getParameters() == null || input.getParameters().size() > MAX_PARAMETERS
                || !Arrays.asList(RUNTIME_JAVA, RUNTIME_PYTHON, RUNTIME_CUSTOM).contains(input.getRuntime())) {
            throw new IllegalArgumentException("导入的服务参数或运行类型无效");
        }
        ProjectProfile imported = mapper.convertValue(input, ProjectProfile.class);
        Map<String, Parameter> previous = new HashMap<>();
        if (mergeId != null) for (Parameter parameter : raw(mergeId.toString()).getParameters()) previous.put(parameter.getName(), parameter);
        Set<String> names = new HashSet<>();
        for (Parameter parameter : imported.getParameters()) {
            if (parameter == null || parameter.getName() == null || !parameter.getName().matches("[A-Z][A-Z0-9_]{0,63}")
                    || RESERVED.contains(parameter.getName()) || parameter.getName().startsWith("SHIPYARD_")
                    || !names.add(parameter.getName())) throw new IllegalArgumentException("导入参数名称无效或重复");
            Parameter local = previous.get(parameter.getName());
            if (local != null) {
                parameter.setValue(local.getValue());
                parameter.setDefaultValue(local.getDefaultValue());
                parameter.setSecret(local.isSecret() || parameter.isSecret());
            }
            if (sensitive(parameter)) parameter.setSecret(true);
            validateValue(parameter.getDefaultValue()); validateValue(parameter.getValue());
        }
        imported.setScript(canonicalScript(imported.getRuntime(), imported.getScript() == null ? "" : imported.getScript()));
        if (!imported.getScript().isEmpty()) validateScriptName(imported.getRuntime(), imported.getScript());
        return imported;
    }
    /** 在复制资源前验证已配置脚本与固定 sources 目录，防止工作根目录变更后写错目标。
     * @param id 项目主键
     * @throws IllegalArgumentException 配置与当前根目录不一致
     */
    public synchronized void validateTarget(Long id) {
        DeployConfig config=configs.requireConfig(id);ProjectProfile p=raw(config.getId().toString());if(p.getScript().isEmpty()) { return; }
        Path work=root("JAVA".equals(p.getRuntime()) ? settings.getJavaRoot() : settings.getPythonRoot());
        Path target=Paths.get(deploymentTarget(config)).toAbsolutePath().normalize();
        if(!target.equals(work.resolve(SOURCE_DIRECTORY)) || Files.isSymbolicLink(target)) { throw new IllegalArgumentException(CONFIG_MESSAGE_22); }
        scriptPath(p.getRuntime(),p.getScript(),true);
    }
    /**
     * 为明确使用统一脚本的服务按当前环境设置解析上传目标。
     * @param config 服务部署配置
     * @return 统一脚本的 sources 目录或服务配置的自定义目标
     * @throws IllegalArgumentException 统一脚本的服务器工作目录无效
     */
    public synchronized String deploymentTarget(DeployConfig config) {
        DeployType type = DeployType.fromCode(config.getDeployType());
        if (!type.isBuiltinScript()) return config.getDeployPath();
        return root(type == DeployType.JAVA_SCRIPT ? settings.getJavaRoot() : settings.getPythonRoot())
                .resolve(SOURCE_DIRECTORY).toString();
    }

    private String effective(Parameter p) { return p.getValue()==null ? Objects.toString(p.getDefaultValue(),"") : p.getValue(); }
    private void ensureBuiltinScripts(String runtime, Path work) throws IOException {
        for (String directory : Arrays.asList(SOURCE_DIRECTORY, RUN_DIRECTORY, LOGS_DIRECTORY, "scripts")) {
            Path child = work.resolve(directory);
            if (Files.isSymbolicLink(child) || (Files.exists(child, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(child))) {
                throw new IllegalArgumentException("工作子目录不能为链接或普通文件: " + directory);
            }
            Files.createDirectories(child);
        }
        List<String> names = RUNTIME_JAVA.equals(runtime) ? Collections.singletonList(JAVA_SCRIPT) : Arrays.asList(PYTHON_SCRIPT, PYTHON_HELPER, "dependency-bundle.py");
        for (String name : names) {
            Path target = work.resolve("scripts").resolve(name);
            if (Files.isSymbolicLink(target) || (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))) {
                throw new IllegalArgumentException("启动脚本不是有效的普通文件: " + name);
            }
            byte[] bundled;
            try (InputStream input = new ClassPathResource(RUNTIME_VALUE + name).getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                ProjectResourceStorage.copy(input, output, MAX_SCRIPT_BYTES); bundled = output.toByteArray();
            }
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.size(target) == bundled.length && Arrays.equals(Files.readAllBytes(target), bundled)) continue;
                // Canonical names belong to the installed center. Keep the previous bytes for recovery.
                Path backups = work.resolve("scripts").resolve(".shipyard-backups");
                if (Files.isSymbolicLink(backups)) throw new IllegalArgumentException("脚本备份目录不能为链接");
                Files.createDirectories(backups);
                Path backup = Files.createTempFile(backups, name + "-", ".bak");
                try { Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING); restrict(backup); }
                catch (IOException ex) { Files.deleteIfExists(backup); throw ex; }
            }
            Path temporary = Files.createTempFile(target.getParent(), ".shipyard-runtime-", ".tmp");
            try {
                Files.write(temporary, bundled); restrict(temporary);
                try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                catch (AtomicMoveNotSupportedException ex) { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING); }
            } finally { Files.deleteIfExists(temporary); }
        }
    }

    private void synchronizeSelectedBuiltin(ProjectProfile profile) {
        if (!(RUNTIME_JAVA.equals(profile.getRuntime()) && JAVA_SCRIPT.equals(profile.getScript()))
                && !(RUNTIME_PYTHON.equals(profile.getRuntime()) && PYTHON_SCRIPT.equals(profile.getScript()))) return;
        try { ensureBuiltinScripts(profile.getRuntime(), root(RUNTIME_JAVA.equals(profile.getRuntime()) ? settings.getJavaRoot() : settings.getPythonRoot())); }
        catch (IOException ex) { throw new IllegalStateException("无法同步当前中心版本的内置运行脚本，请检查工作目录权限", ex); }
    }

    private void validateValue(String value) {
        if(value==null) { return; }
        boolean invalidCharacters=value.indexOf(0)>=0 || value.indexOf('\r')>=0 || value.indexOf('\n')>=0;
        if(value.length()>MAX_PARAMETER_LENGTH || invalidCharacters) { throw new IllegalArgumentException(CONFIG_MESSAGE_23); }
    }
    private Map<String, String> parseEnv(byte[] bytes) throws IOException {
        String text = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString();
        Map<String, String> values = new LinkedHashMap<>();
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index];
            if (index == 0 && line.startsWith("\ufeff")) line = line.substring(1);
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            if (trimmed.startsWith("export ")) trimmed = trimmed.substring(7).trim();
            int separator = trimmed.indexOf('=');
            if (separator <= 0) throw new IllegalArgumentException(".env 第 " + (index + 1) + " 行缺少等号");
            String name = trimmed.substring(0, separator).trim();
            if (!name.matches("[A-Z][A-Z0-9_]{0,63}") || RESERVED.contains(name) || name.startsWith("SHIPYARD_")) {
                throw new IllegalArgumentException(".env 第 " + (index + 1) + " 行参数名受保护或格式无效：" + name);
            }
            if (values.containsKey(name)) throw new IllegalArgumentException(".env 参数重复：" + name);
            values.put(name, parseEnvValue(trimmed.substring(separator + 1).trim(), index + 1));
        }
        return values;
    }

    private String parseEnvValue(String raw, int line) {
        if (raw.isEmpty()) return "";
        char quote = raw.charAt(0);
        if (quote == '\'' || quote == '"') {
            if (raw.length() < 2 || raw.charAt(raw.length() - 1) != quote) {
                throw new IllegalArgumentException(".env 第 " + line + " 行引号未闭合");
            }
            String value = raw.substring(1, raw.length() - 1);
            if (quote == '"') {
                StringBuilder decoded = new StringBuilder(value.length());
                boolean escaped = false;
                for (int index = 0; index < value.length(); index++) {
                    char current = value.charAt(index);
                    if (escaped) {
                        decoded.append(current == 'n' ? '\n' : current == 'r' ? '\r' : current == 't' ? '\t' : current);
                        escaped = false;
                    } else if (current == '\\') {
                        escaped = true;
                    } else {
                        decoded.append(current);
                    }
                }
                if (escaped) throw new IllegalArgumentException(".env 第 " + line + " 行转义不完整");
                value = decoded.toString();
            }
            if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
                throw new IllegalArgumentException(".env 第 " + line + " 行不能包含换行");
            }
            return value;
        }
        for (int index = 1; index < raw.length(); index++) {
            if (raw.charAt(index) == '#' && Character.isWhitespace(raw.charAt(index - 1))) {
                return raw.substring(0, index).trim();
            }
        }
        return raw;
    }
    private String canonicalScript(String runtime, String script) {
        if (RUNTIME_JAVA.equals(runtime) && LEGACY_JAVA_SCRIPT.equals(script)) return JAVA_SCRIPT;
        if (RUNTIME_PYTHON.equals(runtime) && LEGACY_PYTHON_SCRIPT.equals(script)) return PYTHON_SCRIPT;
        return script;
    }
    private ProjectProfile raw(String key) {
        ProjectProfile profile = settings.getProjects().getOrDefault(key, new ProjectProfile());
        String script = canonicalScript(profile.getRuntime(), profile.getScript());
        if (Objects.equals(script, profile.getScript())) return profile;
        ProjectProfile normalized = mapper.convertValue(profile, ProjectProfile.class);
        normalized.setScript(script);
        return normalized;
    }
    private boolean sensitive(Parameter p) { return p.isSecret() || sensitiveName(p.getName()); }
    private boolean sensitiveName(String name) { return name != null && name.matches(".*(PASSWORD|PASSWD|PWD|SECRET|TOKEN|CREDENTIAL|PRIVATE_KEY|API_KEY).*"); }
    private ProjectProfile masked(ProjectProfile p) { ProjectProfile copy=mapper.convertValue(p,ProjectProfile.class);for(Parameter v:copy.getParameters()) { if(sensitive(v)) { v.setSecret(true);v.setDefaultValue("");v.setValue(null); } }return copy; }
    synchronized ProjectConsoleSettings workspaceSnapshot() {
        return copy();
    }

    synchronized void applyWorkspaceSnapshot(ProjectConsoleSettings snapshot, Collection<DeployConfig> changes) {
        ProjectConsoleSettings checked = validateRoots(snapshot);
        try {
            ensureBuiltinScripts("JAVA", Paths.get(checked.getJavaRoot()));
            ensureBuiltinScripts("PYTHON", Paths.get(checked.getPythonRoot()));
        } catch (IOException ex) {
            throw new IllegalArgumentException("同步目标目录的内置脚本失败", ex);
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            for (DeployConfig config : changes) {
                if (!configs.updateById(config)) throw new IllegalStateException("无法保存项目路径：" + config.getId());
            }
            store.saveProjectSettings(snapshot);
        });
        settings = snapshot;
    }

    private ProjectConsoleSettings copy() { return mapper.convertValue(settings,ProjectConsoleSettings.class); }
    private void save(ProjectConsoleSettings next) { store.saveProjectSettings(next);settings=next; }
    private Path root(String name) { if(name==null || name.trim().isEmpty()) { throw new IllegalArgumentException(CONFIG_MESSAGE_27); }Path p=Paths.get(name);boolean invalidPath=!p.isAbsolute() || !Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS);if(invalidPath) { throw new IllegalArgumentException(CONFIG_MESSAGE_26); }try { Path real=p.toRealPath();if(!real.equals(p.toAbsolutePath().normalize()) || real.getParent()==null) { throw new IllegalArgumentException(CONFIG_MESSAGE_25); }return real; }catch(IOException ex) { throw new IllegalArgumentException("工作目录无法访问",ex); } }
    private Path scriptPath(String runtime,String name,boolean existing) {
        if(!RUNTIME_JAVA.equals(runtime) && !RUNTIME_PYTHON.equals(runtime)) { throw new IllegalArgumentException(CONFIG_MESSAGE_28); }
        validateScriptName(runtime,name);
        Path root=root("JAVA".equals(runtime) ? settings.getJavaRoot() : settings.getPythonRoot());Path scripts=root.resolve("scripts");
        try { if(Files.exists(scripts,LinkOption.NOFOLLOW_LINKS)) { if(Files.isSymbolicLink(scripts) || !Files.isDirectory(scripts)) { throw new IllegalArgumentException(CONFIG_MESSAGE_30); } }else { Files.createDirectory(scripts); }Path target=scripts.resolve(name);boolean missingTarget=existing && !Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS);if(Files.isSymbolicLink(target) || missingTarget) { throw new IllegalArgumentException(CONFIG_MESSAGE_29); }return target; }
        catch(IOException ex) { throw new IllegalArgumentException("脚本目录不可写",ex); }
    }
    private void validateScriptName(String runtime,String name) {
        if(RUNTIME_JAVA.equals(runtime)) { if(!JAVA_SCRIPT.equals(name)) { throw new IllegalArgumentException(CONFIG_MESSAGE_32); }return; }
        if(!RUNTIME_PYTHON.equals(runtime)) { throw new IllegalArgumentException(CONFIG_MESSAGE_28); }
        if(!Arrays.asList(PYTHON_SCRIPT,PYTHON_HELPER,"dependency-bundle.py").contains(name)) { throw new IllegalArgumentException(CONFIG_MESSAGE_32); }
    }
    private void restrict(Path path) throws IOException { if(Files.getFileStore(path).supportsFileAttributeView(POSIX_VIEW)) { Files.setPosixFilePermissions(path,java.nio.file.attribute.PosixFilePermissions.fromString(PRIVATE_FILE_MODE)); } }
}
