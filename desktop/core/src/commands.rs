use crate::{
    plans, policy, reminders,
    store::{now_ms, read_note, Note, SaveInput, Store, NOTE_COLS},
};
use anyhow::{anyhow, ensure, Result};
use chrono::DateTime;
use rusqlite::params;
use serde_json::{json, Value};
use std::collections::HashSet;

pub const GUIDANCE: &str = r#"Верни только [[command]] JSON [[/command]] с одним действием.
folder: {"kind":"folder","folder":"Название","notes":[id]}. Новая папка разрешена.
remind: {"kind":"remind","times":[миллисекунды Unix],"notes":[id]}.
clear_reminders: {"kind":"clear_reminders","notes":[id]}. Только записи с plan_completed=true и действующим расписанием.
create: {"kind":"create","title":"Задача","body":"Описание","important":true,"deadline":"ГГГГ-ММ-ДДTЧЧ:ММ:СС+ЧЧ:ММ"}.
Создавай важную задачу только с определимым будущим сроком в часовом поясе пользователя. При явной дате без времени ставь 09:00.
ID бери только из данных. Пользователь подтверждает предпросмотр. Если данных недостаточно, верни пустой объект."#;

pub fn requested(query: &str) -> Option<&'static str> {
    let q = query.trim().to_lowercase();
    let starts = |verbs: &[&str]| verbs.iter().any(|v| q.starts_with(v));
    if starts(&["сними", "убери", "отмени", "очисти", "удали", "отключи"]) && q.contains("напомин")
    {
        return Some("clear_reminders");
    }
    if starts(&["создай", "запиши", "добавь", "поставь", "заведи"])
        && q.contains("важн")
        && q.contains("задач")
    {
        return Some("create");
    }
    if starts(&[
        "перенеси",
        "перемести",
        "разложи",
        "добавь",
        "поставь",
        "установи",
    ]) {
        if q.contains("папк") {
            return Some("folder");
        }
        if q.contains("напомин") {
            return Some("remind");
        }
    }
    None
}

fn future(at: i64, now: i64) -> bool {
    at > now && at <= now + 5 * 366 * 86_400_000
}

pub(crate) fn completed_candidates(st: &Store) -> Result<Vec<Note>> {
    let mut query = st.conn.prepare(&format!(
        "SELECT {NOTE_COLS},plan FROM notes
        WHERE reminder>0 AND plan IS NOT NULL AND coalesce(trashed,0)=0
        AND folder NOT IN (SELECT id FROM folders WHERE incognito=1) ORDER BY updated DESC"
    ))?;
    let rows = query.query_map([], |row| {
        Ok((read_note(row)?, row.get::<_, String>("plan")?))
    })?;
    let mut candidates = Vec::new();
    for row in rows {
        let (note, plan) = row?;
        if plans::completed(Some(&plan)) {
            candidates.push(note);
            if candidates.len() == 24 {
                break;
            }
        }
    }
    Ok(candidates)
}

pub fn preview(
    st: &Store,
    raw: &str,
    action: &str,
    notes: &[Note],
    now: i64,
) -> Result<Option<Value>> {
    let mut eligible = HashSet::new();
    if action == "clear_reminders" {
        for n in notes.iter().filter(|n| n.reminder > 0) {
            let (plan, _) = st.note_details(n.id)?;
            if plans::completed(plan.as_deref()) {
                eligible.insert(n.id);
            }
        }
    }
    Ok(parse(raw, action, notes, &eligible, &st.device()?.0, now))
}

