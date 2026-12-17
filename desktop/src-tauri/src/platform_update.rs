//! @author xiesong
//! @date 2026-11-19
//! @description 使用研发中心真实 admin 会话管理平台独立更新，不进入业务发布队列。
use super::*;
use serde_json::{json, Value};

pub(super) async fn admin_client(base: &str, seconds: u64) -> Result<Client, String> {
    let http = center_auth::client(base, seconds).await?;
    let response = http
        .get(api_url(base, "api/v2/auth/session")?)
        .send()
        .await
        .map_err(|e| format!("读取研发中心身份失败: {e}"))?;
    let session: Value = platform_api::read(response, "读取研发中心身份", "api/v2").await?;
    validate_admin(&session)?;
    let response = http
        .get(api_url(base, "api/capabilities")?)
        .send()
        .await
        .map_err(|e| format!("检查平台更新权限能力失败: {e}"))?;
    let capabilities: Value = read_response(response, "检查平台更新权限能力").await?;
    if capabilities["platformUpdateAdminOnly"] != true {
        return Err(
            "该研发中心尚未启用服务端 admin 更新权限限制，请先升级云端平台后再使用工作台更新"
                .into(),
        );
    }
    Ok(http)
}
fn validate_admin(session: &Value) -> Result<(), String> {
    if session["authenticated"] != true
        || session["enabled"] != true
        || session["username"] != "admin"
        || session["mustChangePassword"] == true
    {
        return Err(
            "请先在发布中心设置中登录 admin 并完成初始改密，只有 admin 可以更新平台".into(),
        );
    }
    Ok(())
}
pub(super) async fn get(http: &Client, base: &str, endpoint: &str) -> Result<Value, String> {
    let response = http
        .get(api_url(
            base,
            &format!("api/v2/platform-update/{endpoint}"),
        )?)
        .send()
        .await
        .map_err(|e| format!("读取平台更新信息失败: {e}"))?;
    platform_api::read(response, "读取平台更新信息", "api/v2").await
}
#[tauri::command]
pub(super) async fn platform_update_context(base_url: String) -> Result<Value, String> {
    let http = admin_client(&base_url, 30).await?;
    let settings = get(&http, &base_url, "settings").await?;
    let status = get(&http, &base_url, "status").await?;
    let activity = get(&http, &base_url, "activity").await?;
    Ok(json!({"settings": settings, "status": status, "activity": activity}))
}
#[tauri::command]
pub(super) async fn platform_update_logs(
    base_url: String,
    record_id: String,
) -> Result<String, String> {
    let http = admin_client(&base_url, 30).await?;
    let response = http
        .get(api_url(&base_url, "api/v2/platform-update/logs")?)
        .query(&[("recordId", record_id)])
        .send()
        .await
        .map_err(|e| e.to_string())?;
    platform_api::read(response, "读取平台更新日志", "api/v2").await
}
#[tauri::command]
pub(super) async fn platform_update_upload(
    base_url: String,
    artifact_path: String,
) -> Result<Value, String> {
    let prepared = prepare_upload(&base_url, Path::new(&artifact_path)).await?;
    prepared
        .submit()
        .await
        .map_err(|error| error.message().to_owned())
}

pub(super) struct PreparedUpload {
    pub http: Client,
    pub filename: String,
    pub bytes: Vec<u8>,
    url: Url,
}

pub(super) async fn prepare_upload(base: &str, path: &Path) -> Result<PreparedUpload, String> {
    let http = admin_client(base, 600).await?;
    let settings = get(&http, base, "settings").await?;
    let status = get(&http, base, "status").await?;
    if status["updateAllowed"] != true || status["configured"] != true {
        return Err("研发中心尚未配置平台更新，或存在进行中的发布任务，请稍后重试".into());
    }
    let expected = settings["artifactName"]
        .as_str()
        .ok_or("平台未配置更新包名称")?;
    validate_artifact(path, expected)?;
    let bytes = tokio::fs::read(path)
        .await
        .map_err(|e| format!("读取平台 JAR 失败: {e}"))?;
    Ok(PreparedUpload {
        http,
        filename: expected.to_owned(),
        bytes,
        url: api_url(base, "api/v2/platform-update/upload")?,
    })
}

