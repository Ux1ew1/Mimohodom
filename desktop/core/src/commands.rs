use crate::{policy, reminders, store::{now_ms, Note, Store}};
use anyhow::{anyhow, ensure, Result};
use rusqlite::params;
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};

pub const GUIDANCE: &str = "Для запроса переноса в папку или добавления дат верни только [[command]] JSON [[/command]]. Формат {\"kind\":\"folder\",\"folder\":\"Название\",\"notes\":[id]} либо {\"kind\":\"remind\",\"times\":[миллисекунды Unix],\"notes\":[id]}. Только ID из данных. Новая папка разрешена. Пользователь выбирает записи и подтверждает действие.";

pub fn requested(query: &str) -> bool {
    let q = query.to_lowercase();
    let verbs = ["перенеси", "перемести", "разложи", "добавь", "поставь", "установи"];
    verbs.iter().any(|v| q.starts_with(v)) && (q.contains("папк") || q.contains("напомин"))
}

pub fn preview(raw: &str, notes: &[Note], device: &str, now: i64) -> Option<Value> {
    let payload = raw.split_once("[[command]]")?.1.split_once("[[/command]]")?.0;
    let value: Value = serde_json::from_str(payload.trim()).ok()?;
    let kind = value["kind"].as_str()?;
    let folder = value["folder"].as_str().unwrap_or("").trim();
    let mut times = Vec::new();
    match kind {
        "folder" if policy::folder_valid(folder) => (),
        "remind" => {
            for t in value["times"].as_array()? {
                let at = t.as_i64()?;
                if at <= now || at > now + 5*366*86_400_000i64 { return None; }
                times.push(at);
            }
            times.sort_unstable(); times.dedup();
            if times.is_empty() || times.len()>40 { return None; }
        }
        _ => return None,
    }
    let mut seen = HashSet::new();
    let mut rows = Vec::new();
    for id in value["notes"].as_array()? {
        let n = notes.iter().find(|n| Some(n.id)==id.as_i64())?;
        if kind=="remind" && (1..=4).contains(&n.repeat) { return None; }
        if seen.insert(n.id) {
            rows.push(json!({"id":n.id,"uid":n.uid,"title":n.title,"revision":n.sync_ts}));
        }
    }
    if rows.is_empty() { return None; }
    Some(json!({"kind":"desktop_command","origin":device,"action":kind,"folder":folder,"times":times,"rows":rows}))
}

pub fn apply(st: &Store, message: i64, selected: &[i64]) -> Result<()> {
    let tx = st.conn.unchecked_transaction()?;
    let draft = st.message(message)?.ok_or_else(|| anyhow!("Сообщение удалено"))?.draft;
    ensure!(draft["kind"]=="desktop_command" && draft["origin"]==st.device()?.0,"Команда недоступна");
    let rows = draft["rows"].as_array().ok_or_else(|| anyhow!("Повреждён черновик"))?;
    let by_id: HashMap<_,_> = rows.iter().filter_map(|r| Some((r["id"].as_i64()?,r))).collect();
    let selected: HashSet<_> = selected.iter().copied().collect();
    ensure!(!selected.is_empty(),"Выберите заметки");
    let mut undo = Vec::new();
    for id in selected {
        let row = by_id.get(&id).ok_or_else(|| anyhow!("Заметки нет в предпросмотре"))?;
        let n = st.note(id)?.ok_or_else(|| anyhow!("Заметка удалена"))?;
        ensure!(st.ai_allowed(id)? && row["uid"]==n.uid && row["revision"]==n.sync_ts,"Заметка изменилась: {}", n.title);
        let (_, old_times) = st.note_details(id)?;
        let (ts,seq) = st.stamp()?;
        match draft["action"].as_str() {
            Some("folder") => {
                let folder = st.write_folder(draft["folder"].as_str().unwrap_or(""),false)?;
                ensure!(folder>0,"Некорректная папка");
                tx.execute("UPDATE notes SET folder=?1,sync_ts=?2,sync_seq=?3,sync_from='' WHERE id=?4",params![folder,ts,seq,id])?;
            }
            Some("remind") => {
                ensure!(!(1..=4).contains(&n.repeat),"У заметки есть периодическая серия");
                let now = now_ms();
                let mut times: Vec<i64> = serde_json::from_value(draft["times"].clone())?;
                ensure!(!times.is_empty() && times.iter().all(|t| *t>now),"Дата уже прошла");
                if n.reminder>now { times.push(n.reminder); }
                if let Some(raw) = &old_times {
                    if !raw.is_empty() { times.extend(serde_json::from_str::<Vec<i64>>(raw)?.into_iter().filter(|t| *t>now)); }
                }
                times.sort_unstable(); times.dedup();
                ensure!(times.len()<=40,"Больше 40 дат");
                let repeat = if times.len()>1 {5} else {0};
                tx.execute("UPDATE notes SET reminder=?1,repeat_mode=?2,reminder_times=?3,sync_ts=?4,sync_seq=?5,sync_from='' WHERE id=?6",
                    params![times[0],repeat, if repeat==5 {Some(json!(times).to_string())} else {None},ts,seq,id])?;
                reminders::on_deleted(st,id)?;
            }
            _ => return Err(anyhow!("Неизвестная команда")),
        }
        undo.push(json!({"uid":n.uid,"after":ts,"folder":n.folder,"reminder":n.reminder,"repeat":n.repeat,"times":old_times}));
    }
    let log = json!({"kind":"desktop_undo","origin":st.device()?.0,"action":draft["action"],"rows":undo,"until":now_ms()+86_400_000});
    tx.execute("UPDATE messages SET draft=?1 WHERE id=?2", params![log.to_string(),message])?;
    tx.commit()?;
    Ok(())
}