fn parse(
    raw: &str,
    action: &str,
    notes: &[Note],
    eligible: &HashSet<i64>,
    device: &str,
    now: i64,
) -> Option<Value> {
    let payload = raw
        .split_once("[[command]]")?
        .1
        .split_once("[[/command]]")?
        .0;
    let value: Value = serde_json::from_str(payload.trim()).ok()?;
    let kind = value["kind"].as_str()?;
    if kind != action {
        return None;
    }
    if kind == "create" {
        let title = value["title"].as_str()?.trim();
        let body = value.get("body").map_or(Some(""), Value::as_str)?.trim();
        let deadline = value["deadline"].as_i64().or_else(|| {
            DateTime::parse_from_rfc3339(value["deadline"].as_str()?)
                .ok()
                .map(|t| t.timestamp_millis())
        })?;
        if value["important"] != true
            || title.is_empty()
            || title.contains(['\n', '\r'])
            || title.encode_utf16().count() > 160
            || body.encode_utf16().count() > 24_000
            || !future(deadline, now)
        {
            return None;
        }
        return Some(
            json!({"kind":"desktop_command","origin":device,"action":kind,
            "title":title,"body":body,"deadline":deadline}),
        );
    }
    let folder = value["folder"].as_str().unwrap_or("").trim();
    let mut times = Vec::new();
    match kind {
        "folder" if policy::folder_valid(folder) => (),
        "clear_reminders" => (),
        "remind" => {
            for t in value["times"].as_array()? {
                let at = t.as_i64()?;
                if !future(at, now) {
                    return None;
                }
                times.push(at);
            }
            times.sort_unstable();
            times.dedup();
            if times.is_empty() || times.len() > 40 {
                return None;
            }
        }
        _ => return None,
    }
    let mut seen = HashSet::new();
    let mut rows = Vec::new();
    for id in value["notes"].as_array()? {
        let n = notes.iter().find(|n| Some(n.id) == id.as_i64())?;
        if kind == "remind" && (1..=4).contains(&n.repeat) {
            return None;
        }
        if kind == "clear_reminders" && !eligible.contains(&n.id) {
            return None;
        }
        if seen.insert(n.id) {
            rows.push(json!({"id":n.id,"uid":n.uid,"title":n.title,"revision":n.sync_ts,"reminder":n.reminder}));
        }
    }
    if rows.is_empty() {
        return None;
    }
    Some(
        json!({"kind":"desktop_command","origin":device,"action":kind,"folder":folder,"times":times,"rows":rows}),
    )
}

fn command_draft(st: &Store, message: i64) -> Result<Value> {
    let draft = st
        .message(message)?
        .ok_or_else(|| anyhow!("Сообщение удалено"))?
        .draft;
    ensure!(
        draft["kind"] == "desktop_command" && draft["origin"] == st.device()?.0,
        "Команда недоступна"
    );
    Ok(draft)
}

pub fn select(st: &Store, message: i64, selected: &[i64]) -> Result<()> {
    let mut draft = command_draft(st, message)?;
    let rows = draft["rows"]
        .as_array()
        .ok_or_else(|| anyhow!("Повреждён черновик"))?;
    let allowed: HashSet<_> = rows.iter().filter_map(|row| row["id"].as_i64()).collect();
    ensure!(
        selected.len() <= allowed.len() && selected.iter().all(|id| allowed.contains(id)),
        "Заметки нет в предпросмотре"
    );
    draft["selected"] = json!(selected);
    st.conn.execute(
        "UPDATE messages SET draft=?1 WHERE id=?2",
        params![draft.to_string(), message],
    )?;
    Ok(())
}

