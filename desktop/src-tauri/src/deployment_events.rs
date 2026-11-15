//! Decode Shipyard's SSE task progress and command logs without a browser EventSource.
use serde_json::Value;

#[derive(Default)]
pub(crate) struct Decoder {
    pending: Vec<u8>,
    event: String,
    data: Vec<String>,
    frame_bytes: usize,
}
impl Decoder {
    pub(crate) fn push(&mut self, bytes: &[u8]) -> Result<Vec<(String, Value)>, String> {
        const LIMIT: usize = 1024 * 1024;
        self.pending.extend_from_slice(bytes);
        let mut events = Vec::new();
        while let Some(end) = self.pending.iter().position(|byte| *byte == b'\n') {
            let mut line: Vec<u8> = self.pending.drain(..=end).collect();
            line.pop();
            if line.last() == Some(&b'\r') {
                line.pop();
            }
            if line.is_empty() {
                if !self.data.is_empty() && matches!(self.event.as_str(), "log" | "progress") {
                    let data = serde_json::from_str(&self.data.join("\n"))
                        .map_err(|error| format!("发布日志事件解析失败: {error}"))?;
                    events.push((self.event.clone(), data));
                }
                self.event.clear();
                self.data.clear();
                self.frame_bytes = 0;
                continue;
            }
            self.frame_bytes += line.len();
            if self.frame_bytes > LIMIT {
                return Err("发布日志单条事件过大".into());
            }
            let line = std::str::from_utf8(&line).map_err(|error| error.to_string())?;
            if let Some(event) = line.strip_prefix("event:") {
                self.event = event.trim().into();
            }
            if let Some(data) = line.strip_prefix("data:") {
                self.data
                    .push(data.strip_prefix(' ').unwrap_or(data).into());
            }
        }
        if self.pending.len() > LIMIT {
            return Err("发布日志单行过大".into());
        }
        Ok(events)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn split_unicode_crlf_and_multiple_events_preserve_logs() {
        let input = "event:progress\r\ndata:{\"state\":\"RUNNING\",\"progress\":60}\r\n\r\nevent:log\ndata:{\"line\":\"容器启动中\"}\n\nevent:heartbeat\ndata:123\n\n";
        let mut decoder = Decoder::default();
        let mut events = Vec::new();
        for byte in input.as_bytes() {
            events.extend(decoder.push(&[*byte]).unwrap());
        }
        assert_eq!(events.len(), 2);
        assert_eq!(events[0].1["progress"], 60);
        assert_eq!(events[1].1["line"], "容器启动中");
    }
    #[test]
    fn multiline_data_and_invalid_or_oversized_frames() {
        let mut decoder = Decoder::default();
        let events = decoder
            .push(b"event:log\ndata:{\ndata: \"line\":\"ready\"}\n\n")
            .unwrap();
        assert_eq!(events[0].1["line"], "ready");
        assert!(decoder.push(b"event:log\ndata:invalid\n\n").is_err());
        assert!(Decoder::default()
            .push(&vec![b'x'; 1024 * 1024 + 1])
            .is_err());
    }
}
