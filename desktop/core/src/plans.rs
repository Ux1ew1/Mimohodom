use crate::store::Store;
use anyhow::{anyhow, ensure, Result};
use serde_json::{json, Value};

pub(crate) fn open_deadlines(raw: Option<&str>) -> (bool, Vec<i64>) {
    let parsed = raw.and_then(|raw| serde_json::from_str::<Value>(raw).ok()).unwrap_or_default();
    let mut open = false;
    let mut dates = Vec::new();
    visit_nodes(&parsed["nodes"], &mut |node| {
        if node["d"] == true { return; }
        let checkable = matches!(node["k"].as_str(), Some("step" | "item"));
        open |= checkable;
        if let Some(at) = node["at"].as_i64().filter(|at| *at > 0) {
            if checkable || node["k"] == "time" { dates.push(at); }
        }
    });
    (open, dates)
}

fn visit_nodes(nodes: &Value, visitor: &mut impl FnMut(&Value)) {
    for node in nodes.as_array().into_iter().flatten() {
        visitor(node);
        visit_nodes(&node["c"], visitor);
    }
}

pub(crate) fn complete_all(st: &Store, note: &crate::store::Note) -> Result<()> {
    fn mark(nodes: &mut Value) -> bool {
        let mut changed = false;
        for node in nodes.as_array_mut().into_iter().flatten() {
            if matches!(node["k"].as_str(), Some("step" | "item")) && node["d"] != true {
                node["d"] = json!(true);
                changed = true;
            }
            if let Some(children) = node.get_mut("c") { changed |= mark(children); }
        }
        changed
    }
    let (raw, _) = st.note_details(note.id)?;
    let mut plan: Value = serde_json::from_str(raw.as_deref().filter(|s| !s.is_empty()).unwrap_or("{}"))?;
    if mark(&mut plan["nodes"]) || (note.important && !note.important_done) {
        let (ts, seq) = st.stamp()?;
        st.conn.execute("UPDATE notes SET plan=coalesce(?2,plan),
            important_done=CASE WHEN important=1 THEN 1 ELSE important_done END,
            sync_ts=?3,sync_seq=?4,sync_from='' WHERE id=?1",
            rusqlite::params![note.id,raw.map(|_| plan.to_string()),ts,seq])?;
        if note.important { crate::reminders::on_completion_changed(st,note.id)?; }
    }
    Ok(())
}

pub(crate) fn completed(raw: Option<&str>) -> bool {
    let Some(plan) = raw.and_then(|raw| serde_json::from_str::<Value>(raw).ok()) else {
        return false;
    };
    let mut has_step = false;
    completed_nodes(&plan["nodes"], 1, &mut has_step) && has_step
}

fn completed_nodes(nodes: &Value, depth: usize, has_step: &mut bool) -> bool {
    let Some(nodes) = nodes.as_array() else {
        return false;
    };
    nodes.iter().all(|node| {
        if depth > 3 || !node.is_object() {
            return false;
        }
        if matches!(node["k"].as_str(), Some("step" | "item")) {
            *has_step = true;
            if node["d"].as_bool() != Some(true) {
                return false;
            }
        }
        node.get("c")
            .is_none_or(|children| completed_nodes(children, depth + 1, has_step))
    })
}

pub(crate) fn set_step_done(st: &Store, id: i64, stamp: i64, step: &str, done: bool) -> Result<()> {
    let tx = st.conn.unchecked_transaction()?;
    let note = st.note(id)?.ok_or_else(|| anyhow!("Заметка удалена"))?;
    ensure!(
        note.sync_ts == stamp && st.ai_allowed(id)?,
        "План изменился. Обновите список."
    );
    let (plan, _) = st.note_details(id)?;
    let mut plan: Value = serde_json::from_str(plan.as_deref().unwrap_or(""))?;
    let item = plan
        .get_mut("nodes")
        .and_then(|nodes| find_step(nodes, step, 1))
        .ok_or_else(|| anyhow!("Пункт плана изменился"))?;
    ensure!(
        matches!(item["k"].as_str(), Some("step" | "item")),
        "Этот пункт нельзя отметить"
    );
    if item["d"].as_bool().unwrap_or(false) != done {
        item["d"] = json!(done);
        let (ts, seq) = st.stamp()?;
        tx.execute(
            "UPDATE notes SET plan=?2,sync_ts=?3,sync_seq=?4,sync_from='' WHERE id=?1",
            rusqlite::params![id, plan.to_string(), ts, seq],
        )?;
    }
    tx.commit()?;
    Ok(())
}

