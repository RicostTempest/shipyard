//! MCP uses stdio between Codex and the client executable. Named pipes reach the desktop session.
use super::mcp::{error, handle_message};
use serde_json::Value;
use std::{io, path::Path, sync::Arc};
use tokio::{
    io::{AsyncBufRead, AsyncBufReadExt, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader},
    sync::Mutex,
    task::JoinSet,
};

const MAX_REQUEST: usize = 1024 * 1024;
const MAX_RESPONSE: usize = 24 * MAX_REQUEST;
const MAX_IN_FLIGHT: usize = 32;

async fn read_line(
    reader: &mut (impl AsyncBufRead + Unpin),
    limit: usize,
) -> io::Result<Option<Vec<u8>>> {
    let mut bytes = Vec::new();
    let count = reader
        .take((limit + 1) as u64)
        .read_until(b'\n', &mut bytes)
        .await?;
    if count > limit {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "MCP message is too large",
        ));
    }
    Ok((count != 0).then_some(bytes))
}

async fn write_message<W: AsyncWrite + Unpin>(writer: &mut W, message: &Value) -> io::Result<()> {
    let mut bytes = serde_json::to_vec(message)?;
    bytes.push(b'\n');
    writer.write_all(&bytes).await?;
    writer.flush().await
}

pub(super) async fn stdio(directory: &Path) -> io::Result<()> {
    let mut input = BufReader::new(tokio::io::stdin());
    let output = Arc::new(Mutex::new(tokio::io::stdout()));
    let mut jobs = JoinSet::new();
    while let Some(line) = read_line(&mut input, MAX_REQUEST).await? {
        while let Some(result) = jobs.try_join_next() {
            result??;
        }
        if jobs.len() >= MAX_IN_FLIGHT {
            if let Some(result) = jobs.join_next().await {
                result??;
            }
        }
        let request: Value = match serde_json::from_slice(&line) {
            Ok(request) => request,
            Err(_) => {
                write_message(
                    &mut *output.lock().await,
                    &error(Value::Null, -32700, "Parse error"),
                )
                .await?;
                continue;
            }
        };
        if request["method"] == "tools/call" && request.get("id").is_some() {
            let directory = directory.to_owned();
            let output = output.clone();
            jobs.spawn(async move {
                let id = request["id"].clone();
                let response = match super::mcp::connect(&directory, &request).await {
                    Ok(response) => response,
                    Err(message) => error(id, -32001, &message),
                };
                write_message(&mut *output.lock().await, &response).await
            });
        } else if let Some(response) = handle_message(None, request).await {
            write_message(&mut *output.lock().await, &response).await?;
        }
    }
    while let Some(result) = jobs.join_next().await {
        result??;
    }
    Ok(())
}

#[cfg(windows)]
mod local {
    use super::{super::mcp::Runtime, *};
    use std::{ffi::c_void, mem::size_of, ptr::null_mut, time::Duration};
    use tokio::net::windows::named_pipe::{ClientOptions, NamedPipeServer, ServerOptions};
    use windows_sys::Win32::{
        Foundation::{LocalFree, ERROR_PIPE_BUSY},
        Security::{
            Authorization::ConvertStringSecurityDescriptorToSecurityDescriptorW,
            SECURITY_ATTRIBUTES,
        },
        Storage::FileSystem::SECURITY_IDENTIFICATION,
    };

    fn create_pipe(name: &str, first: bool) -> io::Result<NamedPipeServer> {
        // The protected DACL permits the owner and LocalSystem. No remote pipe clients.
        let sddl: Vec<u16> = "D:P(A;;GA;;;OW)(A;;GA;;;SY)\0".encode_utf16().collect();
        let mut descriptor = null_mut();
        if unsafe {
            ConvertStringSecurityDescriptorToSecurityDescriptorW(
                sddl.as_ptr(),
                1,
                &mut descriptor,
                null_mut(),
            )
        } == 0
        {
            return Err(io::Error::last_os_error());
        }
        let mut attributes = SECURITY_ATTRIBUTES {
            nLength: size_of::<SECURITY_ATTRIBUTES>() as u32,
            lpSecurityDescriptor: descriptor,
            bInheritHandle: 0,
        };
        // CreateNamedPipe copies the descriptor synchronously.
        let result = unsafe {
            ServerOptions::new()
                .first_pipe_instance(first)
                .reject_remote_clients(true)
                .create_with_security_attributes_raw(
                    name,
                    (&mut attributes as *mut SECURITY_ATTRIBUTES).cast::<c_void>(),
                )
        };
        unsafe { LocalFree(descriptor) };
        result
    }

