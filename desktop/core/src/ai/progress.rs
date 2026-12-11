use crate::store::{now_ms, Message, Note, Store};
use anyhow::{anyhow, ensure, Result};
use chrono::{Local, TimeZone};
use rusqlite::{params, OptionalExtension};
use serde_json::{json, Value};

pub const DAY: i64 = 86_400_000;
const OPTIONS: [&str; 4] = ["Сделано", "В процессе", "Отложить", "Не актуально"];

pub fn start(st: &Store, now: i64, limit: usize) -> Result<usize> {
    let day = Local.timestamp_millis_opt(now).single().unwrap().date_naive().to_string();
    let key = format!("progress.count.{day}");
    let count = st.setting(&key).and_then(|v| v.parse::<usize>().ok()).unwrap_or(0);
    let limit = limit.min(4usize.saturating_sub(count));
    if limit == 0 { return Ok(0); }
    let mut candidates = Vec::new();
    for note in st.notes("", None)? {
        if !st.ai_allowed(note.id)? || note.important_done || !st.attention_allowed(note.id)?
            || st.top_of(note.id) != 0 || note.repeat != 0 {
            continue;
        }
        let next = next_key(&note);
        if st.setting(&next).and_then(|v| v.parse::<i64>().ok()).unwrap_or(0) > now { continue; }
        let (plan, _) = st.note_details(note.id)?;
        let (open, _) = crate::plans::open_deadlines(plan.as_deref());
        if crate::plans::completed(plan.as_deref()) { continue; }
        let kind = st.task_kind(note.id)?;
        if kind == "info" { continue; }
        let near = note.reminder > 0 && note.reminder.abs_diff(now) <= (2 * DAY) as u64;
        let quiet = (open || note.important || matches!(kind.as_str(), "simple" | "event" | "complex"))
            && note.updated <= now - 7 * DAY && note.created >= now - 60 * DAY
            && (note.reminder == 0 || note.reminder > now + 2 * DAY);
        if near || quiet {
            candidates.push((!near, if near { note.reminder.abs_diff(now) as i64 } else { note.updated }, note));
        }
    }
    candidates.sort_by_key(|(quiet, age, note)| (*quiet, *age, note.id));
    let tx = st.conn.unchecked_transaction()?;
    let mut started = 0;
    for (quiet, _, note) in candidates.into_iter().take(limit) {
        let title = display_title(&note.title);
        let question = if quiet { format!("Как продвигается «{title}»?") }
            else if note.reminder <= now { format!("Срок «{title}» прошёл. Как с этим делом?") }
            else { format!("Скоро «{title}» · {}. Как подготовка?", crate::reminders::date_label(note.reminder, &Local)) };
        let chat = st.new_chat(&format!("Как продвигается · {title}"))?;
        st.conn.execute("UPDATE chats SET kind=1,linked_note_uid=?2 WHERE id=?1", params![chat,note.uid])?;
        st.add_message(chat, "assistant", &question, &[source(&note)], Some(&json!({
            "kind":"desktop_progress","uid":note.uid,"phase":"question","options":OPTIONS,"revision":note.sync_ts
        })))?;
        st.set_setting(&next_key(&note), &(now + 3 * DAY).to_string())?;
        started += 1;
    }
    if started > 0 { st.set_setting(&key, &(count + started).to_string())?; }
    tx.commit()?;
    Ok(started)
}

fn next_key(note: &Note) -> String { format!("progress.next.{}", note.uid) }
fn source(note: &Note) -> Value { json!({"id":note.id,"title":note.title}) }
fn display_title(title: &str) -> String {
    title.split_whitespace().collect::<Vec<_>>().join(" ").chars().take(60).collect()
}

fn target(st: &Store, draft: &Value) -> Result<Note> {
    let uid = draft["uid"].as_str().ok_or_else(|| anyhow!("Вопрос недоступен"))?;
    let note = st.note_by_uid(uid)?.ok_or_else(|| anyhow!("Заметка удалена"))?;
    ensure!(st.ai_allowed(note.id)?, "Заметка недоступна");
    Ok(note)
}

fn last(st: &Store, chat: i64) -> Result<Option<Message>> {
    let id = st.conn.query_row("SELECT id FROM messages WHERE chat=?1 ORDER BY created DESC,id DESC LIMIT 1",
        [chat], |r| r.get(0)).optional()?;
    id.map(|id| st.message(id)).transpose().map(Option::flatten)
}

