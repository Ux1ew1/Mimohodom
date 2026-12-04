use crate::policy;
use crate::store::{SaveInput, Store};
use anyhow::{anyhow, ensure, Result};
use rusqlite::params;
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};

fn rows<'a>(data: &'a Value, key: &str, limit: usize) -> Result<&'a [Value]> {
    match data.get(key) {
        None => Ok(&[]),
        Some(Value::Array(rows)) if rows.len() <= limit => Ok(rows),
        _ => Err(anyhow!("Некорректный список {key}")),
    }
}

fn number(row: &Value, key: &str, default: i64) -> Result<i64> {
    row.get(key).map(|v| v.as_i64().ok_or_else(|| anyhow!("Некорректное поле {key}"))).unwrap_or(Ok(default))
}

pub fn import(st: &Store, data: &Value) -> Result<Value> {
    ensure!((1..=5).contains(&number(data, "version", 1)?), "Неизвестный формат копии");
    let notes = rows(data, "notes", 10_000)?;
    ensure!(!notes.is_empty(), "В файле нет заметок");
    let tx = st.conn.unchecked_transaction()?;
    let mut folders = HashMap::new();
    for row in rows(data, "folders", 1000)? {
        let id = number(row, "id", 0)?;
        let name = row["name"].as_str().unwrap_or("");
        ensure!(id > 0 && !folders.contains_key(&id) && policy::folder_valid(name), "Некорректная папка");
        folders.insert(id, st.write_folder(name, false)?);
    }
    let mut seen = HashSet::new();
    let mut added = HashMap::new();
    for row in notes {
        let id = number(row, "id", 0)?;
        ensure!(id > 0 && seen.insert(id), "Некорректный или повторный номер заметки");
        let mut input: SaveInput = serde_json::from_value(row.clone())?;
        input.id = None;
        input.images = None;
        input.folder = Some(*folders.get(&input.folder.unwrap_or(0)).unwrap_or(&0));
        let created = number(row, "created", 0)?.max(0);
        let updated = number(row, "updated", created)?.max(0);
        let plan = row["plan"].as_str().unwrap_or("");
        let times = row["reminderTimes"].as_str().unwrap_or("");
        let title = policy::auto_title(&input.title, &input.body);
        if st.conn.query_row("SELECT EXISTS(SELECT 1 FROM notes WHERE title=?1 AND body=?2 AND created=?3
            AND updated=?4 AND folder=?5 AND reminder=?6 AND repeat_mode=?7 AND lead_minutes=?8
            AND coalesce(plan,'')=?9 AND coalesce(reminder_times,'')=?10)",
            params![title,input.body.trim(),created,updated,input.folder,input.reminder,input.repeat,
                if input.reminder>0 {input.lead} else {-1},plan,times], |r| r.get::<_,bool>(0))? { continue; }
        let note = st.write_note(&input, Some(plan), Some(times))?;
        let meta = policy::metadata_base(&note.title, &note.body, created, updated);
        let search = policy::search_text(&meta);
        tx.execute("UPDATE notes SET created=?2,updated=?3,metadata=?4,search_text=?5 WHERE id=?1",
            params![note.id,created,updated,meta.to_string(),search])?;
        st.fts_put(note.id,&note.title,&note.body,&search)?;
        added.insert(id, note.id);
    }
    let members = rows(data, "members", 10_000)?;
    let mut grouped = HashSet::new();
    let mut groups = HashMap::new();
    for group in rows(data, "groups", 10_000)? {
        let old = number(group, "top", 0)?;
        if let Some(&top) = added.get(&old) {
            groups.insert(old, (top, group["expanded"].as_bool().unwrap_or(false)));
        }
    }
    for member in members {
        let old = number(member, "note", 0)?;
        let parent = number(member, "top", 0)?;
        if let (Some(&note), Some(&(top, expanded))) = (added.get(&old), groups.get(&parent)) {
            if groups.contains_key(&old) || !grouped.insert(note) { continue; }
            tx.execute("INSERT OR IGNORE INTO note_groups(top,expanded) VALUES(?1,?2)",params![top,expanded])?;
            tx.execute("INSERT INTO note_members(note,top) VALUES(?1,?2)",params![note,top])?;
        }
    }
    tx.commit()?;
    Ok(json!({"added":added.len(),"duplicates":notes.len()-added.len()}))
}
