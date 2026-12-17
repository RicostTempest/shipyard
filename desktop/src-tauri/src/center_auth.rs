//! @author xiesong
//! @date 2026-11-18
//! @description Release-center token authentication and legacy cookie compatibility.
use super::*;
use center_credentials::CredentialStore;
use reqwest::{
    cookie::Jar,
    header::{HeaderMap, HeaderValue, AUTHORIZATION},
    StatusCode,
};
use std::sync::OnceLock;

static CREDENTIALS: OnceLock<CredentialStore> = OnceLock::new();
static LOGIN_LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());
static SESSIONS: OnceLock<Mutex<HashMap<String, Arc<Jar>>>> = OnceLock::new();

pub(super) fn configure(directory: PathBuf) -> Result<(), String> {
    CREDENTIALS
        .set(CredentialStore::new(directory))
        .map_err(|_| "工作台凭据目录已初始化".into())
}

fn sessions() -> &'static Mutex<HashMap<String, Arc<Jar>>> {
    SESSIONS.get_or_init(|| Mutex::new(HashMap::new()))
}
fn key(base: &str) -> Result<String, String> {
    Ok(api_url(base, "api/v2/auth/session")?.to_string())
}
fn build(jar: Option<Arc<Jar>>, seconds: u64, headers: HeaderMap) -> Result<Client, String> {
    let builder = Client::builder()
        .default_headers(headers)
        .connect_timeout(Duration::from_secs(10))
        .timeout(Duration::from_secs(seconds))
        .redirect(reqwest::redirect::Policy::none());
    let builder = match jar {
        Some(jar) => builder.cookie_provider(jar),
        None => builder,
    };
    builder.build().map_err(|e| e.to_string())
}

pub(super) fn requires_login(message: &str) -> bool {
    message.contains("请先在发布中心设置中登录")
        || message.contains("发布中心登录已失效或需要修改初始密码")
        || message.contains("请重新登录发布中心")
}

pub(super) async fn client(base: &str, seconds: u64) -> Result<Client, String> {
    client_with_store(base, seconds, CREDENTIALS.get()).await
}

async fn client_with_store(
    base: &str,
    seconds: u64,
    store: Option<&CredentialStore>,
) -> Result<Client, String> {
    let center = key(base)?;
    if let Some(token) = store
        .map(|store| store.token(&center))
        .transpose()?
        .flatten()
    {
        let http = token_client(&token, 30)?;
        let status = read_session(&http, base).await?;
        check_session(&status)?;
        return token_client(&token, seconds);
    }
    let jar = sessions()
        .lock()
        .map_err(|_| "登录状态不可用")?
        .get(&center)
        .cloned();
    let Some(jar) = jar else {
        return build(None, seconds, HeaderMap::new());
    };
    let http = build(Some(jar.clone()), 30, HeaderMap::new())?;
    let session = read_session(&http, base).await?;
    check_session(&session)?;
    let mut headers = HeaderMap::new();
    headers.insert(
        "X-CSRF-Token",
        HeaderValue::from_str(
            session["csrfToken"]
                .as_str()
                .ok_or("登录响应缺少防伪标识")?,
        )
        .map_err(|_| "登录响应中的防伪标识无效")?,
    );
    build(Some(jar), seconds, headers)
}

fn token_client(token: &str, seconds: u64) -> Result<Client, String> {
    if !token.starts_with("syw1_")
        || token.len() != 92
        || !token
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'_' | b'-' | b'.'))
    {
        return Err("工作台令牌格式无效，请重新登录发布中心".into());
    }
    let mut header =
        HeaderValue::from_str(&format!("Bearer {token}")).map_err(|_| "工作台令牌格式无效")?;
    header.set_sensitive(true);
    let mut headers = HeaderMap::new();
    headers.insert(AUTHORIZATION, header);
    build(None, seconds, headers)
}

