use mimo_core::{api::dispatch, app::App};
use serde_json::json;

#[test]
fn import_edit_search_trash_and_restore() {
    let dir = std::env::temp_dir().join(format!("mimo-update-{}", std::process::id()));
    let app = App::open_memory(&dir).unwrap();
    let call = |cmd, args| dispatch(&app, cmd, args).unwrap();
    let start = 1_900_000_000_000i64;
    let times = json!([start,start+3600000]).to_string();
    let plan = json!({"v":1,"nodes":[{"id":"a","k":"step","t":"Купить билет"}]}).to_string();
    let data = json!({"version":4,"folders":[{"id":1,"name":"Личное"}],"notes":[
        {"id":5,"title":"Аэропорт","body":"Регистрация","created":100,"updated":101,"folder":1,
         "repeat":5,"reminder":start,"reminderTimes":times,"plan":plan}
    ]});
    assert_eq!(call("import_backup", data.clone())["added"],1);
    assert_eq!(call("import_backup", data.clone())["duplicates"],1);
    let mut broken = data.clone();
    broken["notes"][0]["body"] = json!("Новая запись");
    broken["notes"].as_array_mut().unwrap().push(json!({"id":5}));
    assert!(dispatch(&app,"import_backup",broken).is_err());
    let exact = call("notes",json!({}));
    assert_eq!(exact.as_array().unwrap().len(),1);
    let id = exact[0]["id"].clone();
    let target = json!({"id":id});
    assert_eq!(call("related_notes",json!({"query":"отпуск"}))[0]["id"],id);
    let range = json!({"from":start,"to":start+7_200_000});
    assert_eq!(call("today",range.clone()).as_array().unwrap().len(),2);
    let n = call("note",target.clone());
    let edit = json!({"id":id,"body":"Регистрация завтра","reminder":start,"repeat":5,"expectedStamp":n["sync_ts"]});
    call("save_note",edit.clone());
    assert!(dispatch(&app,"save_note",edit).is_err());
    assert_eq!(call("note",target.clone())["plan"],plan);
    let chat = call("note_chat",target.clone());
    assert_eq!(call("note_chat",target.clone()),chat);
    call("trash_note",target.clone());
    assert!(call("related_notes",json!({"query":"отпуск"})).as_array().unwrap().is_empty());
    assert!(call("today",range.clone()).as_array().unwrap().is_empty());
    assert_eq!(call("trash_list",json!({}))[0][0],id);
    call("restore_note",target.clone());
    assert_eq!(call("note",target)["reminderTimes"],times);
    assert_eq!(call("today",range).as_array().unwrap().len(),2);
}

#[test]
fn today_completes_only_the_current_step_and_preserves_note_content() {
    let dir = std::env::temp_dir().join(format!("mimo-today-{}", std::process::id()));
    let app = App::open_memory(&dir).unwrap();
    let call = |cmd, args| dispatch(&app, cmd, args).unwrap();
    let day = 1_900_000_000_000i64;
    let raw = json!({"v":1,"nodes":[{"id":"n1","k":"step","t":"Задача","c":[
        {"id":"n2","k":"item","t":"Билет","w":"Ира","at":day},
        {"id":"n3","k":"item","t":"Документы","at":day+1000}]}]}).to_string();
    let note = call("save_note", json!({"body":"Исходный текст", "important":true, "plan":raw}));
    let query = json!({"from":day,"to":day+86_400_000});
    let rows = call("today", query.clone());
    assert_eq!(rows.as_array().unwrap().len(), 2);
    let row = &rows[0];
    let action = json!({"id":row["id"],"stamp":row["stamp"],"step":row["stepId"]});
    call("today_step_done", action.clone());
    assert!(dispatch(&app, "today_step_done", action).is_err());
    let refreshed = call("note", json!({"id":note["id"]}));
    assert_eq!(refreshed["body"], "Исходный текст");
    assert_eq!(refreshed["updated"], note["updated"]);
    assert!(refreshed["sync_seq"].as_i64() > note["sync_seq"].as_i64());
    let plan: serde_json::Value = serde_json::from_str(refreshed["plan"].as_str().unwrap()).unwrap();
    assert_eq!(plan["nodes"][0]["c"][0]["d"], true);
    assert_eq!(plan["nodes"][0]["c"][0]["w"], "Ира");
    assert_eq!(call("today", query)[0]["stepId"], "n3");
}

#[test]
fn today_moves_one_date_and_undo_preserves_later_text_edits() {
    let dir = std::env::temp_dir().join(format!("mimo-move-{}", std::process::id()));
    let app = App::open_memory(&dir).unwrap();
    let call = |cmd, args| dispatch(&app, cmd, args).unwrap();
    let start = 1_900_000_000_000i64;
    let times = json!([start, start+3600_000]).to_string();
    let note = call("save_note", json!({"title":"Билеты","body":"Исходный текст","reminder":start,"repeat":5,"reminderTimes":times}));
    let id = note["id"].clone();
    call("today_move", json!({"id":id,"stamp":note["sync_ts"],"at":start+3600_000,"target":start+7200_000}));
    let last = call("today_last_move", json!({}));
    assert_eq!(last["at"], start + 7200_000);
    let moved = call("note", json!({"id":id}));
    assert_eq!(moved["reminderTimes"], json!([start, start+7200_000]).to_string());
    call("save_note", json!({"id":id,"title":"Билеты","body":"Новый текст","reminder":start,"repeat":5,
        "expectedStamp":moved["sync_ts"]}));
    let undo = json!({"stamp":last["stamp"]});
    call("today_undo_move", undo.clone());
    assert!(dispatch(&app, "today_undo_move", undo).is_err());
    let restored = call("note", json!({"id":id}));
    assert_eq!(restored["reminderTimes"], times);
    assert_eq!(restored["body"], "Новый текст");
}
