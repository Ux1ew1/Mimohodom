use mimo_core::{
    api::dispatch,
    app::App,
    store::{folder_uid, random_hex},
    sync::engine,
};
use serde_json::{json, Value};
use std::{fs, path::PathBuf, sync::Arc};

fn scratch() -> PathBuf {
    std::env::temp_dir().join(format!("mimo-stage3-{}", random_hex(8)))
}

fn call(app: &Arc<App>, name: &str, args: Value) -> Value {
    dispatch(app, name, args).unwrap()
}

fn search_ids(items: &Value) -> Vec<i64> {
    items
        .as_array()
        .unwrap()
        .iter()
        .map(|n| n["id"].as_i64().unwrap())
        .collect()
}

#[test]
fn order_survives_restart_and_a_long_search_result_returns_utf16_offsets() {
    let dir = scratch();
    let app = App::open_dev(&dir).unwrap();
    let body = format!(
        "{}\nВ лаборатории 🔬 спектрометр на полке.",
        "Далёкий текст. ".repeat(600)
    );
    let a = call(&app, "save_note", json!({"title":"Старая","body":body}));
    let b = call(
        &app,
        "save_note",
        json!({"title":"Новая","body":"Спектрометр"}),
    );
    let (a_id, b_id) = (a["id"].as_i64().unwrap(), b["id"].as_i64().unwrap());
    {
        let st = app.store.lock().unwrap();
        st.conn
            .execute(
                "UPDATE notes SET created=100,updated=400 WHERE id=?1",
                [a_id],
            )
            .unwrap();
        st.conn
            .execute(
                "UPDATE notes SET created=200,updated=300 WHERE id=?1",
                [b_id],
            )
            .unwrap();
    }
    let q = json!({"query":"спектрометр"});
    assert_eq!(
        search_ids(&call(&app, "notes", q.clone())),
        vec![a_id, b_id]
    );
    call(
        &app,
        "setting_set",
        json!({"key":"notes.order","value":"created-newest"}),
    );
    assert_eq!(
        search_ids(&call(&app, "notes", q.clone())),
        vec![b_id, a_id]
    );
    call(
        &app,
        "setting_set",
        json!({"key":"notes.order","value":"created-oldest"}),
    );
    drop(app);
    let app = App::open_dev(&dir).unwrap();
    let results = call(&app, "notes", q);
    assert_eq!(search_ids(&results), vec![a_id, b_id]);
    assert!(results[0]["body"]
        .as_str()
        .unwrap()
        .contains("🔬 спектрометр"));
    let snippet = results[0]["body"]
        .as_str()
        .unwrap()
        .encode_utf16()
        .collect::<Vec<_>>();
    let range = &results[0]["bodyHighlights"][0];
    let match_at = |v: &Value| v.as_u64().unwrap() as usize;
    assert_eq!(
        String::from_utf16(&snippet[match_at(&range[0])..match_at(&range[1])]).unwrap(),
        "спектрометр"
    );
    let note = call(&app, "note", json!({"id":a_id,"query":"спектрометр"}));
    let location = &note["searchLocation"];
    assert_eq!(location["field"], "body");
    let range = &location["range"];
    assert!(match_at(&range[0]) > 8000);
    let text: Vec<_> = body.encode_utf16().collect();
    assert_eq!(
        String::from_utf16(&text[match_at(&range[0])..match_at(&range[1])]).unwrap(),
        "спектрометр"
    );
    drop(app);
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn vector_index_invalidates_on_local_edits_and_after_sync() {
    let dir = scratch();
    let app = App::open_dev(&dir).unwrap();
    let trip = call(
        &app,
        "save_note",
        json!({"title":"Поездка","body":"К морю в июле, чемодан и пляж"}),
    );
    let id = trip["id"].as_i64().unwrap();
    let private = call(&app, "create_folder", json!({"name":"Личное"}));
    call(&app, "folder_incognito", json!({"id":private,"on":true}));
    let hidden = call(
        &app,
        "save_note",
        json!({"title":"Гостиница","body":"Поездка к морю","folder":private}),
    );
    let query = json!({"query":"отпуск"});
    assert!(search_ids(&call(&app, "notes", query.clone())).is_empty());
    assert_eq!(
        search_ids(&call(&app, "related_notes", query.clone())),
        vec![id]
    );
    {
        let st = app.store.lock().unwrap();
        let cached: i64 = st
            .conn
            .query_row("SELECT count(*) FROM note_embeddings", [], |row| row.get(0))
            .unwrap();
        assert_eq!(cached, 1);
    }
    drop(app);
    let app = App::open_dev(&dir).unwrap();
    call(
        &app,
        "save_note",
        json!({"id":id,"title":"Сверло","body":"Ремонт, плитка и сантехника"}),
    );
    assert!(search_ids(&call(&app, "related_notes", query.clone())).is_empty());
    assert_eq!(
        search_ids(&call(&app, "related_notes", json!({"query":"ремонт"}))),
        vec![id]
    );
    {
        let st = app.store.lock().unwrap();
        let current = st.note(id).unwrap().unwrap();
        let remote = engine::Record {
            kind: "note".into(),
            uid: current.uid,
            title: "Аэропорт".into(),
            body: "Рейс и гостиница".into(),
            ts: current.sync_ts + 1,
            ..Default::default()
        };
        assert_eq!(
            engine::apply(&st, "phone", current.sync_seq, &[remote])
                .unwrap()
                .applied,
            1
        );
    }
    assert_eq!(
        search_ids(&call(&app, "related_notes", query.clone())),
        vec![id]
    );
    assert_eq!(
        call(&app, "note", json!({"id":hidden["id"]}))["title"],
        "Гостиница"
    );
    drop(app);
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn global_sort_on_a_copy_protects_sources_attachments_and_private_or_archived_decks() {
    let source = scratch();
    let app = App::open_dev(&source).unwrap();
    let north = call(&app, "create_folder", json!({"name":"Север"}));
    let south = call(&app, "create_folder", json!({"name":"Юг"}));
    let private = call(&app, "create_folder", json!({"name":"Закрытая"}));
    call(&app, "folder_incognito", json!({"id":private,"on":true}));
    let user_archive = call(&app, "create_folder", json!({"name":"Архив сводок колод"}));
    let a = call(
        &app,
        "save_note",
        json!({"title":"Ремонт ванной","body":"Плитка и сантехника","folder":north,
        "images":["source.jpg"],"plan":"{\"v\":1,\"nodes\":[{\"id\":\"n1\",\"k\":\"step\",\"t\":\"Плитка\"}]}"}),
    );
    let b = call(
        &app,
        "save_note",
        json!({"title":"Ремонт ванной","body":"Плитка и сантехника","folder":south}),
    );
    let old = call(
        &app,
        "save_note",
        json!({"title":"Старая сводка","body":"Обзор","images":["summary.jpg"]}),
    );
    call(
        &app,
        "deck_set_members",
        json!({"top":old["id"],"expected":[],"members":[a["id"]]}),
    );
    let hidden = call(
        &app,
        "save_note",
        json!({"title":"Ремонт ванной","body":"Плитка и сантехника","folder":private}),
    );
    let protected_top = call(
        &app,
        "save_note",
        json!({"title":"Смешанная колода","body":"Сводка"}),
    );
    {
        let st = app.store.lock().unwrap();
        let top = protected_top["id"].as_i64().unwrap();
        st.conn
            .execute("INSERT INTO note_groups(top) VALUES(?1)", [top])
            .unwrap();
        st.conn
            .execute(
                "INSERT INTO note_members(note,top) VALUES(?1,?2)",
                [hidden["id"].as_i64().unwrap(), top],
            )
            .unwrap();
    }
    fs::write(app.images_dir().join("source.jpg"), b"original attachment").unwrap();
    fs::write(app.images_dir().join("summary.jpg"), b"summary attachment").unwrap();
    drop(app);

    for fate in ["archive", "trash"] {
        let copy = scratch();
        fs::create_dir_all(copy.join("images")).unwrap();
        fs::copy(source.join("mimohodom.db"), copy.join("mimohodom.db")).unwrap();
        for image in ["source.jpg", "summary.jpg"] {
            fs::copy(
                source.join("images").join(image),
                copy.join("images").join(image),
            )
            .unwrap();
        }
        let app = App::open_dev(&copy).unwrap();
        let preview = call(&app, "global_sort_preview", json!({"scope":"notes"}));
        assert_eq!(preview["decks"], 0);
        assert_eq!(preview["summaries"], json!([]));
        let preview = call(&app, "global_sort_preview", json!({"scope":"folders"}));
        assert_eq!(preview["eligible"], 1);
        assert_eq!(preview["summaries"], json!([]));
        let before = call(&app, "note", json!({"id":a["id"]}));
        let preview = call(&app, "global_sort_preview", json!({"scope":"all"}));
        assert_eq!(preview["summaries"].as_array().unwrap().len(), 1);
        assert_eq!(preview["summaries"][0]["id"], old["id"]);
        assert_eq!(preview["decks"], 1);
        let apply = json!({"token":preview["token"],"summaries":fate});
        if fate == "archive" {
            {
                let st = app.store.lock().unwrap();
                st.conn.execute_batch("CREATE TEMP TRIGGER simulated_disk_error BEFORE INSERT ON main.note_members
                  BEGIN SELECT RAISE(ABORT,'test failure'); END;").unwrap();
            }
            assert!(dispatch(&app, "global_sort_apply", apply.clone()).is_err());
            assert_eq!(
                call(&app, "note", json!({"id":a["id"]}))["member_of"],
                old["id"]
            );
            assert_eq!(call(&app, "note", json!({"id":old["id"]}))["folder"], 0);
            app.store
                .lock()
                .unwrap()
                .conn
                .execute_batch("DROP TRIGGER simulated_disk_error")
                .unwrap();
        }
        assert_eq!(
            call(&app, "global_sort_apply", apply.clone())["summaries"],
            1
        );
        assert!(dispatch(&app, "global_sort_apply", apply).is_err());
        let after = call(&app, "note", json!({"id":a["id"]}));
        for key in ["body", "images", "plan", "folder", "sync_ts"] {
            assert_eq!(before[key], after[key], "{key}");
        }
        assert_eq!(
            call(&app, "note", json!({"id":b["id"]}))["member_of"],
            after["member_of"]
        );
        assert_eq!(
            call(&app, "note", json!({"id":hidden["id"]}))["member_of"],
            protected_top["id"]
        );
        assert_eq!(
            call(&app, "note", json!({"id":hidden["id"]}))["folder"],
            private
        );
        if fate == "archive" {
            let archived = call(&app, "note", json!({"id":old["id"]}));
            let archive_id = archived["folder"].as_i64().unwrap();
            assert_ne!(archived["folder"], user_archive);
            let folder = app
                .store
                .lock()
                .unwrap()
                .folder(archive_id)
                .unwrap()
                .unwrap();
            assert!(folder
                .uid
                .starts_with(&folder_uid("global-sort-archive:")[..24]));
            assert_eq!(archived["images"], json!(["summary.jpg"]));
            call(
                &app,
                "rename_folder",
                json!({"id":archive_id,"name":"Прежние сводки"}),
            );
            let peer = mimo_core::store::Store::open_memory().unwrap();
            let st = app.store.lock().unwrap();
            let records = engine::collect(&st, 0, "peer", 100, true, true).unwrap().0;
            let wire = records
                .into_iter()
                .map(|record| serde_json::from_value(record.to_wire()).unwrap())
                .collect::<Vec<_>>();
            engine::apply(&peer, "desktop", 0, &wire).unwrap();
            let peer_archive = peer.folder_by_uid(&folder.uid).unwrap().unwrap();
            assert_eq!(peer_archive.name, "Прежние сводки");
            let peer_summary = peer
                .note_by_uid(old["uid"].as_str().unwrap())
                .unwrap()
                .unwrap();
            let peer_source = peer
                .note_by_uid(a["uid"].as_str().unwrap())
                .unwrap()
                .unwrap();
            assert_eq!(peer_summary.folder, peer_archive.id);
            assert_ne!(peer.top_of(peer_source.id), 0);
        } else {
            assert!(call(&app, "note", json!({"id":old["id"]})).is_null());
            assert_eq!(call(&app, "trash_list", json!({}))[0][0], old["id"]);
        }
        assert_eq!(
            fs::read(app.images_dir().join("source.jpg")).unwrap(),
            b"original attachment"
        );
        assert_eq!(
            fs::read(app.images_dir().join("summary.jpg")).unwrap(),
            b"summary attachment"
        );
        let preview = call(&app, "global_sort_preview", json!({"scope":"all"}));
        assert_ne!(preview["summaries"][0]["id"], old["id"]);
        assert_eq!(preview["eligible"], 2);
        drop(app);
        fs::remove_dir_all(copy).unwrap();
    }
    fs::remove_dir_all(source).unwrap();
}

#[test]
fn narrow_sort_modes_respect_folders_and_leave_existing_decks_attached() {
    let app = App::open_memory(&scratch()).unwrap();
    let a = call(&app, "create_folder", json!({"name":"Первая папка"}));
    let b = call(&app, "create_folder", json!({"name":"Вторая папка"}));
    let health = call(&app, "create_folder", json!({"name":"Здоровье"}));
    let first = call(
        &app,
        "save_note",
        json!({"title":"Ремонт","body":"Плитка и сантехника","folder":a}),
    );
    let second = call(
        &app,
        "save_note",
        json!({"title":"Ремонт","body":"Плитка и сантехника","folder":a}),
    );
    let third = call(
        &app,
        "save_note",
        json!({"title":"Ремонт","body":"Плитка и сантехника","folder":b}),
    );
    let p = call(&app, "global_sort_preview", json!({"scope":"notes"}));
    call(
        &app,
        "global_sort_apply",
        json!({"token":p["token"],"summaries":"archive"}),
    );
    let get = |n: &Value| call(&app, "note", json!({"id":n["id"]}));
    let top = get(&first)["member_of"].clone();
    assert!(top.as_i64().unwrap() > 0);
    assert_eq!(get(&second)["member_of"], top);
    assert_eq!(get(&third)["member_of"], 0);
    assert_eq!(get(&third)["folder"], b);
    let patient = call(
        &app,
        "save_note",
        json!({"title":"Врач","body":"Стоматолог назначил анализы","folder":b}),
    );
    {
        let st = app.store.lock().unwrap();
        st.apply_metadata(
            patient["id"].as_i64().unwrap(),
            patient["updated"].as_i64().unwrap(),
            &json!({"topics":["Здоровье"]}),
        )
        .unwrap();
    }
    let p = call(&app, "global_sort_preview", json!({"scope":"folders"}));
    assert_eq!(p["summaries"], json!([]));
    call(
        &app,
        "global_sort_apply",
        json!({"token":p["token"],"summaries":"archive"}),
    );
    assert_eq!(get(&patient)["folder"], health);
    assert_eq!(get(&first)["member_of"], top);
    assert_eq!(get(&second)["member_of"], top);
}

#[test]
fn deck_edits_and_global_confirmation_reject_stale_membership() {
    let app = App::open_memory(&scratch()).unwrap();
    let top = call(&app, "save_note", json!({"body":"Сводка"}));
    let a = call(&app, "save_note", json!({"body":"Исходник"}));
    let b = call(&app, "save_note", json!({"body":"Ещё исходник"}));
    let t = top["id"].clone();
    let empty = call(&app, "deck_editor", json!({"top":t}));
    call(
        &app,
        "deck_set_members",
        json!({"top":t,"expected":empty["members"],"members":[a["id"]]}),
    );
    let preview = call(&app, "global_sort_preview", json!({"scope":"all"}));
    assert!(dispatch(
        &app,
        "deck_set_members",
        json!({"top":t,"expected":[],"members":[b["id"]]})
    )
    .is_err());
    call(
        &app,
        "deck_set_members",
        json!({"top":t,"expected":[a["id"]],"members":[a["id"],b["id"]]}),
    );
    assert!(dispatch(
        &app,
        "global_sort_apply",
        json!({"token":preview["token"],"summaries":"trash"})
    )
    .is_err());
    call(&app, "deck_remove_member", json!({"top":t,"id":a["id"]}));
    call(&app, "deck_dissolve", json!({"top":t,"trash":true}));
    assert_eq!(call(&app, "note", json!({"id":b["id"]}))["member_of"], 0);
    assert_eq!(call(&app, "trash_list", json!({}))[0][0], t);
}
