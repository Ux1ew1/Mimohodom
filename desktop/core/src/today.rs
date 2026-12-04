use crate::{reminders, store::Store};
use anyhow::Result;
use chrono::{Days, NaiveTime, TimeZone};
use serde_json::{json, Value};

pub(crate) fn events<Tz: TimeZone>(st: &Store, from: i64, to: i64, tz: &Tz) -> Result<Vec<Value>> {
    let mut visible = Vec::new();
    for event in reminders::calendar(st, from, to, tz)? {
        if st.ai_allowed(event["id"].as_i64().unwrap_or(0))? {
            visible.push(event);
        }
    }
    let mut plans = st.conn.prepare(
        "SELECT id,title,plan,sync_ts FROM notes WHERE plan<>'' AND coalesce(trashed,0)=0
        AND folder NOT IN (SELECT id FROM folders WHERE incognito=1)",
    )?;
    let rows = plans.query_map([], |r| {
        Ok((
            r.get::<_, i64>(0)?,
            r.get::<_, String>(1)?,
            r.get::<_, String>(2)?,
            r.get::<_, i64>(3)?,
        ))
    })?;
    for row in rows {
        let (id, title, raw, stamp) = row?;
        if let Ok(plan) = serde_json::from_str::<Value>(&raw) {
            add_steps(&mut visible, id, &title, stamp, &plan["nodes"], from, to);
        }
    }
    visible.sort_by_key(|e| e["at"].as_i64());
    Ok(visible)
}

fn add_steps(
    out: &mut Vec<Value>,
    id: i64,
    title: &str,
    stamp: i64,
    nodes: &Value,
    from: i64,
    to: i64,
) {
    for node in nodes.as_array().into_iter().flatten() {
        let at = node["at"].as_i64().unwrap_or(0);
        if matches!(node["k"].as_str(), Some("step" | "item" | "time"))
            && node["d"] != true
            && (from..to).contains(&at)
        {
            let checkable = matches!(node["k"].as_str(), Some("step" | "item"));
            out.push(
                json!({"id":id,"title":title,"at":at,"step":node["t"],"stamp":stamp,
                "stepId": if checkable { &node["id"] } else { &Value::Null }}),
            );
        }
        add_steps(out, id, title, stamp, &node["c"], from, to);
    }
}

pub(crate) fn morning<Tz: TimeZone>(
    st: &Store,
    now: i64,
    tz: &Tz,
) -> Result<Option<(String, String)>> {
    if st.setting("digest.enabled").as_deref() != Some("1") {
        return Ok(None);
    }
    let Some(local) = tz.timestamp_millis_opt(now).single() else {
        return Ok(None);
    };
    let date = local.date_naive();
    let key = date.to_string();
    let time = st
        .setting("digest.time")
        .and_then(|raw| NaiveTime::parse_from_str(&raw, "%H:%M").ok())
        .unwrap_or_else(|| NaiveTime::from_hms_opt(8, 0, 0).unwrap());
    if st.setting("digest.lastDay").is_some_and(|day| day >= key) {
        return Ok(None);
    }
    let Some(due) = reminders::resolve(tz, date.and_time(time)) else {
        return Ok(None);
    };
    if local < due {
        return Ok(None);
    }
    let Some(tomorrow) = date
        .checked_add_days(Days::new(1))
        .and_then(|date| reminders::resolve(tz, date.and_time(NaiveTime::MIN)))
    else {
        return Ok(None);
    };
    let upcoming: Vec<_> = events(st, now, tomorrow.timestamp_millis(), tz)?
        .into_iter()
        .filter(|event| event["importantDone"] != true)
        .collect();
    // Отмечаем и пустой день, чтобы сводка отражала состояние на момент проверки.
    st.set_setting("digest.lastDay", &key)?;
    if upcoming.is_empty() {
        return Ok(None);
    }
    let mut lines = Vec::new();
    for event in upcoming.iter().take(6) {
        let time = tz
            .timestamp_millis_opt(event["at"].as_i64().unwrap_or(0))
            .single()
            .map(|at| at.time().format("%H:%M").to_string())
            .unwrap_or_default();
        let title: String = event["step"]
            .as_str()
            .or_else(|| event["title"].as_str())
            .unwrap_or("")
            .split_whitespace()
            .collect::<Vec<_>>()
            .join(" ")
            .chars()
            .take(80)
            .collect();
        lines.push(format!("{time}  {title}"));
    }
    if upcoming.len() > 6 {
        lines.push(format!("И ещё {}", upcoming.len() - 6));
    }
    Ok(Some(("Сегодня".into(), lines.join("\n"))))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::SaveInput;
    use chrono::FixedOffset;

    #[test]
    fn digest_is_local_and_once_per_day_with_no_notice_for_empty_days() {
        let st = Store::open_memory().unwrap();
        let tz = FixedOffset::east_opt(3 * 3600).unwrap();
        let at = |day, hour, minute| {
            tz.with_ymd_and_hms(2026, 12, day, hour, minute, 0)
                .single()
                .unwrap()
                .timestamp_millis()
        };
        st.set_setting("digest.time", "08:30").unwrap();
        assert!(morning(&st, at(4, 9, 0), &tz).unwrap().is_none());
        assert!(st.setting("digest.lastDay").is_none());
        st.set_setting("digest.enabled", "1").unwrap();
        let folder = st.create_folder("Приватные", false).unwrap();
        st.set_folder_incognito(folder, true).unwrap();
        for (title, reminder, folder) in [
            ("Уже прошло", at(4, 8, 0), None),
            ("Приватное", at(4, 10, 0), Some(folder)),
            ("Встреча", at(4, 12, 0), None),
        ] {
            st.save_note(&SaveInput {
                title: title.into(),
                reminder,
                folder,
                ..Default::default()
            })
            .unwrap();
        }
        let plan =
            json!({"nodes":[{"id":"x","k":"step","t":"Забрать документы","at":at(4, 11, 0)}]})
                .to_string();
        st.save_note_details(
            &SaveInput {
                title: "План".into(),
                ..Default::default()
            },
            Some(&plan),
            None,
        )
        .unwrap();
        assert!(morning(&st, at(4, 8, 29), &tz).unwrap().is_none());
        let (_, body) = morning(&st, at(4, 8, 30), &tz).unwrap().unwrap();
        assert_eq!(body, "11:00  Забрать документы\n12:00  Встреча");
        assert!(morning(&st, at(4, 9, 0), &tz).unwrap().is_none());
        assert!(morning(&st, at(5, 8, 31), &tz).unwrap().is_none());
        assert_eq!(st.setting("digest.lastDay").as_deref(), Some("2026-12-05"));
    }
}