    pub(crate) fn bind(name: &str) -> Result<NamedPipeServer, String> {
        create_pipe(name, true).map_err(|e| format!("无法启动本机 MCP 通道: {e}"))
    }

    pub(crate) async fn serve(
        mut listener: NamedPipeServer,
        name: &str,
        runtime: &Arc<Runtime>,
    ) -> io::Result<()> {
        let mut connections = JoinSet::new();
        loop {
            while connections.try_join_next().is_some() {}
            if connections.len() >= MAX_IN_FLIGHT {
                connections.join_next().await;
            }
            listener.connect().await?;
            // Keep an idle pipe instance ready while this request executes.
            let connected = std::mem::replace(&mut listener, create_pipe(name, false)?);
            let runtime = runtime.clone();
            connections.spawn(async move {
                let mut stream = BufReader::new(connected);
                let input = tokio::time::timeout(
                    Duration::from_secs(5),
                    read_line(&mut stream, MAX_REQUEST),
                )
                .await;
                if let Ok(Ok(Some(line))) = input {
                    let response = match serde_json::from_slice(&line) {
                        Ok(request) => handle_message(Some(&runtime), request).await,
                        Err(_) => Some(error(Value::Null, -32700, "Parse error")),
                    };
                    if let Some(response) = response {
                        let _ = tokio::time::timeout(Duration::from_secs(5), async {
                            write_message(stream.get_mut(), &response).await?;
                            // The client closes after reading. Hold the server end until then.
                            stream.read_u8().await
                        })
                        .await;
                    }
                }
            });
        }
    }

    pub(crate) async fn exchange(name: &str, request: &Value) -> Result<Value, String> {
        let mut options = ClientOptions::new();
        options.security_qos_flags(SECURITY_IDENTIFICATION);
        let mut retries = 0;
        let pipe = loop {
            match options.open(name) {
                Ok(pipe) => break pipe,
                Err(e) if e.raw_os_error() == Some(ERROR_PIPE_BUSY as i32) && retries < 10 => {
                    retries += 1;
                    tokio::time::sleep(Duration::from_millis(25)).await;
                }
                Err(e) => {
                    return Err(format!(
                        "无法连接工作台。请打开工作台并启用本机 MCP 服务: {e}"
                    ))
                }
            }
        };
        let mut stream = BufReader::new(pipe);
        let interrupted = |e| format!("工作台响应中断。若已提交发布，请用原请求标识查询任务: {e}");
        write_message(stream.get_mut(), request)
            .await
            .map_err(interrupted)?;
        let response = read_line(&mut stream, MAX_RESPONSE)
            .await
            .map_err(interrupted)?
            .ok_or("工作台连接已关闭。若已提交发布，请先查询任务")?;
        serde_json::from_slice(&response).map_err(|e| format!("工作台响应无效: {e}"))
    }
}

#[cfg(not(windows))]
mod local {
    use super::{super::mcp::Runtime, *};

    pub(crate) fn bind(_: &str) -> Result<(), String> {
        Err("本机 MCP 通道需要 Windows".into())
    }

    pub(crate) async fn serve(_: (), _: &str, _: &Arc<Runtime>) -> io::Result<()> {
        Ok(())
    }

    pub(crate) async fn exchange(_: &str, _: &Value) -> Result<Value, String> {
        Err("本机 MCP 通道需要 Windows".into())
    }
}

pub(super) use local::{bind, exchange, serve};
