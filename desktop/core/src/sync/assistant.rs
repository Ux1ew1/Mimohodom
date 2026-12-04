use super::engine::Record;
use crate::store::Store;
use anyhow::{anyhow, bail, Result};
use rusqlite::{params, OptionalExtension};
use serde_json::{json, Value};

pub const SCHEMA: &str = "
CREATE TABLE phone_offers(
    peer TEXT NOT NULL REFERENCES peers(device) ON DELETE CASCADE,
    uid TEXT NOT NULL, version INTEGER NOT NULL, card TEXT NOT NULL,
    decision TEXT NOT NULL DEFAULT '', request INTEGER NOT NULL DEFAULT 0,
    seq INTEGER NOT NULL DEFAULT 0, error TEXT NOT NULL DEFAULT '',
    PRIMARY KEY(peer,uid));
CREATE INDEX phone_offers_decisions ON phone_offers(peer,seq);";

pub(super) fn collect(
    store: &Store,
    peer: &str,
    since: i64,
    snapshot: i64,
    limit: usize,
) -> Result<Vec<(i64, Record)>> {
    let mut stmt = store.conn.prepare(
        "SELECT uid,decision,request,seq FROM phone_offers
         WHERE peer=?1 AND seq>?2 AND seq<=?3 AND decision<>'' ORDER BY seq LIMIT ?4",
    )?;
    let rows = stmt.query_map(params![peer, since, snapshot, limit as i64 + 1], |row| {
        Ok((
            row.get(3)?,
            Record {
                kind: "assistant_decision".into(),
                uid: row.get(0)?,
                body: row.get(1)?,
                ts: row.get(2)?,
                ..Default::default()
            },
        ))
    })?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
}

pub(super) fn receive(store: &Store, peer: &str, record: &Record) -> Result<bool> {
    let changed = match record.kind.as_str() {
        "assistant_offer" if record.ts > 0 && record.uid.len() <= 34 => {
            let card = if record.deleted {
                ""
            } else {
                record.body.as_str()
            };
            if !record.deleted
                && serde_json::from_str::<Value>(card)
                    .ok()
                    .and_then(|v| v["sources"].as_array().map(|a| !a.is_empty()))
                    != Some(true)
            {
                return Ok(false);
            }
            store.conn.execute(
                "INSERT INTO phone_offers(peer,uid,version,card)
                 SELECT device,?2,?3,?4 FROM peers WHERE device=?1
                 ON CONFLICT(peer,uid) DO UPDATE SET version=excluded.version,card=excluded.card
                 WHERE excluded.version>phone_offers.version",
                params![peer, record.uid, record.ts, card],
            )?
        }
        "assistant_receipt" if !record.deleted => {
            let Ok(body) = serde_json::from_str::<Value>(&record.body) else {
                return Ok(false);
            };
            let (Some(request), Some(error)) = (body["request"].as_i64(), body["error"].as_str())
            else {
                return Ok(false);
            };
            store.conn.execute(
                "UPDATE phone_offers SET decision='',error=?4
                 WHERE peer=?1 AND uid=?2 AND request=?3 AND decision<>''",
                params![peer, record.uid, request, error],
            )?
        }
        _ => return Ok(false),
    };
    Ok(changed != 0)
}

fn resolve_sources(store: &Store, card: &mut Value) -> Result<bool> {
    if let Some(sources) = card["sources"].as_array_mut() {
        for source in sources {
            let note: Option<i64> = store
                .conn
                .query_row(
                    "SELECT id FROM notes WHERE uid=?1",
                    [source["uid"].as_str().unwrap_or("")],
                    |row| row.get(0),
                )
                .optional()?;
            if let Some(id) = note {
                if !store.ai_allowed(id)? {
                    return Ok(false);
                }
                source["id"] = json!(id);
            }
        }
    }
    Ok(true)
}

pub fn cards(store: &Store) -> Result<Vec<Value>> {
    let mut stmt = store.conn.prepare(
        "SELECT o.peer,p.name,o.uid,o.version,o.card,o.decision<>'',o.error
         FROM phone_offers o JOIN peers p ON p.device=o.peer
         WHERE o.card<>'' OR o.decision<>'' OR o.error<>''
         ORDER BY o.version DESC,o.uid",
    )?;
    let mut rows = stmt.query([])?;
    let mut out = Vec::new();
    while let Some(row) = rows.next()? {
        let body: String = row.get(4)?;
        let mut card = if body.is_empty() {
            json!({})
        } else {
            serde_json::from_str(&body)?
        };
        if !resolve_sources(store, &mut card)? {
            continue;
        }
        card["peer"] = json!(row.get::<_, String>(0)?);
        card["device"] = json!(row.get::<_, String>(1)?);
        card["uid"] = json!(row.get::<_, String>(2)?);
        card["version"] = json!(row.get::<_, i64>(3)?);
        card["pending"] = json!(row.get::<_, bool>(5)?);
        card["error"] = json!(row.get::<_, String>(6)?);
        out.push(card);
    }
    Ok(out)
}

