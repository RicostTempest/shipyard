//! Idempotent MCP jobs for the platform's admin-only self-update endpoint.
use super::{
    platform_update,
    release_service::{atomic_json, Service},
    *,
};
use serde_json::{json, Value};

#[derive(Clone, Deserialize, Serialize, PartialEq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(super) struct UpdateRequest {
    center_id: String,
    request_id: String,
    artifact_path: PathBuf,
    sha256: String,
    #[serde(default)]
    confirm_production: bool,
    #[serde(default)]
    expected_built_at: Option<String>,
}

#[derive(Clone, Copy, Debug, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
enum Phase {
    Preparing,
    Uploading,
    WaitingRestart,
    Success,
    Failed,
    Interrupted,
    AuthRequired,
    Unknown,
    VersionMismatch,
}

impl Phase {
    fn active(self) -> bool {
        matches!(
            self,
            Self::Preparing | Self::Uploading | Self::WaitingRestart
        )
    }
}

#[derive(Clone, Deserialize, Serialize)]
struct UpdateJob {
    request: UpdateRequest,
    center: DeploymentCenter,
    id: String,
    state: Phase,
    message: String,
    previous_start: Option<u64>,
    current_start: Option<u64>,
    task_id: Option<String>,
    file_id: Value,
    deployment_id: Value,
    version_verified: bool,
}

impl UpdateJob {
    fn summary(&self) -> Value {
        json!({"updateId": self.id, "requestId": self.request.request_id,
            "centerId": self.center.id, "centerName": self.center.name,
            "artifactName": self.request.artifact_path.file_name().and_then(|name| name.to_str()),
            "sha256": self.request.sha256, "state": self.state, "message": self.message,
            "taskId": self.task_id, "fileId": self.file_id, "deploymentId": self.deployment_id,
            "previousStartedAt": self.previous_start, "startedAt": self.current_start,
            "restartConfirmed": self.current_start.is_some(), "versionVerified": self.version_verified,
            "completed": !self.state.active()})
    }
}

pub(super) struct Updates {
    path: PathBuf,
    jobs: Mutex<Vec<UpdateJob>>,
}

impl Updates {
    pub fn load(directory: &Path) -> Result<Arc<Self>, String> {
        let path = directory.join("platform-update-jobs.json");
        let mut jobs: Vec<UpdateJob> = match fs::read(&path) {
            Ok(bytes) => serde_json::from_slice(&bytes)
                .map_err(|e| format!("读取 MCP 平台更新任务失败: {e}"))?,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Vec::new(),
            Err(e) => return Err(e.to_string()),
        };
        let mut changed = false;
        for job in &mut jobs {
            let (state, message) = match job.state {
                Phase::Preparing => (Phase::Interrupted, "工作台在上传前退出，未向发布中心提交"),
                Phase::Uploading => (Phase::Unknown, "工作台在上传时退出，请先查发布中心更新记录"),
                _ => continue,
            };
            job.state = state;
            job.message = message.into();
            changed = true;
        }
        if changed {
            atomic_json(&path, &jobs)?;
        }
        Ok(Arc::new(Self {
            path,
            jobs: Mutex::new(jobs),
        }))
    }

