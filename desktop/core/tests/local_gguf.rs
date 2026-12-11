use mimo_core::{ai::local, api::dispatch, app::App};
use serde_json::json;
use std::{path::PathBuf, sync::Arc, time::{Duration, Instant}};

fn wait(app: &Arc<App>) -> serde_json::Value {
    let until = Instant::now() + Duration::from_secs(40);
    while Instant::now() < until {
        let state = dispatch(app,"ai_state",json!({})).unwrap()["state"].clone();
        if state["running"] == 0 { return state; }
        std::thread::sleep(Duration::from_millis(20));
    }
    panic!("GGUF generation did not finish");
}

#[test]
#[ignore = "requires a compiled mimo-gguf and a small GGUF model"]
fn native_model_import_response_and_cancel_without_polza() {
    let source = PathBuf::from(std::env::var_os("MIMO_TEST_GGUF").unwrap());
    let runner = PathBuf::from(std::env::var_os("MIMO_GGUF_RUNNER").unwrap());
    let temp = std::env::temp_dir().join(format!("mimo-gguf-test-{}-{}",std::process::id(),mimo_core::store::random_hex(4)));
    let app = App::open_memory(&temp).unwrap();
    local::import(&app,&source).unwrap();
    assert!(local::import(&app,&temp.join("missing.gguf")).is_err());
    *app.ai_base.lock().unwrap() = "http://127.0.0.1:1".into();
    dispatch(&app,"ai_local_mode",json!({"mode":"local"})).unwrap();
    assert_eq!(dispatch(&app,"ai_state",json!({})).unwrap()["hasKey"],false);
    dispatch(&app,"setting_set",json!({"key":"ai.maxTokens","value":"48"})).unwrap();
    let chat = dispatch(&app,"chat_new",json!({})).unwrap();
    dispatch(&app,"chat_send",json!({"chat":chat,"text":"Once upon a time there was a small dog."})).unwrap();
    let state = wait(&app);
    assert_eq!(state["error"],"", "{}", state);
    let history = dispatch(&app,"chat_messages",json!({"chat":chat})).unwrap();
    assert_eq!(history[1]["role"],"assistant");
    assert!(!history[1]["body"].as_str().unwrap().trim().is_empty());

    let slow = dispatch(&app,"chat_new",json!({})).unwrap();
    dispatch(&app,"setting_set",json!({"key":"ai.maxTokens","value":"2048"})).unwrap();
    dispatch(&app,"chat_send",json!({"chat":slow,"text":"Tell a very long story about a clever bird."})).unwrap();
    let deadline = Instant::now()+Duration::from_secs(3);
    loop {
        if dispatch(&app,"chat_cancel_local",json!({"chat":slow})).is_ok() { break; }
        assert!(Instant::now() < deadline, "GGUF never became cancellable");
        std::thread::sleep(Duration::from_millis(2));
    }
    assert_eq!(wait(&app)["error"],"Генерация отменена");
    assert_eq!(dispatch(&app,"chat_messages",json!({"chat":slow})).unwrap().as_array().unwrap().len(),1);
    assert_eq!(*app.local.runner.lock().unwrap(),Some(runner));

    if let Some(memory_limiter) = std::env::var_os("MIMO_TEST_GGUF_MEMORY_RUNNER") {
        *app.local.runner.lock().unwrap() = Some(PathBuf::from(memory_limiter));
        let low = dispatch(&app,"chat_new",json!({})).unwrap();
        dispatch(&app,"chat_send",json!({"chat":low,"text":"Once upon a time"})).unwrap();
        assert!(wait(&app)["error"].as_str().unwrap().contains("Недостаточно оперативной памяти"));
    }
}