pub fn queue(store: &Store, args: &Value) -> Result<()> {
    let field = |key: &str| args[key].as_str().unwrap_or("");
    let peer = field("peer");
    let uid = field("uid");
    let version = args["version"].as_i64().unwrap_or(0);
    let (body, pending): (String, bool) = store
        .conn
        .query_row(
            "SELECT card,decision<>'' FROM phone_offers
         WHERE peer=?1 AND uid=?2 AND version=?3 AND card<>''",
            params![peer, uid, version],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )
        .optional()?
        .ok_or_else(|| anyhow!("Предложение изменилось или уже закрыто"))?;
    if pending {
        bail!("Решение уже ждёт синхронизации");
    }
    let mut card: Value = serde_json::from_str(&body)?;
    if !resolve_sources(store, &mut card)? {
        bail!("Исходные заметки изменились");
    }
    let kind = card["type"].as_str().unwrap_or("");
    let action = field("action");
    let title = field("title").trim();
    let text = field("text").trim();
    let valid = match (kind, action) {
        ("clarify_answered", "edit_answer") => !text.is_empty() && text.encode_utf16().count() <= 300,
        ("clarify_answered", _) => false,
        (_, "dismiss") | ("reminder", "accept") => true,
        ("clarify", "answer") => !text.is_empty() && text.encode_utf16().count() <= 300,
        ("plan", "plan") | ("task" | "group" | "merge" | "link" | "extend", "accept") => {
            !text.is_empty()
        }
        _ => false,
    };
    let decision =
        json!({"version": version, "action": action, "title": title, "text": text}).to_string();
    if !valid || decision.len() > 32768 {
        bail!("Проверьте введённые данные");
    }
    let tx = store.conn.unchecked_transaction()?;
    let (request, seq) = store.stamp()?;
    tx.execute(
        "UPDATE phone_offers SET decision=?3,request=?4,seq=?5,error='' WHERE peer=?1 AND uid=?2",
        params![peer, uid, decision, request, seq],
    )?;
    tx.commit()?;
    Ok(())
}

pub fn clear_error(store: &Store, peer: &str, uid: &str) -> Result<()> {
    store.conn.execute(
        "UPDATE phone_offers SET error='' WHERE peer=?1 AND uid=?2",
        params![peer, uid],
    )?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{store::Peer, sync::engine};

    #[test]
    fn offer_decision_and_receipt_follow_the_paired_phone() -> Result<()> {
        let store = Store::open_memory()?;
        for device in ["phone", "other"] {
            store.save_peer(&Peer {
                device: device.into(),
                name: device.into(),
                platform: "android".into(),
                secret: vec![],
                hosts: vec![],
                sent_seq: 0,
                got_seq: 0,
                last_sync: 0,
            })?;
        }
        let mut offer = Record {
            kind: "assistant_offer".into(),
            uid: "p-1".into(),
            ts: 10,
            body: json!({"type":"clarify","sources":[{"uid":"source","title":"Заметка"}]})
                .to_string(),
            ..Default::default()
        };
        assert_eq!(
            engine::apply(&store, "phone", 0, &[offer.clone()])?.applied,
            1
        );
        assert_eq!(cards(&store)?[0]["device"], "phone");
        let args = json!({"peer":"phone","uid":"p-1","version":10,"action":"answer","text":"Да"});
        queue(&store, &args)?;
        assert!(queue(&store, &args).is_err());
        assert!(engine::collect(&store, 0, "other", 100, false, false)?
            .0
            .is_empty());
        let out = engine::collect(&store, 0, "phone", 100, false, false)?.0;
        assert_eq!(out.len(), 1);
        assert_eq!(out[0].to_wire()["kind"], "assistant_decision");
        assert_eq!(serde_json::from_str::<Value>(&out[0].body)?["text"], "Да");
        offer.ts = 11;
        offer.deleted = true;
        let mut receipt = Record {
            kind: "assistant_receipt".into(),
            uid: "p-1".into(),
            ts: 12,
            body: json!({"request":out[0].ts - 1,"error":""}).to_string(),
            ..Default::default()
        };
        engine::apply(&store, "phone", 0, &[offer, receipt.clone()])?;
        assert_eq!(cards(&store)?[0]["pending"], true);
        receipt.body = json!({"request":out[0].ts,"error":""}).to_string();
        engine::apply(&store, "phone", 0, &[receipt])?;
        assert!(cards(&store)?.is_empty());
        assert!(engine::collect(&store, 0, "phone", 100, false, false)?
            .0
            .is_empty());

        let answered = Record {
            kind: "assistant_offer".into(),
            uid: "a-1".into(),
            ts: 13,
            body: json!({"type":"clarify_answered","answer":"Да","sources":[{"uid":"source","title":"Заметка"}]}).to_string(),
            ..Default::default()
        };
        engine::apply(&store, "phone", 0, &[answered])?;
        assert!(queue(&store, &json!({"peer":"phone","uid":"a-1","version":12,"action":"edit_answer","text":"Нет"})).is_err());
        assert!(queue(&store, &json!({"peer":"phone","uid":"a-1","version":13,"action":"answer","text":"Нет"})).is_err());
        queue(&store, &json!({"peer":"phone","uid":"a-1","version":13,"action":"edit_answer","text":"Нет"}))?;
        let outgoing = engine::collect(&store, 0, "phone", 100, false, false)?.0;
        assert_eq!(outgoing.len(), 1);
        assert_eq!(serde_json::from_str::<Value>(&outgoing[0].body)?["action"], "edit_answer");
        Ok(())
    }
}
