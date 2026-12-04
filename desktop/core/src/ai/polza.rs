//! HTTP-клиент Polza.AI (порт `Polza.request`, `models`, `balance`). Адрес можно подменить для
//! тестов (`App::ai_base`), поэтому проверки обходятся без платных запросов.

use anyhow::{anyhow, Result};
use serde_json::{json, Value};
use std::io::{BufRead, BufReader, Read};
use std::time::Duration;

pub const DEFAULT_BASE: &str = "https://polza.ai/api";

/// Ошибка с текстом для пользователя. `timeout` — ответ не пришёл, запрос мог быть оплачен.
#[derive(Debug)]
pub struct AiError {
    pub message: String,
    pub timeout: bool,
}

impl std::fmt::Display for AiError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}
impl std::error::Error for AiError {}

fn fail(message: &str) -> anyhow::Error {
    anyhow::Error::new(AiError { message: message.into(), timeout: false })
}

pub fn request(base: &str, version: &str, path: &str, key: &str, body: Option<&Value>, read_timeout: Duration) -> Result<Value> {
    let resp = response(base, version, path, key, body, read_timeout)?;
    let mut buf = Vec::new();
    resp.into_reader().take(4_000_001).read_to_end(&mut buf)?;
    if buf.len() > 4_000_000 {
        return Err(fail("Слишком большой ответ сервера"));
    }
    serde_json::from_slice(&buf).map_err(|_| fail("Polza.AI вернул непонятный ответ. Повторите запрос позже."))
}

fn response(base: &str, version: &str, path: &str, key: &str, body: Option<&Value>, read_timeout: Duration) -> Result<ureq::Response> {
    let agent = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(15))
        .timeout_read(read_timeout)
        .timeout_write(Duration::from_secs(60))
        .redirects(0)
        .build();
    let url = format!("{}/{}/{}", base.trim_end_matches('/'), version, path);
    let req = agent.request(if body.is_some() { "POST" } else { "GET" }, &url)
        .set("Authorization", &format!("Bearer {}", key))
        .set("Accept", if body.and_then(|v| v["stream"].as_bool()) == Some(true) { "text/event-stream" } else { "application/json" });
    let result = match body {
        Some(b) => req.set("Content-Type", "application/json; charset=utf-8").send_string(&b.to_string()),
        None => req.call(),
    };
    match result {
        Ok(r) => Ok(r),
        Err(ureq::Error::Status(code, _)) => {
            return Err(fail(&match code {
                401 | 403 => "Проверьте API-ключ и доступ к модели в настройках.".to_string(),
                402 => "Недостаточно средств на балансе Polza.AI.".to_string(),
                429 => "Превышен лимит запросов. Попробуйте позже.".to_string(),
                _ => format!("Polza.AI вернул ошибку {}. Повторите запрос позже.", code),
            }))
        }
        Err(ureq::Error::Transport(t)) => {
            let text = t.to_string().to_lowercase();
            if text.contains("timed out") || text.contains("timeout") {
                return Err(anyhow::Error::new(AiError {
                    message: "Время ожидания истекло. Ответ не получен; запрос мог быть обработан и оплачен. Повтор — только вручную.".into(),
                    timeout: true,
                }));
            }
            return Err(fail("Нет связи с Polza.AI. Проверьте подключение к интернету."));
        }
    }
}

pub fn complete(base: &str, key: &str, payload: &Value, timeout_secs: u64) -> Result<Value> {
    request(base, "v1", "chat/completions", key, Some(payload), Duration::from_secs(timeout_secs))
}

pub fn stream(base: &str, key: &str, payload: &Value, timeout_secs: u64, progress: impl FnMut(&str) -> Result<()>) -> Result<Value> {
    let mut payload = payload.clone();
    payload["stream"] = json!(true);
    let resp = response(base, "v1", "chat/completions", key, Some(&payload), Duration::from_secs(timeout_secs))?;
    read_stream(resp.into_reader(), progress)
}

