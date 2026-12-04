use serde_json::{json, Value};
use std::time::Duration;
use tauri::{AppHandle, State};
use tauri_plugin_updater::{Update, UpdaterExt};

#[derive(Default)]
pub struct InstallLock(tauri::async_runtime::Mutex<()>);

fn configured(app: &AppHandle) -> bool {
    app.config().plugins.0.get("updater").is_some_and(|config| {
        config["pubkey"].as_str().is_some_and(|key| !key.trim().is_empty())
            && config["endpoints"].as_array().is_some_and(|urls| !urls.is_empty())
    })
}

async fn available(app: &AppHandle) -> Result<Option<Update>, String> {
    let updater = app.updater_builder()
        .timeout(Duration::from_secs(30))
        .build().map_err(|error| error.to_string())?;
    updater.check().await.map_err(|error| error.to_string())
}

#[tauri::command]
pub async fn check_update(app: AppHandle) -> Result<Value, String> {
    if !configured(&app) {
        return Ok(json!({"status":"unconfigured"}));
    }
    Ok(match available(&app).await? {
        Some(update) => json!({"status":"available","version":update.version,"notes":update.body}),
        None => json!({"status":"current"}),
    })
}

#[tauri::command]
pub async fn install_update(app: AppHandle, lock: State<'_, InstallLock>, version: String) -> Result<(), String> {
    if !configured(&app) {
        return Err("Для этой сборки канал обновлений не настроен".into());
    }
    let _guard = lock.0.try_lock().map_err(|_| "Обновление уже устанавливается".to_string())?;
    let mut update = available(&app).await?.filter(|update| update.version == version)
        .ok_or_else(|| "Доступная версия изменилась. Проверьте обновления ещё раз.".to_string())?;
    update.timeout = Some(Duration::from_secs(300));
    update.download_and_install(|_, _| {}, || {}).await.map_err(|error| error.to_string())?;
    // On Windows the plugin exits the process after handing off to NSIS.
    app.restart();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn local_build_has_valid_updater_config_without_a_channel() {
        let config: Value = serde_json::from_str(include_str!("../tauri.conf.json")).unwrap();
        let updater: tauri_plugin_updater::Config =
            serde_json::from_value(config["plugins"]["updater"].clone()).unwrap();
        assert!(updater.endpoints.is_empty());
        assert!(updater.pubkey.is_empty());
        assert!(updater.require_signed_version);
    }
}
