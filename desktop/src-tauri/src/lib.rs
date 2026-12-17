mod center_auth;
mod center_credentials;
mod deployment_events;
mod git_source;
mod mcp;
mod mcp_transport;
mod platform_api;
mod platform_update;
mod platform_update_jobs;
mod project_logs;
mod release_service;
use reqwest::{
    multipart::{Form, Part},
    Client, Response, Url,
};
use serde::{de::DeserializeOwned, Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    collections::HashMap,
    fs::{self, File},
    io::{BufRead, BufReader, Read, Write},
    path::{Component, Path, PathBuf},
    process::{Command, Stdio},
    sync::{Arc, Mutex},
    time::Duration,
};
use tauri::{AppHandle, Emitter, Manager};
use uuid::Uuid;

#[derive(Debug, Serialize, Deserialize, Clone)]
#[serde(rename_all = "camelCase")]
pub struct Project {
    pub id: String,
    pub name: String,
    pub root: String,
    #[serde(default)]
    pub script_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub build_command: Option<String>,
    pub output_dir: String,
    pub artifact_name: String,
    pub center_id: String,
    pub deploy_config_code: String,
    #[serde(default)]
    pub bindings: Option<Vec<ProjectBinding>>,
    #[serde(default)]
    pub source_mode: String,
    #[serde(default)]
    pub git_remote: String,
    #[serde(default)]
    pub git_branch: String,
    #[serde(default)]
    pub git_prepare_command: String,
    #[serde(default)]
    pub worktree_enabled: bool,
    #[serde(default)]
    pub base_command: String,
    #[serde(default)]
    pub arguments: String,
}

#[derive(Debug, Serialize, Deserialize, Clone, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct ProjectBinding {
    pub log_observation_enabled: bool,
    pub log_timezone: String,
    pub center_id: String,
    pub deploy_config_code: String,
    pub deployment_argument_template: String,
    pub deployment_parameter_values: HashMap<String, String>,
    pub base_command: String,
    pub arguments: String,
}

#[derive(Debug, Deserialize, Clone, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct RunOptions {
    pub variables: HashMap<String, String>,
    pub arguments: Vec<String>,
    pub base_command: String,
    pub managed_worktree_root: String,
}

fn variable_name(name: &str) -> bool {
    let mut chars = name.chars();
    matches!(chars.next(), Some(c) if c.is_ascii_alphabetic() || c == '_')
        && chars.all(|c| c.is_ascii_alphanumeric() || c == '_')
        && !name.to_ascii_uppercase().starts_with("QD_")
}

fn expand_markers(template: &str, variables: &HashMap<String, String>) -> Result<String, String> {
    let mut rest = template;
    let mut expanded = String::new();
    while let Some(start) = rest.find("{{") {
        expanded.push_str(&rest[..start]);
        let after = &rest[start + 2..];
        let end = after.find("}}").ok_or("参数标记未闭合")?;
        let name = after[..end].to_ascii_uppercase();
        if !variable_name(&name) || !variables.contains_key(&name) {
            return Err(format!("无效或未填写的会话变量: {name}"));
        }
        // Values never enter executable command text. PowerShell reads them
        // from this child process's environment, including quotes and spaces.
        expanded.push_str(&format!("${{env:{name}}}"));
        rest = &after[end + 2..];
    }
    expanded.push_str(rest);
    Ok(expanded)
}

#[derive(Debug, Serialize, Deserialize, Clone)]
#[serde(rename_all = "camelCase")]
pub struct ScriptPreset {
    pub id: String,
    pub name: String,
    pub command: String,
    pub description: String,
    pub file_path: Option<String>,
}

#[derive(Debug, Serialize, Deserialize, Clone)]
#[serde(rename_all = "camelCase")]
pub struct DeploymentCenter {
    pub id: String,
    pub name: String,
    pub base_url: String,
    pub production: bool,
}

#[derive(Debug, Serialize, Deserialize, Clone, Default)]
#[serde(rename_all = "camelCase")]
pub struct ReleaseRecord {
    pub id: String,
    #[serde(default)]
    pub project_id: String,
    #[serde(default)]
    pub center_id: String,
    pub project_name: String,
    pub center_name: String,
    pub artifact_name: String,
    #[serde(default)]
    pub git_branch: Option<String>,
    #[serde(default)]
    pub git_commit: Option<String>,
    pub base_url: Option<String>,
    pub task_id: Option<String>,
    pub state: String,
    pub message: String,
    pub created_at: String,
}

#[derive(Debug, Serialize, Deserialize, Clone, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct WorkbenchState {
    pub projects: Vec<Project>,
    pub scripts: Vec<ScriptPreset>,
    pub centers: Vec<DeploymentCenter>,
    pub releases: Vec<ReleaseRecord>,
    pub worktree_root: String,
}

#[derive(Debug, Serialize, Deserialize, Clone)]
#[serde(rename_all = "camelCase")]
pub struct ArtifactInfo {
    pub project_id: String,
    pub artifact_path: String,
    pub artifact_name: String,
    pub file_count: usize,
    pub source_root: String,
    pub git_commit: Option<String>,
    pub git_branch: Option<String>,
    pub source_bytes: u64,
    pub zip_bytes: u64,
    pub sha256: String,
}

#[derive(Debug, Serialize, Deserialize, Clone)]
#[serde(rename_all = "camelCase")]
pub struct DeployConfig {
    pub id: Option<i64>,
    pub code: Option<String>,
    pub name: Option<String>,
    pub file_pattern: Option<String>,
    pub command: Option<String>,
    pub deploy_path: Option<String>,
    pub command_executor: Option<String>,
    pub working_directory: Option<String>,
    pub deploy_type: Option<String>,
    pub frontend_preserve_paths: Option<Vec<String>>,
    #[serde(flatten)]
    pub extra: HashMap<String, serde_json::Value>,
}

#[derive(Debug, Serialize, Deserialize, Clone)]
#[serde(rename_all = "camelCase")]
pub struct BuildLog {
    pub project_id: String,
    pub line: String,
    pub stream: String,
}

fn data_dir(app: &AppHandle) -> Result<PathBuf, String> {
    let dir = app.path().app_data_dir().map_err(|e| e.to_string())?;
    fs::create_dir_all(&dir).map_err(|e| format!("创建应用数据目录失败: {e}"))?;
    Ok(dir)
}

#[tauri::command]
fn load_state(app: AppHandle) -> Result<WorkbenchState, String> {
    let _guard = release_service::STATE_LOCK
        .lock()
        .map_err(|e| e.to_string())?;
    load_state_from_directory(&data_dir(&app)?)
}

fn read_state_file(path: &Path) -> Result<WorkbenchState, String> {
    let content = fs::read_to_string(path).map_err(|e| e.to_string())?;
    let mut state: WorkbenchState = serde_json::from_str(&content)
        .map_err(|e| format!("读取配置失败，请检查应用数据目录中的配置文件: {e}"))?;
    for project in &mut state.projects {
        if project.source_mode == "branch" {
            project.worktree_enabled = true;
        }
    }
    Ok(state)
}

fn load_state_from_directory(directory: &Path) -> Result<WorkbenchState, String> {
    let destination = directory.join("shipyard-workbench.json");
    if destination.exists() {
        return read_state_file(&destination);
    }
    let mut candidates = Vec::new();
    let local_legacy = directory.join("quick-deploy-workbench.json");
    if local_legacy.is_file() {
        candidates.push(local_legacy);
    }
    if let Some(parent) = directory.parent() {
        for entry in fs::read_dir(parent).map_err(|e| format!("读取旧版配置目录失败: {e}"))?
        {
            let entry = entry.map_err(|e| e.to_string())?;
            if entry
                .file_name()
                .to_string_lossy()
                .ends_with(".quickdeploy.workbench")
            {
                let path = entry.path().join("quick-deploy-workbench.json");
                if path.is_file() {
                    candidates.push(path);
                }
            }
        }
    }
    if candidates.len() > 1 {
        return Err(format!(
            "发现多个旧版工作台配置，请将需要的配置复制为 {} 后重试",
            destination.display()
        ));
    }
    let Some(source) = candidates.first() else {
        return Ok(WorkbenchState::default());
    };
    let mut state = read_state_file(source)?;
    if state.worktree_root.trim().is_empty() {
        state.worktree_root = source
            .parent()
            .ok_or("旧版配置路径无效")?
            .join("worktrees")
            .to_string_lossy()
            .into_owned();
    }
    let mut temporary = tempfile::NamedTempFile::new_in(directory).map_err(|e| e.to_string())?;
    serde_json::to_writer_pretty(&mut temporary, &state).map_err(|e| e.to_string())?;
    temporary.flush().map_err(|e| e.to_string())?;
    temporary.as_file().sync_all().map_err(|e| e.to_string())?;
    match temporary.persist_noclobber(&destination) {
        Ok(_) => Ok(state),
        Err(error) if error.error.kind() == std::io::ErrorKind::AlreadyExists => {
            read_state_file(&destination)
        }
        Err(error) => Err(format!("导入旧版工作台配置失败: {error}")),
    }
}