async fn read_session(http: &Client, base: &str) -> Result<serde_json::Value, String> {
    let response = http
        .get(api_url(base, "api/v2/auth/session")?)
        .send()
        .await
        .map_err(|_| "读取发布中心登录状态失败")?;
    if matches!(
        response.status(),
        StatusCode::NOT_FOUND | StatusCode::UNAUTHORIZED
    ) {
        return Ok(serde_json::Value::Null);
    }
    platform_api::read(response, "读取登录状态", "api/v2").await
}

fn check_session(session: &serde_json::Value) -> Result<(), String> {
    if session["authenticated"] != true || session["mustChangePassword"] == true {
        return Err("发布中心登录已失效或需要修改初始密码，请重新登录".into());
    }
    Ok(())
}

#[tauri::command]
pub(super) async fn login_center(
    base_url: String,
    username: String,
    password: String,
) -> Result<String, String> {
    let _guard = LOGIN_LOCK.lock().await;
    login_with_store(&base_url, &username, &password, CREDENTIALS.get()).await
}

async fn login_with_store(
    base_url: &str,
    username: &str,
    password: &str,
    store: Option<&CredentialStore>,
) -> Result<String, String> {
    if username.trim().is_empty() || password.is_empty() {
        return Err("请填写发布中心账号和密码".into());
    }
    let center = key(base_url)?;
    let http = build(None, 30, HeaderMap::new())?;
    let supports_tokens = read_session(&http, base_url).await?["workbenchTokenSupported"] == true;
    let _file_lock = match store {
        Some(store) => Some(store.lock().await?),
        None => None,
    };
    if supports_tokens {
        let store = store.ok_or("工作台凭据目录尚未初始化")?;
        let installation_id = store.installation_id()?;
        let response = http
            .post(api_url(base_url, "api/v2/auth/workbench/login")?)
            .json(&serde_json::json!({"username": username, "password": password, "installationId": installation_id}))
            .send()
            .await
            .map_err(|_| "连接工作台令牌登录接口失败")?;
        let result: serde_json::Value =
            platform_api::read(response, "登录发布中心", "api/v2").await?;
        let token = result["token"].as_str().ok_or("发布中心未返回工作台令牌")?;
        token_client(token, 30)?;
        store.save(&center, token)?;
        sessions()
            .lock()
            .map_err(|_| "登录状态不可用")?
            .remove(&center);
        return Ok("已登录，工作台令牌已保存在本机".into());
    }

    let jar = Arc::new(Jar::default());
    let http = build(Some(jar.clone()), 30, HeaderMap::new())?;
    let response = http
        .post(api_url(base_url, "api/v2/auth/login")?)
        .json(&serde_json::json!({"username":username,"password":password}))
        .send()
        .await
        .map_err(|_| "连接发布中心登录接口失败")?;
    let value: serde_json::Value = read_response(response, "登录发布中心").await?;
    if value["data"]["authenticated"] != true {
        return Err("发布中心未确认登录状态".into());
    }
    if value["data"]["mustChangePassword"] == true {
        return Err("请先在云端发布台修改初始密码，再回到工作台登录".into());
    }
    if let Some(store) = store {
        store.remove(&center)?;
    }
    sessions()
        .lock()
        .map_err(|_| "登录状态不可用")?
        .insert(center, jar);
    Ok("已登录；此发布中心版本仅支持本次运行期间保持登录".into())
}

