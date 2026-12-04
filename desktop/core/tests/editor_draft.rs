use mimo_core::{api::dispatch, app::App, store::random_hex, sync::engine};
use serde_json::{json, Value};
use std::sync::Arc;

fn call(app: &Arc<App>, cmd: &str, args: Value) -> Value {
    dispatch(app, cmd, args).unwrap()
}

#[test]
fn failed_save_keeps_new_draft_and_attachment_across_restart() {
    let dir = std::env::temp_dir().join(format!("mimo-editor-{}", random_hex(8)));
    let app = App::open_dev(&dir).unwrap();
    let draft =
        json!({"title": "Черновик", "body": "Восстановленный текст", "images": ["draft.jpg"]});
    call(&app, "editor_draft_set", draft.clone());
    let image = app.images_dir().join("draft.jpg");
    std::fs::write(&image, b"draft attachment").unwrap();
    let file = std::fs::OpenOptions::new()
        .write(true)
        .open(&image)
        .unwrap();
    file.set_modified(std::time::SystemTime::now() - std::time::Duration::from_secs(24 * 3600))
        .unwrap();
    drop(file);
    app.cleanup_images();
    assert!(image.exists());
    app.store
        .lock()
        .unwrap()
        .conn
        .execute_batch(
            "CREATE TRIGGER reject_draft_save BEFORE DELETE ON settings
         WHEN old.k='editor.draft' BEGIN SELECT RAISE(ABORT, 'test write failure'); END;",
        )
        .unwrap();
    assert!(dispatch(&app, "editor_draft_save", json!({})).is_err());
    drop(app);

    let app = App::open_dev(&dir).unwrap();
    assert_eq!(call(&app, "editor_draft_get", json!({})), draft);
    assert_eq!(call(&app, "notes", json!({})), json!([]));
    app.store
        .lock()
        .unwrap()
        .conn
        .execute_batch("DROP TRIGGER reject_draft_save")
        .unwrap();
    let saved = call(&app, "editor_draft_save", json!({}));
    assert_eq!(saved["note"]["body"], draft["body"]);
    assert_eq!(saved["note"]["images"], draft["images"]);
    assert!(call(&app, "editor_draft_get", json!({})).is_null());
    assert!(dispatch(&app, "editor_draft_save", json!({})).is_err());
    assert!(image.exists());
    drop(app);
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn remote_edit_leaves_original_and_allows_saving_a_copy() {
    let dir = std::env::temp_dir().join(format!("mimo-editor-{}", random_hex(8)));
    let app = App::open_dev(&dir).unwrap();
    let reminder = 1_900_000_000_000i64;
    let times = json!([reminder, reminder + 3600000]).to_string();
    let plan = json!({"v":1,"nodes":[{"id":"a","k":"step","t":"Купить билет"}]}).to_string();
    let initial = call(
        &app,
        "save_note",
        json!({
            "title":"Поездка", "body":"Исходный текст", "reminder":reminder, "repeat":5,
            "plan":plan, "reminderTimes":times
        }),
    );
    let id = initial["id"].clone();
    let draft = json!({
        "id":id, "uid":initial["uid"], "stamp":initial["sync_ts"], "seq":initial["sync_seq"],
        "title":"Поездка", "body":"Правка с компьютера", "reminder":reminder, "repeat":5,
        "plan":plan, "reminderTimes":times
    });
    call(&app, "editor_draft_set", draft.clone());
    {
        let st = app.store.lock().unwrap();
        let remote = engine::Record {
            kind: "note".into(),
            uid: initial["uid"].as_str().unwrap().into(),
            ts: initial["sync_ts"].as_i64().unwrap() + 1,
            title: "Поездка".into(),
            body: "Правка с телефона".into(),
            ..Default::default()
        };
        engine::apply(
            &st,
            "phone",
            initial["sync_seq"].as_i64().unwrap(),
            &[remote],
        )
        .unwrap();
    }
    drop(app);

    let app = App::open_dev(&dir).unwrap();
    assert_eq!(call(&app, "editor_draft_get", json!({})), draft);
    assert_eq!(
        call(&app, "editor_draft_save", json!({})),
        json!({"conflict":true})
    );
    assert_eq!(call(&app, "editor_draft_get", json!({})), draft);
    let copy = call(&app, "editor_draft_save", json!({"copy":true}));
    assert_ne!(copy["note"]["uid"], initial["uid"]);
    assert_eq!(copy["note"]["body"], draft["body"]);
    assert_eq!(copy["note"]["plan"], plan);
    assert_eq!(copy["note"]["reminderTimes"], times);
    assert_eq!(
        call(&app, "note", json!({"id":id}))["body"],
        "Правка с телефона"
    );
    assert!(call(&app, "editor_draft_get", json!({})).is_null());
    drop(app);
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn checklist_and_photo_order_survive_restart_and_sync_without_removing_shared_photos() {
    let dir = std::env::temp_dir().join(format!("mimo-stage4-{}", random_hex(8)));
    let app = App::open_dev(&dir).unwrap();
    let photo = |data| call(&app, "image_add", json!({"data":data}));
    let from_note = photo("YWJj");
    let from_chat = photo("ZGVm");
    let edited_note = photo("Z2hp");
    let edited_chat = photo("amts");
    call(&app, "save_note", json!({"title":"Общая фотография","images":[from_note]}));
    let chat = call(&app, "chat_new", json!({"title":"Фото"})).as_i64().unwrap();
    let attachment = format!("[[img:{}]]", from_chat.as_str().unwrap());
    app.store.lock().unwrap().add_message(chat, "user", &attachment, &[], None).unwrap();
    let note = call(&app, "save_note", json!({"title":"Список","body":"- [ ] **Собрать вещи**","images":[from_note,from_chat]}));
    let body = "- [x] **Собрать вещи**\n- [ ] ***Билеты***";
    let images = json!([edited_chat, edited_note]);
    call(&app, "editor_draft_set", json!({
        "id":note["id"], "uid":note["uid"], "stamp":note["sync_ts"], "seq":note["sync_seq"],
        "title":"Список", "body":body, "images":images,
    }));
    call(&app, "editor_draft_save", json!({}));
    for shared in [&from_note, &from_chat] {
        let path = app.image_path(shared.as_str().unwrap()).unwrap();
        std::fs::OpenOptions::new().write(true).open(path).unwrap()
            .set_modified(std::time::SystemTime::now() - std::time::Duration::from_secs(86400)).unwrap();
    }
    app.cleanup_images();
    for shared in [&from_note, &from_chat] {
        assert!(!call(&app, "image_get", json!({"name":shared})).is_null());
    }
    drop(app);

    let app = App::open_dev(&dir).unwrap();
    let saved = call(&app, "note", json!({"id":note["id"]}));
    assert_eq!(saved["body"], body);
    assert_eq!(saved["images"], images);
    let a = app.store.lock().unwrap();
    let b = mimo_core::store::Store::open_memory().unwrap();
    let (records, _, _) = engine::collect(&a, 0, "peer", 100, true, true).unwrap();
    let records = records.iter().map(|r| serde_json::from_value(r.to_wire()).unwrap()).collect::<Vec<_>>();
    engine::apply(&b, "desktop", 0, &records).unwrap();
    let synced = b.note_by_uid(note["uid"].as_str().unwrap()).unwrap().unwrap();
    assert_eq!(synced.body, body);
    assert_eq!(json!(synced.images), images);
    drop(a);
    drop(app);
    std::fs::remove_dir_all(dir).unwrap();
}