#[tauri::command]
fn save_state(app: AppHandle, state: WorkbenchState) -> Result<(), String> {
    if !state.worktree_root.trim().is_empty()
        && !Path::new(state.worktree_root.trim()).is_absolute()
    {
        return Err("工作树管理目录必须是绝对路径".into());
    }
    let directory = data_dir(&app)?;
    let _guard = release_service::STATE_LOCK
        .lock()
        .map_err(|e| e.to_string())?;
    let mut state = state;
    if directory.join("shipyard-workbench.json").exists() {
        let disk = load_state_from_directory(&directory)?;
        // The task service owns its release records; an older UI snapshot must not erase them.
        for release in disk.releases {
            if release.id.starts_with("mcp-") {
                state.releases.retain(|item| item.id != release.id);
                state.releases.push(release);
            }
        }
        state
            .releases
            .sort_by(|a, b| b.created_at.cmp(&a.created_at));
    }
    release_service::atomic_json(&directory.join("shipyard-workbench.json"), &state)
}

fn worktree_directory(app: &AppHandle) -> Result<String, String> {
    let configured = load_state(app.clone())?.worktree_root;
    let path = if configured.trim().is_empty() {
        data_dir(app)?.join("worktrees")
    } else {
        PathBuf::from(configured.trim())
    };
    if !path.is_absolute() {
        return Err("工作树管理目录必须是绝对路径".into());
    }
    Ok(path.to_string_lossy().into_owned())
}
#[tauri::command]
fn get_worktree_directory(app: AppHandle) -> Result<String, String> {
    worktree_directory(&app)
}
#[tauri::command]
async fn list_git_branches(project_root: String, remote: String) -> Result<Vec<String>, String> {
    tauri::async_runtime::spawn_blocking(move || {
        git_source::remote_branches(Path::new(&project_root), &remote)
    })
    .await
    .map_err(|error| error.to_string())?
}

#[tauri::command]
fn import_script(app: AppHandle, file_path: String) -> Result<String, String> {
    let source = PathBuf::from(file_path);
    let extension = source
        .extension()
        .and_then(|value| value.to_str())
        .unwrap_or("")
        .to_lowercase();
    if !["ps1", "cmd", "bat"].contains(&extension.as_str()) || !source.is_file() {
        return Err("请选择有效的 .ps1、.cmd 或 .bat 文件".into());
    }
    let directory = data_dir(&app)?.join("scripts");
    fs::create_dir_all(&directory).map_err(|e| e.to_string())?;
    let destination = directory.join(format!("{}.{}", Uuid::new_v4(), extension));
    fs::copy(source, &destination).map_err(|e| format!("导入脚本失败: {e}"))?;
    Ok(destination.to_string_lossy().into_owned())
}

#[tauri::command]
fn script_parameters(app: AppHandle, script: ScriptPreset) -> Result<Vec<String>, String> {
    let content = if let Some(path) = script.file_path.as_deref() {
        let root =
            dunce::canonicalize(data_dir(&app)?.join("scripts")).map_err(|e| e.to_string())?;
        let target = dunce::canonicalize(path).map_err(|e| e.to_string())?;
        if !target.starts_with(root)
            || fs::metadata(&target).map_err(|e| e.to_string())?.len() > 1024 * 1024
        {
            return Err("只能解析已导入且小于 1MB 的脚本".into());
        }
        fs::read_to_string(target).map_err(|e| format!("请使用 UTF-8 编码的参数脚本: {e}"))?
    } else {
        script.command
    };
    Ok(extract_parameter_names(&content))
}

fn extract_parameter_names(content: &str) -> Vec<String> {
    let mut names = Vec::new();
    let lower = content.to_ascii_lowercase();
    for (index, _) in lower.match_indices("$env:") {
        let name: String = content[index + 5..]
            .chars()
            .take_while(|c| c.is_ascii_alphanumeric() || *c == '_')
            .collect();
        let name = name.to_ascii_uppercase();
        if variable_name(&name) && !names.contains(&name) {
            names.push(name);
        }
    }
    for (index, _) in content.match_indices("{{") {
        if let Some(end) = content[index + 2..].find("}}") {
            let name = content[index + 2..index + 2 + end].to_ascii_uppercase();
            if variable_name(&name) && !names.contains(&name) {
                names.push(name);
            }
        }
    }
    let parts: Vec<&str> = content.split('%').collect();
    for pair in parts.windows(3) {
        let name = pair[1].to_ascii_uppercase();
        if variable_name(&name) && !names.contains(&name) {
            names.push(name);
        }
    }
    names
}

fn validate_artifact_name(name: &str) -> Result<(), String> {
    if name.trim().is_empty()
        || name.contains(['/', '\\', ':', '*', '?', '"', '<', '>', '|'])
        || name.ends_with(['.', ' '])
        || name == "."
        || name == ".."
    {
        return Err("制品文件名不能包含目录或无效字符".into());
    }
    Ok(())
}

fn resolve_output(root: &Path, output: &str) -> Result<PathBuf, String> {
    let relative = Path::new(output);
    if output.trim().is_empty()
        || relative
            .components()
            .any(|part| !matches!(part, Component::Normal(_) | Component::CurDir))
    {
        return Err("产物路径必须是项目内的相对文件或目录".into());
    }
    Ok(root.join(relative))
}

fn sha256(path: &Path) -> Result<String, String> {
    let mut file = File::open(path).map_err(|e| e.to_string())?;
    let mut digest = Sha256::new();
    let mut buffer = [0; 65536];
    loop {
        let read = file.read(&mut buffer).map_err(|e| e.to_string())?;
        if read == 0 {
            break;
        }
        digest.update(&buffer[..read]);
    }
    Ok(format!("{:x}", digest.finalize()))
}