pub fn apply(st: &Store, message: i64) -> Result<()> {
    let tx = st.conn.unchecked_transaction()?;
    let draft = command_draft(st, message)?;
    let now = now_ms();
    let mut undo = Vec::new();
    if draft["action"] == "create" {
        let deadline = draft["deadline"]
            .as_i64()
            .filter(|at| future(*at, now))
            .ok_or_else(|| anyhow!("Срок уже прошёл или повреждён"))?;
        let title = draft["title"]
            .as_str()
            .filter(|v| !v.is_empty())
            .ok_or_else(|| anyhow!("В черновике нет названия задачи"))?;
        let body = draft["body"].as_str().unwrap_or("");
        let n = st.write_note(
            &SaveInput {
                title: title.into(),
                body: body.into(),
                reminder: deadline,
                lead: -1,
                ..Default::default()
            },
            None,
            None,
        )?;
        st.write_importance(n.id, Some(true), None, None)?;
        undo.push(json!({"uid":n.uid,"after":n.sync_ts}));
    } else {
        let rows = draft["rows"]
            .as_array()
            .ok_or_else(|| anyhow!("Повреждён черновик"))?;
        let selected = match draft.get("selected") {
            Some(ids) => serde_json::from_value::<HashSet<i64>>(ids.clone())?,
            None => rows.iter().filter_map(|row| row["id"].as_i64()).collect(),
        };
        for row in rows
            .iter()
            .filter(|row| row["id"].as_i64().is_some_and(|id| selected.contains(&id)))
        {
            undo.push(apply_existing(st, &draft, row, now)?);
        }
        ensure!(
            !undo.is_empty() && undo.len() == selected.len(),
            "Выберите заметки из предпросмотра"
        );
    }
    let log = json!({"kind":"desktop_undo","origin":st.device()?.0,"action":draft["action"],"rows":undo,"until":now+86_400_000});
    tx.execute(
        "UPDATE messages SET draft=?1 WHERE id=?2",
        params![log.to_string(), message],
    )?;
    tx.commit()?;
    Ok(())
}

fn apply_existing(st: &Store, draft: &Value, row: &Value, now: i64) -> Result<Value> {
    let id = row["id"]
        .as_i64()
        .ok_or_else(|| anyhow!("Повреждён черновик"))?;
    let n = st.note(id)?.ok_or_else(|| anyhow!("Заметка удалена"))?;
    ensure!(
        st.ai_allowed(id)? && row["uid"] == n.uid && row["revision"] == n.sync_ts,
        "Заметка изменилась: {}",
        n.title
    );
    let (plan, old_times) = st.note_details(id)?;
    let (ts, seq) = st.stamp()?;
    match draft["action"].as_str() {
        Some("folder") => {
            let folder = st.write_folder(draft["folder"].as_str().unwrap_or(""), false)?;
            ensure!(
                st.folder(folder)?.is_some_and(|f| !f.incognito),
                "Папка недоступна"
            );
            st.conn.execute(
                "UPDATE notes SET folder=?1,sync_ts=?2,sync_seq=?3,sync_from='' WHERE id=?4",
                params![folder, ts, seq, id],
            )?;
        }
        Some("remind") => {
            ensure!(
                !(1..=4).contains(&n.repeat),
                "У заметки есть периодическая серия"
            );
            let mut times: Vec<i64> = serde_json::from_value(draft["times"].clone())?;
            ensure!(
                !times.is_empty() && times.iter().all(|t| *t > now),
                "Дата уже прошла"
            );
            if n.reminder > now {
                times.push(n.reminder);
            }
            if let Some(raw) = &old_times {
                if !raw.is_empty() {
                    times.extend(
                        serde_json::from_str::<Vec<i64>>(raw)?
                            .into_iter()
                            .filter(|t| *t > now),
                    );
                }
            }
            times.sort_unstable();
            times.dedup();
            ensure!(times.len() <= 40, "Больше 40 дат");
            let repeat = if times.len() > 1 { 5 } else { 0 };
            st.conn.execute("UPDATE notes SET reminder=?1,repeat_mode=?2,reminder_times=?3,sync_ts=?4,sync_seq=?5,sync_from='' WHERE id=?6",
                    params![times[0],repeat, if repeat==5 {Some(json!(times).to_string())} else {None},ts,seq,id])?;
            reminders::on_deleted(st, id)?;
        }
        Some("clear_reminders") => {
            ensure!(
                n.reminder > 0 && plans::completed(plan.as_deref()),
                "У заметки нет напоминания или план ещё не выполнен: {}",
                n.title
            );
            st.conn.execute("UPDATE notes SET reminder=0,repeat_mode=0,reminder_times=NULL,sync_ts=?1,sync_seq=?2,sync_from='' WHERE id=?3",
                    params![ts,seq,id])?;
            reminders::on_deleted(st, id)?;
        }
        _ => return Err(anyhow!("Неизвестная команда")),
    }
    Ok(
        json!({"uid":n.uid,"after":ts,"folder":n.folder,"reminder":n.reminder,"repeat":n.repeat,"times":old_times}),
    )
}