    pub fn start(
        self: &Arc<Self>,
        service: &Service,
        mut request: UpdateRequest,
    ) -> Result<Value, String> {
        if request.request_id.trim().is_empty() || request.request_id.len() > 128 {
            return Err("requestId 必须为 1 至 128 字符，同次更新须复用".into());
        }
        if request.sha256.len() != 64 || !request.sha256.bytes().all(|c| c.is_ascii_hexdigit()) {
            return Err("sha256 必须是本次 JAR 的 64 位十六进制摘要".into());
        }
        request.sha256.make_ascii_lowercase();
        if request
            .expected_built_at
            .as_deref()
            .is_some_and(|value| chrono::DateTime::parse_from_rfc3339(value).is_err())
        {
            return Err("expectedBuiltAt 必须为含时区的 RFC3339 构建时间".into());
        }
        let mut jobs = self.jobs.lock().map_err(|e| e.to_string())?;
        if let Some(job) = jobs
            .iter()
            .find(|job| job.request.request_id == request.request_id)
        {
            return if job.request == request {
                Ok(job.summary())
            } else {
                Err("requestId 已绑定另一项更新，请查询原任务".into())
            };
        }
        let center = find_center(service, &request.center_id)?;
        if center.production && !request.confirm_production {
            return Err(
                "生产更新须先获得用户对中心和制品的明确授权，再设置 confirmProduction=true".into(),
            );
        }
        if !request.artifact_path.is_absolute()
            || request.artifact_path.extension().and_then(|p| p.to_str()) != Some("jar")
        {
            return Err("artifactPath 必须为本机平台 JAR 的绝对路径".into());
        }
        let center_url = api_url(&center.base_url, "api/v2/platform-update/status")?;
        if jobs.iter().any(|job| {
            job.state.active()
                && (job.center.id == center.id
                    || api_url(&job.center.base_url, "api/v2/platform-update/status")
                        .ok()
                        .as_ref()
                        == Some(&center_url))
        }) {
            return Err("该中心已有 MCP 平台更新，先查询原任务".into());
        }
        let job = UpdateJob {
            request,
            center,
            id: Uuid::new_v4().to_string(),
            state: Phase::Preparing,
            message: "校验管理员会话、中心空闲状态和 JAR".into(),
            previous_start: None,
            current_start: None,
            task_id: None,
            file_id: Value::Null,
            deployment_id: Value::Null,
            version_verified: false,
        };
        jobs.push(job.clone());
        if let Err(error) = atomic_json(&self.path, &*jobs) {
            jobs.pop();
            return Err(error);
        }
        drop(jobs);
        let summary = job.summary();
        let service = self.clone();
        tokio::spawn(async move { service.run(job).await });
        Ok(summary)
    }

    fn save(&self, job: &UpdateJob) -> Result<(), String> {
        let mut jobs = self.jobs.lock().map_err(|e| e.to_string())?;
        let index = jobs
            .iter()
            .position(|existing| existing.id == job.id)
            .ok_or("平台更新任务不存在")?;
        let previous = std::mem::replace(&mut jobs[index], job.clone());
        if let Err(error) = atomic_json(&self.path, &*jobs) {
            jobs[index] = previous;
            return Err(error);
        }
        Ok(())
    }

    async fn run(&self, mut job: UpdateJob) {
        match self.submit(&mut job).await {
            Ok(()) => {}
            Err(error) => {
                job.state = match error {
                    ReleaseSubmissionError::Authentication(_) => Phase::AuthRequired,
                    ReleaseSubmissionError::Rejected(_) => Phase::Failed,
                    ReleaseSubmissionError::Uncertain(_) => Phase::Unknown,
                };
                job.message = error.message().into();
            }
        }
        if let Err(error) = self.save(&job) {
            // Keep the last durable state. On process restart an in-flight upload becomes UNKNOWN.
            eprintln!("无法保存平台更新任务 {}: {error}", job.id);
        }
    }

    async fn submit(&self, job: &mut UpdateJob) -> Result<(), ReleaseSubmissionError> {
        let base = &job.center.base_url;
        let upload = platform_update::prepare_upload(base, &job.request.artifact_path).await?;
        if format!("{:x}", Sha256::digest(&upload.bytes)) != job.request.sha256 {
            return Err(ReleaseSubmissionError::Rejected(
                "JAR 的 SHA-256 与请求不一致，上传未执行".into(),
            ));
        }
        let activity = platform_update::get(&upload.http, base, "activity").await?;
        job.previous_start = Some(
            activity["startedAt"]
                .as_u64()
                .filter(|time| *time > 0)
                .ok_or("发布中心未提供当前启动时间，上传未执行")?,
        );
        job.state = Phase::Uploading;
        job.message = "正在上传平台 JAR".into();
        self.save(job)?;
        let task = upload.submit().await?;
        job.task_id = Some(
            task["taskId"]
                .as_str()
                .filter(|id| !id.is_empty())
                .ok_or_else(|| {
                    ReleaseSubmissionError::Uncertain(
                        "更新响应缺少任务标识，请先核实发布中心更新记录".into(),
                    )
                })?
                .to_owned(),
        );
        job.file_id = task["fileId"].clone();
        job.deployment_id = task["deploymentId"].clone();
        job.state = Phase::WaitingRestart;
        job.message = "已受理，等待服务端任务完成并重启".into();
        Ok(())
    }