fn execute_script(
    project: &Project,
    script: &ScriptPreset,
    root: &Path,
    output: &Path,
    artifact: &Path,
    options: &RunOptions,
    on_log: Arc<dyn Fn(String, &str) + Send + Sync>,
) -> Result<(), String> {
    let mut variables = HashMap::new();
    for (name, value) in &options.variables {
        if !variable_name(name)
            || variables
                .insert(name.to_ascii_uppercase(), value.clone())
                .is_some()
        {
            return Err(format!("无效或重复的会话变量名称: {name}"));
        }
    }
    let mut expanded_file = None;
    if let Some(path) = script
        .file_path
        .as_deref()
        .filter(|path| !path.trim().is_empty())
    {
        let content = fs::read_to_string(path)
            .map_err(|e| format!("读取脚本失败，请使用 UTF-8 编码: {e}"))?;
        if content.contains("{{") {
            let extension = Path::new(path)
                .extension()
                .and_then(|value| value.to_str())
                .unwrap_or("ps1");
            let mut expanded = expand_markers(&content, &variables)?;
            if extension.eq_ignore_ascii_case("cmd") || extension.eq_ignore_ascii_case("bat") {
                for name in variables.keys() {
                    expanded = expanded.replace(&format!("${{env:{name}}}"), &format!("%{name}%"));
                }
            }
            let mut file = tempfile::Builder::new()
                .prefix("qd-session-")
                .suffix(&format!(".{extension}"))
                .tempfile_in(artifact.parent().ok_or("无效的制品路径")?)
                .map_err(|e| e.to_string())?;
            file.write_all(expanded.as_bytes())
                .map_err(|e| e.to_string())?;
            file.flush().map_err(|e| e.to_string())?;
            expanded_file = Some(file);
        }
    }
    let mut body = match script
        .file_path
        .as_deref()
        .filter(|path| !path.trim().is_empty())
    {
        Some(path) => {
            if !Path::new(path).is_file() {
                return Err(format!("脚本文件不存在，请重新导入: {path}"));
            }
            "& $env:QD_SCRIPT $env:QD_PROJECT_DIR $env:QD_OUTPUT_DIR $env:QD_ARTIFACT_PATH"
                .to_string()
        }
        None => {
            if script.command.trim().is_empty() {
                return Err("请先配置脚本命令".into());
            }
            // Environment variables keep paths with spaces, quotes and non-ASCII characters intact.
            script
                .command
                .replace("{projectDir}", "$env:QD_PROJECT_DIR")
                .replace("{outputDir}", "$env:QD_OUTPUT_DIR")
                .replace("{artifactPath}", "$env:QD_ARTIFACT_PATH")
                .replace("{artifactDir}", "$env:QD_ARTIFACT_DIR")
                .replace("{artifactName}", "$env:QD_ARTIFACT_NAME")
                .replace("{sourceProjectDir}", "$env:QD_SOURCE_PROJECT_DIR")
        }
    };
    body = expand_markers(&body, &variables)?;
    if !options.arguments.is_empty() {
        let args = (0..options.arguments.len())
            .map(|index| format!("$env:QD_ARG_{index}"))
            .collect::<Vec<_>>()
            .join(",");
        body = format!(
            "$qdArgs = @({args}); {} @qdArgs",
            body.trim().trim_end_matches(';')
        );
    }
    let prelude = expand_markers(&options.base_command, &variables)?;
    let command_text = format!(
        "$ErrorActionPreference='Stop'; [Console]::OutputEncoding=[Text.UTF8Encoding]::new(); $OutputEncoding=[Console]::OutputEncoding; & {{ {prelude}\nif (-not $?) {{ exit 1 }}; if ($null -ne $LASTEXITCODE -and $LASTEXITCODE -ne 0) {{ exit $LASTEXITCODE }}; {body}\n }}; if (-not $?) {{ exit 1 }}; if ($null -ne $LASTEXITCODE -and $LASTEXITCODE -ne 0) {{ exit $LASTEXITCODE }}"
    );
    let mut command = Command::new("powershell.exe");
    command
        .args([
            "-NoLogo",
            "-NoProfile",
            "-NonInteractive",
            "-ExecutionPolicy",
            "Bypass",
            "-Command",
            &command_text,
        ])
        .env("QD_SOURCE_PROJECT_DIR", &project.root)
        .env("QD_PROJECT_DIR", root)
        .env("QD_OUTPUT_PATH", output)
        .env("QD_OUTPUT_DIR", output)
        .env("QD_ARTIFACT_PATH", artifact)
        .env(
            "QD_ARTIFACT_DIR",
            artifact.parent().ok_or("制品路径缺少父目录")?,
        )
        .env(
            "QD_ARTIFACT_NAME",
            artifact.file_name().ok_or("制品路径缺少文件名")?,
        )
        .env(
            "QD_SCRIPT",
            expanded_file
                .as_ref()
                .map(|file| file.path())
                .unwrap_or_else(|| Path::new(script.file_path.as_deref().unwrap_or(""))),
        )
        .current_dir(root)
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    command.envs(&variables);
    for (index, value) in options.arguments.iter().enumerate() {
        command.env(format!("QD_ARG_{index}"), value);
    }
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        command.creation_flags(0x08000000);
    }
    let mut child = command
        .spawn()
        .map_err(|e| format!("无法启动 PowerShell: {e}"))?;
    let errors = Arc::new(Mutex::new(Vec::new()));
    let stdout = child.stdout.take().ok_or("无法读取标准输出")?;
    let stderr = child.stderr.take().ok_or("无法读取错误输出")?;
    let output_log = on_log.clone();
    let stdout_thread = std::thread::spawn(move || {
        for line in BufReader::new(stdout).split(b'\n').map_while(Result::ok) {
            output_log(
                String::from_utf8_lossy(&line)
                    .trim_end_matches('\r')
                    .to_string(),
                "stdout",
            );
        }
    });
    let error_log = on_log.clone();
    let captured_errors = errors.clone();
    let stderr_thread = std::thread::spawn(move || {
        for line in BufReader::new(stderr).split(b'\n').map_while(Result::ok) {
            let text = String::from_utf8_lossy(&line)
                .trim_end_matches('\r')
                .to_string();
            if let Ok(mut lines) = captured_errors.lock() {
                if lines.len() >= 20 {
                    lines.remove(0);
                }
                lines.push(text.clone());
            }
            error_log(text, "stderr");
        }
    });
    let status = child.wait().map_err(|e| format!("等待脚本结束失败: {e}"))?;
    stdout_thread.join().map_err(|_| "读取脚本输出失败")?;
    stderr_thread.join().map_err(|_| "读取脚本错误失败")?;
    if !status.success() {
        let details = errors.lock().map_err(|e| e.to_string())?.join("\n");
        return Err(format!(
            "{} 执行失败，退出码 {}\n{}",
            project.name,
            status.code().unwrap_or(-1),
            details
        ));
    }
    Ok(())
}

#[cfg(test)]
fn package_project(
    project: Project,
    script: ScriptPreset,
    artifact_directory: &Path,
    on_log: Arc<dyn Fn(String, &str) + Send + Sync>,
) -> Result<ArtifactInfo, String> {
    package_project_with_options(
        project,
        script,
        artifact_directory,
        RunOptions::default(),
        on_log,
    )
}

#[derive(Debug, Deserialize)]
struct ArtifactReceipt {
    path: String,
    size: u64,
    sha256: String,
}

fn configured_artifact(root: &Path, output: &str) -> Result<PathBuf, String> {
    if output.trim().is_empty() {
        return Err("请配置脚本最终输出的制品文件路径".into());
    }
    let path = PathBuf::from(output);
    if path.is_absolute() {
        Ok(path)
    } else {
        resolve_output(root, output)
    }
}
fn verify_receipt(
    expected_path: &Path,
    lines: &[String],
) -> Result<(PathBuf, u64, String), String> {
    if lines.len() != 1 {
        return Err("脚本必须且只能输出一行 QD_ARTIFACT={\"path\":\"完整制品路径\",\"size\":字节数,\"sha256\":\"文件哈希\"}".into());
    }
    let receipt: ArtifactReceipt =
        serde_json::from_str(&lines[0]).map_err(|e| format!("制品声明 JSON 无效: {e}"))?;
    let reported = Path::new(&receipt.path);
    if !reported.is_absolute() {
        return Err("脚本声明的制品路径必须为绝对路径".into());
    }
    let expected = dunce::canonicalize(expected_path)
        .map_err(|e| format!("配置的制品文件不存在 {}: {e}", expected_path.display()))?;
    if !expected.is_file() {
        return Err("制品位置必须是脚本生成的文件，工作台不会自动压缩目录".into());
    }
    let actual = dunce::canonicalize(reported).map_err(|e| format!("声明的制品文件不存在: {e}"))?;
    if actual != expected {
        return Err("脚本声明路径与项目配置的制品路径不一致，已拒绝发布".into());
    }
    let size = fs::metadata(&actual).map_err(|e| e.to_string())?.len();
    let digest = sha256(&actual)?;
    if size == 0 || receipt.size != size || !receipt.sha256.eq_ignore_ascii_case(&digest) {
        return Err("制品大小或 SHA-256 与脚本声明不一致，已拒绝发布".into());
    }
    Ok((actual, size, digest))
}
fn package_project_with_options(
    project: Project,
    script: ScriptPreset,
    artifact_directory: &Path,
    options: RunOptions,
    on_log: Arc<dyn Fn(String, &str) + Send + Sync>,
) -> Result<ArtifactInfo, String> {
    on_log("prepare".into(), "stage");
    let script = match project.build_command.as_deref() {
        Some(command) if command.trim().is_empty() => return Err("请先配置打包命令".into()),
        Some(command) => ScriptPreset {
            id: project.id.clone(),
            name: "项目打包命令".into(),
            command: command.into(),
            description: String::new(),
            file_path: None,
        },
        None => script,
    };
    validate_artifact_name(&project.artifact_name)?;
    let original_root =
        dunce::canonicalize(&project.root).map_err(|e| format!("项目目录不可用: {e}"))?;
    let output_path = configured_artifact(&original_root, &project.output_dir)?;
    if output_path.file_name().and_then(|name| name.to_str()) != Some(&project.artifact_name) {
        return Err("制品文件名必须与配置输出路径的文件名一致".into());
    }
    let source = git_source::SourceCheckout::prepare(
        &project,
        &if options.managed_worktree_root.is_empty() {
            artifact_directory.join("worktrees")
        } else {
            PathBuf::from(&options.managed_worktree_root)
        },
        &on_log,
    )?;
    if !source.root.is_dir() {
        return Err("项目路径必须是文件夹".into());
    }
    if project.source_mode == "branch" && !project.git_prepare_command.trim().is_empty() {
        on_log("准备独立分支的打包依赖…".into(), "info");
        let preparation = ScriptPreset {
            id: "prepare".into(),
            name: "分支环境准备".into(),
            command: project.git_prepare_command.clone(),
            description: String::new(),
            file_path: None,
        };
        execute_script(
            &project,
            &preparation,
            &source.root,
            &output_path,
            &output_path,
            &RunOptions::default(),
            on_log.clone(),
        )?;
    }
    let receipts = Arc::new(Mutex::new(Vec::new()));
    let capture = receipts.clone();
    let forward = on_log.clone();
    let capture_log: Arc<dyn Fn(String, &str) + Send + Sync> = Arc::new(move |line, stream| {
        if stream == "stdout" {
            if let Some(json) = line.strip_prefix("QD_ARTIFACT=") {
                if let Ok(mut lines) = capture.lock() {
                    lines.push(json.to_string());
                }
            }
        }
        forward(line, stream);
    });
    on_log(
        format!(
            "执行脚本 {}，读取制品 {}",
            script.name,
            output_path.display()
        ),
        "info",
    );
    on_log("build".into(), "stage");
    execute_script(
        &project,
        &script,
        &source.root,
        &output_path,
        &output_path,
        &options,
        capture_log,
    )?;
    on_log("verify".into(), "stage");
    let lines = receipts.lock().map_err(|e| e.to_string())?;
    let (path, size, digest) = verify_receipt(&output_path, &lines)?;
    source.verify_protection()?;
    source.finish(&on_log);
    on_log(
        format!(
            "制品校验通过 {}，{size} 字节，SHA-256 {digest}",
            path.display()
        ),
        "info",
    );
    Ok(ArtifactInfo {
        project_id: project.id,
        artifact_path: path.to_string_lossy().into_owned(),
        artifact_name: project.artifact_name,
        file_count: 1,
        source_bytes: size,
        zip_bytes: size,
        sha256: digest,
        source_root: source.root.to_string_lossy().into_owned(),
        git_commit: source.commit,
        git_branch: source.branch,
    })
}