pub fn undo(st: &Store, message: i64) -> Result<()> {
    let tx = st.conn.unchecked_transaction()?;
    let log = st
        .message(message)?
        .ok_or_else(|| anyhow!("Сообщение удалено"))?
        .draft;
    ensure!(
        log["kind"] == "desktop_undo"
            && log["origin"] == st.device()?.0
            && log["until"].as_i64().unwrap_or(0) > now_ms(),
        "Отмена недоступна"
    );
    for row in log["rows"]
        .as_array()
        .ok_or_else(|| anyhow!("Повреждён журнал"))?
    {
        let n = st
            .note_by_uid(row["uid"].as_str().unwrap_or(""))?
            .ok_or_else(|| anyhow!("Заметка удалена"))?;
        ensure!(
            row["after"] == n.sync_ts && st.ai_allowed(n.id)?,
            "Заметка изменилась: {}",
            n.title
        );
        if log["action"] == "create" {
            st.write_trashed(n.id, true, false)?;
            continue;
        }
        let (ts, seq) = st.stamp()?;
        if log["action"] == "folder" {
            let folder = row["folder"]
                .as_i64()
                .ok_or_else(|| anyhow!("Некорректная папка"))?;
            ensure!(
                folder == 0 || st.folder_exists(folder)?,
                "Исходная папка удалена"
            );
            tx.execute(
                "UPDATE notes SET folder=?1,sync_ts=?2,sync_seq=?3,sync_from='' WHERE id=?4",
                params![folder, ts, seq, n.id],
            )?;
        } else {
            tx.execute("UPDATE notes SET reminder=?1,repeat_mode=?2,reminder_times=?3,sync_ts=?4,sync_seq=?5,sync_from='' WHERE id=?6",
                params![row["reminder"].as_i64(),row["repeat"].as_i64(),row["times"].as_str(),ts,seq,n.id])?;
            reminders::on_deleted(st, n.id)?;
        }
    }
    st.dismiss_draft(message)?;
    tx.commit()?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn select_apply_conflict_and_undo() {
        let st = Store::open_memory().unwrap();
        let note = |title: &str| {
            st.save_note(&SaveInput {
                title: title.into(),
                ..Default::default()
            })
            .unwrap()
        };
        let a = note("A");
        let b = note("B");
        let c = st.new_chat("Команда").unwrap();
        let raw = format!(
            "[[command]]{}[[/command]]",
            json!({"kind":"folder","folder":"Работа","notes":[a.id,b.id]})
        );
        let make = || {
            let d = preview(&st, &raw, "folder", &[a.clone(), b.clone()], now_ms())
                .unwrap()
                .unwrap();
            st.add_message(c, "assistant", "Проверить", &[], Some(&d))
                .unwrap()
        };
        let first = make();
        let stale = make();
        assert!(select(&st, first, &[0]).is_err());
        select(&st, first, &[]).unwrap();
        assert!(apply(&st, first).is_err());
        select(&st, first, &[a.id]).unwrap();
        assert_eq!(st.messages(c).unwrap()[0].draft["selected"], json!([a.id]));
        apply(&st, first).unwrap();
        assert!(apply(&st, first).is_err());
        assert!(apply(&st, stale).is_err());
        assert_eq!(st.note(b.id).unwrap().unwrap().folder, 0);
        assert_ne!(st.note(a.id).unwrap().unwrap().folder, 0);
        undo(&st, first).unwrap();
        assert_eq!(st.note(a.id).unwrap().unwrap().folder, 0);
        assert!(undo(&st, first).is_err());
    }
}
