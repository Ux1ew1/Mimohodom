//! Сквозная проверка ИИ-чата против локальной заглушки Polza.AI: запрос, ответ, черновик, ошибки,
//! повтор без дубля, заметка по картинке. Платных запросов нет.

use mimo_core::api::dispatch;
use mimo_core::app::App;
use serde_json::{json, Value};
use std::sync::{Arc, Mutex};
use std::time::Duration;

fn temp(name: &str) -> std::path::PathBuf {
    let p = std::env::temp_dir().join(format!("mimo-chat-{}-{}", name, std::process::id()));
    let _ = std::fs::remove_dir_all(&p);
    p
}

/// Заглушка: отвечает на /v1/chat/completions по очереди из `replies`, запоминает тела запросов.
fn fake(replies: Vec<(u16, Value)>) -> (String, Arc<Mutex<Vec<Value>>>) {
    let server = tiny_http::Server::http("127.0.0.1:0").unwrap();
    let base = format!("http://{}/api", server.server_addr().to_ip().unwrap());
    let seen = Arc::new(Mutex::new(Vec::new()));
    let seen2 = seen.clone();
    std::thread::spawn(move || {
        let mut queue = replies.into_iter();
        for mut req in server.incoming_requests() {
            let mut body = String::new();
            let _ = req.as_reader().read_to_string(&mut body);
            let url = req.url().to_string();
            if url.contains("models") {
                let _ = req.respond(tiny_http::Response::from_string(r#"{"data":[{"id":"b/model"},{"id":"a/model"}]}"#));
                continue;
            }
            if url.contains("balance") {
                let _ = req.respond(tiny_http::Response::from_string(r#"{"amount":"12.50","available":"10.00"}"#));
                continue;
            }
            seen2.lock().unwrap().push(serde_json::from_str(&body).unwrap_or(Value::Null));
            let (code, v) = queue.next().unwrap_or((500, json!({})));
            let _ = req.respond(tiny_http::Response::from_string(v.to_string()).with_status_code(code));
        }
    });
    (base, seen)
}

fn reply(text: &str) -> (u16, Value) {
    (200, json!({"choices": [{"message": {"content": text}, "finish_reason": "stop"}], "usage": {"total_tokens": 42, "cost_rub": "0.01"}}))
}

fn wait(app: &Arc<App>) -> Value {
    for _ in 0..200 {
        let st = dispatch(app, "ai_state", json!({})).unwrap();
        if st["state"]["running"] == 0 {
            return st;
        }
        std::thread::sleep(Duration::from_millis(25));
    }
    panic!("ответ не пришёл");
}

fn setup(name: &str, replies: Vec<(u16, Value)>) -> (Arc<App>, Arc<Mutex<Vec<Value>>>) {
    let app = App::open_memory(&temp(name)).unwrap();
    let (base, seen) = fake(replies);
    *app.ai_base.lock().unwrap() = base;
    dispatch(&app, "ai_key_set", json!({"key": "test-key"})).unwrap();
    dispatch(&app, "setting_set", json!({"key": "ai.model", "value": "test/model"})).unwrap();
    (app, seen)
}

#[test]
fn confirmed_commands_create_important_task_and_clear_only_completed_plans() {
    use mimo_core::store::{now_ms, SaveInput};

    let app = App::open_memory(&temp("commands")).unwrap();
    let at = now_ms() + 86_400_000;
    let plan = |done| json!({"v":1,"nodes":[{"id":"s","k":"step","t":"Шаг","d":done,
        "c":[{"id":"i","k":"item","t":"Вложенный шаг","d":true}]}]}).to_string();
    let times = json!([at, at + 86_400_000]).to_string();
    let (a, b, unfinished, private) = {
        let st = app.store.lock().unwrap();
        let note = |title: &str, done, folder| {
            st.save_note_details(&SaveInput { title: title.into(), reminder: at,
                repeat: 5, lead: 25, folder, ..Default::default() }, Some(&plan(done)), Some(&times)).unwrap()
        };
        let folder = st.create_folder("Приватные", false).unwrap();
        st.set_folder_incognito(folder, true).unwrap();
        (note("План А", true, None), note("План Б", true, None),
            note("Незавершённый план", false, None), note("Приватный план", true, Some(folder)))
    };
    let command = |value: Value| reply(&format!("[[command]]{value}[[/command]]"));
    let (base, seen) = fake(vec![
        command(json!({"kind":"create","important":true,"title":"Подать заявление","body":"Приложить копию","deadline":at})),
        command(json!({"kind":"clear_reminders","notes":[a.id,b.id]})),
        command(json!({"kind":"clear_reminders","notes":[unfinished.id]})),
        reply(r#"[[command]]{"kind":"create","deadline":}[[/command]]"#),
    ]);
    *app.ai_base.lock().unwrap() = base;
    dispatch(&app, "ai_key_set", json!({"key":"test-key"})).unwrap();
    dispatch(&app, "setting_set", json!({"key":"ai.model","value":"test/model"})).unwrap();
    let chat = dispatch(&app, "chat_new", json!({})).unwrap();
    let ask = |text| {
        dispatch(&app, "chat_send", json!({"chat":chat,"text":text})).unwrap();
        assert_eq!(wait(&app)["state"]["error"], "");
        dispatch(&app, "chat_messages", json!({"chat":chat})).unwrap()
            .as_array().unwrap().last().unwrap().clone()
    };
    let create = ask("Создай важную задачу подать заявление завтра");
    let create_args = json!({"message":create["id"]});
    assert_eq!(create["draft"]["deadline"], at);
    assert_eq!(app.store.lock().unwrap().count_notes().unwrap(), 4);
    dispatch(&app, "command_apply", create_args.clone()).unwrap();
    assert!(dispatch(&app, "command_apply", create_args.clone()).is_err());
    let made = app.store.lock().unwrap().notes("Подать заявление", None).unwrap().pop().unwrap();
    assert!(made.important);
    assert!(!made.important_done);
    assert_eq!(made.reminder, at);
    assert_eq!(made.body, "Приложить копию");
    dispatch(&app, "command_undo", create_args).unwrap();
    assert!(app.store.lock().unwrap().is_trashed(made.id).unwrap());

    let clear = ask("Сними напоминания у завершённых планов");
    let clear_args = json!({"message":clear["id"]});
    dispatch(&app, "command_select", json!({"message":clear["id"],"selected":[b.id]})).unwrap();
    let messages = dispatch(&app, "chat_messages", json!({"chat":chat})).unwrap();
    assert_eq!(messages.as_array().unwrap().last().unwrap()["draft"]["selected"], json!([b.id]));
    {
        let st = app.store.lock().unwrap();
        st.save_note(&SaveInput { id: Some(a.id), title: a.title.clone(), body: "Новая правка".into(),
            reminder: at, repeat: 5, lead: 25, ..Default::default() }).unwrap();
    }
    dispatch(&app, "command_apply", clear_args.clone()).unwrap();
    {
        let st = app.store.lock().unwrap();
        assert_eq!(st.note(a.id).unwrap().unwrap().reminder, at);
        assert_eq!(st.note(b.id).unwrap().unwrap().reminder, 0);
        assert_eq!(st.note(b.id).unwrap().unwrap().repeat, 0);
        assert_eq!(st.note_details(b.id).unwrap().1, None);
    }
    dispatch(&app, "command_undo", clear_args.clone()).unwrap();
    assert!(dispatch(&app, "command_undo", clear_args).is_err());
    {
        let st = app.store.lock().unwrap();
        let restored = st.note(b.id).unwrap().unwrap();
        assert_eq!((restored.reminder, restored.repeat, restored.lead), (at, 5, 25));
        assert_eq!(st.note_details(b.id).unwrap().1, Some(times));
        assert_eq!(st.note(unfinished.id).unwrap().unwrap().reminder, at);
        assert_eq!(st.note(private.id).unwrap().unwrap().reminder, at);
    }
    assert!(ask("Сними напоминание у незавершённого плана")["draft"].is_null());
    assert!(ask("Создай важную задачу на завтра утром")["draft"].is_null());
    let seen = seen.lock().unwrap();
    let prompt = seen[1]["messages"][0]["content"].as_str().unwrap();
    assert!(prompt.contains("\"plan_completed\":true"));
    assert!(!prompt.contains(&unfinished.title));
    assert!(!prompt.contains(&private.title));
}

#[test]
fn agent_memory_learns_and_syncs_with_sources_and_deletions() {
    use mimo_core::sync::{client, pairing, server};
    use sha2::{Digest, Sha256};

    fn ask(app: &Arc<App>, text: &str) -> i64 {
        let id = dispatch(app, "chat_new", json!({})).unwrap().as_i64().unwrap();
        dispatch(app, "chat_send", json!({"chat": id, "text": text})).unwrap();
        assert_eq!(wait(app)["state"]["error"], "");
        id
    }

    fn proposed(facts: Value) -> (u16, Value) {
        reply(&format!("Понял. [[agent_memory]]{facts}[[/agent_memory]]"))
    }

    fn texts(app: &Arc<App>) -> Vec<String> {
        let state = dispatch(app, "agent_memory", json!({})).unwrap();
        state["facts"].as_array().unwrap().iter()
            .map(|f| f["text"].as_str().unwrap().to_string()).collect()
    }

    let brief = "Я предпочитаю краткие ответы";
    let detailed = "Теперь я предпочитаю подробные ответы";
    let project = "Проект Атлас ведём в Казани";
    let rule = "Обзоры мы всегда пишем по пятницам";
    let back = "Снова хочу краткие ответы";
    let uid = format!("{:x}", Sha256::digest("я предпочитаю краткие ответы".as_bytes()));
    let newer_id = format!("{:x}", Sha256::digest("теперь я предпочитаю подробные ответы".as_bytes()));
    let (a, seen) = setup("memory-a", vec![
        reply("Добрый день."),
        proposed(json!([
            {"category":"preference","text":brief,"note":0,"quote":brief},
            {"category":"project","text":project,"note":1,"quote":project},
            {"category":"rule","text":"Чужая догадка","note":0,"quote":"Этого нет"}
        ])),
        proposed(json!([{"category":"preference","text":detailed,"note":0,"quote":detailed,"replace":uid}])),
        proposed(json!([{"category":"preference","text":brief,"note":0,"quote":back,"replace":newer_id}])),
    ]);
    let (b, _) = setup("memory-b", vec![
        proposed(json!([{"category":"rule","text":rule,"note":0,"quote":rule}])),
    ]);
    assert_eq!(dispatch(&a, "agent_memory", json!({})).unwrap()["enabled"], false);
    ask(&a, "Привет");
    assert!(!seen.lock().unwrap()[0]["messages"][0]["content"].as_str().unwrap().contains("[[agent_memory]]"));

    dispatch(&a, "agent_memory_enable", json!({"on": true})).unwrap();
    let folder = dispatch(&a, "create_folder", json!({"name": "Проекты"})).unwrap();
    let note = dispatch(&a, "save_note", json!({"title": "Атлас", "body": project, "folder":folder})).unwrap();
    assert_eq!(note["id"], 1);
    let learned = ask(&a, brief);
    assert_eq!(texts(&a).len(), 2);
    assert_eq!(dispatch(&a, "chat_messages", json!({"chat": learned})).unwrap()[1]["body"], "Понял.");
    ask(&a, detailed);
    assert!(seen.lock().unwrap()[2]["messages"][0]["content"].as_str().unwrap().contains(brief));
    assert!(!texts(&a).contains(&brief.to_string()));
    ask(&a, back);
    assert!(texts(&a).contains(&brief.to_string()));

    let port = server::start(&a, 0).unwrap();
    let code = pairing::new_code(&a).unwrap();
    let uri = format!("{}&h=127.0.0.1:{port}", code.uri.split("&h=").next().unwrap());
    let peer = pairing::accept_code(&b, &uri).unwrap();
    client::sync_peer(&b, &peer.device).unwrap();
    assert!(texts(&b).is_empty(), "memory disabled on the other device");

    dispatch(&b, "agent_memory_enable", json!({"on": true})).unwrap();
    ask(&b, rule);
    client::sync_peer(&b, &peer.device).unwrap();
    for app in [&a, &b] {
        let entries = texts(app);
        assert_eq!(entries.len(), 3, "{entries:?}");
        assert!(entries.iter().any(|v| v == rule));
        assert!(entries.iter().any(|v| v == brief));
    }

    dispatch(&a, "folder_incognito", json!({"id":folder,"on":true})).unwrap();
    client::sync_peer(&b, &peer.device).unwrap();
    assert!(!texts(&a).contains(&project.to_string()));
    assert!(!texts(&b).contains(&project.to_string()));
    dispatch(&a, "folder_incognito", json!({"id":folder,"on":false})).unwrap();
    client::sync_peer(&b, &peer.device).unwrap();
    assert!(texts(&b).contains(&project.to_string()));

    dispatch(&a, "save_note", json!({"id": note["id"], "title": "Атлас", "body":"Архивный проект"})).unwrap();
    client::sync_peer(&b, &peer.device).unwrap();
    assert!(!texts(&b).contains(&project.to_string()));
    dispatch(&b, "agent_memory_clear", json!({})).unwrap();
    client::sync_peer(&b, &peer.device).unwrap();
    client::sync_peer(&b, &peer.device).unwrap();
    assert!(texts(&a).is_empty() && texts(&b).is_empty());
    server::stop(&a);
}

#[test]
fn chat_answer_draft_and_retry() {
    let (app, seen) = setup(
        "answer",
        vec![
            (402, json!({})),
            reply("Нужна мука [[note:1]]. [[draft]]{\"title\":\"Блины\",\"body\":\"Мука и молоко\",\"metadata\":{\"topics\":[\"кухня\"]}}[[/draft]]"),
        ],
    );
    dispatch(&app, "save_note", json!({"title": "Рецепт блинов", "body": "Мука, молоко, яйца"})).unwrap();
    let chat = dispatch(&app, "chat_new", json!({})).unwrap().as_i64().unwrap();

    // Ошибка оплаты: текст для пользователя, сообщение пользователя сохранено один раз.
    dispatch(&app, "chat_send", json!({"chat": chat, "text": "Что нужно для блинов?"})).unwrap();
    let st = wait(&app);
    assert_eq!(st["state"]["error"], "Недостаточно средств на балансе Polza.AI.");
    assert_eq!(st["state"]["error_chat"].as_i64(), Some(chat));
    // Повтор того же текста не дублирует сообщение.
    dispatch(&app, "chat_send", json!({"chat": chat, "text": "Что нужно для блинов?"})).unwrap();
    let st = wait(&app);
    assert_eq!(st["state"]["error"], "");
    let msgs = dispatch(&app, "chat_messages", json!({"chat": chat})).unwrap();
    let msgs = msgs.as_array().unwrap();
    assert_eq!(msgs.len(), 2, "один вопрос и один ответ: {:?}", msgs);
    assert_eq!(msgs[1]["body"], "Нужна мука [[note:1]].");
    assert_eq!(msgs[1]["sources"], json!([{"id": 1, "title": "Рецепт блинов"}]));
    assert_eq!(msgs[1]["draft"]["title"], "Блины");
    assert!(st["state"]["usage"].as_str().unwrap().contains("42 токенов"));
    // Чат получил название по первому сообщению.
    let chats = dispatch(&app, "chats", json!({})).unwrap();
    assert_eq!(chats[0]["title"], "Что нужно для блинов?");

    // Запрос: системный промпт с заметкой, вопрос последним.
    let req = seen.lock().unwrap().last().cloned().unwrap();
    assert_eq!(req["model"], "test/model");
    let m = req["messages"].as_array().unwrap();
    assert!(m[0]["content"].as_str().unwrap().contains("Рецепт блинов"));
    assert_eq!(m.last().unwrap()["content"], "Что нужно для блинов?");

    // Черновик сохраняется заметкой с подсказками ИИ.
    let note = dispatch(&app, "draft_accept", json!({"message": msgs[1]["id"], "title": "Блины", "body": "Мука и молоко"})).unwrap();
    let found = dispatch(&app, "notes", json!({"query": "кухня"})).unwrap();
    assert_eq!(found[0]["id"], note["id"]);
    assert!(dispatch(&app, "draft_accept", json!({"message": msgs[1]["id"], "title": "Блины", "body": "x"})).is_err());

    // Без ключа отправить нельзя.
    dispatch(&app, "ai_key_set", json!({"key": ""})).unwrap();
    assert!(dispatch(&app, "chat_send", json!({"chat": chat, "text": "ещё"})).is_err());
}

#[test]
fn selected_chat_model_and_fallback_retry_reuse_the_failed_message() {
    let (app, seen) = setup("fallback", vec![(500, json!({})), reply("Готово")]);
    let chat = dispatch(&app, "chat_new", json!({})).unwrap();
    dispatch(&app, "chat_model", json!({"chat":chat,"model":"primary/selected"})).unwrap();
    dispatch(&app, "setting_set", json!({"key":"ai.fallbackModel","value":"backup/selected"})).unwrap();
    dispatch(&app, "setting_set", json!({"key":"ai.maxTokens","value":"0"})).unwrap();
    dispatch(&app, "chat_send", json!({"chat":chat,"text":"Проверка"})).unwrap();
    let failed = wait(&app)["state"]["failed_message"].clone();
    dispatch(&app, "chat_retry", json!({"chat":chat})).unwrap();
    assert_eq!(wait(&app)["state"]["error"], "");

    let messages = dispatch(&app, "chat_messages", json!({"chat":chat})).unwrap();
    assert_eq!(messages.as_array().unwrap().len(), 2);
    assert_eq!(messages[0]["id"], failed);
    assert_eq!(messages[1]["body"], "Готово");
    let requests = seen.lock().unwrap();
    assert_eq!(requests[0]["model"], "primary/selected");
    assert_eq!(requests[1]["model"], "backup/selected");
    assert!(requests.iter().all(|request| request.get("max_tokens").is_none()));
    assert!(dispatch(&app, "chat_retry", json!({"chat":chat})).is_err());
}

#[test]
fn chat_search_and_assistant_reply_in_the_same_thread() {
    let (app, _) = setup("feed", vec![reply("Хороший план")]);
    let own = dispatch(&app, "chat_new", json!({"title":"Личный чат"})).unwrap();
    let note = dispatch(&app, "save_note", json!({"title":"Поездка","body":"Чемодан"})).unwrap();
    let linked = dispatch(&app, "note_chat", json!({"id":note["id"]})).unwrap();
    let helper = app.store.lock().unwrap().new_assistant_chat("Вопрос дня", "Что в планах?", &[]).unwrap();
    app.store.lock().unwrap().add_message(own.as_i64().unwrap(), "user", "Берём ТЕРМОС", &[], None).unwrap();

    let found = dispatch(&app, "chat_search", json!({"query":"термос"})).unwrap();
    assert_eq!(found[0]["id"], own);
    assert_eq!(found[0]["by_note"], false);
    let chats = dispatch(&app, "chats", json!({})).unwrap();
    let find = |id: &Value| chats.as_array().unwrap().iter().find(|c| &c["id"] == id).unwrap();
    assert_eq!(find(&linked)["by_note"], true);
    assert_eq!(find(&json!(helper))["question"], "Что в планах?");

    dispatch(&app, "chat_send", json!({"chat":helper,"text":"Собрать чемодан"})).unwrap();
    assert_eq!(wait(&app)["state"]["error"], "");
    let messages = dispatch(&app, "chat_messages", json!({"chat":helper})).unwrap();
    assert_eq!(messages[1]["body"], "Собрать чемодан");
    let chats = dispatch(&app, "chats", json!({})).unwrap();
    assert!(chats.as_array().unwrap().iter().find(|c| c["id"] == helper).unwrap()["question"].is_null());
}

#[test]
fn image_note_and_models() {
    let (app, seen) = setup(
        "vision",
        vec![reply("{\"title\":\"Чек из магазина\",\"summary\":\"Итого 450 ₽\",\"reminder_at\":null,\"reason\":\"\",\"metadata\":{\"topics\":[\"покупки\"]}}")],
    );
    let models = dispatch(&app, "ai_models", json!({})).unwrap();
    assert_eq!(models, json!(["a/model", "b/model"]));
    let bal = dispatch(&app, "ai_balance", json!({})).unwrap();
    assert_eq!(bal["available"], "10.00");

    let name = dispatch(&app, "image_add", json!({"data": "data:image/jpeg;base64,/9j/AAAA"})).unwrap();
    let chat = dispatch(&app, "chat_new", json!({})).unwrap().as_i64().unwrap();
    dispatch(&app, "chat_send", json!({"chat": chat, "text": "", "images": [name.clone()]})).unwrap();
    let st = wait(&app);
    assert_eq!(st["state"]["error"], "", "{}", st);
    let notes = dispatch(&app, "notes", json!({"query": ""})).unwrap();
    assert_eq!(notes[0]["title"], "Чек из магазина");
    assert_eq!(notes[0]["images"], json!([name.clone()]));
    let msgs = dispatch(&app, "chat_messages", json!({"chat": chat})).unwrap();
    assert!(msgs[0]["body"].as_str().unwrap().ends_with(&format!("[[img:{}]]", name.as_str().unwrap())));
    assert!(msgs[1]["body"].as_str().unwrap().contains("Создана заметка [[note:"));
    // Запрос с картинкой ушёл моделью для картинок по умолчанию.
    let req = seen.lock().unwrap()[0].clone();
    assert_eq!(req["model"], "google/gemini-2.5-flash");
    assert_eq!(req["messages"][1]["content"][1]["type"], "image_url");
    // Картинка чата не удаляется уборкой.
    app.cleanup_images();
    assert!(app.image_path(name.as_str().unwrap()).unwrap().exists());
}