impl PreparedUpload {
    pub async fn submit(self) -> Result<Value, ReleaseSubmissionError> {
        let part = Part::bytes(self.bytes)
            .file_name(self.filename)
            .mime_str("application/java-archive")
            .map_err(|e| e.to_string())?;
        let response = self
            .http
            .post(self.url)
            .multipart(Form::new().part("file", part))
            .send()
            .await
            .map_err(|_| {
                ReleaseSubmissionError::Uncertain(
                    "上传连接中断，更新是否受理待核实。请先查独立更新记录".into(),
                )
            })?;
        let status = response.status();
        match platform_api::read(response, "提交研发中心平台更新", "api/v2").await {
            Ok(task) => Ok(task),
            Err(message) if status == reqwest::StatusCode::UNAUTHORIZED => {
                Err(ReleaseSubmissionError::Authentication(message))
            }
            Err(message) if matches!(status.as_u16(), 400 | 403 | 409 | 413 | 415 | 422) => {
                Err(ReleaseSubmissionError::Rejected(message))
            }
            Err(message) => Err(ReleaseSubmissionError::Uncertain(message)),
        }
    }
}
fn validate_artifact(path: &Path, expected: &str) -> Result<(), String> {
    if !path.is_absolute()
        || !path.is_file()
        || path.file_name().and_then(|v| v.to_str()) != Some(expected)
        || !expected.ends_with(".jar")
        || path.metadata().map_err(|e| e.to_string())?.len() == 0
    {
        return Err(format!(
            "请选择非空的平台安装包 {expected}（JAR），不是本地工作台安装包"
        ));
    }
    Ok(())
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_verified_admin_may_update() {
        let admin = json!({"authenticated":true,"enabled":true,"username":"admin","mustChangePassword":false});
        assert!(validate_admin(&admin).is_ok());
        for (key, value) in [
            ("username", json!("viewer")),
            ("username", json!("Admin")),
            ("enabled", json!(false)),
            ("authenticated", json!(false)),
            ("mustChangePassword", json!(true)),
        ] {
            let mut invalid = admin.clone();
            invalid[key] = value;
            assert!(validate_admin(&invalid).is_err());
        }
        assert!(validate_admin(&json!({})).is_err());
    }
    #[test]
    fn rejects_wrong_and_empty_packages() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("shipyard-server.jar");
        fs::write(&path, b"jar").unwrap();
        assert!(validate_artifact(&path, "shipyard-server.jar").is_ok());
        assert!(validate_artifact(&path, "another.jar").is_err());
        fs::write(&path, b"").unwrap();
        assert!(validate_artifact(&path, "shipyard-server.jar").is_err());
        assert!(
            validate_artifact(Path::new("shipyard-server.jar"), "shipyard-server.jar").is_err()
        );
    }
    #[test]
    fn rejects_older_platforms_without_server_side_admin_gate() {
        use std::io::{Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let server = std::thread::spawn(move || {
            for (endpoint, payload) in [
                (
                    "/api/v2/auth/session",
                    json!({"code":0,"data":{"authenticated":true,"enabled":true,"username":"admin","mustChangePassword":false}}),
                ),
                (
                    "/api/capabilities",
                    json!({"managementApiVersion":2,"platformUpdateMonitor":true}),
                ),
            ] {
                let (mut stream, _) = listener.accept().unwrap();
                let mut request = [0u8; 4096];
                let count = stream.read(&mut request).unwrap();
                assert!(String::from_utf8_lossy(&request[..count])
                    .starts_with(&format!("GET {endpoint} HTTP/1.1")));
                let body = payload.to_string();
                write!(stream,"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",body.len()).unwrap();
            }
        });
        let result = tauri::async_runtime::block_on(platform_update_context(base));
        assert!(result.unwrap_err().contains("请先升级云端平台"));
        server.join().unwrap();
    }
    #[test]
    fn upload_reuses_admin_cookie_csrf_and_independent_endpoint() {
        use std::io::{Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let session = json!({"authenticated":true,"enabled":true,"username":"admin","mustChangePassword":false,"csrfToken":"update-csrf"});
        let server = std::thread::spawn(move || {
            for (index, (method, path, data)) in [
                (
                    "GET",
                    "/api/v2/auth/session",
                    json!({"code":0,"data":{"authenticated":false,"enabled":true}}),
                ),
                (
                    "POST",
                    "/api/v2/auth/login",
                    json!({"code":0,"data":session}),
                ),
                (
                    "GET",
                    "/api/v2/auth/session",
                    json!({"code":0,"data":session}),
                ),
                (
                    "GET",
                    "/api/v2/auth/session",
                    json!({"code":0,"data":session}),
                ),
                (
                    "GET",
                    "/api/capabilities",
                    json!({"platformUpdateAdminOnly":true}),
                ),
                (
                    "GET",
                    "/api/v2/platform-update/settings",
                    json!({"code":0,"data":{"artifactName":"shipyard-server.jar"}}),
                ),
                (
                    "GET",
                    "/api/v2/platform-update/status",
                    json!({"code":0,"data":{"configured":true,"updateAllowed":true}}),
                ),
                (
                    "POST",
                    "/api/v2/platform-update/upload",
                    json!({"code":0,"data":{"taskId":"platform-only"}}),
                ),
            ]
            .into_iter()
            .enumerate()
            {
                let (mut stream, _) = listener.accept().unwrap();
                stream
                    .set_read_timeout(Some(Duration::from_secs(5)))
                    .unwrap();
                let mut bytes = Vec::new();
                let mut buffer = [0u8; 8192];
                loop {
                    let count = stream.read(&mut buffer).unwrap();
                    if count == 0 {
                        break;
                    }
                    bytes.extend_from_slice(&buffer[..count]);
                    if let Some(end) = bytes.windows(4).position(|v| v == b"\r\n\r\n") {
                        let headers = String::from_utf8_lossy(&bytes[..end]).to_lowercase();
                        let length = headers
                            .lines()
                            .find_map(|line| {
                                line.strip_prefix("content-length:")
                                    .and_then(|n| n.trim().parse::<usize>().ok())
                            })
                            .unwrap_or(0);
                        if bytes.len() >= end + 4 + length {
                            break;
                        }
                    }
                }
                let request = String::from_utf8_lossy(&bytes);
                assert!(request.starts_with(&format!("{method} {path} HTTP/1.1")));
                if index > 1 {
                    assert!(request
                        .to_lowercase()
                        .contains("cookie: admin-session=trusted"));
                }
                if path.ends_with("/upload") {
                    assert!(request.to_lowercase().contains("x-csrf-token: update-csrf"));
                    assert!(request.contains("filename=\"shipyard-server.jar\""));
                    assert!(request.contains("test-jar-bytes"));
                }
                let body = data.to_string();
                write!(stream,"HTTP/1.1 200 OK\r\nSet-Cookie: admin-session=trusted; Path=/; HttpOnly\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",body.len()).unwrap();
            }
        });
        let dir = tempfile::tempdir().unwrap();
        let artifact = dir.path().join("shipyard-server.jar");
        fs::write(&artifact, b"test-jar-bytes").unwrap();
        tauri::async_runtime::block_on(async {
            center_auth::login_center(base.clone(), "admin".into(), "test-password".into())
                .await
                .unwrap();
            let task = platform_update_upload(base, artifact.to_string_lossy().into_owned())
                .await
                .unwrap();
            assert_eq!(task["taskId"], "platform-only");
        });
        server.join().unwrap();
    }
}