fn read_stream(reader: impl Read, mut progress: impl FnMut(&str) -> Result<()>) -> Result<Value> {
    let mut text = String::new();
    let mut reason = Value::Null;
    let mut usage = Value::Null;
    const LIMIT: u64 = 4_000_001;
    let mut reader = BufReader::new(reader.take(LIMIT));
    let mut line = String::new();
    let mut received = 0;
    let mut done = false;
    loop {
        line.clear();
        let count = reader.read_line(&mut line).map_err(|_| fail("Связь прервалась во время ответа. Повторите запрос вручную."))?;
        if count == 0 { break; }
        received += count as u64;
        if received >= LIMIT { return Err(fail("Слишком большой ответ сервера")); }
        let Some(data) = line.strip_prefix("data:").map(str::trim) else { continue };
        if data == "[DONE]" { done = true; break; }
        let chunk: Value = serde_json::from_str(data).map_err(|_| fail("Polza.AI вернул непонятный ответ."))?;
        let choice = &chunk["choices"][0];
        if !chunk["error"].is_null() || choice["finish_reason"] == "error" {
            return Err(fail("Модель завершила ответ с ошибкой. Повторите запрос вручную."));
        }
        if let Some(delta) = choice.pointer("/delta/content").and_then(Value::as_str).filter(|s| !s.is_empty()) {
            text.push_str(delta);
            progress(&text)?;
        }
        if !choice["finish_reason"].is_null() { reason = choice["finish_reason"].clone(); }
        if !chunk["usage"].is_null() { usage = chunk["usage"].clone(); }
    }
    if !done && reason.is_null() || text.trim().is_empty() {
        return Err(fail("Модель не завершила ответ. Повторите запрос вручную."));
    }
    Ok(json!({"choices":[{"message":{"content":text},"finish_reason":reason}],"usage":usage}))
}

pub fn models(base: &str, key: &str) -> Result<Vec<String>> {
    let v = request(base, "v1", "models?type=chat", key, None, Duration::from_secs(60))?;
    let mut ids: Vec<String> = v
        .get("data")
        .and_then(|d| d.as_array())
        .ok_or_else(|| anyhow!("Нет списка моделей"))?
        .iter()
        .filter_map(|m| m.get("id").and_then(|i| i.as_str()).map(String::from))
        .collect();
    ids.sort();
    Ok(ids)
}

/// Баланс: (всего, доступно) строками, как их отдаёт сервер.
pub fn balance(base: &str, key: &str) -> Result<(String, String)> {
    let v = request(base, "v2", "balance", key, None, Duration::from_secs(60))?;
    let get = |k: &str| match v.get(k) {
        Some(Value::String(s)) => s.clone(),
        Some(other) => other.to_string(),
        None => "?".into(),
    };
    Ok((get("amount"), get("available")))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stream_collects_deltas_and_usage_and_rejects_broken_answers() {
        let feed = concat!(
            ": heartbeat\r\n\r\n",
            "data: {\"choices\":[{\"delta\":{\"content\":\"При\"}}]}\r\n\r\n",
            "data: {\"choices\":[{\"delta\":{\"content\":\"вет\"},\"finish_reason\":\"stop\"}]}\n\n",
            "data: {\"choices\":[],\"usage\":{\"total_tokens\":42}}\n\n",
            "data: [DONE]\n\n",
        );
        let mut partials = Vec::new();
        let answer = read_stream(feed.as_bytes(), |text| { partials.push(text.to_string()); Ok(()) }).unwrap();
        assert_eq!(partials, ["При", "Привет"]);
        assert_eq!(answer["choices"][0]["message"]["content"], "Привет");
        assert_eq!(answer["choices"][0]["finish_reason"], "stop");
        assert_eq!(answer["usage"]["total_tokens"], 42);
        let broken = feed.lines().take(4).collect::<Vec<_>>().join("\n");
        assert!(read_stream(broken.as_bytes(), |_| Ok(())).is_err());
        let error = format!("{broken}\n\ndata: {{\"error\":{{}}}}\n\n");
        assert!(read_stream(error.as_bytes(), |_| Ok(())).is_err());
    }
}
