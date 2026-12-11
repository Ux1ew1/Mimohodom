use crate::store::{Note, Store};
use anyhow::Result;
use rusqlite::params;
use serde_json::Value;

const GAP: i64 = 20 * 3_600_000;
const DAY: i64 = 86_400_000;

impl Store {
    pub(crate) fn attention_enabled(&self) -> bool {
        self.setting("attention.enabled").as_deref() == Some("1")
    }

    pub(crate) fn attention_score(&self, id: i64) -> Result<i64> {
        Ok(self.conn.query_row("SELECT attention FROM notes WHERE id=?1", [id], |r| r.get(0))?)
    }

    pub(crate) fn attention_allowed(&self, id: i64) -> Result<bool> {
        Ok(!self.attention_enabled() || self.attention_score(id)? != 0)
    }

    pub(crate) fn task_kind(&self, id: i64) -> Result<String> {
        Ok(self.conn.query_row("SELECT task_kind FROM notes WHERE id=?1", [id], |r| r.get(0))?)
    }

    pub(crate) fn attention_change(&self, id: i64, delta: i64, gated: bool, now: i64) -> Result<bool> {
        if !self.attention_enabled() || delta == 0 { return Ok(false); }
        let field = if delta > 0 { "attention_at" } else { "attention_down" };
        let changed = self.conn.execute(&format!("UPDATE notes SET
            attention=CASE WHEN attention=0 AND ?2>0 THEN max(2,?2) ELSE min(8,max(0,attention+?2)) END,
            {field}=CASE WHEN ?3 THEN ?4 ELSE {field} END
            WHERE id=?1 AND attention>=0 AND trashed=0 AND (NOT ?3 OR {field}<=?5)"),
            params![id,delta,gated,now,now-GAP])?;
        Ok(changed == 1)
    }

    pub(crate) fn attention_classify(&self, id: i64, kind: &str) -> Result<()> {
        if kind.is_empty() { return Ok(()); }
        let first = self.task_kind(id)?.is_empty();
        self.conn.execute("UPDATE notes SET task_kind=?2 WHERE id=?1", params![id,kind])?;
        if first && self.attention_enabled() {
            let (plan, _) = self.note_details(id)?;
            let bonus = i64::from(kind == "event") + i64::from(kind == "complex" || plan.is_some_and(|p| !p.is_empty()));
            self.conn.execute("UPDATE notes SET attention=min(8,attention+?2) WHERE id=?1 AND attention>=0",
                params![id,bonus])?;
        }
        Ok(())
    }

    pub(crate) fn attention_progress(&self, note: &Note, answer: &str, now: i64) -> Result<()> {
        if !self.attention_enabled() { return Ok(()); }
        let key = format!("attention.later.{}", note.uid);
        match answer {
            "Не актуально" => { self.attention_change(note.id,-2,true,now)?; self.delete_setting(&key)?; }
            "Отложить" if self.setting(&key).is_some() => {
                self.attention_change(note.id,-1,true,now)?;
                self.delete_setting(&key)?;
            }
            "Отложить" => self.set_setting(&key,"1")?,
            _ => { self.attention_change(note.id,1,false,now)?; self.delete_setting(&key)?; }
        }
        Ok(())
    }

    pub(crate) fn attention_sweep(&self, now: i64) -> Result<()> {
        if !self.attention_enabled() { return Ok(()); }
        let week_ago = now - 7 * DAY;
        let tx = self.conn.unchecked_transaction()?;
        self.conn.execute("UPDATE notes SET attention=attention-1,attention_down=?1 WHERE attention>0 AND trashed=0
            AND attention_at<?2 AND attention_down<?2 AND updated<?2 AND created<?2",
            params![now,week_ago])?;
        let questions = {
            let mut query = self.conn.prepare("SELECT id,data FROM manager_proposals
                WHERE state='pending' AND json_valid(data) AND json_extract(data,'$.type')='question' AND created<?1")?;
            let rows = query.query_map([now-3*DAY], |r| Ok((r.get::<_,i64>(0)?,r.get::<_,String>(1)?)))?;
            rows.collect::<rusqlite::Result<Vec<_>>>()?
        };
        for (id, raw) in questions {
            let key = format!("attention.question.{id}");
            let data: Value = serde_json::from_str(&raw)?;
            if let Some(note) = data["sources"][0]["id"].as_i64() {
                if self.setting(&key).is_none() && self.ai_allowed(note)? && self.attention_change(note,-1,true,now)? {
                    self.set_setting(&key,"1")?;
                }
            }
        }
        tx.commit()?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::{now_ms, SaveInput};

    #[test]
    fn attention_is_opt_in_with_separate_gates_and_zero_recovery() {
        let st = Store::open_memory().unwrap();
        let old = st.save_note(&SaveInput { title:"Старая".into(), ..Default::default() }).unwrap();
        st.set_setting("attention.enabled","1").unwrap();
        let now = now_ms();
        let n = st.save_note(&SaveInput { title:"Текущая".into(),reminder:now+DAY,..Default::default() }).unwrap();
        assert_eq!(st.attention_score(old.id).unwrap(),-1);
        assert_eq!(st.attention_score(n.id).unwrap(),6);
        st.attention_classify(n.id,"event").unwrap();
        st.attention_classify(n.id,"complex").unwrap();
        assert_eq!(st.attention_score(n.id).unwrap(),7);
        assert!(st.attention_change(n.id,-8,true,now).unwrap());
        assert!(!st.attention_allowed(n.id).unwrap());
        assert!(!st.attention_change(n.id,-1,true,now).unwrap());
        assert!(st.attention_change(n.id,1,true,now).unwrap());
        assert_eq!(st.attention_score(n.id).unwrap(),2);
        let later = now + 7*DAY + 1000;
        st.attention_sweep(later).unwrap();
        st.attention_sweep(later).unwrap();
        assert_eq!(st.attention_score(n.id).unwrap(),1);
        assert_eq!(st.attention_score(old.id).unwrap(),-1);
    }
}