pub fn answer(st: &Store, chat: i64, message: Option<i64>, answer: &str, now: i64) -> Result<bool> {
    let Some(answer) = OPTIONS.iter().find(|option| option.to_lowercase() == answer.trim().to_lowercase()) else {
        ensure!(message.is_none(), "Выберите ответ на вопрос");
        return Ok(false);
    };
    let last = last(st, chat)?;
    let Some(last) = last.filter(|m| m.draft["kind"] == "desktop_progress" && m.draft["phase"] == "question") else {
        ensure!(message.is_none(), "На вопрос уже ответили");
        return Ok(false);
    };
    ensure!(message.is_none_or(|id| id == last.id), "Вопрос изменился");
    let note = target(st, &last.draft)?;
    let tx = st.conn.unchecked_transaction()?;
    let postpone = note.reminder > 0 && note.repeat == 0 && !note.important_done;
    let (next, phase, reply) = match *answer {
        "Сделано" => (i64::MAX, "done", "Отметить задачу выполненной или убрать в корзину?"),
        "Не актуально" => (i64::MAX, "drop", "Убрать заметку в корзину?"),
        "Отложить" if postpone => (now + 7 * DAY, "later", "Перенести напоминание?"),
        "Отложить" => (now + 7 * DAY, "", "Хорошо, спрошу через неделю."),
        _ => (now + 3 * DAY, "", "Хорошо, спрошу через несколько дней."),
    };
    st.dismiss_draft(last.id)?;
    st.add_message(chat, "user", answer, &[], None)?;
    let draft = json!({"kind":"desktop_progress","uid":note.uid,"phase":phase,"revision":note.sync_ts,"reminder":note.reminder});
    st.add_message(chat, "assistant", reply, &[source(&note)], (!phase.is_empty()).then_some(&draft))?;
    st.set_setting(&next_key(&note), &next.to_string())?;
    st.attention_progress(&note, answer, now)?;
    tx.commit()?;
    Ok(true)
}

pub fn action(st: &Store, id: i64, action: &str, title: &str) -> Result<()> {
    let message = st.message(id)?.ok_or_else(|| anyhow!("Карточка устарела"))?;
    let draft = message.draft;
    ensure!(draft["kind"] == "desktop_progress" && last(st, message.chat)?.is_some_and(|m| m.id == id),
        "Карточка устарела");
    let phase = draft["phase"].as_str().unwrap_or("");
    let note = target(st, &draft)?;
    let tx = st.conn.unchecked_transaction()?;
    let mut dismiss = true;
    match (phase, action) {
        ("question", "rename") => {
            let title = title.trim();
            ensure!(!title.is_empty() && title.encode_utf16().count() <= 160 && !title.contains(['\r','\n']), "Укажите название одной строкой");
            ensure!(draft["revision"].as_i64().is_none_or(|stamp| stamp == note.sync_ts), "Заметка изменилась");
            st.rename_note_title(&note, title)?;
            let mut draft = draft;
            let fresh = st.note(note.id)?.ok_or_else(|| anyhow!("Заметка удалена"))?;
            draft["revision"] = json!(fresh.sync_ts);
            let name = display_title(&fresh.title);
            let body = message.body.replacen(&format!("«{}»",display_title(&note.title)),&format!("«{name}»"),1);
            st.conn.execute("UPDATE messages SET draft=?2,sources=?3,body=?4 WHERE id=?1",
                params![id,draft.to_string(),json!([source(&fresh)]).to_string(),body])?;
            st.rename_chat(message.chat,&format!("Как продвигается · {name}"))?;
            dismiss = false;
        }
        ("done" | "drop" | "later", "dismiss") => (),
        ("done" | "drop", "trash") => {
            ensure!(draft["revision"] == note.sync_ts, "Заметка изменилась");
            st.write_trashed(note.id, true, false)?;
        }
        ("done", "complete") => {
            ensure!(draft["revision"] == note.sync_ts, "Заметка изменилась");
            crate::plans::complete_all(st, &note)?;
        }
        ("later", "day" | "week") => {
            ensure!(draft["revision"] == note.sync_ts && draft["reminder"] == note.reminder
                && note.repeat == 0 && note.reminder > 0 && !note.important_done, "Напоминание изменилось");
            let now = now_ms();
            let base = if note.reminder > now { note.reminder } else { now - (now - note.reminder).rem_euclid(DAY) };
            let days = if action == "day" { 1 } else { 7 };
            crate::reminders::write_progress_move(st, &note, base + days * DAY)?;
        }
        _ => return Err(anyhow!("Действие недоступно")),
    }
    if dismiss { st.dismiss_draft(id)?; }
    tx.commit()?;
    Ok(())
}
