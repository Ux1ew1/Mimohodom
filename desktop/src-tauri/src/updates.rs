use serde_json::{json, Value};
use std::sync::Mutex;
use std::time::Duration;
use tauri::ipc::Channel;
use tauri::{AppHandle, State};
use tauri_plugin_updater::{Update, UpdaterExt};

#[derive(Default)]
pub struct UpdateState {
    operation: tauri::async_runtime::Mutex<()>,
    ready: Mutex<Option<(Update, Vec<u8>)>>,
}

fn configured(app: &AppHandle) -> bool {
    app.config().plugins.0.get("updater").is_some_and(|config| {
        config["pubkey"]
            .as_str()
            .is_some_and(|key| !key.trim().is_empty())
            && config["endpoints"]
                .as_array()
                .is_some_and(|urls| !urls.is_empty())
    })
}

async fn available(app: &AppHandle) -> Result<Option<Update>, String> {
    let updater = app
        .updater_builder()
        .timeout(Duration::from_secs(30))
        .build()
        .map_err(|error| error.to_string())?;
    updater.check().await.map_err(|error| error.to_string())
}

#[tauri::command]
pub async fn check_update(app: AppHandle, state: State<'_, UpdateState>) -> Result<Value, String> {
    if !configured(&app) {
        return Ok(json!({"status":"unconfigured"}));
    }
    if let Some((update, _)) = state.ready.lock().unwrap().as_ref() {
        return Ok(update_info(update, true));
    }
    Ok(match available(&app).await? {
        Some(update) => update_info(&update, false),
        None => json!({"status":"current"}),
    })
}

fn update_info(update: &Update, ready: bool) -> Value {
    json!({"status":"available","version":update.version,"notes":update.body,"ready":ready})
}

#[tauri::command]
pub async fn download_update(
    app: AppHandle,
    state: State<'_, UpdateState>,
    version: String,
    progress: Channel<Value>,
) -> Result<Value, String> {
    if !configured(&app) {
        return Err("Для этой сборки канал обновлений не настроен".into());
    }
    let _guard = state
        .operation
        .try_lock()
        .map_err(|_| "Обновление уже обрабатывается".to_string())?;
    {
        let mut ready = state.ready.lock().unwrap();
        if let Some((update, _)) = ready
            .as_ref()
            .filter(|(update, _)| update.version == version)
        {
            return Ok(update_info(update, true));
        }
        *ready = None;
    }
    let mut update = available(&app)
        .await?
        .filter(|update| update.version == version)
        .ok_or_else(|| "Доступная версия изменилась. Проверьте обновления ещё раз.".to_string())?;
    update.timeout = Some(Duration::from_secs(300));
    let bytes = download_bytes(&update, |event| {
        let _ = progress.send(event);
    })
    .await?;
    let info = update_info(&update, true);
    *state.ready.lock().unwrap() = Some((update, bytes));
    Ok(info)
}

async fn download_bytes(update: &Update, report: impl Fn(Value)) -> Result<Vec<u8>, String> {
    let mut received = 0u64;
    let mut last_report = 0;
    update
        .download(
            |size, total| {
                received += size as u64;
                if last_report == 0
                    || received - last_report >= 256 * 1024
                    || total == Some(received)
                {
                    report(json!({"received":received,"total":total}));
                    last_report = received;
                }
            },
            || {
                report(json!({"verifying":true}));
            },
        )
        .await
        .map_err(|error| error.to_string())
}