    pub async fn status(&self, id: &str) -> Result<Value, String> {
        let mut job = self
            .jobs
            .lock()
            .map_err(|e| e.to_string())?
            .iter()
            .find(|job| job.id == id)
            .cloned()
            .ok_or("平台更新任务不存在")?;
        if job.state != Phase::WaitingRestart {
            return Ok(job.summary());
        }
        match refresh(&mut job).await {
            Ok(()) => {
                if !job.state.active() {
                    self.save(&job)?;
                }
                Ok(job.summary())
            }
            Err(error) => {
                let mut result = job.summary();
                result["trackingError"] = json!(error);
                Ok(result)
            }
        }
    }
}

async fn refresh(job: &mut UpdateJob) -> Result<(), String> {
    let base = &job.center.base_url;
    let http = platform_update::admin_client(base, 15).await?;
    let activity = platform_update::get(&http, base, "activity").await?;
    let record_id = format!(
        "task:{}",
        job.task_id.as_deref().ok_or("更新任务缺少服务端标识")?
    );
    let record = activity["records"]
        .as_array()
        .and_then(|records| records.iter().find(|r| r["id"] == record_id))
        .ok_or("最近更新记录未返回此任务，请核实平台状态")?;
    match record["state"].as_str() {
        Some("FAILED") | Some("INTERRUPTED") => {
            job.state = if record["state"] == "FAILED" {
                Phase::Failed
            } else {
                Phase::Interrupted
            };
            job.message = record["error"]
                .as_str()
                .or_else(|| record["message"].as_str())
                .unwrap_or("平台更新未完成")
                .into();
        }
        Some("SUCCESS") => {
            let started = activity["startedAt"]
                .as_u64()
                .ok_or("发布中心未返回启动时间")?;
            let finished = record["finishedAt"]
                .as_u64()
                .or_else(|| record["createdAt"].as_u64())
                .ok_or("更新记录未返回执行时间")?;
            if started <= finished || started <= job.previous_start.unwrap_or(u64::MAX) {
                job.message = "更新包已处理，等待观察到新进程".into();
                return Ok(());
            }
            job.current_start = Some(started);
            if let Some(expected) = &job.request.expected_built_at {
                let response = http
                    .get(api_url(base, "api/v2/environment-bundles/version")?)
                    .send()
                    .await
                    .map_err(|e| format!("读取运行版本失败: {e}"))?;
                let version: Value = platform_api::read(response, "读取运行版本", "api/v2").await?;
                if version["startedAt"] != started {
                    return Err("版本响应与更新记录来自不同进程，请重新查询".into());
                }
                let actual = version["builtAt"].as_str().ok_or("平台未公开构建时间")?;
                job.version_verified = chrono::DateTime::parse_from_rfc3339(expected).ok()
                    == chrono::DateTime::parse_from_rfc3339(actual).ok();
                if !job.version_verified {
                    job.state = Phase::VersionMismatch;
                    job.message = format!("服务已恢复，构建时间与预期不一致：{actual}");
                    return Ok(());
                }
            }
            job.state = Phase::Success;
            job.message = if job.version_verified {
                "平台已重启，运行构建时间匹配"
            } else {
                "平台已重启，未比对运行构建时间"
            }
            .into();
        }
        _ => {}
    }
    Ok(())
}

fn find_center(service: &Service, id: &str) -> Result<DeploymentCenter, String> {
    service
        .state()?
        .centers
        .into_iter()
        .find(|center| center.id == id)
        .ok_or("发布中心不存在，请先查询 list_centers".into())
}

pub(super) async fn context(service: &Service, id: &str) -> Result<Value, String> {
    let center = find_center(service, id)?;
    let data = platform_update::platform_update_context(center.base_url.clone()).await?;
    Ok(
        json!({"center":center,"artifactName":data["settings"]["artifactName"],
        "status":data["status"],"activity":data["activity"]}),
    )
}
