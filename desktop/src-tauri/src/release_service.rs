//! Shared release jobs used by both Tauri and MCP. No caller-supplied shell commands.
use super::*;
use serde_json::{json, Value};
use std::{collections::VecDeque, io::BufWriter, sync::mpsc, thread};

pub(super) static STATE_LOCK: Mutex<()> = Mutex::new(());
const MAX_LOGS: usize = 2000;
const LOG_SAVE_INTERVAL: Duration = Duration::from_millis(250);

pub(super) fn atomic_json(path: &Path, value: &impl Serialize) -> Result<(), String> {
    let directory = path.parent().ok_or("无效的配置路径")?;
    fs::create_dir_all(directory).map_err(|e| e.to_string())?;
    let mut temporary = tempfile::NamedTempFile::new_in(directory).map_err(|e| e.to_string())?;
    {
        let mut buffer = BufWriter::new(temporary.as_file_mut());
        serde_json::to_writer_pretty(&mut buffer, value).map_err(|e| e.to_string())?;
        buffer.flush().map_err(|e| e.to_string())?;
    }
    temporary.as_file().sync_all().map_err(|e| e.to_string())?;
    temporary.persist(path).map_err(|e| e.to_string())?;
    Ok(())
}

fn now() -> String {
    chrono::Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Millis, true)
}
pub(super) fn terminal(state: &str) -> bool {
    matches!(state, "SUCCESS" | "FAILED" | "INTERRUPTED" | "AUTH_REQUIRED")
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct ReleaseRequest {
    pub project_id: String,
    pub center_id: String,
    pub request_id: String,
    #[serde(default)]
    pub branch: Option<String>,
    #[serde(default)]
    pub confirm_production: bool,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LogEntry {
    pub cursor: u64,
    pub time: String,
    pub stream: String,
    pub line: String,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReleaseJob {
    pub id: String,
    pub request_id: String,
    pub project_id: String,
    pub project_name: String,
    pub center_id: String,
    pub center_name: String,
    pub base_url: String,
    pub branch: Option<String>,
    pub state: String,
    pub phase: String,
    pub message: String,
    pub created_at: String,
    pub updated_at: String,
    pub task_id: Option<String>,
    #[serde(default)]
    pub deploy_config_code: Option<String>,
    pub artifact: Option<ArtifactInfo>,
    pub server_progress: Option<u64>,
    #[serde(default, skip_serializing)]
    pub logs: VecDeque<LogEntry>,
    pub next_cursor: u64,
}
impl ReleaseJob {
    pub fn summary(&self) -> Value {
        let mut value = serde_json::to_value(self).expect("serializable release job");
        value["completed"] = json!(terminal(&self.state));
        value
    }
}

fn log_path(directory: &Path, id: &str) -> PathBuf {
    directory.join(format!("{:x}.json", Sha256::digest(id.as_bytes())))
}

fn load_job_logs(directory: &Path, job: &mut ReleaseJob) -> Result<(), String> {
    let path = log_path(directory, &job.id);
    let has_inline_logs = !job.logs.is_empty();
    match fs::read(&path) {
        Ok(bytes) => match serde_json::from_slice::<VecDeque<LogEntry>>(&bytes) {
            Ok(saved_logs) => job.logs.extend(saved_logs),
            Err(error) => eprintln!("读取发布任务 {} 日志失败: {error}", job.id),
        },
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => eprintln!("读取发布任务 {} 日志失败: {error}", job.id),
    }
    // Interrupted migrations can leave both copies on disk.
    job.logs
        .make_contiguous()
        .sort_unstable_by_key(|entry| entry.cursor);
    let mut previous = None;
    job.logs.retain(|entry| previous.replace(entry.cursor) != Some(entry.cursor));
    job.logs.drain(..job.logs.len().saturating_sub(MAX_LOGS));
    if let Some(entry) = job.logs.back() {
        job.next_cursor = job.next_cursor.max(entry.cursor.saturating_add(1));
    }
    if has_inline_logs {
        atomic_json(&path, &job.logs)?;
    }
    Ok(())
}

struct LogWriter {
    flush_requests: Option<mpsc::Sender<mpsc::Sender<()>>>,
    worker: Option<thread::JoinHandle<()>>,
}

impl LogWriter {
    fn start(directory: PathBuf, jobs: Arc<Mutex<Vec<ReleaseJob>>>) -> Result<Self, String> {
        let mut saved: HashMap<_, _> = jobs
            .lock()
            .map_err(|e| e.to_string())?
            .iter()
            .map(|job| (job.id.clone(), job.next_cursor))
            .collect();
        let (sender, receiver) = mpsc::channel::<mpsc::Sender<()>>();
        let worker = thread::Builder::new()
            .name("shipyard-release-logs".into())
            .spawn(move || loop {
                let request = receiver.recv_timeout(LOG_SAVE_INTERVAL);
                // Copy dirty jobs under the lock. Serialize and sync outside it.
                let pending: Vec<_> = match jobs.lock() {
                    Ok(jobs) => jobs
                        .iter()
                        .filter(|job| {
                            !job.logs.is_empty() && saved.get(&job.id) != Some(&job.next_cursor)
                        })
                        .map(|job| (job.id.clone(), job.next_cursor, job.logs.clone()))
                        .collect(),
                    Err(_) => break,
                };
                for (id, next_cursor, logs) in pending {
                    match atomic_json(&log_path(&directory, &id), &logs) {
                        Ok(()) => {
                            saved.insert(id, next_cursor);
                        }
                        Err(error) => eprintln!("保存发布任务 {id} 日志失败: {error}"),
                    }
                }
                match request {
                    Ok(acknowledge) => {
                        let _ = acknowledge.send(());
                    }
                    Err(mpsc::RecvTimeoutError::Timeout) => {}
                    Err(mpsc::RecvTimeoutError::Disconnected) => break,
                }
            })
            .map_err(|e| format!("启动发布日志写入线程失败: {e}"))?;
        Ok(Self {
            flush_requests: Some(sender),
            worker: Some(worker),
        })
    }

    fn flush(&self) {
        if let Some(sender) = &self.flush_requests {
            let (acknowledge, flushed) = mpsc::channel();
            if sender.send(acknowledge).is_ok() {
                let _ = flushed.recv();
            }
        }
    }
}

impl Drop for LogWriter {
    fn drop(&mut self) {
        self.flush_requests.take();
        if let Some(worker) = self.worker.take() {
            let _ = worker.join();
        }
    }
}

pub struct Service {
    pub directory: PathBuf,
    app: Option<AppHandle>,
    jobs: Arc<Mutex<Vec<ReleaseJob>>>,
    log_writer: LogWriter,
    _lease: File,
}
impl Service {
    pub fn new(directory: PathBuf, app: Option<AppHandle>) -> Result<Arc<Self>, String> {
        fs::create_dir_all(&directory).map_err(|e| e.to_string())?;
        let lease = fs::OpenOptions::new()
            .create(true)
            .truncate(false)
            .read(true)
            .write(true)
            .open(directory.join("workbench-runtime.lock"))
            .map_err(|e| e.to_string())?;
        lease
            .try_lock()
            .map_err(|_| "此配置目录已有工作台进程运行，请使用已启动的实例".to_string())?;
        let path = directory.join("release-jobs.json");
        let mut jobs: Vec<ReleaseJob> = if path.exists() {
            serde_json::from_str(&fs::read_to_string(&path).map_err(|e| e.to_string())?)
                .map_err(|e| format!("读取发布任务失败: {e}"))?
        } else {
            vec![]
        };
        let log_directory = directory.join("release-logs");
        for job in &mut jobs {
            load_job_logs(&log_directory, job)?;
            recover_auth_failure(job);
            if !terminal(&job.state) && job.state != "UNKNOWN" {
                if job.task_id.is_some() {
                    job.state = "TRACKING_ERROR".into();
                    job.message = "工作台重启，正在恢复服务端状态跟踪".into();
                } else if job.phase == "upload" {
                    job.state = "UNKNOWN".into();
                    job.message =
                        "上传时工作台退出；发布中心可能已受理，请人工核实，禁止重复提交".into();
                } else {
                    job.state = "INTERRUPTED".into();
                    job.message = "工作台退出，本地打包任务已中断，未自动重新发布".into();
                }
            }
        }
        atomic_json(&path, &jobs)?;
        let jobs = Arc::new(Mutex::new(jobs));
        let log_writer = LogWriter::start(log_directory, jobs.clone())?;
        Ok(Arc::new(Self {
            directory,
            app,
            jobs,
            log_writer,
            _lease: lease,
        }))
    }
    pub(super) fn flush_logs(&self) {
        self.log_writer.flush();
    }
    pub fn state(&self) -> Result<WorkbenchState, String> {
        let _guard = STATE_LOCK.lock().map_err(|e| e.to_string())?;
        load_state_from_directory(&self.directory)
    }
    pub fn get(&self, id: &str) -> Result<ReleaseJob, String> {
        self.jobs
            .lock()
            .map_err(|e| e.to_string())?
            .iter()
            .find(|job| job.id == id)
            .cloned()
            .ok_or_else(|| "发布任务不存在".into())
    }
    pub fn list(&self) -> Result<Vec<Value>, String> {
        Ok(self
            .jobs
            .lock()
            .map_err(|e| e.to_string())?
            .iter()
            .rev()
            .map(ReleaseJob::summary)
            .collect())
    }
    fn save_jobs(&self, jobs: &[ReleaseJob]) -> Result<(), String> {
        atomic_json(&self.directory.join("release-jobs.json"), &jobs)
    }
    fn record(&self, job: &ReleaseJob) -> Result<(), String> {
        let _guard = STATE_LOCK.lock().map_err(|e| e.to_string())?;
        let mut state = load_state_from_directory(&self.directory)?;
        let record = ReleaseRecord {
            id: job.id.clone(),
            project_id: job.project_id.clone(),
            center_id: job.center_id.clone(),
            project_name: job.project_name.clone(),
            center_name: job.center_name.clone(),
            artifact_name: job
                .artifact
                .as_ref()
                .map(|a| a.artifact_name.clone())
                .unwrap_or_default(),
            git_branch: job
                .artifact
                .as_ref()
                .and_then(|a| a.git_branch.clone())
                .or_else(|| job.branch.clone()),
            git_commit: job.artifact.as_ref().and_then(|a| a.git_commit.clone()),
            base_url: Some(job.base_url.clone()),
            task_id: job.task_id.clone(),
            state: job.state.clone(),
            message: job.message.clone(),
            created_at: job.created_at.clone(),
        };
        state.releases.retain(|item| item.id != job.id);
        state.releases.insert(0, record);
        state.releases.truncate(200);
        atomic_json(&self.directory.join("shipyard-workbench.json"), &state)?;
        if let Some(app) = &self.app {
            let _ = app.emit("release-job", job.summary());
        }
        Ok(())
    }
    fn update(&self, id: &str, update: impl FnOnce(&mut ReleaseJob)) -> Result<ReleaseJob, String> {
        let mut jobs = self.jobs.lock().map_err(|e| e.to_string())?;
        let job = jobs
            .iter_mut()
            .find(|job| job.id == id)
            .ok_or("发布任务不存在")?;
        update(job);
        job.updated_at = now();
        let copy = job.clone();
        self.save_jobs(&jobs)?;
        self.record(&copy)?;
        Ok(copy)
    }
    fn log(&self, id: &str, line: String, stream: &str) {
        let result = (|| -> Result<(), String> {
            let mut jobs = self.jobs.lock().map_err(|e| e.to_string())?;
            let job = jobs
                .iter_mut()
                .find(|job| job.id == id)
                .ok_or("发布任务不存在")?;
            let cursor = job.next_cursor;
            job.next_cursor += 1;
            job.logs.push_back(LogEntry {
                cursor,
                time: now(),
                stream: stream.into(),
                line: line.chars().take(16384).collect(),
            });
            while job.logs.len() > MAX_LOGS {
                job.logs.pop_front();
            }
            let project_id = job.project_id.clone();
            if stream == "stage" && matches!(line.as_str(), "prepare" | "build" | "verify") {
                job.phase = line.clone();
            }
            if let Some(app) = &self.app {
                let _ = app.emit(
                    "build-log",
                    BuildLog {
                        project_id,
                        line,
                        stream: stream.into(),
                    },
                );
            }
            Ok(())
        })();
        if let Err(error) = result {
            eprintln!("记录发布日志失败: {error}");
        }
    }
    pub fn logs(&self, id: &str, cursor: u64, limit: usize) -> Result<Value, String> {
        let job = self.get(id)?;
        let logs: Vec<_> = job
            .logs
            .iter()
            .filter(|log| log.cursor > cursor)
            .take(limit.clamp(1, 500))
            .collect();
        let next = logs.last().map(|log| log.cursor).unwrap_or(cursor);
        let mut previous = cursor;
        let has_gap = logs.iter().any(|entry| {
            let gap = previous.saturating_add(1) < entry.cursor;
            previous = entry.cursor;
            gap
        });
        let truncated = has_gap || (logs.is_empty() && cursor.saturating_add(1) < job.next_cursor);
        Ok(json!({
            "releaseId": id,
            "logs": logs,
            "nextCursor": next,
            "truncated": truncated,
            "hasMore": job.logs.back().is_some_and(|entry| next < entry.cursor),
            "completed": terminal(&job.state),
        }))
    }
    pub fn start(self: &Arc<Self>, request: ReleaseRequest) -> Result<Value, String> {
        if request.request_id.trim().is_empty() || request.request_id.len() > 128 {
            return Err("requestId 必须为 1 至 128 字符，同次发布重试须复用".into());
        }
        {
            let jobs = self.jobs.lock().map_err(|e| e.to_string())?;
            if let Some(existing) = jobs.iter().find(|job| job.request_id == request.request_id) {
                return same_request(existing, &request);
            }
        }
        let state = self.state()?;
        let mut project = state
            .projects
            .iter()
            .find(|p| p.id == request.project_id)
            .cloned()
            .ok_or("项目不存在，请先查询 list_projects")?;
        let center = state
            .centers
            .iter()
            .find(|c| c.id == request.center_id)
            .cloned()
            .ok_or("发布中心不存在")?;
        let binding = project
            .bindings
            .as_ref()
            .and_then(|items| items.iter().find(|b| b.center_id == center.id))
            .cloned()
            .or_else(|| {
                (project.center_id == center.id && !project.deploy_config_code.is_empty()).then(
                    || ProjectBinding {
                        center_id: center.id.clone(),
                        deploy_config_code: project.deploy_config_code.clone(),
                        ..Default::default()
                    },
                )
            })
            .ok_or("该项目尚未绑定目标发布中心")?;
        if binding.deploy_config_code.trim().is_empty() {
            return Err("发布中心项目编码为空".into());
        }
        // Cloud project configuration is the only launch-parameter source for UI and MCP.
        let deployment_args = String::new();
        if center.production && !request.confirm_production {
            return Err("生产发布必须先获得用户明确确认，再设置 confirmProduction=true".into());
        }
        if let Some(branch) = &request.branch {
            if !(project.worktree_enabled || project.source_mode == "branch") {
                return Err("指定分支必须先为项目启用独立工作树".into());
            }
            if branch.trim().is_empty() {
                return Err("分支不能为空".into());
            }
            project.git_branch = branch.trim().into();
            project.source_mode = "branch".into();
        }
        if project.source_mode == "branch" && project.git_branch.trim().is_empty() {
            return Err("请配置打包分支".into());
        }
        let script = match &project.build_command {
            Some(command) if !command.trim().is_empty() => ScriptPreset {
                id: project.id.clone(),
                name: "项目打包命令".into(),
                command: command.clone(),
                description: String::new(),
                file_path: None,
            },
            Some(_) => return Err("请配置打包命令".into()),
            None => state
                .scripts
                .iter()
                .find(|s| s.id == project.script_id)
                .cloned()
                .ok_or("请配置打包脚本")?,
        };
        let output = configured_artifact(Path::new(&project.root), &project.output_dir)?;
        validate_artifact_name(&project.artifact_name)?;
        if output.file_name().and_then(|name| name.to_str()) != Some(project.artifact_name.as_str())
        {
            return Err("制品文件名与输出路径不一致".into());
        }
        if !Path::new(&project.root).is_dir() {
            return Err("项目目录不可用".into());
        }
        let mut jobs = self.jobs.lock().map_err(|e| e.to_string())?;
        if let Some(existing) = jobs.iter().find(|job| job.request_id == request.request_id) {
            return same_request(existing, &request);
        }
        if jobs
            .iter()
            .any(|job| job.project_id == project.id && !terminal(&job.state))
        {
            return Err(
                "该项目仍有发布任务或结果待核实；请先查询原任务，禁止并行打包同一制品".into(),
            );
        }
        if state
            .releases
            .iter()
            .any(|record| record.project_id == project.id && !terminal(&record.state))
        {
            return Err("该项目存在未完成的历史发布，请先核实原任务".into());
        }
        let timestamp = now();
        let job = ReleaseJob {
            id: format!("mcp-{}", Uuid::new_v4()),
            request_id: request.request_id,
            project_id: project.id.clone(),
            project_name: project.name.clone(),
            center_id: center.id,
            center_name: center.name,
            base_url: center.base_url,
            branch: request.branch,
            state: "RUNNING".into(),
            phase: "prepare".into(),
            message: "准备代码与打包环境".into(),
            created_at: timestamp.clone(),
            updated_at: timestamp,
            task_id: None,
            deploy_config_code: Some(binding.deploy_config_code.clone()),
            artifact: None,
            server_progress: None,
            logs: VecDeque::new(),
            next_cursor: 1,
        };
        jobs.push(job.clone());
        if let Err(error) = self.save_jobs(&jobs).and_then(|_| self.record(&job)) {
            jobs.pop();
            return Err(error);
        }
        drop(jobs);
        let service = self.clone();
        let id = job.id.clone();
        tauri::async_runtime::spawn(async move {
            if let Err(error) = service
                .execute(
                    &id,
                    project,
                    script,
                    binding,
                    deployment_args,
                    state.worktree_root,
                )
                .await
            {
                service.log(&id, error.clone(), "error");
                let _ = service.update(&id, |job| {
                    if !matches!(job.state.as_str(), "UNKNOWN" | "AUTH_REQUIRED") {
                        job.state = "FAILED".into();
                    }
                    job.message = error;
                });
            }
        });
        Ok(job.summary())
    }
    async fn execute(
        self: &Arc<Self>,
        id: &str,
        project: Project,
        script: ScriptPreset,
        binding: ProjectBinding,
        args: String,
        worktree_root: String,
    ) -> Result<(), String> {
        let center = self.state()?.centers.into_iter().find(|item| item.id == binding.center_id)
            .ok_or("发布中心不存在")?;
        validate_platform_arguments(&center.base_url, &binding.deploy_config_code, &args).await?;
        let service = self.clone();
        let release_id = id.to_string();
        let directory = self.directory.join("artifacts");
        let managed = if worktree_root.trim().is_empty() {
            self.directory
                .join("worktrees")
                .to_string_lossy()
                .into_owned()
        } else {
            worktree_root
        };
        let log = Arc::new(move |line, stream: &str| service.log(&release_id, line, stream));
        let artifact = tauri::async_runtime::spawn_blocking(move || {
            package_project_with_options(
                project,
                script,
                &directory,
                RunOptions {
                    managed_worktree_root: managed,
                    ..Default::default()
                },
                log,
            )
        })
        .await
        .map_err(|e| e.to_string())??;
        let job = self.update(id, |job| {
            job.artifact = Some(artifact.clone());
            job.phase = "upload".into();
            job.message = "制品校验通过，正在上传".into();
        })?;
        self.upload(&job.id, artifact, binding.deploy_config_code, args).await
    }
    async fn upload(
        self: &Arc<Self>,
        id: &str,
        artifact: ArtifactInfo,
        config_code: String,
        args: String,
    ) -> Result<(), String> {
        let job = self.get(id)?;
        let remote = match submit_release_artifact(
            job.base_url.clone(),
            artifact.artifact_path,
            config_code,
            Some(args),
            artifact.sha256,
            artifact.zip_bytes,
            artifact.git_branch,
            artifact.git_commit,
        )
        .await
        {
            Ok(value) => value,
            Err(error) => {
                let message = match &error {
                    ReleaseSubmissionError::Authentication(_) => format!("发布中心未登录或登录已失效，尚未受理本次发布。登录后可继续上传已校验的制品。{}", error.message()),
                    ReleaseSubmissionError::Rejected(_) => format!("本次发布未受理，可修正问题后重新发布：{}", error.message()),
                    ReleaseSubmissionError::Uncertain(_) => format!("发布受理结果待确认，请先在中心核实：{}", error.message()),
                };
                self.update(id, |job| {
                    job.state = error.state().into();
                    job.message = message.clone();
                })?;
                return Err(message);
            }
        };
        let task = remote
            .get("taskId")
            .and_then(Value::as_str)
            .filter(|id| !id.is_empty());
        let Some(task) = task else {
            self.update(id, |job| {
                job.state = "UNKNOWN".into();
                job.message = "中心未返回任务 ID，禁止重复提交，请在中心核实".into();
            })?;
            return Ok(());
        };
        self.update(id, |job| {
            job.task_id = Some(task.into());
            job.phase = "deploy".into();
            job.message = "发布中心已受理，正在部署".into();
        })?;
        let service = self.clone();
        let owned = id.to_string();
        let stream = tauri::async_runtime::spawn(async move {
            if let Err(error) = service.stream_logs(&owned).await {
                service.log(&owned, error, "warning");
            }
        });
        self.monitor(id).await;
        stream.abort();
        Ok(())
    }
    pub fn resume_authenticated(self: &Arc<Self>, id: &str) -> Result<Value, String> {
        let state = self.state()?;
        let mut jobs = self.jobs.lock().map_err(|e| e.to_string())?;
        let index = jobs
            .iter()
            .position(|job| job.id == id)
            .ok_or("发布任务不存在")?;
        let job = &jobs[index];
        if job.state != "AUTH_REQUIRED" || job.phase != "upload" || job.task_id.is_some() {
            return Err("此任务不能继续上传，请查看当前发布状态".into());
        }
        if jobs.iter().any(|other| {
            other.id != id && other.project_id == job.project_id && !terminal(&other.state)
        }) || state.releases.iter().any(|other| {
            other.id != id && other.project_id == job.project_id && !terminal(&other.state)
        }) {
            return Err("该项目已有其他发布任务，请先核实执行状态".into());
        }
        let center = state
            .centers
            .iter()
            .find(|center| center.id == job.center_id)
            .ok_or("发布中心已删除，请重新配置后发布")?;
        if api_url(&center.base_url, "api/releases")? != api_url(&job.base_url, "api/releases")? {
            return Err("发布中心地址已变更，请重新发布".into());
        }
        let project = state
            .projects
            .iter()
            .find(|project| project.id == job.project_id)
            .ok_or("项目已删除")?;
        let config_code = project
            .bindings
            .as_ref()
            .and_then(|bindings| {
                bindings
                    .iter()
                    .find(|binding| binding.center_id == job.center_id)
            })
            .map(|binding| binding.deploy_config_code.clone())
            .or_else(|| {
                (project.center_id == job.center_id).then(|| project.deploy_config_code.clone())
            })
            .filter(|code| !code.trim().is_empty())
            .ok_or("项目已解除关联，请重新配置后发布")?;
        if job
            .deploy_config_code
            .as_ref()
            .is_some_and(|original| original != &config_code)
        {
            return Err("关联的云端项目已变更，请重新发布".into());
        }
        let artifact = job
            .artifact
            .clone()
            .ok_or("任务没有已校验制品，请重新发布")?;
        let job = &mut jobs[index];
        job.state = "RUNNING".into();
        job.message = "登录完成，正在重新校验并上传原制品".into();
        job.updated_at = now();
        let copy = job.clone();
        self.save_jobs(&jobs)?;
        self.record(&copy)?;
        drop(jobs);
        let service = self.clone();
        let id = id.to_owned();
        tauri::async_runtime::spawn(async move {
            if let Err(error) = service
                .upload(&id, artifact, config_code, String::new())
                .await
            {
                service.log(&id, error, "error");
            }
        });
        Ok(copy.summary())
    }
    pub async fn resume(self: &Arc<Self>) {
        let jobs = self
            .jobs
            .lock()
            .map(|jobs| jobs.clone())
            .unwrap_or_default();
        for job in jobs {
            let _ = self.record(&job);
            if !terminal(&job.state) && job.task_id.is_some() {
                let service = self.clone();
                tauri::async_runtime::spawn(async move {
                    service.monitor(&job.id).await;
                });
            }
        }
    }
    async fn monitor(self: &Arc<Self>, id: &str) {
        loop {
            let Ok(job) = self.get(id) else {
                return;
            };
            let Some(task) = job.task_id else {
                return;
            };
            match get_deployment_task(job.base_url, task).await {
                Ok(value) => {
                    let state = value
                        .get("state")
                        .and_then(Value::as_str)
                        .unwrap_or("RUNNING");
                    let message = value
                        .get("error")
                        .and_then(Value::as_str)
                        .filter(|m| !m.is_empty())
                        .or_else(|| value.get("message").and_then(Value::as_str))
                        .unwrap_or(state);
                    let done = terminal(state);
                    if state != job.state || message != job.message {
                        self.log(id, message.into(), "deployment");
                    }
                    if let Err(error) = self.update(id, |job| {
                        job.state = state.into();
                        job.message = message.into();
                        job.server_progress = value.get("progress").and_then(Value::as_u64);
                    }) {
                        eprintln!("发布状态持久化失败: {error}");
                        return;
                    }
                    if done {
                        return;
                    }
                }
                Err(error) => {
                    if job.state != "TRACKING_ERROR" {
                        self.log(id, error.clone(), "warning");
                    }
                    let _ = self.update(id, |job| {
                        job.state = "TRACKING_ERROR".into();
                        job.message = format!("部署可能仍在执行，正在重连: {error}");
                    });
                }
            }
            tokio::time::sleep(Duration::from_secs(2)).await;
        }
    }
    async fn stream_logs(&self, id: &str) -> Result<(), String> {
        let job = self.get(id)?;
        let task = job.task_id.ok_or("尚无服务端任务")?;
        let mut url = api_url(&job.base_url, "api/deploy/progress")?;
        url.path_segments_mut().map_err(|_| "无效地址")?.push(&task);
        let mut response = center_auth::client(&job.base_url, 3600)
            .await?
            .get(url)
            .header("Accept", "text/event-stream")
            .send()
            .await
            .map_err(|e| e.to_string())?;
        if !response.status().is_success()
            || !response
                .headers()
                .get("content-type")
                .and_then(|v| v.to_str().ok())
                .is_some_and(|s| s.starts_with("text/event-stream"))
        {
            return Err("服务端日志不可用，继续查询任务状态".into());
        }
        let mut decoder = deployment_events::Decoder::default();
        while let Some(chunk) = response.chunk().await.map_err(|e| e.to_string())? {
            for (kind, data) in decoder.push(&chunk)? {
                if data
                    .get("taskId")
                    .and_then(Value::as_str)
                    .is_some_and(|id| id != task)
                {
                    continue;
                }
                if kind == "log" {
                    self.log(
                        id,
                        data.get("line")
                            .or_else(|| data.get("message"))
                            .and_then(Value::as_str)
                            .map(String::from)
                            .unwrap_or_else(|| data.to_string()),
                        "server",
                    );
                }
                if let Some(app) = &self.app {
                    let _ = app.emit(
                        "deployment-event",
                        json!({"releaseId":id,"kind":kind,"data":data}),
                    );
                }
            }
        }
        Ok(())
    }
}


// Older versions incorrectly classified an explicit authentication rejection as UNKNOWN.
fn recover_auth_failure(job: &mut ReleaseJob) {
    if job.state == "UNKNOWN"
        && job.phase == "upload"
        && job.task_id.is_none()
        && center_auth::requires_login(&job.message)
    {
        job.state = "AUTH_REQUIRED".into();
        job.message =
            "发布中心未登录或登录已失效，尚未受理本次发布。登录后可继续上传已校验的制品。".into();
        job.updated_at = now();
    }
}

fn same_request(existing: &ReleaseJob, request: &ReleaseRequest) -> Result<Value, String> {
    if existing.project_id != request.project_id
        || existing.center_id != request.center_id
        || existing.branch != request.branch
    {
        return Err("requestId 已用于其他发布参数，不能复用".into());
    }
    Ok(existing.summary())
}

#[tauri::command]
pub async fn start_release(
    runtime: tauri::State<'_, Arc<super::mcp::Runtime>>,
    request: ReleaseRequest,
) -> Result<Value, String> {
    runtime.service.start(request)
}
#[tauri::command]
pub fn resume_release(
    runtime: tauri::State<'_, Arc<super::mcp::Runtime>>,
    release_id: String,
) -> Result<Value, String> {
    runtime.service.resume_authenticated(&release_id)
}
#[tauri::command]
pub fn get_release(
    runtime: tauri::State<'_, Arc<super::mcp::Runtime>>,
    release_id: String,
) -> Result<Value, String> {
    Ok(runtime.service.get(&release_id)?.summary())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn cursor_detects_pruning() {
        let temp = tempfile::tempdir().unwrap();
        let service = Service::new(temp.path().into(), None).unwrap();
        let mut job:ReleaseJob=serde_json::from_value(json!({"id":"a","requestId":"r","projectId":"p","projectName":"p","centerId":"c","centerName":"c","baseUrl":"http://127.0.0.1","branch":null,"state":"RUNNING","phase":"build","message":"","createdAt":"","updatedAt":"","taskId":null,"artifact":null,"serverProgress":null,"logs":[],"nextCursor":4})).unwrap();
        job.logs.push_back(LogEntry {
            cursor: 3,
            time: now(),
            stream: "stdout".into(),
            line: "hello".into(),
        });
        service.jobs.lock().unwrap().push(job);
        let logs = service.logs("a", 0, 10).unwrap();
        assert_eq!(logs["truncated"], true);
        assert_eq!(logs["nextCursor"], 3);
    }
}


#[cfg(test)]
mod recovery_tests {
    use super::*;
    use axum::{
        body::Body,
        extract::State,
        http::{HeaderMap, Method, StatusCode, Uri},
        response::{IntoResponse, Response},
        routing::any,
        Json, Router,
    };
    use std::sync::atomic::{AtomicUsize, Ordering};

    #[derive(Clone, Default)]
    struct FakeCenter {
        uploads: Arc<AtomicUsize>,
        accepted: Arc<AtomicUsize>,
    }

    async fn endpoint(
        State(center): State<FakeCenter>,
        method: Method,
        uri: Uri,
        headers: HeaderMap,
        body: axum::body::Bytes,
    ) -> Response {
        let session =
            json!({"authenticated":true,"mustChangePassword":false,"csrfToken":"recovery-csrf"});
        match (method.as_str(), uri.path()) {
            ("POST", "/api/v2/auth/login") => (
                [("set-cookie", "session=recovery; Path=/; HttpOnly")],
                Json(json!({"code":0,"data":session})),
            ).into_response(),
            ("GET", "/api/v2/auth/session") => Json(json!({"code":0,"data":session})).into_response(),
            ("GET", "/api/capabilities") => Json(json!({"managementApiVersion":2})).into_response(),
            ("POST", "/api/releases") => {
                center.uploads.fetch_add(1, Ordering::SeqCst);
                if headers.get("cookie").and_then(|v| v.to_str().ok()).is_none_or(|v| !v.contains("session=recovery")) {
                    return StatusCode::UNAUTHORIZED.into_response();
                }
                assert_eq!(headers["x-csrf-token"], "recovery-csrf");
                assert!(body.windows(b"verified-original-artifact".len()).any(|v| v == b"verified-original-artifact"));
                center.accepted.fetch_add(1, Ordering::SeqCst);
                (StatusCode::ACCEPTED, Json(json!({"taskId":"recovery-task"}))).into_response()
            },
            ("GET", "/api/v2/deploy/tasks/recovery-task") => Json(json!({"code":0,"data":{"taskId":"recovery-task","state":"SUCCESS","progress":100,"completed":true,"message":"deployed"}})).into_response(),
            ("GET", "/api/deploy/progress/recovery-task") => Response::builder().header("content-type", "text/event-stream").body(Body::from("event: complete\ndata: {\"taskId\":\"recovery-task\"}\n\n")).unwrap(),
            _ => StatusCode::NOT_FOUND.into_response(),
        }
    }

    fn fixture_job(directory: &Path, base: &str, state: &str) -> ReleaseJob {
        let path = directory.join("original.tar");
        fs::write(&path, b"verified-original-artifact").unwrap();
        let artifact = ArtifactInfo {
            project_id: "project-a".into(),
            artifact_path: path.to_string_lossy().into(),
            artifact_name: "original.tar".into(),
            file_count: 1,
            source_root: directory.to_string_lossy().into(),
            git_commit: None,
            git_branch: None,
            source_bytes: 26,
            zip_bytes: 26,
            sha256: sha256(&path).unwrap(),
        };
        serde_json::from_value(json!({"id":"mcp-recovery","requestId":"original-request","projectId":"project-a","projectName":"测试项目",
            "centerId":"center-a","centerName":"测试中心","baseUrl":base,"state":state,"phase":"upload","message":"请先在发布中心设置中登录",
            "createdAt":now(),"updatedAt":now(),"taskId":null,"deployConfigCode":"app","artifact":artifact,"serverProgress":null,"logs":[],"nextCursor":1})).unwrap()
    }
    fn fixture(base: &str) -> (tempfile::TempDir, Arc<Service>) {
        let dir = tempfile::tempdir().unwrap();
        let service = Service::new(dir.path().into(), None).unwrap();
        let state = WorkbenchState {
            projects: vec![super::super::tests::fixture_project(dir.path())],
            centers: vec![DeploymentCenter {
                id: "center-a".into(),
                name: "测试中心".into(),
                base_url: base.into(),
                production: false,
            }],
            ..Default::default()
        };
        atomic_json(&dir.path().join("shipyard-workbench.json"), &state).unwrap();
        service
            .jobs
            .lock()
            .unwrap()
            .push(fixture_job(dir.path(), base, "AUTH_REQUIRED"));
        service.update("mcp-recovery", |_| {}).unwrap();
        (dir, service)
    }
    async fn server() -> (String, FakeCenter, tokio::task::JoinHandle<()>) {
        let state = FakeCenter::default();
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let app = Router::new()
            .fallback(any(endpoint))
            .with_state(state.clone());
        let server = tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });
        (base, state, server)
    }
    async fn wait_for(service: &Service, expected: &str) {
        tokio::time::timeout(Duration::from_secs(5), async {
            while service.get("mcp-recovery").unwrap().state != expected {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await
        .unwrap();
    }

    #[test]
    fn migrates_release_logs_and_preserves_upload_checkpoint_on_restart() {
        let dir = tempfile::tempdir().unwrap();
        let base = "http://127.0.0.1:1";
        let path = dir.path().join("release-jobs.json");
        let job = fixture_job(dir.path(), base, "AUTH_REQUIRED");
        let historical_logs: Vec<_> = (1..=MAX_LOGS)
            .map(|cursor| LogEntry {
                cursor: cursor as u64,
                time: now(),
                stream: "stderr".into(),
                line: format!("historical output {cursor}"),
            })
            .collect();
        let mut legacy: Vec<_> = (0..5)
            .map(|index| {
                let mut old_job = job.clone();
                old_job.id = format!("legacy-{index}");
                old_job.next_cursor = MAX_LOGS as u64 + 1;
                let mut row = old_job.summary();
                row["logs"] = json!(historical_logs);
                row
            })
            .collect();
        legacy.push(job.summary());
        atomic_json(&path, &legacy).unwrap();
        // Simulate an interruption after saving logs but before replacing job metadata.
        let sidecar_dir = dir.path().join("release-logs");
        atomic_json(&log_path(&sidecar_dir, "legacy-0"), &historical_logs).unwrap();
        let service = Service::new(dir.path().into(), None).unwrap();
        let metadata = fs::read(&path).unwrap();
        let metadata_json: Vec<Value> = serde_json::from_slice(&metadata).unwrap();
        assert!(metadata_json.iter().all(|job| job.get("logs").is_none()));
        assert_eq!(service.get("legacy-0").unwrap().logs.len(), MAX_LOGS);
        assert_eq!(service.logs("legacy-0", 0, 1).unwrap()["logs"][0]["cursor"], 1);

        let started = std::time::Instant::now();
        for index in 1..=240 {
            service.log("mcp-recovery", format!("build output {index}"), "stderr");
        }
        assert_eq!(fs::read(&path).unwrap(), metadata);
        let page = service.logs("mcp-recovery", 0, 100).unwrap();
        assert_eq!(page["nextCursor"], 100);
        assert_eq!(page["hasMore"], true);
        assert_eq!(page["truncated"], false);
        service
            .update("mcp-recovery", |job| job.state = "RUNNING".into())
            .unwrap();
        let elapsed = started.elapsed();
        eprintln!("240 lines + upload state checkpoint: {elapsed:?}");
        assert!(elapsed < Duration::from_secs(3), "release checkpoint took {elapsed:?}");

        for index in 1..=2 {
            service.log("legacy-0", format!("new output {index}"), "server");
        }
        service.flush_logs();
        drop(service);
        let reopened = Service::new(dir.path().into(), None).unwrap();
        assert_eq!(reopened.get("mcp-recovery").unwrap().state, "UNKNOWN");
        let tail = reopened.logs("mcp-recovery", 100, 500).unwrap();
        assert_eq!(tail["logs"].as_array().unwrap().len(), 140);
        assert_eq!(tail["nextCursor"], 240);
        assert_eq!(tail["hasMore"], false);
        let retained = reopened.logs("legacy-0", 0, 1).unwrap();
        assert_eq!(retained["truncated"], true);
        assert_eq!(retained["logs"][0]["cursor"], 3);
        reopened.log("mcp-recovery", "after restart".into(), "warning");
        assert_eq!(reopened.logs("mcp-recovery", 240, 1).unwrap()["nextCursor"], 241);
    }

    #[tokio::test]
    async fn login_resumes_original_artifact_once_and_reaches_server_success() {
        let (base, center, server) = server().await;
        let (_dir, service) = fixture(&base);
        let original = service.get("mcp-recovery").unwrap();
        // A real 401 must unlock publishing without pretending that the task was accepted.
        assert!(service
            .upload(
                &original.id,
                original.artifact.clone().unwrap(),
                "app".into(),
                String::new()
            )
            .await
            .is_err());
        assert_eq!(service.get(&original.id).unwrap().state, "AUTH_REQUIRED");
        assert_eq!(service.state().unwrap().releases[0].state, "AUTH_REQUIRED");
        assert_eq!(center.accepted.load(Ordering::SeqCst), 0);
        center_auth::login_center(base, "admin".into(), "isolated-test-password".into())
            .await
            .unwrap();
        assert_eq!(
            service.resume_authenticated(&original.id).unwrap()["state"],
            "RUNNING"
        );
        assert!(service.resume_authenticated(&original.id).is_err());
        wait_for(&service, "SUCCESS").await;
        let completed = service.get(&original.id).unwrap();
        assert_eq!(completed.request_id, original.request_id);
        assert_eq!(completed.task_id.as_deref(), Some("recovery-task"));
        assert_eq!(
            completed.artifact.unwrap().sha256,
            original.artifact.unwrap().sha256
        );
        assert_eq!(center.uploads.load(Ordering::SeqCst), 2); // First rejected, second accepted.
        assert_eq!(center.accepted.load(Ordering::SeqCst), 1);
        assert!(
            !fs::read_to_string(service.directory.join("release-jobs.json"))
                .unwrap()
                .contains("isolated-test-password")
        );
        server.abort();
    }

    #[tokio::test]
    async fn resumed_artifact_is_reverified_and_changes_are_rejected_before_upload() {
        let (base, center, server) = server().await;
        let (dir, service) = fixture(&base);
        fs::write(dir.path().join("original.tar"), b"tampered").unwrap();
        service.resume_authenticated("mcp-recovery").unwrap();
        wait_for(&service, "FAILED").await;
        assert!(service
            .get("mcp-recovery")
            .unwrap()
            .message
            .contains("制品在打包校验后发生变化"));
        assert_eq!(center.uploads.load(Ordering::SeqCst), 0);
        server.abort();
    }

    #[test]
    fn restart_recovers_only_unambiguous_authentication_rejections() {
        let dir = tempfile::tempdir().unwrap();
        let original = fixture_job(dir.path(), "http://127.0.0.1:1", "UNKNOWN");
        let mut uncertain = original.clone();
        uncertain.id = "uncertain".into();
        uncertain.message = "上传发布请求超时".into();
        let mut accepted = original.clone();
        accepted.id = "accepted".into();
        accepted.task_id = Some("remote-task".into());
        let mut failed = original.clone();
        failed.id = "failed".into();
        failed.state = "FAILED".into();
        atomic_json(
            &dir.path().join("release-jobs.json"),
            &vec![original, uncertain, accepted, failed],
        )
        .unwrap();
        let service = Service::new(dir.path().into(), None).unwrap();
        assert_eq!(service.get("mcp-recovery").unwrap().state, "AUTH_REQUIRED");
        assert_eq!(service.get("uncertain").unwrap().state, "UNKNOWN");
        assert_eq!(service.get("accepted").unwrap().state, "UNKNOWN");
        assert_eq!(service.get("failed").unwrap().state, "FAILED");
        assert!(terminal("AUTH_REQUIRED"));
        assert!(!terminal("UNKNOWN"));
    }

    #[test]
    fn continuation_rejects_uncertain_accepted_conflicting_and_reconfigured_jobs() {
        let (_dir, service) = fixture("http://127.0.0.1:1");
        service
            .update("mcp-recovery", |job| job.state = "UNKNOWN".into())
            .unwrap();
        assert!(service.resume_authenticated("mcp-recovery").is_err());
        service
            .update("mcp-recovery", |job| {
                job.state = "AUTH_REQUIRED".into();
                job.task_id = Some("accepted".into());
            })
            .unwrap();
        assert!(service.resume_authenticated("mcp-recovery").is_err());
        service
            .update("mcp-recovery", |job| job.task_id = None)
            .unwrap();
        let mut other = service.get("mcp-recovery").unwrap();
        other.id = "other".into();
        other.state = "RUNNING".into();
        service.jobs.lock().unwrap().push(other);
        assert!(service
            .resume_authenticated("mcp-recovery")
            .unwrap_err()
            .contains("其他发布任务"));
        service.jobs.lock().unwrap().pop();
        let mut state = service.state().unwrap();
        state.centers[0].base_url = "http://127.0.0.1:2".into();
        atomic_json(&service.directory.join("shipyard-workbench.json"), &state).unwrap();
        assert!(service
            .resume_authenticated("mcp-recovery")
            .unwrap_err()
            .contains("地址已变更"));
        state.centers[0].base_url = "http://127.0.0.1:1".into();
        state.projects[0].deploy_config_code = "another-app".into();
        atomic_json(&service.directory.join("shipyard-workbench.json"), &state).unwrap();
        assert!(service
            .resume_authenticated("mcp-recovery")
            .unwrap_err()
            .contains("云端项目已变更"));
    }

    #[tokio::test]
    async fn release_responses_distinguish_rejection_from_uncertain_acceptance() {
        for (status, body, expected) in [
            (401, "", "AUTH_REQUIRED"),
            (403, "{}", "FAILED"),
            (400, "{\"message\":\"invalid config\"}", "FAILED"),
            (408, "{}", "UNKNOWN"),
            (500, "{}", "UNKNOWN"),
            (202, "malformed response", "UNKNOWN"),
        ] {
            let response = reqwest::Response::from(
                axum::http::Response::builder()
                    .status(status)
                    .body(body)
                    .unwrap(),
            );
            let error = read_release_response(response).await.unwrap_err();
            assert_eq!(error.state(), expected, "HTTP {status}");
        }
        let response = reqwest::Response::from(
            axum::http::Response::builder()
                .status(202)
                .body("{\"taskId\":\"accepted\"}")
                .unwrap(),
        );
        assert_eq!(
            read_release_response(response).await.unwrap()["taskId"],
            "accepted"
        );
        let local = ReleaseSubmissionError::from("读取制品失败");
        assert_eq!(local.state(), "FAILED");
        let auth = ReleaseSubmissionError::from("发布中心登录已失效或需要修改初始密码，请重新登录");
        assert_eq!(auth.state(), "AUTH_REQUIRED");
    }
}