fn find_step<'a>(nodes: &'a mut Value, id: &str, depth: usize) -> Option<&'a mut Value> {
    if depth > 3 || id.is_empty() {
        return None;
    }
    for node in nodes.as_array_mut()? {
        if node["id"].as_str() == Some(id) {
            return Some(node);
        }
        if let Some(found) = node
            .get_mut("c")
            .and_then(|children| find_step(children, id, depth + 1))
        {
            return Some(found);
        }
    }
    None
}

pub(crate) fn from_model(raw: &str, checklist: bool) -> Result<Value> {
    let raw = raw.trim();
    let raw = raw
        .strip_prefix("```json")
        .or_else(|| raw.strip_prefix("```"))
        .and_then(|value| value.trim_end().strip_suffix("```"))
        .unwrap_or(raw);
    let parsed: Value =
        serde_json::from_str(raw).map_err(|_| anyhow!("Модель вернула некорректный план"))?;
    let mut count = 0;
    let nodes = model_nodes(&parsed["nodes"], checklist, 1, &mut count);
    ensure!(!nodes.is_empty(), "Модель не предложила пунктов плана");
    Ok(json!({"v":1,"nodes":nodes}))
}

fn model_nodes(rows: &Value, checklist: bool, depth: usize, count: &mut usize) -> Vec<Value> {
    let mut nodes = Vec::new();
    if depth > 3 {
        return nodes;
    }
    for row in rows.as_array().into_iter().flatten() {
        if *count >= 120 {
            break;
        }
        let text: String = row["text"]
            .as_str()
            .unwrap_or("")
            .trim()
            .chars()
            .take(200)
            .collect();
        if text.is_empty() {
            continue;
        }
        *count += 1;
        let kind = if checklist {
            "item"
        } else {
            match row["kind"].as_str() {
                Some(kind @ ("step" | "item" | "time" | "person" | "place" | "note")) => kind,
                _ => "step",
            }
        };
        let mut node = json!({"id":format!("n{count}"),"k":kind,"t":text});
        let who: String = row["who"]
            .as_str()
            .unwrap_or("")
            .trim()
            .chars()
            .take(60)
            .collect();
        if !who.is_empty() {
            node["w"] = json!(who);
        }
        if matches!(kind, "step" | "item" | "time") {
            if let Some(at) = row["at"]
                .as_i64()
                .filter(|v| (1..=253_402_300_799_999).contains(v))
            {
                node["at"] = json!(at);
            }
        }
        let children = model_nodes(&row["children"], checklist, depth + 1, count);
        if !children.is_empty() {
            node["c"] = json!(children);
        }
        nodes.push(node);
    }
    nodes
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn model_draft_validates_shape_and_keeps_source_order() {
        assert!(from_model("not JSON", false).is_err());
        assert!(from_model(r#"{"nodes":[{"text":""}]}"#, false).is_err());
        let plan = from_model(
            r#"{"nodes":[{"text":"Билеты","kind":"place","who":"Ира",
            "at":1900000000000,"done":true,"children":[{"text":"Место"}]},{"text":"Документы"}]}"#,
            true,
        )
        .unwrap();
        assert_eq!(plan["nodes"][0]["k"], "item");
        assert_eq!(plan["nodes"][0]["w"], "Ира");
        assert_eq!(plan["nodes"][0]["at"], 1_900_000_000_000i64);
        assert!(plan["nodes"][0]["d"].is_null());
        assert_eq!(plan["nodes"][0]["c"][0]["id"], "n2");
        assert_eq!(plan["nodes"][1]["id"], "n3");
    }
}
