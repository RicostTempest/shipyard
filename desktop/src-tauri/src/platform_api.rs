//! Negotiate Shipyard management API versions and decode their JSON responses.

use reqwest::{Client, Response, StatusCode};
use serde::de::DeserializeOwned;
use serde_json::Value;

use super::{api_url, read_response};

pub(super) async fn prefix(http: &Client, base_url: &str) -> Result<&'static str, String> {
    let response = http
        .get(api_url(base_url, "api/capabilities")?)
        .send()
        .await
        .map_err(|error| format!("协商发布中心接口失败: {error}"))?;
    if response.status() == StatusCode::NOT_FOUND {
        return Ok("api");
    }
    let capabilities: Value = read_response(response, "协商发布中心接口").await?;
    Ok(
        if capabilities
            .get("managementApiVersion")
            .and_then(Value::as_u64)
            .unwrap_or(1)
            >= 2
        {
            "api/v2"
        } else {
            "api"
        },
    )
}

pub(super) async fn read<T: DeserializeOwned>(
    response: Response,
    action: &str,
    prefix: &str,
) -> Result<T, String> {
    decode(read_response(response, action).await?, action, prefix)
}

fn decode<T: DeserializeOwned>(value: Value, action: &str, prefix: &str) -> Result<T, String> {
    let payload = if prefix == "api/v2" {
        match value.get("code").and_then(Value::as_i64) {
            Some(0) => value
                .get("data")
                .filter(|data| !data.is_null())
                .cloned()
                .ok_or_else(|| format!("{action}响应缺少业务数据"))?,
            Some(_) => {
                return Err(format!(
                    "{action}失败: {}",
                    value
                        .get("message")
                        .and_then(Value::as_str)
                        .unwrap_or("发布中心返回业务错误")
                ))
            }
            None => return Err(format!("{action}的 v2 响应格式无效")),
        }
    } else {
        value
    };
    serde_json::from_value(payload).map_err(|error| format!("{action}响应格式无效: {error}"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};
    use std::net::TcpListener;

    #[test]
    fn decodes_v2_and_legacy_payloads_without_double_wrapping() {
        let configs = serde_json::json!([{"id": 7, "code": "web"}]);
        let legacy: Vec<Value> = decode(configs.clone(), "查询", "api").unwrap();
        let modern: Vec<Value> = decode(
            serde_json::json!({"code": 0, "message": "成功", "data": configs}),
            "查询",
            "api/v2",
        )
        .unwrap();
        assert_eq!(modern, legacy);
        assert_eq!(modern[0]["id"], 7);
        assert!(decode::<Value>(serde_json::json!({"code": 0}), "查询", "api/v2").is_err());
        assert!(decode::<Value>(
            serde_json::json!({"code": 0, "data": null}),
            "查询",
            "api/v2"
        )
        .is_err());
        assert!(decode::<Value>(
            serde_json::json!({"code": 400, "message": "配置无效", "data": null}),
            "查询",
            "api/v2"
        )
        .unwrap_err()
        .contains("配置无效"));
    }

    #[test]
    fn negotiates_modern_and_legacy_servers_and_preserves_context_paths() {
        for (status, body, expected) in [
            ("200 OK", r#"{"managementApiVersion":2}"#, Some("api/v2")),
            ("200 OK", r#"{"releaseApiVersion":1}"#, Some("api")),
            ("404 Not Found", r#"{"message":"not found"}"#, Some("api")),
            (
                "503 Service Unavailable",
                r#"{"message":"unavailable"}"#,
                None,
            ),
        ] {
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            let address = listener.local_addr().unwrap();
            let server = std::thread::spawn(move || {
                let (mut stream, _) = listener.accept().unwrap();
                let mut request = [0u8; 4096];
                let count = stream.read(&mut request).unwrap();
                let request = String::from_utf8_lossy(&request[..count]);
                assert!(request.starts_with("GET /deploy/api/capabilities HTTP/1.1"));
                write!(stream, "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len()).unwrap();
            });
            let actual = tauri::async_runtime::block_on(prefix(
                &Client::new(),
                &format!("http://{address}/deploy"),
            ));
            assert_eq!(actual.ok(), expected);
            server.join().unwrap();
        }
    }
}