#[tauri::command]
async fn run_packaging(
    app: AppHandle,
    project: Project,
    script: ScriptPreset,
    options: Option<RunOptions>,
) -> Result<ArtifactInfo, String> {
    let directory = data_dir(&app)?.join("artifacts");
    let mut run_options = options.unwrap_or_default();
    if project.source_mode == "branch" {
        run_options.managed_worktree_root = worktree_directory(&app)?;
    }
    let project_id = project.id.clone();
    let on_log = Arc::new(move |line, stream: &str| {
        let _ = app.emit(
            "build-log",
            BuildLog {
                project_id: project_id.clone(),
                line,
                stream: stream.into(),
            },
        );
    });
    tauri::async_runtime::spawn_blocking(move || {
        package_project_with_options(project, script, &directory, run_options, on_log)
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
async fn stream_deployment_events(
    app: AppHandle,
    base_url: String,
    task_id: String,
    release_id: String,
) -> Result<(), String> {
    let mut url = api_url(&base_url, "api/deploy/progress")?;
    url.path_segments_mut()
        .map_err(|_| "无效发布中心地址")?
        .push(&task_id);
    let client = center_auth::client(&base_url, 3600).await?;
    let mut response = client
        .get(url)
        .header("Accept", "text/event-stream")
        .send()
        .await
        .map_err(|error| format!("连接服务端日志失败: {error}"))?;
    if !response.status().is_success() {
        return Err(format!("服务端日志接口返回 {}", response.status()));
    }
    if !response
        .headers()
        .get("content-type")
        .and_then(|value| value.to_str().ok())
        .is_some_and(|value| value.starts_with("text/event-stream"))
    {
        return Err("发布中心未返回 SSE 日志流".into());
    }
    let mut decoder = deployment_events::Decoder::default();
    let mut completed = false;
    while let Some(chunk) = response
        .chunk()
        .await
        .map_err(|error| format!("读取服务端日志失败: {error}"))?
    {
        for (kind, data) in decoder.push(&chunk)? {
            if data
                .get("taskId")
                .and_then(|value| value.as_str())
                .is_some_and(|id| id != task_id)
            {
                continue;
            }
            if kind == "progress" {
                completed |= data.get("completed").and_then(|value| value.as_bool()) == Some(true)
                    || data
                        .get("state")
                        .and_then(|value| value.as_str())
                        .is_some_and(|state| matches!(state, "SUCCESS" | "FAILED" | "INTERRUPTED"));
            }
            app.emit(
                "deployment-event",
                serde_json::json!({"releaseId":release_id,"kind":kind,"data":data}),
            )
            .map_err(|error| error.to_string())?;
        }
    }
    if !completed {
        return Err("服务端日志连接已结束，任务结果由状态查询继续确认".into());
    }
    Ok(())
}

fn api_url(base_url: &str, endpoint: &str) -> Result<Url, String> {
    let mut url = Url::parse(base_url.trim()).map_err(|_| "请输入有效的发布中心地址")?;
    if !["http", "https"].contains(&url.scheme()) || url.host_str().is_none() {
        return Err("发布中心地址必须使用 HTTP 或 HTTPS".into());
    }
    if !url.username().is_empty() || url.password().is_some() {
        return Err("发布中心地址不能包含用户名和密码".into());
    }
    if url.query().is_some() || url.fragment().is_some() {
        return Err("发布中心地址不能包含查询参数或锚点".into());
    }
    url.set_path(&format!(
        "{}/{}",
        url.path().trim_end_matches('/'),
        endpoint.trim_start_matches('/')
    ));
    Ok(url)
}

#[cfg(test)]
fn client() -> Result<Client, String> {
    Client::builder()
        .connect_timeout(Duration::from_secs(10))
        .timeout(Duration::from_secs(300))
        .build()
        .map_err(|e| e.to_string())
}

async fn read_response<T: DeserializeOwned>(response: Response, action: &str) -> Result<T, String> {
    let status = response.status();
    if status == reqwest::StatusCode::UNAUTHORIZED {
        return Err(format!("{action}失败：请先在发布中心设置中登录"));
    }
    let body = response
        .text()
        .await
        .map_err(|e| format!("{action}响应读取失败: {e}"))?;
    if !status.is_success() {
        let value = serde_json::from_str::<serde_json::Value>(&body).ok();
        let message = value
            .as_ref()
            .and_then(|json| json.get("message").and_then(|value| value.as_str()))
            .filter(|text| !text.is_empty())
            .unwrap_or(&body);
        return Err(format!(
            "{action}失败（HTTP {}）{}",
            status.as_u16(),
            message.chars().take(1500).collect::<String>()
        ));
    }
    serde_json::from_str(&body).map_err(|e| format!("{action}响应格式无效: {e}"))
}

#[tauri::command]
async fn test_center(base_url: String) -> Result<serde_json::Value, String> {
    let response = center_auth::client(&base_url, 300)
        .await?
        .get(api_url(&base_url, "api/capabilities")?)
        .send()
        .await
        .map_err(|e| format!("连接发布中心失败: {e}"))?;
    let capabilities: serde_json::Value = read_response(response, "连接发布中心").await?;
    if capabilities
        .get("releaseApiVersion")
        .and_then(|value| value.as_i64())
        .is_none()
    {
        return Err("该地址未返回 Shipyard 发布中心能力信息".into());
    }
    Ok(capabilities)
}

#[tauri::command]
async fn get_deploy_configs(base_url: String) -> Result<Vec<DeployConfig>, String> {
    let http = center_auth::client(&base_url, 300).await?;
    let prefix = platform_api::prefix(&http, &base_url).await?;
    let response = http
        .get(api_url(&base_url, &format!("{prefix}/configs"))?)
        .send()
        .await
        .map_err(|e| format!("读取云端项目失败: {e}"))?;
    platform_api::read(response, "读取云端项目", prefix).await
}

/// Read the selected center's sanitized launch configuration without persisting credentials.
#[tauri::command]
async fn get_project_launch_context(base_url: String, config_code: String) -> Result<serde_json::Value, String> {
    let http = center_auth::client(&base_url, 300).await?;
    let prefix = platform_api::prefix(&http, &base_url).await?;
    if prefix != "api/v2" {
        return Err("此发布中心不支持云端启动参数，请先升级发布中心；本机不再维护独立参数".into());
    }
    let config = get_deploy_configs(base_url.clone()).await?.into_iter()
        .find(|item| item.code.as_deref() == Some(config_code.as_str()))
        .ok_or("该中心不存在所选项目编码，请先检查关联")?;
    let id = config.id.ok_or("云端项目缺少主键")?;
    let profile = read_launch_value(&http, &base_url, &format!("api/v2/configs/{id}/parameters"), "读取云端启动参数").await?;
    let roots = read_launch_value(&http, &base_url, "api/v2/project-settings", "读取云端工作目录").await?;
    let files = read_launch_value(&http, &base_url, "api/v2/files", "读取云端资源包").await?;
    let artifacts: Vec<serde_json::Value> = files.as_array().ok_or("资源包响应格式无效")?.iter()
        .filter(|item| item.get("configId").and_then(serde_json::Value::as_i64) == Some(id)).cloned().collect();
    Ok(serde_json::json!({"config":config,"profile":profile,"roots":roots,"artifacts":artifacts}))
}

/// Save launch parameters only to the selected cloud project; never persist secrets locally.
#[tauri::command]
async fn save_project_parameters(base_url: String, config_code: String, profile: serde_json::Value, expected_profile: serde_json::Value) -> Result<serde_json::Value, String> {
    let http = center_auth::client(&base_url, 300).await?;
    let prefix = platform_api::prefix(&http, &base_url).await?;
    if prefix != "api/v2" { return Err("此发布中心不支持云端启动参数，请先升级发布中心".into()); }
    let config = get_deploy_configs(base_url.clone()).await?.into_iter()
        .find(|item| item.code.as_deref() == Some(config_code.as_str()))
        .ok_or("所选云端项目不存在，请刷新关联")?;
    let id = config.id.ok_or("云端项目缺少主键")?;
    let current = read_launch_value(&http, &base_url, &format!("api/v2/configs/{id}/parameters"), "校验云端启动参数").await?;
    if current != expected_profile { return Err("云端参数已被修改，请刷新后重新编辑，避免覆盖其他人的配置".into()); }
    let response = http.put(api_url(&base_url, &format!("api/v2/configs/{id}/parameters"))?)
        .json(&profile).send().await.map_err(|_| "保存云端参数失败，请检查连接和登录状态".to_string())?;
    platform_api::read(response, "保存云端启动参数", "api/v2").await
}

async fn read_launch_value(http: &Client, base: &str, path: &str, action: &str) -> Result<serde_json::Value, String> {
    let response = http.get(api_url(base, path)?).send().await.map_err(|_| format!("{action}失败，请检查连接和登录状态"))?;
    platform_api::read(response, action, "api/v2").await
}

/// Standard profiles accept project parameters only, not a second local argument source.
async fn validate_platform_arguments(base: &str, code: &str, arguments: &str) -> Result<(), String> {
    if arguments.trim().is_empty() { return Ok(()); }
    let http = center_auth::client(base, 300).await?;
    if platform_api::prefix(&http, base).await? != "api/v2" { return Ok(()); }
    let config = get_deploy_configs(base.to_owned()).await?.into_iter()
        .find(|item| item.code.as_deref() == Some(code)).ok_or("云端项目不存在")?;
    let id = config.id.ok_or("云端项目缺少主键")?;
    let profile = read_launch_value(&http, base, &format!("api/v2/configs/{id}/parameters"), "校验云端启动配置").await?;
    if matches!(profile.get("runtime").and_then(serde_json::Value::as_str), Some("JAVA" | "PYTHON"))
        && profile.get("script").and_then(serde_json::Value::as_str).is_some_and(|name| !name.is_empty()) {
        return Err("该项目已使用平台内置启动脚本，请将参数移至云端并清空本机关联中的兼容参数模板后发布".into());
    }
    Ok(())
}

#[tauri::command]
async fn save_deploy_config(
    base_url: String,
    config: DeployConfig,
) -> Result<DeployConfig, String> {
    let http = center_auth::client(&base_url, 300).await?;
    let prefix = platform_api::prefix(&http, &base_url).await?;
    let request = match config.id {
        Some(id) => http.put(api_url(&base_url, &format!("{prefix}/configs/{id}"))?),
        None => http.post(api_url(&base_url, &format!("{prefix}/configs"))?),
    };
    let response = request
        .json(&config)
        .send()
        .await
        .map_err(|e| format!("保存云端项目失败: {e}"))?;
    platform_api::read(response, "保存云端项目", prefix).await
}

fn verify_upload_payload(
    payload: &[u8],
    expected_sha256: &str,
    expected_size: u64,
) -> Result<String, String> {
    let digest = format!("{:x}", Sha256::digest(payload));
    if payload.is_empty()
        || payload.len() as u64 != expected_size
        || !digest.eq_ignore_ascii_case(expected_sha256)
    {
        return Err("制品在打包校验后发生变化，已拒绝发布，请重新推送以重新打包".into());
    }
    Ok(digest)
}


#[derive(Debug)]
enum ReleaseSubmissionError {
    Authentication(String),
    Rejected(String),
    Uncertain(String),
}
impl ReleaseSubmissionError {
    fn message(&self) -> &str {
        match self {
            Self::Authentication(message) | Self::Rejected(message) | Self::Uncertain(message) => {
                message
            }
        }
    }
    fn state(&self) -> &'static str {
        match self {
            Self::Authentication(_) => "AUTH_REQUIRED",
            Self::Rejected(_) => "FAILED",
            Self::Uncertain(_) => "UNKNOWN",
        }
    }
}
impl From<String> for ReleaseSubmissionError {
    fn from(message: String) -> Self {
        if center_auth::requires_login(&message) {
            Self::Authentication(message)
        } else {
            Self::Rejected(message)
        }
    }
}
impl From<&str> for ReleaseSubmissionError {
    fn from(message: &str) -> Self {
        message.to_owned().into()
    }
}

// Only failures after sending the request can leave acceptance uncertain.
async fn read_release_response(
    response: Response,
) -> Result<serde_json::Value, ReleaseSubmissionError> {
    let status = response.status();
    match read_response(response, "创建发布任务").await {
        Ok(value) => Ok(value),
        Err(message) if status == reqwest::StatusCode::UNAUTHORIZED => {
            Err(ReleaseSubmissionError::Authentication(message))
        }
        Err(message)
            if status.is_client_error() && status != reqwest::StatusCode::REQUEST_TIMEOUT =>
        {
            Err(ReleaseSubmissionError::Rejected(message))
        }
        Err(message) => Err(ReleaseSubmissionError::Uncertain(message)),
    }
}

#[tauri::command]
async fn release_artifact(
    base_url: String,
    artifact_path: String,
    deploy_config: String,
    deployment_args: Option<String>,
    expected_sha256: String,
    expected_size: u64,
) -> Result<serde_json::Value, String> {
    submit_release_artifact(
        base_url,
        artifact_path,
        deploy_config,
        deployment_args,
        expected_sha256,
        expected_size,
        None,
        None,
    )
    .await
    .map_err(|error| error.message().to_owned())
}

async fn submit_release_artifact(
    base_url: String,
    artifact_path: String,
    deploy_config: String,
    deployment_args: Option<String>,
    expected_sha256: String,
    expected_size: u64,
    git_branch: Option<String>,
    git_commit: Option<String>,
) -> Result<serde_json::Value, ReleaseSubmissionError> {
    let deployment_args = deployment_args.unwrap_or_default();
    if !deployment_args.is_empty() {
        let capabilities = test_center(base_url.clone()).await?;
        if capabilities
            .get("deploymentArguments")
            .and_then(|value| value.as_bool())
            != Some(true)
        {
            return Err("该发布中心尚不支持启动参数，请先更新发布中心后重试".into());
        }
    }
    validate_platform_arguments(&base_url, &deploy_config, &deployment_args).await?;
    let path = PathBuf::from(artifact_path);
    let payload = tokio::fs::read(&path)
        .await
        .map_err(|e| format!("读取制品失败: {e}"))?;
    let digest = verify_upload_payload(&payload, &expected_sha256, expected_size)?;
    let part = Part::bytes(payload).file_name(
        path.file_name()
            .and_then(|v| v.to_str())
            .ok_or("无效的制品文件名")?
            .to_string(),
    );
    let mut form = Form::new()
        .part("file", part)
        .text("deployConfig", deploy_config)
        .text("deploymentArgs", deployment_args)
        .text("sha256", digest)
        .text("source", "tauri-workbench");
    if let Some(branch) = git_branch {
        form = form.text("gitBranch", branch);
    }
    if let Some(commit) = git_commit {
        form = form.text("gitCommit", commit);
    }
    let response = center_auth::client(&base_url, 300)
        .await?
        .post(api_url(&base_url, "api/releases")?)
        .multipart(form)
        .send()
        .await
        .map_err(|e| {
            ReleaseSubmissionError::Uncertain(format!(
                "上传发布请求失败: {e}。请在发布中心核实任务，避免重复提交"
            ))
        })?;
    read_release_response(response).await
}

#[tauri::command]
async fn get_deployment_task(
    base_url: String,
    task_id: String,
) -> Result<serde_json::Value, String> {
    let http = center_auth::client(&base_url, 300).await?;
    let prefix = platform_api::prefix(&http, &base_url).await?;
    let mut url = api_url(&base_url, &format!("{prefix}/deploy/tasks"))?;
    url.path_segments_mut()
        .map_err(|_| "无效的发布中心地址")?
        .push(&task_id);
    let response = http
        .get(url)
        .send()
        .await
        .map_err(|e| format!("查询发布任务失败: {e}"))?;
    platform_api::read(response, "查询发布任务", prefix).await
}

#[tauri::command]
fn show_artifact(artifact_path: String) -> Result<(), String> {
    let path = PathBuf::from(&artifact_path);
    if !path.is_file() {
        return Err("制品文件已不存在，请重新打包".into());
    }
    Command::new("explorer.exe")
        .arg(format!("/select,{}", path.display()))
        .spawn()
        .map_err(|e| format!("打开制品位置失败: {e}"))?;
    Ok(())
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .invoke_handler(tauri::generate_handler![
            mcp::get_mcp_status,
            mcp::configure_mcp,
            mcp::register_codex,
            release_service::start_release,
            release_service::resume_release,
            release_service::get_release,
            load_state,
            save_state,
            import_script,
            script_parameters,
            run_packaging,
            get_worktree_directory,
            list_git_branches,
            stream_deployment_events,
            test_center,
            center_auth::login_center,
            center_auth::logout_center,
            platform_update::platform_update_context,
            platform_update::platform_update_upload,
            platform_update::platform_update_logs,
            get_deploy_configs,
            get_project_launch_context,
            save_project_parameters,
            save_deploy_config,
            release_artifact,
            get_deployment_task,
            show_artifact
        ])
        .setup(|app| {
            let directory = data_dir(app.handle()).map_err(std::io::Error::other)?;
            let local = app.path().app_local_data_dir().map_err(std::io::Error::other)?;
            center_auth::configure(local.join("center-credentials")).map_err(std::io::Error::other)?;
            let service = release_service::Service::new(directory, Some(app.handle().clone()))
                .map_err(std::io::Error::other)?;
            let runtime = mcp::Runtime::new(service).map_err(std::io::Error::other)?;
            app.manage(runtime.clone());
            tauri::async_runtime::spawn(async move {
                runtime.restore().await;
            });
            Ok(())
        })
        .build(tauri::generate_context!())
        .expect("error while building tauri application")
        .run(|app, event| {
            if matches!(event, tauri::RunEvent::Exit) {
                app.state::<Arc<mcp::Runtime>>().service.flush_logs();
            }
        });
}
#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    pub(crate) fn fixture_project(root: &Path) -> Project {
        Project {
            id: "project-a".into(),
            name: "测试项目".into(),
            root: root.to_string_lossy().into_owned(),
            script_id: "script".into(),
            build_command: None,
            output_dir: "output/app.tar".into(),
            artifact_name: "app.tar".into(),
            center_id: "center-a".into(),
            deploy_config_code: "app".into(),
            bindings: None,
            source_mode: String::new(),
            git_remote: String::new(),
            git_branch: String::new(),
            git_prepare_command: String::new(),
            worktree_enabled: false,
            base_command: String::new(),
            arguments: String::new(),
        }
    }
    #[test]
    fn worktree_settings_and_commit_history_survive_state_roundtrip() {
        let mut project = fixture_project(Path::new("D:/source"));
        project.worktree_enabled = true;
        project.source_mode = "branch".into();
        project.git_branch = "release/test".into();
        let state = WorkbenchState {
            projects: vec![project],
            worktree_root: "D:/managed worktrees".into(),
            releases: vec![ReleaseRecord {
                git_branch: Some("origin/release/test".into()),
                git_commit: Some("abcdef0123456789".into()),
                ..Default::default()
            }],
            ..Default::default()
        };
        let json = serde_json::to_string(&state).unwrap();
        let restored: WorkbenchState = serde_json::from_str(&json).unwrap();
        assert!(restored.projects[0].worktree_enabled);
        assert_eq!(restored.worktree_root, "D:/managed worktrees");
        assert_eq!(
            restored.releases[0].git_commit.as_deref(),
            Some("abcdef0123456789")
        );
        assert_eq!(
            restored.releases[0].git_branch.as_deref(),
            Some("origin/release/test")
        );
    }
    pub(crate) fn receipt() -> &'static str {
        r#"Write-Output ('QD_ARTIFACT=' + (@{path=$env:QD_ARTIFACT_PATH;size=(Get-Item -LiteralPath $env:QD_ARTIFACT_PATH).Length;sha256=([BitConverter]::ToString([Security.Cryptography.SHA256]::Create().ComputeHash([IO.File]::ReadAllBytes($env:QD_ARTIFACT_PATH))).Replace('-','').ToLowerInvariant())} | ConvertTo-Json -Compress))"#
    }
    fn build(project: Project, command: String, directory: &Path) -> Result<ArtifactInfo, String> {
        package_project(
            project,
            ScriptPreset {
                id: "script".into(),
                name: "test".into(),
                command,
                description: String::new(),
                file_path: None,
            },
            directory,
            Arc::new(|_, _| {}),
        )
    }
    #[test]
    fn script_controls_stable_output_and_receipt_matches() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().join("项目 'with & space");
        fs::create_dir(&root).unwrap();
        let project = fixture_project(&root);
        let command = format!("New-Item -ItemType Directory -Force (Split-Path -Parent $env:QD_OUTPUT_DIR) | Out-Null; [IO.File]::WriteAllText($env:QD_ARTIFACT_PATH,'real-tar-content'); {}", receipt());
        let artifact = build(project, command, &dir.path().join("artifacts")).unwrap();
        assert_eq!(
            PathBuf::from(&artifact.artifact_path),
            dunce::canonicalize(root.join("output/app.tar")).unwrap()
        );
        assert_eq!(
            fs::read_to_string(&artifact.artifact_path).unwrap(),
            "real-tar-content"
        );
        assert_eq!(artifact.sha256.len(), 64);
        assert_eq!(artifact.zip_bytes, 16);
        assert!(!dir.path().join("artifacts").exists());
    }
    #[test]
    fn project_command_controls_output_directory_and_overrides_legacy_script() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().join("项目 'with & space");
        fs::create_dir(&root).unwrap();
        let mut project = fixture_project(&root);
        project.output_dir = "制品 'with & space/app.tar".into();
        project.build_command = Some(format!(
            r#"$directory = "{{artifactDir}}"; $name = "{{artifactName}}"; if ("{{projectDir}}" -ne $env:QD_PROJECT_DIR -or "{{sourceProjectDir}}" -ne $env:QD_SOURCE_PROJECT_DIR) {{ exit 8 }}; New-Item -ItemType Directory -Force -Path $directory | Out-Null; [IO.File]::WriteAllText((Join-Path $directory $name),'command-payload'); {}"#,
            receipt()
        ));
        let artifact = build(
            project,
            "throw 'legacy script must not run'".into(),
            dir.path(),
        )
        .unwrap();
        assert_eq!(
            fs::read_to_string(&artifact.artifact_path).unwrap(),
            "command-payload"
        );
        assert_eq!(artifact.artifact_name, "app.tar");
        assert!(artifact.artifact_path.contains("制品 'with & space"));
        let mut empty = fixture_project(&root);
        empty.build_command = Some("  ".into());
        assert!(build(empty, "Write-Output 'legacy'".into(), dir.path())
            .unwrap_err()
            .contains("打包命令"));
    }
    #[test]
    fn project_relative_command_runs_from_project_directory() {
        let directory = tempfile::tempdir().unwrap();
        let root = directory.path().join("project");
        fs::create_dir(&root).unwrap();
        fs::write(root.join("source.txt"), "project-owned-payload").unwrap();
        fs::write(
            root.join("package.ps1"),
            format!(
                r#"param([string]$OutputDirectory, [string]$ArtifactName)
New-Item -ItemType Directory -Force -Path $OutputDirectory | Out-Null
$payload = [IO.File]::ReadAllText((Join-Path (Get-Location).Path 'source.txt'))
[IO.File]::WriteAllText((Join-Path $OutputDirectory $ArtifactName), $payload)
{}"#,
                receipt()
            ),
        )
        .unwrap();
        let mut project = fixture_project(&root);
        project.script_id = String::new();
        project.build_command = Some(
            r#"& ".\package.ps1" -OutputDirectory "{artifactDir}" -ArtifactName "{artifactName}""#
                .into(),
        );
        let artifact = build(
            project,
            "throw 'workbench script must not run'".into(),
            directory.path(),
        )
        .unwrap();
        assert_eq!(
            fs::read_to_string(&artifact.artifact_path).unwrap(),
            "project-owned-payload"
        );
    }
    #[test]
    fn requires_fresh_receipt_and_script_success() {
        let dir = tempfile::tempdir().unwrap();
        let project = fixture_project(dir.path());
        fs::create_dir(dir.path().join("output")).unwrap();
        fs::write(dir.path().join("output/app.tar"), "old").unwrap();
        assert!(
            build(project.clone(), "Write-Output 'done'".into(), dir.path())
                .unwrap_err()
                .contains("QD_ARTIFACT")
        );
        assert!(build(project, "cmd.exe /c exit 7".into(), dir.path())
            .unwrap_err()
            .contains("7"));
    }
    #[test]
    fn rejects_mismatched_path_hash_size_and_duplicate_receipts() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("app.tar");
        fs::write(&file, "payload").unwrap();
        let other = dir.path().join("other.tar");
        fs::write(&other, "payload").unwrap();
        let digest = sha256(&file).unwrap();
        let line = |path: &Path, size: u64, hash: &str| {
            serde_json::json!({"path":path,"size":size,"sha256":hash}).to_string()
        };
        assert!(verify_receipt(&file, &[line(&file, 7, &digest)]).is_ok());
        assert!(verify_receipt(&file, &[line(&other, 7, &digest)]).is_err());
        assert!(verify_receipt(&file, &[line(&file, 8, &digest)]).is_err());
        assert!(verify_receipt(&file, &[line(&file, 7, &"0".repeat(64))]).is_err());
        assert!(
            verify_receipt(&file, &[line(&file, 7, &digest), line(&file, 7, &digest)]).is_err()
        );
        assert!(verify_receipt(&file, &["invalid".into()]).is_err());
    }
    #[test]
    fn accepts_explicit_absolute_output_and_rejects_directories() {
        let dir = tempfile::tempdir().unwrap();
        let output = dir.path().join("external/app.tar");
        assert_eq!(
            configured_artifact(Path::new("C:/project"), output.to_str().unwrap()).unwrap(),
            output
        );
        assert!(configured_artifact(Path::new("C:/project"), "../outside").is_err());
        assert!(verify_receipt(
            dir.path(),
            &[serde_json::json!({"path":dir.path(),"size":1,"sha256":"x"}).to_string()]
        )
        .is_err());
        assert!(validate_artifact_name("../app.zip").is_err());
    }
    #[test]
    fn imported_script_receives_selected_output_without_shell_corruption() {
        let dir = tempfile::tempdir().unwrap();
        let project = fixture_project(dir.path());
        fs::create_dir(dir.path().join("output")).unwrap();
        let script_path = dir.path().join("脚本 'with & space.ps1");
        fs::write(&script_path, format!("param($root,$output,$artifact)\nif($root -ne $env:QD_PROJECT_DIR -or $output -ne $artifact -or $artifact -ne $env:QD_ARTIFACT_PATH){{exit 4}}\n[IO.File]::WriteAllText($artifact,'jar-content')\n{}", receipt())).unwrap();
        let script = ScriptPreset {
            id: "script".into(),
            name: "script".into(),
            command: String::new(),
            description: String::new(),
            file_path: Some(script_path.to_string_lossy().into_owned()),
        };
        assert!(package_project(project, script, dir.path(), Arc::new(|_, _| {})).is_ok());
    }
    #[test]
    fn session_values_stay_literal_in_script_arguments() {
        let dir = tempfile::tempdir().unwrap();
        let project = fixture_project(dir.path());
        fs::create_dir(dir.path().join("output")).unwrap();
        let value = "quoted 'with & $(danger) space";
        let script = ScriptPreset {
            id: "script".into(),
            name: "script".into(),
            command: format!(
                "[IO.File]::WriteAllText($env:QD_ARTIFACT_PATH,$env:MODE); {}",
                receipt()
            ),
            description: String::new(),
            file_path: None,
        };
        let mut variables = HashMap::new();
        variables.insert("MODE".into(), value.into());
        let artifact = package_project_with_options(
            project,
            script,
            dir.path(),
            RunOptions {
                variables,
                ..Default::default()
            },
            Arc::new(|_, _| {}),
        )
        .unwrap();
        assert_eq!(fs::read_to_string(artifact.artifact_path).unwrap(), value);
        assert!(!variable_name("QD_ARTIFACT_PATH"));
    }
    #[test]
    fn changed_or_empty_upload_payload_is_rejected() {
        let payload = b"verified-package";
        let digest = format!("{:x}", Sha256::digest(payload));
        assert!(verify_upload_payload(payload, &digest, payload.len() as u64).is_ok());
        assert!(verify_upload_payload(b"modified-package", &digest, payload.len() as u64).is_err());
        assert!(verify_upload_payload(payload, &digest, 1).is_err());
        assert!(verify_upload_payload(b"", &format!("{:x}", Sha256::digest(b"")), 0).is_err());
    }

    #[test]
    fn imports_legacy_state_once_and_preserves_existing_worktree_location() {
        let root = tempfile::tempdir().unwrap();
        let legacy = root.path().join("legacy.quickdeploy.workbench");
        let current = root.path().join("com.windsoft.shipyard.workbench");
        fs::create_dir_all(&legacy).unwrap();
        fs::create_dir_all(&current).unwrap();
        let original = serde_json::to_vec(&WorkbenchState {
            projects: vec![fixture_project(root.path())],
            ..Default::default()
        })
        .unwrap();
        fs::write(legacy.join("quick-deploy-workbench.json"), &original).unwrap();
        let restored = load_state_from_directory(&current).unwrap();
        assert_eq!(restored.projects[0].name, "测试项目");
        assert_eq!(
            PathBuf::from(&restored.worktree_root),
            legacy.join("worktrees")
        );
        assert!(current.join("shipyard-workbench.json").is_file());
        assert_eq!(
            fs::read(legacy.join("quick-deploy-workbench.json")).unwrap(),
            original
        );
        fs::write(
            legacy.join("quick-deploy-workbench.json"),
            "invalid later content",
        )
        .unwrap();
        assert_eq!(
            load_state_from_directory(&current).unwrap().projects.len(),
            1
        );
    }

    #[test]
    fn invalid_or_ambiguous_legacy_state_is_reported_before_import() {
        let root = tempfile::tempdir().unwrap();
        let current = root.path().join("com.windsoft.shipyard.workbench");
        fs::create_dir(&current).unwrap();
        assert!(load_state_from_directory(&current)
            .unwrap()
            .projects
            .is_empty());
        let first = root.path().join("first.quickdeploy.workbench");
        fs::create_dir(&first).unwrap();
        fs::write(first.join("quick-deploy-workbench.json"), "invalid").unwrap();
        assert!(load_state_from_directory(&current)
            .unwrap_err()
            .contains("读取配置失败"));
        assert!(!current.join("shipyard-workbench.json").exists());
        let second = root.path().join("second.quickdeploy.workbench");
        fs::create_dir(&second).unwrap();
        fs::write(second.join("quick-deploy-workbench.json"), "{}").unwrap();
        assert!(load_state_from_directory(&current)
            .unwrap_err()
            .contains("多个旧版"));
        assert!(!current.join("shipyard-workbench.json").exists());
    }

    #[test]
    #[ignore = "requires an isolated running Shipyard server and ZIP artifact"]
    fn release_to_shipyard_platform() {
        let base = std::env::var("SHIPYARD_TEST_PLATFORM_URL").expect("SHIPYARD_TEST_PLATFORM_URL");
        let artifact =
            PathBuf::from(std::env::var("SHIPYARD_TEST_ARTIFACT").expect("SHIPYARD_TEST_ARTIFACT"));
        let site = tempfile::tempdir().unwrap();
        fs::write(site.path().join("config.js"), "window.CONFIG = 'server';").unwrap();
        tauri::async_runtime::block_on(async {
            assert_eq!(
                platform_api::prefix(&client().unwrap(), &base)
                    .await
                    .unwrap(),
                "api/v2"
            );
            let name = artifact.file_name().unwrap().to_string_lossy().into_owned();
            let request = DeployConfig {
                id: None,
                code: Some(format!("desktop-test-{}", Uuid::new_v4())),
                name: Some("Shipyard desktop integration".into()),
                file_pattern: Some(".*\\.zip$".into()),
                command: Some(String::new()),
                deploy_path: Some(site.path().to_string_lossy().into_owned()),
                command_executor: Some("AUTO".into()),
                working_directory: Some(String::new()),
                deploy_type: Some("FRONTEND".into()),
                frontend_preserve_paths: Some(vec!["config.js".into()]),
                extra: HashMap::new(),
            };
            let mut config = save_deploy_config(base.clone(), request).await.unwrap();
            let id = config.id.unwrap();
            assert!(get_deploy_configs(base.clone())
                .await
                .unwrap()
                .iter()
                .any(|value| value.id == Some(id)));
            config.name = Some("Updated Shipyard desktop integration".into());
            assert_eq!(
                save_deploy_config(base.clone(), config.clone())
                    .await
                    .unwrap()
                    .name,
                config.name
            );
            let payload = fs::read(&artifact).unwrap();
            let task = release_artifact(
                base.clone(),
                artifact.to_string_lossy().into_owned(),
                config.code.unwrap(),
                None,
                format!("{:x}", Sha256::digest(&payload)),
                payload.len() as u64,
            )
            .await
            .unwrap();
            assert_eq!(task["fileName"], name);
            let task_id = task["taskId"].as_str().unwrap();
            let deadline = std::time::Instant::now() + Duration::from_secs(30);
            loop {
                let state = get_deployment_task(base.clone(), task_id.to_string())
                    .await
                    .unwrap();
                if state["completed"] == true {
                    assert_eq!(state["state"], "SUCCESS", "{state}");
                    break;
                }
                assert!(std::time::Instant::now() < deadline, "deployment timed out");
                std::thread::sleep(Duration::from_millis(100));
            }
            assert!(fs::read_to_string(site.path().join("index.html"))
                .unwrap()
                .contains("Shipyard"));
            assert_eq!(
                fs::read_to_string(site.path().join("config.js")).unwrap(),
                "window.CONFIG = 'server';"
            );
            let response = client()
                .unwrap()
                .delete(api_url(&base, &format!("api/v2/configs/{id}")).unwrap())
                .send()
                .await
                .unwrap();
            let result: serde_json::Value = read_response(response, "清理测试配置").await.unwrap();
            assert_eq!(result["code"], 0);
        });
    }

    #[tokio::test]
    async fn cloud_parameter_roundtrip_targets_selected_project_and_masks_secrets() {
        use axum::{extract::State, http::{Method, Uri}, routing::any, Json, Router};
        type Shared = Arc<Mutex<(serde_json::Value, Vec<serde_json::Value>)>>;
        async fn endpoint(State(state): State<Shared>, method: Method, uri: Uri, body: String) -> Json<serde_json::Value> {
            let path = uri.path();
            if path.ends_with("/api/capabilities") { return Json(serde_json::json!({"managementApiVersion":2})); }
            let data = match path {
                "/platform/api/v2/configs" => serde_json::json!([
                    {"id":2,"code":"ai-agent","command":"original"},
                    {"id":7,"code":"omni-knowledge","command":"bash /ktwork/python/scripts/shipyard-python-start.sh"}
                ]),
                "/platform/api/v2/configs/7/parameters" => {
                    let mut guard=state.lock().unwrap();
                    if method==Method::PUT { let value:serde_json::Value=serde_json::from_str(&body).unwrap(); guard.1.push(value.clone()); guard.0=value; }
                    guard.0.clone()
                },
                "/platform/api/v2/project-settings" => serde_json::json!({"javaRoot":"/ktwork/java","pythonRoot":"/ktwork/python"}),
                "/platform/api/v2/files" => serde_json::json!([{"id":3,"configId":7,"name":"omni-knowledge.tar"},{"id":4,"configId":2,"name":"ai-agent.jar"}]),
                _ => panic!("unexpected cloud endpoint: {method} {path}")
            };
            Json(serde_json::json!({"code":0,"data":data}))
        }
        let initial=serde_json::json!({"runtime":"PYTHON","script":"shipyard-python-start.sh","parameters":[
            {"name":"NACOS_SERVER_ADDR","label":"地址","defaultValue":"","value":"old:8848","secret":false,"required":true},
            {"name":"NACOS_AUTH_PWD","label":"密码","defaultValue":"","value":null,"secret":true,"required":true}
        ]});
        let state:Shared=Arc::new(Mutex::new((initial.clone(),Vec::new())));
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base=format!("http://{}/platform",listener.local_addr().unwrap());
        let app=Router::new().fallback(any(endpoint)).with_state(state.clone());
        let server=tokio::spawn(async move { axum::serve(listener,app).await.unwrap(); });
        let context=get_project_launch_context(base.clone(),"omni-knowledge".into()).await.unwrap();
        assert_eq!(context["config"]["id"],7);
        assert_eq!(context["artifacts"].as_array().unwrap().len(),1);
        assert_eq!(context["artifacts"][0]["name"],"omni-knowledge.tar");
        assert!(context["profile"]["parameters"][1]["value"].is_null());
        let mut next=initial.clone(); next["parameters"][0]["value"]=serde_json::json!("new:8848");
        let saved=save_project_parameters(base.clone(),"omni-knowledge".into(),next.clone(),initial.clone()).await.unwrap();
        assert_eq!(saved,next);
        assert_eq!(state.lock().unwrap().1.len(),1);
        assert!(state.lock().unwrap().1[0]["parameters"][1]["value"].is_null());
        let conflict=save_project_parameters(base.clone(),"omni-knowledge".into(),initial.clone(),initial.clone()).await.unwrap_err();
        assert!(conflict.contains("已被修改"));
        assert_eq!(state.lock().unwrap().1.len(),1);
        let missing=save_project_parameters(base,"not-a-project".into(),initial.clone(),initial).await.unwrap_err();
        assert!(missing.contains("不存在"));
        assert_eq!(state.lock().unwrap().1.len(),1);
        server.abort();
    }

    #[test]
    fn center_api_urls_preserve_context_path() {
        assert_eq!(
            api_url("http://localhost:8210/deploy/", "api/configs")
                .unwrap()
                .as_str(),
            "http://localhost:8210/deploy/api/configs"
        );
        assert!(api_url("file:///tmp", "api/configs").is_err());
    }
}

/// Run the workbench without a webview using an explicit data directory.
pub fn run_mcp_headless() -> Result<(), String> {
    mcp::headless()
}

/// Serve MCP on stdin and stdout, or register this executable as a Codex command.
pub fn run_mcp_stdio() -> Result<(), String> {
    mcp::stdio()
}