pub fn undo(st: &Store, message: i64) -> Result<()> {
    let tx = st.conn.unchecked_transaction()?;
    let log = st.message(message)?.ok_or_else(|| anyhow!("Сообщение удалено"))?.draft;
    ensure!(log["kind"]=="desktop_undo" && log["origin"]==st.device()?.0 && log["until"].as_i64().unwrap_or(0)>now_ms(),"Отмена недоступна");
    for row in log["rows"].as_array().ok_or_else(|| anyhow!("Повреждён журнал"))? {
        let n = st.note_by_uid(row["uid"].as_str().unwrap_or(""))?.ok_or_else(|| anyhow!("Заметка удалена"))?;
        ensure!(row["after"]==n.sync_ts,"Заметка изменилась: {}",n.title);
        let (ts,seq) = st.stamp()?;
        if log["action"]=="folder" {
            let folder = row["folder"].as_i64().ok_or_else(|| anyhow!("Некорректная папка"))?;
            ensure!(folder==0 || st.folder_exists(folder)?,"Исходная папка удалена");
            tx.execute("UPDATE notes SET folder=?1,sync_ts=?2,sync_seq=?3,sync_from='' WHERE id=?4",params![folder,ts,seq,n.id])?;
        } else {
            tx.execute("UPDATE notes SET reminder=?1,repeat_mode=?2,reminder_times=?3,sync_ts=?4,sync_seq=?5,sync_from='' WHERE id=?6",
                params![row["reminder"].as_i64(),row["repeat"].as_i64(),row["times"].as_str(),ts,seq,n.id])?;
            reminders::on_deleted(st,n.id)?;
        }
    }
    st.dismiss_draft(message)?;
    tx.commit()?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::SaveInput;

    #[test]
    fn select_apply_conflict_and_undo() {
        let st = Store::open_memory().unwrap();
        let note = |title: &str| st.save_note(&SaveInput { title:title.into(), ..Default::default() }).unwrap();
        let a = note("A");
        let b = note("B");
        let c = st.new_chat("Команда").unwrap();
        let raw = format!("[[command]]{}[[/command]]",json!({"kind":"folder","folder":"Работа","notes":[a.id,b.id]}));
        let make = || {
            let d = preview(&raw,&[a.clone(),b.clone()],&st.device().unwrap().0,now_ms()).unwrap();
            st.add_message(c,"assistant","Проверить",&[],Some(&d)).unwrap()
        };
        let first = make();
        let stale = make();
        apply(&st, first, &[a.id]).unwrap();
        assert!(apply(&st,first,&[a.id]).is_err());
        assert!(apply(&st,stale,&[a.id,b.id]).is_err());
        assert_eq!(st.note(b.id).unwrap().unwrap().folder,0);
        assert_ne!(st.note(a.id).unwrap().unwrap().folder,0);
        undo(&st,first).unwrap();
        assert_eq!(st.note(a.id).unwrap().unwrap().folder,0);
        assert!(undo(&st,first).is_err());
    }
}