#[tauri::command]
pub async fn install_update(
    app: AppHandle,
    state: State<'_, UpdateState>,
    version: String,
) -> Result<(), String> {
    let _guard = state
        .operation
        .try_lock()
        .map_err(|_| "Обновление уже обрабатывается".to_string())?;
    let (update, bytes) = {
        let mut ready = state.ready.lock().unwrap();
        if !ready
            .as_ref()
            .is_some_and(|(update, _)| update.version == version)
        {
            return Err("Сначала скачайте пакет для этой версии".into());
        }
        ready.take().unwrap()
    };
    if let Err(error) = update.install(&bytes) {
        *state.ready.lock().unwrap() = Some((update, bytes));
        return Err(error.to_string());
    }
    // On Windows the plugin exits the process after handing off to NSIS.
    app.restart();
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        cell::RefCell,
        io::{BufRead, BufReader, Write},
        net::TcpListener,
    };
    use tauri::test::{mock_builder, mock_context, noop_assets};

    #[test]
    fn local_build_has_valid_updater_config_without_a_channel() {
        let config: Value = serde_json::from_str(include_str!("../tauri.conf.json")).unwrap();
        let updater: tauri_plugin_updater::Config =
            serde_json::from_value(config["plugins"]["updater"].clone()).unwrap();
        assert!(updater.endpoints.is_empty());
        assert!(updater.pubkey.is_empty());
        assert!(updater.require_signed_version);
    }

    #[test]
    fn signed_download_reports_progress_and_recovers_after_a_broken_response() {
        // An inert fixture signed with a test key for version 9.9.9.
        const PACKAGE: &[u8] = b"Mimohodom updater integration fixture";
        const KEY: &str = "dW50cnVzdGVkIGNvbW1lbnQ6IG1pbmlzaWduIHB1YmxpYyBrZXk6IDYzMUNCRUE0QzJERUIzQjgKUldTNHM5N0NwTDRjWTkxRGd3SlQxUEJubHBLKzRPdU1Wa2ZBRVRBOGdudFRXbVU5NkdhWjJpVFcK";
        const SIGNATURE: &str = "dW50cnVzdGVkIGNvbW1lbnQ6IHNpZ25hdHVyZSBmcm9tIHRhdXJpIHNlY3JldCBrZXkKUlVTNHM5N0NwTDRjWTVubDZXSUo4UXBQUUFFdVlNOTVPa2x4MHNXL0xQNmVLY1JkT1JMTzN3T250TXNOM1Q4RnpSQklXbDJPZWdOdHhwdEsxb3FMV3E4ODFXUVFURnBEREFBPQp0cnVzdGVkIGNvbW1lbnQ6IHRpbWVzdGFtcDoxNzk2Mzc4NDQ2CWZpbGU6dXBkYXRlLmV4ZQl2ZXJzaW9uOjkuOS45CkdNU1ExdFdieHYwekxYVVlDdE1scXYyMElqek54OHB1VkxQRWI4b0xEcDNYc0cvaWFlaU5SWkxqNUFjNzlMVFZFM0lYR2U5TjFZN1Z3V29pT0NBQUN3PT0K";
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://{}", server.local_addr().unwrap());
        let manifest =
            json!({"version":"9.9.9","url":format!("{base}/update.exe"),"signature":SIGNATURE})
                .to_string();
        let task = std::thread::spawn(move || {
            let mut corrupt = PACKAGE.to_vec();
            corrupt[0] ^= 1;
            for (path, body, size) in [
                ("/latest.json", manifest.as_bytes(), manifest.len()),
                ("/update.exe", &PACKAGE[..4], PACKAGE.len()),
                ("/update.exe", corrupt.as_slice(), PACKAGE.len()),
                ("/update.exe", PACKAGE, PACKAGE.len()),
            ] {
                let (mut stream, _) = server.accept().unwrap();
                let mut reader = BufReader::new(&mut stream);
                let mut request = String::new();
                reader.read_line(&mut request).unwrap();
                assert!(request.starts_with(&format!("GET {path} ")));
                for line in reader.lines() {
                    if line.unwrap().is_empty() {
                        break;
                    }
                }
                write!(
                    stream,
                    "HTTP/1.1 200 OK\r\nContent-Length: {size}\r\nConnection: close\r\n\r\n"
                )
                .unwrap();
                stream.write_all(body).unwrap();
            }
        });
        let mut context = mock_context(noop_assets());
        context.config_mut().plugins.0.insert(
            "updater".into(),
            json!({
                "endpoints":[format!("{base}/latest.json")],"pubkey":KEY,
                "requireSignedVersion":true,"dangerousInsecureTransportProtocol":true
            }),
        );
        let app = mock_builder()
            .plugin(tauri_plugin_updater::Builder::new().build())
            .build(context)
            .unwrap();
        tauri::async_runtime::block_on(async {
            let updater = app
                .updater_builder()
                .timeout(Duration::from_secs(5))
                .no_proxy()
                .build()
                .unwrap();
            let update = updater.check().await.unwrap().unwrap();
            assert!(download_bytes(&update, |_| {}).await.is_err());
            assert!(download_bytes(&update, |_| {}).await.is_err());
            let events = RefCell::new(Vec::new());
            let bytes = download_bytes(&update, |event| events.borrow_mut().push(event))
                .await
                .unwrap();
            assert_eq!(bytes, PACKAGE);
            let events = events.into_inner();
            assert!(events.contains(&json!({"received":PACKAGE.len(),"total":PACKAGE.len()})));
            assert_eq!(events.last(), Some(&json!({"verifying":true})));
        });
        task.join().unwrap();
    }
}