#[tauri::command]
pub(super) async fn logout_center(base_url: String) -> Result<(), String> {
    let _guard = LOGIN_LOCK.lock().await;
    let center = key(&base_url)?;
    let store = CREDENTIALS.get();
    let _file_lock = match store {
        Some(store) => Some(store.lock().await?),
        None => None,
    };
    let token = store
        .map(|store| store.token(&center))
        .transpose()?
        .flatten();
    let has_session = sessions()
        .lock()
        .map_err(|_| "登录状态不可用")?
        .contains_key(&center);
    let http = match token {
        Some(token) => Some(token_client(&token, 30)?),
        None if has_session => match client(&base_url, 30).await {
            Ok(http) => Some(http),
            Err(error) if requires_login(&error) => None,
            Err(error) => return Err(error),
        },
        None => None,
    };
    if let Some(http) = http {
        let response = http
            .post(api_url(&base_url, "api/v2/auth/logout")?)
            .send()
            .await
            .map_err(|_| "连接发布中心退出接口失败")?;
        if response.status() != StatusCode::UNAUTHORIZED {
            let result: serde_json::Value = read_response(response, "退出发布中心").await?;
            if result["code"] != 0 {
                return Err("发布中心未确认退出登录".into());
            }
        }
    }
    if let Some(store) = store {
        store.remove(&center)?;
    }
    sessions()
        .lock()
        .map_err(|_| "登录状态不可用")?
        .remove(&center);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn isolates_session_keys_by_port_and_context_and_rejects_embedded_credentials() {
        assert_eq!(
            key("http://127.0.0.1:18210").unwrap(),
            key("http://127.0.0.1:18210/").unwrap()
        );
        assert_ne!(
            key("http://127.0.0.1:18210").unwrap(),
            key("http://127.0.0.1:18211").unwrap()
        );
        assert_ne!(
            key("http://127.0.0.1:18210/a").unwrap(),
            key("http://127.0.0.1:18210/b").unwrap()
        );
        assert!(key("http://user:password@127.0.0.1:18210").is_err());
    }

    #[tokio::test]
    async fn workbench_login_restores_bearer_from_disk_without_sending_cookies() {
        use axum::{
            extract::State,
            http::HeaderMap as RequestHeaders,
            routing::{get, post},
            Json, Router,
        };
        use serde_json::{json, Value};

        let token = format!("syw1_{}.{}", "a".repeat(43), "b".repeat(43));
        let installation = Arc::new(Mutex::new(None::<Uuid>));
        let routes = Router::new()
            .route("/api/v2/auth/session", get(|State((token, _)): State<(String, Arc<Mutex<Option<Uuid>>>)>, headers: RequestHeaders| async move {
                assert!(headers.get("cookie").is_none());
                let authenticated = headers.get("authorization").and_then(|value| value.to_str().ok()) == Some(format!("Bearer {token}").as_str());
                Json(json!({"code": 0, "data": {"workbenchTokenSupported": true, "authenticated": authenticated}}))
            }))
            .route("/api/v2/auth/workbench/login", post(|State((token, installation)): State<(String, Arc<Mutex<Option<Uuid>>>)>, Json(data): Json<Value>| async move {
                let id = Uuid::parse_str(data["installationId"].as_str().unwrap()).unwrap();
                *installation.lock().unwrap() = Some(id);
                Json(json!({"code": 0, "data": {"token": token, "expiresAt": 4102444800000u64}}))
            }))
            .with_state((token.clone(), installation.clone()));
        let socket = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", socket.local_addr().unwrap());
        let server = tokio::spawn(async move { axum::serve(socket, routes).await.unwrap() });
        let directory = tempfile::tempdir().unwrap();
        let store = CredentialStore::new(directory.path().to_owned());
        login_with_store(&base, "admin", "test-password", Some(&store))
            .await
            .unwrap();
        assert_eq!(
            *installation.lock().unwrap(),
            Some(store.installation_id().unwrap())
        );
        drop(store);

        let reopened = CredentialStore::new(directory.path().to_owned());
        assert_eq!(
            *installation.lock().unwrap(),
            Some(reopened.installation_id().unwrap())
        );
        assert!(reopened
            .token(&key(&format!("{base}/other")).unwrap())
            .unwrap()
            .is_none());
        let http = client_with_store(&base, 30, Some(&reopened)).await.unwrap();
        assert_eq!(
            read_session(&http, &base).await.unwrap()["authenticated"],
            true
        );
        #[cfg(windows)]
        for entry in fs::read_dir(directory.path()).unwrap().flatten() {
            let bytes = fs::read(entry.path()).unwrap();
            assert!(!bytes
                .windows(token.len())
                .any(|window| window == token.as_bytes()));
            assert!(!bytes
                .windows(b"test-password".len())
                .any(|window| window == b"test-password"));
        }
        server.abort();
    }

    #[test]
    #[ignore = "Requires an explicitly configured isolated loopback acceptance server"]
    fn live_local_release_uses_authenticated_workbench_pipeline() {
        tauri::async_runtime::block_on(async {
            let base = std::env::var("SHIPYARD_NACOS_TEST_URL").expect("isolated URL");
            let url = Url::parse(&base).unwrap();
            assert!(matches!(
                url.host_str(),
                Some("127.0.0.1") | Some("localhost")
            ));
            let password = std::env::var("SHIPYARD_NACOS_TEST_PASSWORD").expect("test password");
            login_center(base.clone(), "admin".into(), password)
                .await
                .unwrap();
            let http = client(&base, 300).await.unwrap();
            let config: serde_json::Value =
                serde_json::from_str(&std::env::var("SHIPYARD_NACOS_TEST_CONFIG").unwrap())
                    .unwrap();
            assert!(config["code"].as_str().unwrap().starts_with("nacos-local-"));
            let response = http
                .post(api_url(&base, "api/v2/configs").unwrap())
                .json(&config)
                .send()
                .await
                .unwrap();
            let created: serde_json::Value =
                read_response(response, "create isolated configuration")
                    .await
                    .unwrap();
            let id = created["data"]["id"].as_u64().unwrap();
            let profile: serde_json::Value =
                serde_json::from_str(&std::env::var("SHIPYARD_NACOS_TEST_PROFILE").unwrap())
                    .unwrap();
            let response = http
                .put(api_url(&base, &format!("api/v2/configs/{id}/parameters")).unwrap())
                .json(&profile)
                .send()
                .await
                .unwrap();
            let saved: serde_json::Value = read_response(response, "save isolated Nacos profile")
                .await
                .unwrap();
            assert!(!saved.to_string().contains("test-nacos-password"));
            let path = std::env::var("SHIPYARD_NACOS_TEST_ARTIFACT").unwrap();
            let payload = fs::read(&path).unwrap();
            let size = payload.len() as u64;
            let sha = format!("{:x}", Sha256::digest(&payload));
            let task = release_artifact(
                base.clone(),
                path,
                config["code"].as_str().unwrap().into(),
                Some("--local-probe".into()),
                sha.clone(),
                size,
            )
            .await
            .unwrap();
            let task_id = task["taskId"].as_str().unwrap().to_owned();
            for _ in 0..180 {
                let status = get_deployment_task(base.clone(), task_id.clone())
                    .await
                    .unwrap();
                if status["completed"] == true {
                    assert_eq!(status["state"], "SUCCESS", "{}", status);
                    let logs = client(&base, 30)
                        .await
                        .unwrap()
                        .get(
                            api_url(&base, &format!("api/v2/deploy/tasks/{task_id}/logs")).unwrap(),
                        )
                        .send()
                        .await
                        .unwrap()
                        .text()
                        .await
                        .unwrap();
                    assert!(logs.contains("NACOS_INJECTION_PROBE_PASS"), "{}", logs);
                    assert!(!logs.contains("test-nacos-password"));
                    let stream = client(&base, 5)
                        .await
                        .unwrap()
                        .get(api_url(&base, &format!("api/deploy/progress/{task_id}")).unwrap())
                        .header("Accept", "text/event-stream")
                        .send()
                        .await
                        .unwrap();
                    assert!(stream.status().is_success());
                    assert!(stream.headers()["content-type"]
                        .to_str()
                        .unwrap()
                        .starts_with("text/event-stream"));
                    let report = serde_json::json!({"platform":base,"testOnly":true,"configId":id,"configCode":config["code"],"fileId":task["fileId"],"taskId":task_id,"deploymentId":status["deploymentId"],"sha256":sha,"bytes":size,"state":status["state"],"nacos":"mock HTTP; real omni-knowledge configuration loader","productionChanged":false});
                    fs::write(
                        std::env::var("SHIPYARD_NACOS_TEST_REPORT").unwrap(),
                        serde_json::to_vec_pretty(&report).unwrap(),
                    )
                    .unwrap();
                    return;
                }
                tokio::time::sleep(Duration::from_secs(1)).await;
            }
            panic!("Local deployment timed out; do not repeat upload blindly");
        });
    }
}
