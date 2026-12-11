//! Хранилище на компьютере: SQLite с теми же понятиями, что в Android `Store`
//! (заметки, папки, поиск), плюс служебные поля синхронизации (см. docs/SYNC.md).

use crate::policy;
use anyhow::{anyhow, Result};
use rand::RngCore;
use rusqlite::{params, Connection, OptionalExtension, Row};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};

pub fn now_ms() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as i64).unwrap_or(0)
}

pub fn random_hex(bytes: usize) -> String {
    let mut buf = vec![0u8; bytes];
    rand::thread_rng().fill_bytes(&mut buf);
    buf.iter().map(|b| format!("{:02x}", b)).collect()
}

/// Постоянный `uid` папки по её имени на момент создания: одноимённые папки сливаются.
pub fn folder_uid(key: &str) -> String {
    let mut h = Sha256::new();
    h.update(format!("folder:{}", key).as_bytes());
    let d = h.finalize();
    d[..16].iter().map(|b| format!("{:02x}", b)).collect()
}

#[derive(Serialize, Clone, Debug, Default, PartialEq)]
pub struct Note {
    pub id: i64,
    pub uid: String,
    pub title: String,
    pub body: String,
    pub created: i64,
    pub updated: i64,
    pub reminder: i64,
    pub repeat: i64,
    pub lead: i64,
    pub images: Vec<String>,
    pub folder: i64,
    pub title_auto: bool,
    pub ai_checked: bool,
    pub metadata: String,
    pub sync_ts: i64,
    pub sync_seq: i64,
    pub important: bool,
    #[serde(rename = "importantDone")]
    pub important_done: bool,
    #[serde(rename = "urgentLead")]
    pub urgent_lead: i64,
}

#[derive(Serialize, Clone, Debug, Default, PartialEq)]
pub struct Folder {
    pub id: i64,
    pub uid: String,
    pub name: String,
    pub key: String,
    pub created: i64,
    pub auto: bool,
    pub incognito: bool,
    pub notes: i64,
    pub sync_ts: i64,
    pub sync_seq: i64,
}

#[derive(Deserialize, Debug, Default)]
pub struct SaveInput {
    pub id: Option<i64>,
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub body: String,
    #[serde(default)]
    pub reminder: i64,
    #[serde(default)]
    pub repeat: i64,
    #[serde(default = "minus_one")]
    pub lead: i64,
    pub images: Option<Vec<String>>,
    pub folder: Option<i64>,
}

fn minus_one() -> i64 {
    -1
}

#[derive(Serialize, Clone, Debug)]
pub struct Peer {
    pub device: String,
    pub name: String,
    pub platform: String,
    pub hosts: Vec<String>,
    pub sent_seq: i64,
    pub got_seq: i64,
    pub last_sync: i64,
    #[serde(skip)]
    pub secret: Vec<u8>,
}

pub(crate) const EDITOR_DRAFT_KEY: &str = "editor.draft";

#[derive(Clone, Copy, Default)]
pub(crate) enum NoteOrder {
    CreatedNewest,
    CreatedOldest,
    #[default]
    Updated,
}

impl NoteOrder {
    pub(crate) fn from_setting(value: &str) -> Self {
        match value {
            "created-newest" => Self::CreatedNewest,
            "created-oldest" => Self::CreatedOldest,
            _ => Self::Updated,
        }
    }

    fn sql(self) -> &'static str {
        match self {
            Self::CreatedNewest => "created DESC,id DESC",
            Self::CreatedOldest => "created ASC,id ASC",
            Self::Updated => "updated DESC,id DESC",
        }
    }

    pub(crate) fn compare(self, a: &Note, b: &Note) -> std::cmp::Ordering {
        match self {
            Self::CreatedNewest => (b.created, b.id).cmp(&(a.created, a.id)),
            Self::CreatedOldest => (a.created, a.id).cmp(&(b.created, b.id)),
            Self::Updated => (b.updated, b.id).cmp(&(a.updated, a.id)),
        }
    }
}

pub struct Store {
    pub conn: Connection,
}

/// Сообщение ИИ-чата. `draft` — черновик заметки или пачка напоминаний (JSON), `null` — нет.
#[derive(Serialize, Clone, Debug, Default)]
pub struct Message {
    pub id: i64,
    pub chat: i64,
    pub role: String,
    pub body: String,
    pub sources: serde_json::Value,
    pub draft: serde_json::Value,
    pub created: i64,
}

#[derive(Serialize, Clone, Debug)]
pub struct Chat {
    pub id: i64,
    pub title: String,
    pub created: i64,
    pub last: i64,
    pub by_note: bool,
    pub by_agent: bool,
    pub question: Option<String>,
    pub progress: Option<Message>,
}


/// Триггеры синхронизации чатов и сообщений (те же правила, что `addChatSync` на Android).
/// Новая строка получает uid, ts и seq; правка названия чата и содержимого сообщения — новые ts и
/// seq (только если seq не менял сам приём записи соседа); удаление чата оставляет надгробие.
/// Удаление сообщений отдельно не передаётся: они уходят вместе с чатом.
const CHAT_TRIGGERS: &str = "
CREATE TRIGGER IF NOT EXISTS chats_sync_ins AFTER INSERT ON chats WHEN new.sync_seq=0 BEGIN
  UPDATE sync_meta SET seq=seq+1, hlc=max(hlc+1, CAST((julianday('now')-2440587.5)*86400000 AS INTEGER)) WHERE id=1;
  UPDATE chats SET uid=CASE WHEN new.uid='' THEN lower(hex(randomblob(16))) ELSE new.uid END,
    sync_ts=(SELECT hlc FROM sync_meta WHERE id=1), sync_seq=(SELECT seq FROM sync_meta WHERE id=1), sync_from=''
    WHERE id=new.id;
END;
CREATE TRIGGER IF NOT EXISTS chats_sync_upd AFTER UPDATE OF title ON chats
  WHEN new.sync_seq=old.sync_seq AND new.title<>old.title BEGIN
  UPDATE sync_meta SET seq=seq+1, hlc=max(hlc+1, CAST((julianday('now')-2440587.5)*86400000 AS INTEGER)) WHERE id=1;
  UPDATE chats SET sync_ts=(SELECT hlc FROM sync_meta WHERE id=1), sync_seq=(SELECT seq FROM sync_meta WHERE id=1),
    sync_from='' WHERE id=new.id;
END;
CREATE TRIGGER IF NOT EXISTS chats_sync_del AFTER DELETE ON chats WHEN old.uid<>'' BEGIN
  UPDATE sync_meta SET seq=seq+1, hlc=max(hlc+1, CAST((julianday('now')-2440587.5)*86400000 AS INTEGER)) WHERE id=1;
  INSERT OR REPLACE INTO tombstones(kind,uid,ts,seq,from_peer)
    VALUES('chat',old.uid,(SELECT hlc FROM sync_meta WHERE id=1),(SELECT seq FROM sync_meta WHERE id=1),'');
END;
CREATE TRIGGER IF NOT EXISTS messages_sync_ins AFTER INSERT ON messages WHEN new.sync_seq=0 BEGIN
  UPDATE sync_meta SET seq=seq+1, hlc=max(hlc+1, CAST((julianday('now')-2440587.5)*86400000 AS INTEGER)) WHERE id=1;
  UPDATE messages SET uid=CASE WHEN new.uid='' THEN lower(hex(randomblob(16))) ELSE new.uid END,
    sync_ts=(SELECT hlc FROM sync_meta WHERE id=1), sync_seq=(SELECT seq FROM sync_meta WHERE id=1), sync_from=''
    WHERE id=new.id;
END;
CREATE TRIGGER IF NOT EXISTS messages_sync_upd AFTER UPDATE OF body,sources,draft ON messages
  WHEN new.sync_seq=old.sync_seq AND (new.body<>old.body OR new.sources<>old.sources OR new.draft<>old.draft) BEGIN
  UPDATE sync_meta SET seq=seq+1, hlc=max(hlc+1, CAST((julianday('now')-2440587.5)*86400000 AS INTEGER)) WHERE id=1;
  UPDATE messages SET sync_ts=(SELECT hlc FROM sync_meta WHERE id=1), sync_seq=(SELECT seq FROM sync_meta WHERE id=1),
    sync_from='' WHERE id=new.id;
END;
";

pub(crate) const NOTE_COLS: &str = "id,uid,title,body,created,updated,reminder,repeat_mode,lead_minutes,image,folder,title_auto,ai_checked,metadata,sync_ts,sync_seq,important,important_done,urgent_lead";

pub(crate) fn read_note(r: &Row) -> rusqlite::Result<Note> {
    Ok(Note {
        id: r.get(0)?,
        uid: r.get(1)?,
        title: r.get(2)?,
        body: r.get(3)?,
        created: r.get(4)?,
        updated: r.get(5)?,
        reminder: r.get(6)?,
        repeat: r.get(7)?,
        lead: r.get(8)?,
        images: policy::image_parse(&r.get::<_, String>(9)?),
        folder: r.get(10)?,
        title_auto: r.get::<_, i64>(11)? == 1,
        ai_checked: r.get::<_, i64>(12)? != 0,
        metadata: r.get(13)?,
        sync_ts: r.get(14)?,
        sync_seq: r.get(15)?,
        important: r.get(16)?,
        important_done: r.get(17)?,
        urgent_lead: r.get(18)?,
    })
}

const FOLDER_COLS: &str = "f.id,f.uid,f.name,f.key,f.created,f.auto,(SELECT count(*) FROM notes n WHERE n.folder=f.id AND coalesce(n.trashed,0)=0),f.sync_ts,f.sync_seq,f.incognito";

fn read_folder(r: &Row) -> rusqlite::Result<Folder> {
    Ok(Folder {
        id: r.get(0)?,
        uid: r.get(1)?,
        name: r.get(2)?,
        key: r.get(3)?,
        created: r.get(4)?,
        auto: r.get::<_, i64>(5)? == 1,
        notes: r.get(6)?,
        sync_ts: r.get(7)?,
        sync_seq: r.get(8)?,
        incognito: r.get::<_, i64>(9)? != 0,
    })
}

impl Store {
    pub fn open(path: &Path) -> Result<Store> {
        let conn = Connection::open(path)?;
        conn.execute_batch("PRAGMA journal_mode=WAL; PRAGMA foreign_keys=ON; PRAGMA busy_timeout=5000;")?;
        let s = Store { conn };
        s.migrate()?;
        s.track_privacy_changes()?;
        Ok(s)
    }

    pub fn open_memory() -> Result<Store> {
        let conn = Connection::open_in_memory()?;
        conn.execute_batch("PRAGMA foreign_keys=ON;")?;
        let s = Store { conn };
        s.migrate()?;
        s.track_privacy_changes()?;
        Ok(s)
    }

    fn track_privacy_changes(&self) -> Result<()> {
        self.conn.execute_batch(
            "CREATE TEMP TABLE privacy_revision (revision INTEGER NOT NULL);
             INSERT INTO privacy_revision VALUES (0);
             CREATE TEMP TRIGGER privacy_folder_update AFTER UPDATE OF incognito ON main.folders
             WHEN old.incognito <> new.incognito BEGIN
                 UPDATE privacy_revision SET revision=revision+1;
             END;
             CREATE TEMP TRIGGER privacy_folder_insert AFTER INSERT ON main.folders
             WHEN new.incognito=1 BEGIN
                 UPDATE privacy_revision SET revision=revision+1;
             END;
             CREATE TEMP TRIGGER privacy_folder_delete AFTER DELETE ON main.folders
             WHEN old.incognito=1 BEGIN
                 UPDATE privacy_revision SET revision=revision+1;
             END;
             CREATE TEMP TRIGGER privacy_note_move AFTER UPDATE OF folder ON main.notes
             WHEN old.folder<>new.folder AND EXISTS(
                 SELECT 1 FROM folders WHERE incognito=1 AND id IN (old.folder,new.folder))
             BEGIN
                 UPDATE privacy_revision SET revision=revision+1;
             END;",
        )?;
        Ok(())
    }

    pub(crate) fn privacy_revision(&self) -> Result<i64> {
        Ok(self.conn.query_row("SELECT revision FROM privacy_revision", [], |r| r.get(0))?)
    }

    pub(crate) fn require_privacy_revision(&self, revision: i64) -> Result<()> {
        anyhow::ensure!(self.privacy_revision()? == revision,
            "Режим инкогнито изменился во время запроса. Повторите запрос.");
        Ok(())
    }

    fn migrate(&self) -> Result<()> {
        let version: i64 = self.conn.query_row("PRAGMA user_version", [], |r| r.get(0))?;
        if version < 1 {
            self.conn.execute_batch(
                "CREATE TABLE notes(
                   id INTEGER PRIMARY KEY AUTOINCREMENT, uid TEXT NOT NULL UNIQUE,
                   title TEXT NOT NULL, body TEXT NOT NULL,
                   created INTEGER NOT NULL, updated INTEGER NOT NULL,
                   reminder INTEGER NOT NULL DEFAULT 0, repeat_mode INTEGER NOT NULL DEFAULT 0,
                   lead_minutes INTEGER NOT NULL DEFAULT -1, image TEXT NOT NULL DEFAULT '',
                   folder INTEGER NOT NULL DEFAULT 0, title_auto INTEGER NOT NULL DEFAULT 0,
                   ai_checked INTEGER NOT NULL DEFAULT 0, metadata TEXT NOT NULL DEFAULT '{}',
                   search_text TEXT NOT NULL DEFAULT '',
                   sync_ts INTEGER NOT NULL DEFAULT 0, sync_seq INTEGER NOT NULL DEFAULT 0,
                   sync_from TEXT NOT NULL DEFAULT '');
                 CREATE INDEX notes_updated ON notes(updated DESC);
                 CREATE INDEX notes_folder ON notes(folder, updated DESC);
                 CREATE INDEX notes_seq ON notes(sync_seq);
                 CREATE TABLE folders(
                   id INTEGER PRIMARY KEY AUTOINCREMENT, uid TEXT NOT NULL UNIQUE,
                   name TEXT NOT NULL, key TEXT NOT NULL UNIQUE, created INTEGER NOT NULL,
                   auto INTEGER NOT NULL DEFAULT 0,
                   sync_ts INTEGER NOT NULL DEFAULT 0, sync_seq INTEGER NOT NULL DEFAULT 0,
                   sync_from TEXT NOT NULL DEFAULT '');
                 CREATE TABLE tombstones(
                   kind TEXT NOT NULL, uid TEXT NOT NULL, ts INTEGER NOT NULL, seq INTEGER NOT NULL,
                   from_peer TEXT NOT NULL DEFAULT '', PRIMARY KEY(kind, uid));
                 CREATE INDEX tombstones_seq ON tombstones(seq);
                 CREATE TABLE sync_meta(
                   id INTEGER PRIMARY KEY CHECK(id=1), hlc INTEGER NOT NULL, seq INTEGER NOT NULL,
                   device TEXT NOT NULL, name TEXT NOT NULL);
                 CREATE TABLE peers(
                   device TEXT PRIMARY KEY, name TEXT NOT NULL, platform TEXT NOT NULL DEFAULT '',
                   secret BLOB NOT NULL, hosts TEXT NOT NULL DEFAULT '[]',
                   sent_seq INTEGER NOT NULL DEFAULT 0, got_seq INTEGER NOT NULL DEFAULT 0,
                   last_sync INTEGER NOT NULL DEFAULT 0);
                 CREATE TABLE settings(k TEXT PRIMARY KEY, v TEXT NOT NULL);
                 CREATE VIRTUAL TABLE notes_fts USING fts5(title, body, metadata, tokenize='unicode61');
                 PRAGMA user_version=1;",
            )?;
            self.conn.execute(
                "INSERT INTO sync_meta(id,hlc,seq,device,name) VALUES(1,?1,0,?2,?3)",
                params![now_ms(), random_hex(16), default_device_name()],
            )?;
        }
        if version < 2 {
            // Этап 2: ИИ-чат. Чаты пока живут только на этом устройстве и не синхронизируются.
            self.conn.execute_batch(
                "CREATE TABLE IF NOT EXISTS chats(
                   id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, created INTEGER NOT NULL);
                 CREATE TABLE IF NOT EXISTS messages(
                   id INTEGER PRIMARY KEY AUTOINCREMENT,
                   chat INTEGER NOT NULL REFERENCES chats(id) ON DELETE CASCADE,
                   role TEXT NOT NULL, body TEXT NOT NULL, sources TEXT NOT NULL DEFAULT '[]',
                   draft TEXT NOT NULL DEFAULT '', created INTEGER NOT NULL);
                 CREATE INDEX IF NOT EXISTS messages_chat ON messages(chat, id);
                 CREATE TABLE IF NOT EXISTS cache(
                   cache_key TEXT PRIMARY KEY, body TEXT NOT NULL, created INTEGER NOT NULL);
                 PRAGMA user_version=2;",
            )?;
        }
        if version < 3 {
            // Этап 2, часть 2: фоновый помощник. Всё это живёт только на этом устройстве:
            // предложения напоминаний, очередь проверки, предложения менеджера, стопки, история.
            self.conn.execute_batch(
                "ALTER TABLE notes ADD COLUMN suggestion INTEGER NOT NULL DEFAULT 0;
                 ALTER TABLE notes ADD COLUMN suggestion_reason TEXT NOT NULL DEFAULT '';
                 ALTER TABLE notes ADD COLUMN ai_failed INTEGER NOT NULL DEFAULT 0;
                 ALTER TABLE chats ADD COLUMN kind INTEGER NOT NULL DEFAULT 0;
                 CREATE TABLE IF NOT EXISTS manager_review(
                   note INTEGER PRIMARY KEY REFERENCES notes(id) ON DELETE CASCADE,
                   revision TEXT NOT NULL, attempted INTEGER NOT NULL, failed INTEGER NOT NULL DEFAULT 1);
                 CREATE TABLE IF NOT EXISTS manager_proposals(
                   id INTEGER PRIMARY KEY AUTOINCREMENT, identity TEXT NOT NULL UNIQUE, data TEXT NOT NULL,
                   state TEXT NOT NULL DEFAULT 'pending', created INTEGER NOT NULL, result INTEGER);
                 CREATE TABLE IF NOT EXISTS note_groups(
                   top INTEGER PRIMARY KEY REFERENCES notes(id) ON DELETE CASCADE,
                   expanded INTEGER NOT NULL DEFAULT 0);
                 CREATE TABLE IF NOT EXISTS note_members(
                   note INTEGER PRIMARY KEY REFERENCES notes(id) ON DELETE CASCADE,
                   top INTEGER NOT NULL REFERENCES note_groups(top) ON DELETE CASCADE);
                 CREATE TABLE IF NOT EXISTS review_log(
                   id INTEGER PRIMARY KEY AUTOINCREMENT, time INTEGER NOT NULL, text TEXT NOT NULL);
                 PRAGMA user_version=3;",
            )?;
        }
        if version < 4 {
            // Этап 2, часть 4: синхронизация чатов, сообщений и стопок (docs/SYNC.md). У чатов и
            // сообщений — постоянный uid, время и номер изменения; всё остальное ведут триггеры,
            // поэтому любой путь записи (чат, помощник) учитывается без правок кода.
            let tx = self.conn.unchecked_transaction()?;
            self.conn.execute_batch(
                "ALTER TABLE chats ADD COLUMN uid TEXT NOT NULL DEFAULT '';
                 ALTER TABLE chats ADD COLUMN sync_ts INTEGER NOT NULL DEFAULT 0;
                 ALTER TABLE chats ADD COLUMN sync_seq INTEGER NOT NULL DEFAULT 0;
                 ALTER TABLE chats ADD COLUMN sync_from TEXT NOT NULL DEFAULT '';
                 ALTER TABLE messages ADD COLUMN uid TEXT NOT NULL DEFAULT '';
                 ALTER TABLE messages ADD COLUMN sync_ts INTEGER NOT NULL DEFAULT 0;
                 ALTER TABLE messages ADD COLUMN sync_seq INTEGER NOT NULL DEFAULT 0;
                 ALTER TABLE messages ADD COLUMN sync_from TEXT NOT NULL DEFAULT '';
                 CREATE INDEX IF NOT EXISTS chats_seq ON chats(sync_seq);
                 CREATE INDEX IF NOT EXISTS messages_seq ON messages(sync_seq);
                 CREATE TABLE IF NOT EXISTS stack_sync(
                   top TEXT PRIMARY KEY, members TEXT NOT NULL, ts INTEGER NOT NULL, seq INTEGER NOT NULL,
                   from_peer TEXT NOT NULL DEFAULT '', deleted INTEGER NOT NULL DEFAULT 0);
                 CREATE INDEX IF NOT EXISTS stack_sync_seq ON stack_sync(seq);
                 UPDATE chats SET uid=lower(hex(randomblob(16))), sync_ts=created,
                   sync_seq=(SELECT seq FROM sync_meta WHERE id=1)+id WHERE uid='';
                 UPDATE messages SET uid=lower(hex(randomblob(16))), sync_ts=created,
                   sync_seq=(SELECT seq FROM sync_meta WHERE id=1)+(SELECT ifnull(max(id),0) FROM chats)+id
                   WHERE uid='';
                 UPDATE sync_meta SET
                   seq=max(seq,(SELECT ifnull(max(sync_seq),0) FROM chats),(SELECT ifnull(max(sync_seq),0) FROM messages)),
                   hlc=max(hlc,(SELECT ifnull(max(sync_ts),0) FROM chats),(SELECT ifnull(max(sync_ts),0) FROM messages))
                   WHERE id=1;",
            )?;
            self.conn.execute_batch(CHAT_TRIGGERS)?;
            self.conn.execute_batch("PRAGMA user_version=4;")?;
            tx.commit()?;
        }
        if version < 5 {
            let tx = self.conn.unchecked_transaction()?;
            self.conn.execute_batch(
                "ALTER TABLE folders ADD COLUMN incognito INTEGER NOT NULL DEFAULT 0;
                 ALTER TABLE chats ADD COLUMN linked_note_uid TEXT NOT NULL DEFAULT '';
                 PRAGMA user_version=5;",
            )?;
            tx.commit()?;
        }
        if version < 6 {
            let tx = self.conn.unchecked_transaction()?;
            let has_trash = self.conn.query_row(
                "SELECT EXISTS(SELECT 1 FROM pragma_table_info('notes') WHERE name='trashed')",
                [], |row| row.get::<_, bool>(0))?;
            if !has_trash {
                self.conn.execute_batch("ALTER TABLE notes ADD COLUMN trashed INTEGER;")?;
            }
            self.conn.execute_batch(crate::ai::memory::SCHEMA)?;
            self.conn.execute_batch("PRAGMA user_version=6;")?;
            tx.commit()?;
        }
        if version < 7 {
            let tx = self.conn.unchecked_transaction()?;
            tx.execute_batch("ALTER TABLE notes ADD COLUMN suggestion_times TEXT;
                              ALTER TABLE notes ADD COLUMN plan TEXT;
                              ALTER TABLE notes ADD COLUMN reminder_times TEXT;
                              PRAGMA user_version=7;")?;
            tx.commit()?;
        }
        if version < 8 {
            let tx = self.conn.unchecked_transaction()?;
            tx.execute_batch(crate::sync::assistant::SCHEMA)?;
            tx.execute_batch("PRAGMA user_version=8;")?;
            tx.commit()?;
        }
        if version < 9 {
            let tx = self.conn.unchecked_transaction()?;
            tx.execute_batch(
                "ALTER TABLE notes ADD COLUMN important INTEGER NOT NULL DEFAULT 0;
                 ALTER TABLE notes ADD COLUMN important_done INTEGER NOT NULL DEFAULT 0;
                 ALTER TABLE notes ADD COLUMN urgent_lead INTEGER NOT NULL DEFAULT -1;
                 PRAGMA user_version=9;",
            )?;
            tx.commit()?;
        }
        if version < 10 {
            let tx = self.conn.unchecked_transaction()?;
            tx.execute_batch(crate::semantic::SCHEMA)?;
            tx.execute_batch("PRAGMA user_version=10;")?;
            tx.commit()?;
        }
        if version < 11 {
            let tx = self.conn.unchecked_transaction()?;
            tx.execute_batch("ALTER TABLE notes ADD COLUMN attention INTEGER NOT NULL DEFAULT -1;
                ALTER TABLE notes ADD COLUMN attention_at INTEGER NOT NULL DEFAULT 0;
                ALTER TABLE notes ADD COLUMN attention_down INTEGER NOT NULL DEFAULT 0;
                ALTER TABLE notes ADD COLUMN task_kind TEXT NOT NULL DEFAULT '';
                PRAGMA user_version=11;")?;
            tx.commit()?;
        }
        Ok(())
    }

    pub fn note_details(&self, id: i64) -> Result<(Option<String>, Option<String>)> {
        Ok(self.conn.query_row("SELECT plan,reminder_times FROM notes WHERE id=?1", [id],
            |r| Ok((r.get(0)?, r.get(1)?)))?)
    }

    // ---------- служебное ----------

    pub fn device(&self) -> Result<(String, String)> {
        Ok(self.conn.query_row("SELECT device,name FROM sync_meta WHERE id=1", [], |r| {
            Ok((r.get(0)?, r.get(1)?))
        })?)
    }

    pub fn set_device_name(&self, name: &str) -> Result<()> {
        let n = name.trim();
        if n.is_empty() {
            return Ok(());
        }
        self.conn.execute("UPDATE sync_meta SET name=?1 WHERE id=1", params![n])?;
        Ok(())
    }

    pub fn current_seq(&self) -> Result<i64> {
        Ok(self.conn.query_row("SELECT seq FROM sync_meta WHERE id=1", [], |r| r.get(0))?)
    }

    /// Новые (ts, seq) для локального изменения.
    pub fn stamp(&self) -> Result<(i64, i64)> {
        self.conn.execute(
            "UPDATE sync_meta SET seq=seq+1, hlc=max(hlc+1, ?1) WHERE id=1",
            params![now_ms()],
        )?;
        Ok(self.conn.query_row("SELECT hlc,seq FROM sync_meta WHERE id=1", [], |r| {
            Ok((r.get(0)?, r.get(1)?))
        })?)
    }

    /// Новый seq для записи, принятой от соседа; `ts` соседа запоминается в часах.
    pub fn stamp_remote(&self, remote_ts: i64) -> Result<i64> {
        self.conn.execute(
            "UPDATE sync_meta SET seq=seq+1, hlc=max(hlc, ?1) WHERE id=1",
            params![remote_ts],
        )?;
        Ok(self.current_seq()?)
    }

    pub fn setting(&self, key: &str) -> Option<String> {
        self.conn
            .query_row("SELECT v FROM settings WHERE k=?1", params![key], |r| r.get(0))
            .optional()
            .ok()
            .flatten()
    }

    pub fn set_setting(&self, key: &str, value: &str) -> Result<()> {
        self.conn.execute(
            "INSERT INTO settings(k,v) VALUES(?1,?2) ON CONFLICT(k) DO UPDATE SET v=excluded.v",
            params![key, value],
        )?;
        Ok(())
    }

    pub fn delete_setting(&self, key: &str) -> Result<()> {
        self.conn.execute("DELETE FROM settings WHERE k=?1", params![key])?;
        Ok(())
    }

    /// Все настройки, чьё имя начинается с `prefix` (для напоминаний: по одной записи на заметку).
    pub fn settings_with_prefix(&self, prefix: &str) -> Result<Vec<(String, String)>> {
        let mut st = self.conn.prepare("SELECT k,v FROM settings WHERE substr(k,1,?2)=?1 ORDER BY k")?;
        let rows = st.query_map(params![prefix, prefix.chars().count() as i64], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))?;
        Ok(rows.collect::<std::result::Result<Vec<_>, _>>()?)
    }

    // ---------- напоминания ----------

    /// Заметки, у которых напоминание ещё может сработать: время не раньше `min` либо серия (её время
    /// всегда передвигается вперёд).
    pub fn reminder_notes(&self, min: i64) -> Result<Vec<Note>> {
        let mut st = self.conn.prepare(&format!(
            "SELECT {} FROM notes WHERE coalesce(trashed,0)=0 AND important_done=0 AND reminder>0 AND (reminder>=?1 OR repeat_mode<>0) ORDER BY reminder",
            NOTE_COLS
        ))?;
        let rows = st.query_map(params![min], read_note)?;
        Ok(rows.collect::<std::result::Result<Vec<_>, _>>()?)
    }

    /// Заметки с напоминанием, которые могут попасть в окно `[from, to)` календаря: одиночные по времени,
    /// серии — все, чьё ближайшее время не позже конца окна.
    pub fn calendar_notes(&self, from: i64, to: i64) -> Result<Vec<Note>> {
        let mut st = self.conn.prepare(&format!(
            "SELECT {} FROM notes WHERE coalesce(trashed,0)=0 AND reminder>0 AND ((reminder>=?1 AND reminder<?2) OR (repeat_mode<>0 AND reminder<?2)) ORDER BY reminder",
            NOTE_COLS
        ))?;
        let rows = st.query_map(params![from, to], read_note)?;
        Ok(rows.collect::<std::result::Result<Vec<_>, _>>()?)
    }

    /// Передвигает время напоминания серии, не считая это правкой для синхронизации (как на телефоне:
    /// каждое устройство само переносит серию, поэтому конфликтов правок не возникает).
    pub fn advance_reminder(&self, id: i64, expected: i64, next: i64) -> Result<bool> {
        let n = self.conn.execute("UPDATE notes SET reminder=?3 WHERE id=?1 AND reminder=?2", params![id, expected, next])?;
        Ok(n == 1)
    }

    pub(crate) fn write_importance(&self, id: i64, important: Option<bool>, done: Option<bool>, lead: Option<i64>) -> Result<()> {
        self.conn.execute(
            "UPDATE notes SET important=coalesce(?2,important),
             important_done=CASE WHEN coalesce(?2,important)=0 THEN 0 ELSE coalesce(?3,important_done) END,
             urgent_lead=coalesce(?4,urgent_lead) WHERE id=?1",
            params![id, important, done, lead.map(crate::reminders::clean_urgent_lead)],
        )?;
        Ok(())
    }

    pub fn set_important_done(&self, id: i64, expected: i64, done: bool) -> Result<()> {
        let tx = self.conn.unchecked_transaction()?;
        let note = self.note(id)?.ok_or_else(|| anyhow!("Заметка удалена"))?;
        anyhow::ensure!(!self.is_trashed(id)? && note.important && note.sync_ts == expected,
            "Задача изменилась. Откройте её заново.");
        if note.important_done != done {
            let (ts, seq) = self.stamp()?;
            tx.execute("UPDATE notes SET important_done=?2,sync_ts=?3,sync_seq=?4,sync_from='' WHERE id=?1",
                params![id, done, ts, seq])?;
            crate::reminders::on_completion_changed(self, id)?;
        }
        tx.commit()?;
        Ok(())
    }

    // ---------- индекс поиска ----------

    pub(crate) fn fts_put(&self, id: i64, title: &str, body: &str, search_text: &str) -> Result<()> {
        self.conn.execute("DELETE FROM notes_fts WHERE rowid=?1", params![id])?;
        self.conn.execute(
            "INSERT INTO notes_fts(rowid,title,body,metadata) VALUES(?1,?2,?3,?4)",
            params![id, title, body, search_text],
        )?;
        Ok(())
    }

    pub(crate) fn fts_del(&self, id: i64) -> Result<()> {
        self.conn.execute("DELETE FROM notes_fts WHERE rowid=?1", params![id])?;
        Ok(())
    }

    // ---------- заметки ----------

    pub fn note(&self, id: i64) -> Result<Option<Note>> {
        Ok(self
            .conn
            .query_row(&format!("SELECT {} FROM notes WHERE id=?1", NOTE_COLS), params![id], read_note)
            .optional()?)
    }

    pub fn note_by_uid(&self, uid: &str) -> Result<Option<Note>> {
        Ok(self
            .conn
            .query_row(&format!("SELECT {} FROM notes WHERE uid=?1", NOTE_COLS), params![uid], read_note)
            .optional()?)
    }

    /// Список: все заметки, по папке и/или по поиску. Новые правки сверху.
    pub fn notes(&self, query: &str, folder: Option<i64>) -> Result<Vec<Note>> {
        self.ordered_notes(query, folder, NoteOrder::Updated)
    }

    pub(crate) fn ordered_notes(&self, query: &str, folder: Option<i64>, order: NoteOrder) -> Result<Vec<Note>> {
        let mut out = Vec::new();
        let q = query.trim();
        let order = order.sql();
        if q.is_empty() {
            let (sql, p): (String, Vec<i64>) = match folder {
                Some(f) => (
                    format!("SELECT {NOTE_COLS} FROM notes WHERE folder=?1 AND coalesce(trashed,0)=0 ORDER BY {order}"),
                    vec![f],
                ),
                None => (format!("SELECT {NOTE_COLS} FROM notes WHERE coalesce(trashed,0)=0 ORDER BY {order}"), vec![]),
            };
            let mut st = self.conn.prepare(&sql)?;
            let rows = st.query_map(rusqlite::params_from_iter(p), read_note)?;
            for r in rows {
                out.push(r?);
            }
            return Ok(out);
        }
        let m = policy::search_query(q);
        if m.is_empty() {
            return Ok(out);
        }
        let mut sql = format!(
            "SELECT {} FROM notes WHERE coalesce(trashed,0)=0 AND id IN (SELECT rowid FROM notes_fts WHERE notes_fts MATCH ?1)",
            NOTE_COLS
        );
        if folder.is_some() {
            sql.push_str(" AND folder=?2");
        }
        sql.push_str(&format!(" ORDER BY {order} LIMIT 200"));
        let mut st = self.conn.prepare(&sql)?;
        let rows = match folder {
            Some(f) => st.query_map(params![m, f], read_note)?.collect::<Vec<_>>(),
            None => st.query_map(params![m], read_note)?.collect::<Vec<_>>(),
        };
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    pub fn count_notes(&self) -> Result<i64> {
        Ok(self.conn.query_row("SELECT count(*) FROM notes", [], |r| r.get(0))?)
    }

    /// Сохраняет заметку (создаёт при `id == None`). Логика полей — порт Android `Store.save`.
    pub fn save_note(&self, input: &SaveInput) -> Result<Note> {
        self.save_note_details(input, None, None)
    }

    pub fn save_note_details(&self, input: &SaveInput, plan: Option<&str>, times: Option<&str>) -> Result<Note> {
        let tx = self.conn.unchecked_transaction()?;
        let note = self.write_note(input, plan, times)?;
        tx.commit()?;
        Ok(note)
    }

    pub(crate) fn write_note(&self, input: &SaveInput, plan: Option<&str>, times: Option<&str>) -> Result<Note> {
        let id = input.id.filter(|i| *i != 0);
        let old = match id {
            Some(i) => Some(self.note(i)?.ok_or_else(|| anyhow!("Заметка уже удалена"))?),
            None => None,
        };
        let mut now = now_ms();
        if let Some(o) = &old {
            now = now.max(o.updated + 1);
        }
        let title_auto = input.title.trim().is_empty()
            || old.as_ref().map(|o| o.title_auto && o.title == input.title.trim()).unwrap_or(false);
        let title = policy::auto_title(&input.title, &input.body);
        let body = input.body.trim().to_string();
        let created = old.as_ref().map(|o| o.created).unwrap_or(now);
        let meta = policy::metadata_base(&title, &body, created, now);
        let search = policy::search_text(&meta);
        let reminder = input.reminder.max(0);
        let repeat = if reminder == 0 { 0 } else { input.repeat };
        let lead = if reminder == 0 { -1 } else { input.lead };
        let images = match &input.images {
            Some(list) => {
                let mut v = list.clone();
                v.retain(|n| policy::safe_file_name(n));
                v.truncate(policy::MAX_IMAGES);
                policy::image_join(&v)
            }
            None => policy::image_join(&old.as_ref().map(|o| o.images.clone()).unwrap_or_default()),
        };
        let folder = match input.folder {
            Some(f) if f == 0 || self.folder_exists(f)? => f,
            _ => old.as_ref().map(|o| o.folder).unwrap_or(0),
        };
        let (ts, seq) = self.stamp()?;
        let row_id = match old {
            None => {
                let uid = random_hex(16);
                self.conn.execute(
                    "INSERT INTO notes(uid,title,body,created,updated,reminder,repeat_mode,lead_minutes,image,folder,title_auto,ai_checked,metadata,search_text,sync_ts,sync_seq,sync_from)
                     VALUES(?1,?2,?3,?4,?4,?5,?6,?7,?8,?9,?10,0,?11,?12,?13,?14,'')",
                    params![uid, title, body, now, reminder, repeat, lead, images, folder, title_auto as i64, meta.to_string(), search, ts, seq],
                )?;
                // Новая запись больше не нужна как надгробие (uid свежий, на всякий случай).
                self.conn.execute("DELETE FROM tombstones WHERE kind='note' AND uid=?1", params![uid])?;
                self.conn.last_insert_rowid()
            }
            Some(o) => {
                self.conn.execute(
                    "UPDATE notes SET title=?2,body=?3,updated=?4,reminder=?5,repeat_mode=?6,lead_minutes=?7,image=?8,folder=?9,title_auto=?10,metadata=?11,search_text=?12,sync_ts=?13,sync_seq=?14,sync_from='',suggestion=0,suggestion_reason='',suggestion_times=NULL,ai_failed=0 WHERE id=?1",
                    params![o.id, title, body, now, reminder, repeat, lead, images, folder, title_auto as i64, meta.to_string(), search, ts, seq],
                )?;
                o.id
            }
        };
        self.conn.execute(
            "UPDATE notes SET plan=coalesce(?2,plan),reminder_times=CASE WHEN repeat_mode=5 THEN coalesce(?3,reminder_times) ELSE NULL END WHERE id=?1",
            params![row_id, plan, times],
        )?;
        self.fts_put(row_id, &title, &body, &search)?;
        if self.attention_enabled() && id.is_none() {
            self.conn.execute("UPDATE notes SET attention=?2 WHERE id=?1",
                params![row_id,5 + i64::from(reminder > 0)])?;
        }
        self.note(row_id)?.ok_or_else(|| anyhow!("заметка не найдена после сохранения"))
    }

    pub(crate) fn rename_note_title(&self, note: &Note, title: &str) -> Result<()> {
        let now = now_ms().max(note.updated + 1);
        let meta = policy::metadata_base(title, &note.body, note.created, now);
        let search = policy::search_text(&meta);
        let (ts, seq) = self.stamp()?;
        self.conn.execute("UPDATE notes SET title=?2,title_auto=0,updated=?3,metadata=?4,search_text=?5,
            suggestion=0,suggestion_times=NULL,suggestion_reason='',ai_failed=0,sync_ts=?6,sync_seq=?7,sync_from='' WHERE id=?1",
            params![note.id,title,now,meta.to_string(),search,ts,seq])?;
        self.fts_put(note.id,title,&note.body,&search)?;
        self.attention_change(note.id,1,true,now)?;
        Ok(())
    }

    pub fn trashed_notes(&self) -> Result<Vec<(i64, String, i64, i64)>> {
        let mut st = self.conn.prepare(
            "SELECT n.id,n.title,n.trashed,1+(SELECT count(*) FROM note_members m
               JOIN notes member ON member.id=m.note WHERE m.top=n.id AND member.trashed=n.trashed)
             FROM notes n WHERE n.trashed>0 AND NOT EXISTS(
               SELECT 1 FROM note_members m JOIN notes top ON top.id=m.top
               WHERE m.note=n.id AND top.trashed=n.trashed)
             ORDER BY n.trashed DESC,n.id DESC",
        )?;
        let rows = st.query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)))?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub fn is_trashed(&self, id: i64) -> Result<bool> {
        Ok(self.conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM notes WHERE id=?1 AND trashed>0)",
            [id], |r| r.get(0),
        )?)
    }

    pub fn set_trashed(&self, id: i64, trash: bool, whole_stack: bool) -> Result<()> {
        let tx = self.conn.unchecked_transaction()?;
        self.write_trashed(id, trash, whole_stack)?;
        tx.commit()?;
        Ok(())
    }

    pub(crate) fn write_trashed(&self, id: i64, trash: bool, whole_stack: bool) -> Result<()> {
        let previous = self.conn.query_row("SELECT coalesce(trashed,0) FROM notes WHERE id=?1",
            [id], |r| r.get::<_, i64>(0)).optional()?;
        let previous = previous.filter(|at| (*at == 0) == trash)
            .ok_or_else(|| anyhow!("Состояние заметки уже изменилось"))?;
        let mut targets = vec![id];
        if !trash || whole_stack {
            let mut query = self.conn.prepare(
                "SELECT n.id FROM note_members m JOIN notes n ON n.id=m.note
                 WHERE m.top=?1 AND coalesce(n.trashed,0)=?2",
            )?;
            targets.extend(query.query_map(params![id, previous], |r| r.get::<_, i64>(0))?
                .collect::<rusqlite::Result<Vec<_>>>()?);
        }
        if trash {
            self.conn.execute("DELETE FROM note_members WHERE note=?1", [id])?;
            if !whole_stack {
                self.unstack(id)?;
            }
            self.stacks_cleanup()?;
        }
        let trashed = if trash { now_ms() } else { 0 };
        for id in targets {
            let (ts, seq) = self.stamp()?;
            self.conn.execute("UPDATE notes SET trashed=?2,sync_ts=?3,sync_seq=?4,sync_from='' WHERE id=?1",
                params![id, trashed, ts, seq])?;
            if trash { crate::reminders::on_deleted(self, id)?; }
        }
        Ok(())
    }

    pub fn purge_trash(&self, id: Option<i64>, through: i64) -> Result<usize> {
        let tx = self.conn.unchecked_transaction()?;
        let targets = {
            let mut query = tx.prepare(
                "SELECT n.id FROM notes n WHERE n.trashed>0 AND n.trashed<=?2 AND
                 (?1 IS NULL OR n.id=?1 OR EXISTS(
                   SELECT 1 FROM note_members m JOIN notes top ON top.id=m.top
                   WHERE m.note=n.id AND top.id=?1 AND top.trashed=n.trashed))",
            )?;
            let rows = query.query_map(params![id, through], |r| r.get::<_, i64>(0))?;
            rows.collect::<rusqlite::Result<Vec<_>>>()?
        };
        for id in &targets {
            self.delete_note_inner(*id)?;
            crate::reminders::on_deleted(self, *id)?;
        }
        self.stacks_cleanup()?;
        tx.commit()?;
        Ok(targets.len())
    }

    /// Удаляет заметку и оставляет надгробие для синхронизации. Возвращает имена её картинок.
    pub fn delete_note(&self, id: i64) -> Result<Vec<String>> {
        let tx = self.conn.unchecked_transaction()?;
        let images = self.delete_note_inner(id)?;
        self.stacks_cleanup()?;
        tx.commit()?;
        Ok(images)
    }

    fn delete_note_inner(&self, id: i64) -> Result<Vec<String>> {
        let Some(n) = self.note(id)? else { return Ok(vec![]) };
        let (ts, seq) = self.stamp()?;
        self.conn.execute("DELETE FROM notes WHERE id=?1", params![id])?;
        self.fts_del(id)?;
        self.conn.execute(
            "INSERT OR REPLACE INTO tombstones(kind,uid,ts,seq,from_peer) VALUES('note',?1,?2,?3,'')",
            params![n.uid, ts, seq],
        )?;
        Ok(n.images)
    }

    /// Все имена картинок, на которые ссылаются заметки.
    pub fn image_names(&self) -> Result<std::collections::HashSet<String>> {
        let mut out = std::collections::HashSet::new();
        let mut st = self.conn.prepare("SELECT image FROM notes WHERE image<>''")?;
        let rows = st.query_map([], |r| r.get::<_, String>(0))?;
        for r in rows {
            for n in policy::image_parse(&r?) {
                out.insert(n);
            }
        }
        Ok(out)
    }

    pub(crate) fn editor_draft_images(&self) -> Result<Vec<String>> {
        let Some(raw) = self.setting(EDITOR_DRAFT_KEY) else { return Ok(Vec::new()) };
        let input: SaveInput = serde_json::from_str(&raw)?;
        Ok(input.images.unwrap_or_default())
    }

    /// Картинки, на которые ссылаются сообщения чатов (блок `[[img:…]]`).
    pub fn chat_image_names(&self) -> Result<std::collections::HashSet<String>> {
        let mut out = std::collections::HashSet::new();
        let mut st = self.conn.prepare("SELECT body FROM messages WHERE instr(body,'[[img:')>0")?;
        let rows = st.query_map([], |r| r.get::<_, String>(0))?;
        for r in rows {
            out.extend(crate::ai::text::split(&r?).1);
        }
        Ok(out)
    }

    /// Подсказки ИИ к заметке без смены версии и меток синхронизации (порт `Store.applyMetadata`):
    /// пишутся, только если заметку не правили после `revision`.
    pub fn apply_metadata(&self, id: i64, revision: i64, incoming: &serde_json::Value) -> Result<bool> {
        let Some(n) = self.note(id)? else { return Ok(false) };
        if n.updated != revision {
            return Ok(false);
        }
        let merged = crate::ai::text::metadata_with_ai(&policy::metadata_read(&n.metadata), incoming, revision);
        let text = merged.to_string();
        if text == n.metadata {
            return Ok(true);
        }
        let search = policy::search_text(&merged);
        let changed = self.conn.execute(
            "UPDATE notes SET metadata=?2,search_text=?3 WHERE id=?1 AND updated=?4",
            params![id, text, search, revision],
        )?;
        if changed == 1 {
            self.fts_put(id, &n.title, &n.body, &search)?;
        }
        Ok(changed == 1)
    }

    /// Заметки-кандидаты для ответа ИИ (порт `Store.candidates`).
    pub fn candidates(&self, query: &str, now: i64) -> Result<Vec<Note>> {
        let mut result = self.notes(query, None)?;
        let mut blocked = self.conn.prepare("SELECT id FROM notes WHERE trashed<>0
            OR folder IN (SELECT id FROM folders WHERE incognito=1)")?;
        let blocked = blocked.query_map([], |row| row.get(0))?
            .collect::<rusqlite::Result<std::collections::HashSet<i64>>>()?;
        result.retain(|n| !blocked.contains(&n.id));
        let mut ids: std::collections::HashSet<i64> = result.iter().map(|n| n.id).collect();
        let q = policy::normalize(query);
        if q.contains("ближайш") || q.contains("напомин") || q.contains("сегодня") || q.contains("завтра") {
            let mut st = self.conn.prepare(&format!("SELECT {} FROM notes WHERE reminder>=?1 AND coalesce(trashed,0)=0 AND folder NOT IN (SELECT id FROM folders WHERE incognito=1) ORDER BY reminder LIMIT 16", NOTE_COLS))?;
            for n in st.query_map(params![now], read_note)? {
                let n = n?;
                if ids.insert(n.id) {
                    result.push(n);
                }
            }
        }
        if result.is_empty() {
            let mut st = self.conn.prepare(&format!("SELECT {} FROM notes WHERE coalesce(trashed,0)=0 AND folder NOT IN (SELECT id FROM folders WHERE incognito=1) ORDER BY updated DESC LIMIT 24", NOTE_COLS))?;
            for n in st.query_map([], read_note)? {
                result.push(n?);
            }
        }
        Ok(result)
    }

    pub fn ai_allowed(&self, note: i64) -> Result<bool> {
        Ok(self.conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM notes n LEFT JOIN folders f ON n.folder=f.id
               WHERE n.id=?1 AND coalesce(n.trashed,0)=0 AND coalesce(f.incognito,0)=0)",
            params![note], |row| row.get(0),
        )?)
    }

    pub(crate) fn ai_sources_allowed(&self, sources: &[serde_json::Value]) -> Result<bool> {
        for source in sources {
            if !self.ai_allowed(source["id"].as_i64().unwrap_or(0))? {
                return Ok(false);
            }
        }
        Ok(true)
    }

    /// Отпечаток всех заметок для ключа кеша ответов: любая правка делает старый ответ негодным.
    pub fn revision(&self) -> Result<String> {
        let mut h = Sha256::new();
        let mut st = self.conn.prepare("SELECT n.id,n.updated,n.metadata,n.folder,coalesce(f.incognito,0)
            FROM notes n LEFT JOIN folders f ON f.id=n.folder ORDER BY n.id")?;
        let rows = st.query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?,
            r.get::<_, String>(2)?, r.get::<_, i64>(3)?, r.get::<_, i64>(4)?)))?;
        for r in rows {
            let (id, updated, meta, folder, incognito) = r?;
            h.update(format!("{}:{}:{}:{}:{};", id, updated, meta, folder, incognito).as_bytes());
        }
        Ok(h.finalize().iter().map(|b| format!("{:02x}", b)).collect())
    }

    pub fn cached(&self, key: &str) -> Result<Option<String>> {
        Ok(self
            .conn
            .query_row("SELECT body FROM cache WHERE cache_key=?1 AND created>?2", params![key, now_ms() - 86_400_000], |r| r.get(0))
            .optional()?)
    }

    pub fn cache(&self, key: &str, body: &str) -> Result<()> {
        self.conn.execute("DELETE FROM cache WHERE created<?1", params![now_ms() - 86_400_000])?;
        self.conn.execute(
            "INSERT OR REPLACE INTO cache(cache_key,body,created) VALUES(?1,?2,?3)",
            params![key, body, now_ms()],
        )?;
        Ok(())
    }

    // ---------- чаты ----------

    pub fn new_chat(&self, title: &str) -> Result<i64> {
        self.conn.execute("INSERT INTO chats(title,created) VALUES(?1,?2)", params![title, now_ms()])?;
        Ok(self.conn.last_insert_rowid())
    }

    pub fn chats(&self) -> Result<Vec<Chat>> {
        let mut st = self.conn.prepare(
            "SELECT c.id,c.title,c.created,coalesce(m.created,c.created) AS last,
                    c.kind<>1 AND (c.kind=2 OR c.linked_note_uid<>''), c.kind=1,
                    CASE WHEN c.kind=1 AND m.role='assistant' AND
                         (NOT EXISTS(SELECT 1 FROM messages u WHERE u.chat=c.id AND u.role='user')
                          OR instr(m.draft,'\"kind\":\"progress\"')>0)
                    THEN m.body END
             FROM chats c LEFT JOIN messages m ON m.id=(
               SELECT id FROM messages WHERE chat=c.id ORDER BY created DESC,id DESC LIMIT 1
             ) ORDER BY last DESC, c.id DESC",
        )?;
        let rows = st.query_map([], |r| Ok(Chat {
            id: r.get(0)?, title: r.get(1)?, created: r.get(2)?, last: r.get(3)?,
            by_note: r.get(4)?, by_agent: r.get(5)?, question: r.get(6)?,
            progress: None,
        }))?;
        let mut chats = rows.collect::<rusqlite::Result<Vec<_>>>()?;
        for chat in chats.iter_mut().filter(|chat| chat.by_agent) {
            let last = self.conn.query_row("SELECT id,chat,role,body,sources,draft,created FROM messages
                WHERE chat=?1 ORDER BY created DESC,id DESC LIMIT 1", [chat.id], read_message).optional()?;
            if let Some(message) = last.filter(|m| m.draft["kind"] == "desktop_progress") {
                let sources = message.sources.as_array().map(Vec::as_slice).unwrap_or_default();
                if self.ai_sources_allowed(sources)? { chat.progress = Some(message); }
            }
        }
        Ok(chats)
    }

    pub fn search_chats(&self, query: &str) -> Result<Vec<Chat>> {
        let query = query.trim().to_lowercase();
        let mut chats = self.chats()?;
        if query.is_empty() { return Ok(chats); }
        let mut matched = std::collections::HashSet::new();
        let mut statement = self.conn.prepare("SELECT chat,body FROM messages")?;
        let rows = statement.query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?)))?;
        for row in rows {
            let (chat, body) = row?;
            if !matched.contains(&chat) && crate::ai::text::split(&body).0.to_lowercase().contains(&query) {
                matched.insert(chat);
            }
        }
        chats.retain(|chat| matched.contains(&chat.id) || chat.title.to_lowercase().contains(&query));
        Ok(chats)
    }

    pub(crate) fn chat_model_key(&self, chat: i64) -> Result<String> {
        let uid: String = self.conn.query_row("SELECT uid FROM chats WHERE id=?1", [chat], |r| r.get(0))?;
        Ok(format!("ai.chatModel.{uid}"))
    }

    pub fn rename_chat(&self, id: i64, title: &str) -> Result<()> {
        let t = title.trim();
        if !t.is_empty() {
            self.conn.execute("UPDATE chats SET title=?2 WHERE id=?1", params![id, t])?;
        }
        Ok(())
    }

    pub fn delete_chat(&self, id: i64) -> Result<()> {
        // Сообщения уходят каскадом (внешний ключ), надгробие остаётся только у чата.
        let tx = self.conn.unchecked_transaction()?;
        tx.execute("DELETE FROM settings WHERE k=(SELECT 'ai.chatModel.' || uid FROM chats WHERE id=?1)", [id])?;
        tx.execute("DELETE FROM chats WHERE id=?1", [id])?;
        tx.commit()?;
        Ok(())
    }

    pub fn chat_exists(&self, id: i64) -> Result<bool> {
        Ok(self.conn.query_row("SELECT count(*) FROM chats WHERE id=?1", params![id], |r| r.get::<_, i64>(0))? > 0)
    }

    pub fn add_message(&self, chat: i64, role: &str, body: &str, sources: &[serde_json::Value], draft: Option<&serde_json::Value>) -> Result<i64> {
        self.conn.execute(
            "INSERT INTO messages(chat,role,body,sources,draft,created) VALUES(?1,?2,?3,?4,?5,?6)",
            params![chat, role, body, serde_json::Value::Array(sources.to_vec()).to_string(), draft.map(|d| d.to_string()).unwrap_or_default(), now_ms()],
        )?;
        Ok(self.conn.last_insert_rowid())
    }

    pub fn messages(&self, chat: i64) -> Result<Vec<Message>> {
        let mut st = self.conn.prepare("SELECT id,chat,role,body,sources,draft,created FROM messages WHERE chat=?1 ORDER BY created, id")?;
        let rows = st.query_map(params![chat], read_message)?;
        Ok(rows.collect::<rusqlite::Result<Vec<_>>>()?)
    }

    pub(crate) fn message(&self, id: i64) -> Result<Option<Message>> {
        Ok(self
            .conn
            .query_row("SELECT id,chat,role,body,sources,draft,created FROM messages WHERE id=?1", params![id], read_message)
            .optional()?)
    }

    /// Сохраняет предложенную заметку (с правками пользователя) и снимает предложение.
    pub fn accept_draft(&self, message: i64, title: &str, body: &str) -> Result<Note> {
        let m = self.message(message)?.filter(|m| m.draft.is_object()).ok_or_else(|| anyhow!("Предложение уже обработано"))?;
        let mut sources = m.sources.as_array().cloned().unwrap_or_default();
        anyhow::ensure!(self.ai_sources_allowed(&sources)?, "Доступ к источникам изменился.");
        if m.draft.get("kind").and_then(|k| k.as_str()) == Some("reminders") {
            return Err(anyhow!("Это предложение напоминаний"));
        }
        if body.trim().is_empty() && title.trim().is_empty() {
            return Err(anyhow!("Заметка пустая"));
        }
        let tx = self.conn.unchecked_transaction()?;
        let mut input = SaveInput { title: title.into(), body: body.into(), lead: -1, ..Default::default() };
        if m.draft["kind"] == "linked_edit" {
            let linked: String = tx.query_row("SELECT linked_note_uid FROM chats WHERE id=?1", [m.chat], |r| r.get(0))?;
            let old = self.note_by_uid(&linked)?.ok_or_else(|| anyhow!("Заметка удалена"))?;
            if !self.ai_allowed(old.id)? || m.draft["uid"] != old.uid || m.draft["revision"] != old.sync_ts {
                return Err(anyhow!("Заметка изменилась. Запросите новую правку."));
            }
            input.id = Some(old.id); input.reminder = old.reminder; input.repeat = old.repeat; input.lead = old.lead;
        }
        let note = self.write_note(&input, None, None)?;
        let same = title.trim() == m.draft["title"].as_str().unwrap_or("") && body.trim() == m.draft["body"].as_str().unwrap_or("");
        if same {
            self.apply_metadata(note.id, note.updated, &m.draft["metadata"])?;
        }
        sources.push(serde_json::json!({"id": note.id, "title": note.title}));
        self.conn.execute(
            "UPDATE messages SET draft='',sources=?2 WHERE id=?1",
            params![message, serde_json::Value::Array(sources).to_string()],
        )?;
        tx.commit()?;
        Ok(note)
    }

    /// Создаёт по заметке с напоминанием на каждую дату, кроме номеров из `skip` (порт `acceptReminders`).
    pub fn accept_reminders(&self, message: i64, skip: &[usize]) -> Result<Vec<Note>> {
        let m = self.message(message)?.filter(|m| m.draft.is_object()).ok_or_else(|| anyhow!("Предложение уже обработано"))?;
        if m.draft.get("kind").and_then(|k| k.as_str()) != Some("reminders") {
            return Err(anyhow!("Это не предложение напоминаний"));
        }
        let now = now_ms();
        let items = m.draft["items"].as_array().cloned().unwrap_or_default();
        let mut sources = m.sources.as_array().cloned().unwrap_or_default();
        anyhow::ensure!(self.ai_sources_allowed(&sources)?, "Доступ к источникам изменился.");
        let mut created = Vec::new();
        for (i, item) in items.iter().enumerate() {
            let at = item["at"].as_i64().unwrap_or(0);
            let title = item["title"].as_str().unwrap_or("");
            if skip.contains(&i) || at <= now || title.is_empty() {
                continue;
            }
            let body = item["body"].as_str().unwrap_or("");
            let n = self.save_note(&SaveInput {
                title: title.into(),
                body: if body.is_empty() { title.into() } else { body.into() },
                reminder: at,
                lead: -1,
                ..Default::default()
            })?;
            sources.push(serde_json::json!({"id": n.id, "title": n.title}));
            created.push(n);
        }
        if created.is_empty() {
            return Err(anyhow!("Нет напоминаний с будущим временем"));
        }
        self.conn.execute(
            "UPDATE messages SET draft='',sources=?2,body=?3 WHERE id=?1",
            params![message, serde_json::Value::Array(sources).to_string(), format!("{}\n\nСоздано напоминаний: {}.", m.body, created.len())],
        )?;
        Ok(created)
    }

    pub fn dismiss_draft(&self, message: i64) -> Result<()> {
        self.conn.execute("UPDATE messages SET draft='' WHERE id=?1", params![message])?;
        Ok(())
    }

    // ---------- папки ----------

    pub fn folders(&self) -> Result<Vec<Folder>> {
        let mut st = self.conn.prepare(&format!("SELECT {} FROM folders f ORDER BY f.key", FOLDER_COLS))?;
        let rows = st.query_map([], read_folder)?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    pub fn folder(&self, id: i64) -> Result<Option<Folder>> {
        Ok(self
            .conn
            .query_row(&format!("SELECT {} FROM folders f WHERE f.id=?1", FOLDER_COLS), params![id], read_folder)
            .optional()?)
    }

    pub fn folder_by_uid(&self, uid: &str) -> Result<Option<Folder>> {
        Ok(self
            .conn
            .query_row(&format!("SELECT {} FROM folders f WHERE f.uid=?1", FOLDER_COLS), params![uid], read_folder)
            .optional()?)
    }

    pub fn folder_exists(&self, id: i64) -> Result<bool> {
        Ok(id != 0 && self.folder(id)?.is_some())
    }

    /// Создаёт папку или возвращает существующую с тем же ключом. 0 — имя недопустимо.
    pub fn create_folder(&self, name: &str, auto: bool) -> Result<i64> {
        let tx = self.conn.unchecked_transaction()?;
        let id = self.write_folder(name, auto)?;
        tx.commit()?;
        Ok(id)
    }

    pub(crate) fn write_folder(&self, name: &str, auto: bool) -> Result<i64> {
        if !policy::folder_valid(name) {
            return Ok(0);
        }
        let key = policy::folder_key(name);
        if let Some(id) = self
            .conn
            .query_row("SELECT id FROM folders WHERE key=?1", params![key], |r| r.get::<_, i64>(0))
            .optional()?
        {
            return Ok(id);
        }
        let uid = folder_uid(&key);
        self.insert_folder(name, &key, &uid, auto)
    }

    pub(crate) fn insert_folder(&self, name: &str, key: &str, uid: &str, auto: bool) -> Result<i64> {
        // Папка с этим uid могла быть удалена: надгробие снимаем, новая запись новее.
        let (ts, seq) = self.stamp()?;
        self.conn.execute("DELETE FROM tombstones WHERE kind='folder' AND uid=?1", params![uid])?;
        self.conn.execute(
            "INSERT INTO folders(uid,name,key,created,auto,sync_ts,sync_seq,sync_from) VALUES(?1,?2,?3,?4,?5,?6,?7,'')",
            params![uid, policy::folder_clean(name), key, now_ms(), auto as i64, ts, seq],
        )?;
        let id = self.conn.last_insert_rowid();
        Ok(id)
    }

    /// Переименовывает папку. false — имя недопустимо, занято или папки нет.
    pub fn rename_folder(&self, id: i64, name: &str) -> Result<bool> {
        if !policy::folder_valid(name) {
            return Ok(false);
        }
        let key = policy::folder_key(name);
        let taken: Option<i64> = self
            .conn
            .query_row("SELECT id FROM folders WHERE key=?1 AND id<>?2", params![key, id], |r| r.get(0))
            .optional()?;
        if taken.is_some() {
            return Ok(false);
        }
        let (ts, seq) = self.stamp()?;
        let n = self.conn.execute(
            "UPDATE folders SET name=?2,key=?3,sync_ts=?4,sync_seq=?5,sync_from='' WHERE id=?1",
            params![id, policy::folder_clean(name), key, ts, seq],
        )?;
        Ok(n == 1)
    }

    pub fn set_folder_incognito(&self, id: i64, on: bool) -> Result<()> {
        let tx = self.conn.unchecked_transaction()?;
        let folder = self.folder(id)?.ok_or_else(|| anyhow!("Папка удалена"))?;
        if folder.incognito != on {
            let (ts, seq) = self.stamp()?;
            tx.execute(
                "UPDATE folders SET incognito=?2,sync_ts=?3,sync_seq=?4,sync_from='' WHERE id=?1",
                params![id, on, ts, seq],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    /// Удаляет папку; заметки возвращаются в «Все заметки» и получают новый ts.
    pub fn delete_folder(&self, id: i64) -> Result<()> {
        let Some(f) = self.folder(id)? else { return Ok(()) };
        let tx = self.conn.unchecked_transaction()?;
        let ids: Vec<i64> = {
            let mut st = self.conn.prepare("SELECT id FROM notes WHERE folder=?1")?;
            let rows = st.query_map(params![id], |r| r.get(0))?;
            rows.collect::<rusqlite::Result<Vec<_>>>()?
        };
        for nid in ids {
            let (ts, seq) = self.stamp()?;
            self.conn.execute(
                "UPDATE notes SET folder=0,sync_ts=?2,sync_seq=?3,sync_from='' WHERE id=?1",
                params![nid, ts, seq],
            )?;
        }
        let (ts, seq) = self.stamp()?;
        self.conn.execute("DELETE FROM folders WHERE id=?1", params![id])?;
        self.conn.execute(
            "INSERT OR REPLACE INTO tombstones(kind,uid,ts,seq,from_peer) VALUES('folder',?1,?2,?3,'')",
            params![f.uid, ts, seq],
        )?;
        tx.commit()?;
        Ok(())
    }

    /// Кладёт заметку в папку (0 — «Все заметки»). Время изменения заметки не трогает.
    pub fn move_note(&self, note_id: i64, folder: i64) -> Result<()> {
        if folder != 0 && !self.folder_exists(folder)? {
            return Ok(());
        }
        let (ts, seq) = self.stamp()?;
        self.conn.execute(
            "UPDATE notes SET folder=?2,sync_ts=?3,sync_seq=?4,sync_from='' WHERE id=?1",
            params![note_id, folder, ts, seq],
        )?;
        Ok(())
    }

    // ---------- соседи ----------

    pub fn peers(&self) -> Result<Vec<Peer>> {
        let mut st = self.conn.prepare(
            "SELECT device,name,platform,secret,hosts,sent_seq,got_seq,last_sync FROM peers ORDER BY name",
        )?;
        let rows = st.query_map([], read_peer)?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    pub fn peer(&self, device: &str) -> Result<Option<Peer>> {
        Ok(self
            .conn
            .query_row(
                "SELECT device,name,platform,secret,hosts,sent_seq,got_seq,last_sync FROM peers WHERE device=?1",
                params![device],
                read_peer,
            )
            .optional()?)
    }

    pub fn save_peer(&self, p: &Peer) -> Result<()> {
        self.conn.execute(
            "INSERT INTO peers(device,name,platform,secret,hosts,sent_seq,got_seq,last_sync) VALUES(?1,?2,?3,?4,?5,?6,?7,?8)
             ON CONFLICT(device) DO UPDATE SET name=excluded.name,platform=excluded.platform,secret=excluded.secret,hosts=excluded.hosts",
            params![p.device, p.name, p.platform, p.secret, serde_json::to_string(&p.hosts)?, p.sent_seq, p.got_seq, p.last_sync],
        )?;
        Ok(())
    }

    pub fn update_peer_progress(&self, device: &str, sent: Option<i64>, got: Option<i64>, when: Option<i64>) -> Result<()> {
        if let Some(s) = sent {
            self.conn.execute("UPDATE peers SET sent_seq=?2 WHERE device=?1", params![device, s])?;
        }
        if let Some(g) = got {
            self.conn.execute("UPDATE peers SET got_seq=?2 WHERE device=?1", params![device, g])?;
        }
        if let Some(w) = when {
            self.conn.execute("UPDATE peers SET last_sync=?2 WHERE device=?1", params![device, w])?;
        }
        Ok(())
    }

    pub fn set_peer_hosts(&self, device: &str, hosts: &[String]) -> Result<()> {
        self.conn.execute(
            "UPDATE peers SET hosts=?2 WHERE device=?1",
            params![device, serde_json::to_string(hosts)?],
        )?;
        Ok(())
    }

    pub fn delete_peer(&self, device: &str) -> Result<()> {
        self.conn.execute("DELETE FROM peers WHERE device=?1", params![device])?;
        Ok(())
    }
}

fn read_message(r: &Row) -> rusqlite::Result<Message> {
    let sources: String = r.get(4)?;
    let draft: String = r.get(5)?;
    Ok(Message {
        id: r.get(0)?,
        chat: r.get(1)?,
        role: r.get(2)?,
        body: r.get(3)?,
        sources: serde_json::from_str(&sources).unwrap_or_else(|_| serde_json::json!([])),
        draft: if draft.is_empty() { serde_json::Value::Null } else { serde_json::from_str(&draft).unwrap_or(serde_json::Value::Null) },
        created: r.get(6)?,
    })
}

fn read_peer(r: &Row) -> rusqlite::Result<Peer> {
    let hosts: String = r.get(4)?;
    Ok(Peer {
        device: r.get(0)?,
        name: r.get(1)?,
        platform: r.get(2)?,
        secret: r.get(3)?,
        hosts: serde_json::from_str(&hosts).unwrap_or_default(),
        sent_seq: r.get(5)?,
        got_seq: r.get(6)?,
        last_sync: r.get(7)?,
    })
}

pub fn default_device_name() -> String {
    let host = std::env::var("COMPUTERNAME").or_else(|_| std::env::var("HOSTNAME")).unwrap_or_default();
    let os = if cfg!(target_os = "macos") {
        "Mac"
    } else if cfg!(target_os = "windows") {
        "Windows"
    } else {
        "Компьютер"
    };
    if host.trim().is_empty() {
        os.to_string()
    } else {
        format!("{} ({})", host.trim(), os)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn input(title: &str, body: &str) -> SaveInput {
        SaveInput { id: None, title: title.into(), body: body.into(), reminder: 0, repeat: 0, lead: -1, images: None, folder: None }
    }

    #[test]
    fn save_search_delete() {
        let s = Store::open_memory().unwrap();
        let a = s.save_note(&input("", "Купить молоко и хлеб\nещё что-то")).unwrap();
        assert_eq!(a.title, "Купить молоко и хлеб");
        assert!(a.title_auto);
        assert_eq!(a.uid.len(), 32);
        let b = s.save_note(&input("Рецепт борща", "свёкла, капуста")).unwrap();
        assert_eq!(s.notes("", None).unwrap().len(), 2);
        let found = s.notes("молоко", None).unwrap();
        assert_eq!(found.len(), 1);
        assert_eq!(found[0].id, a.id);
        assert_eq!(s.notes("борщ", None).unwrap().len(), 1);
        // редактирование обновляет индекс
        let mut edit = input("Рецепт борща", "теперь про картошку");
        edit.id = Some(b.id);
        let b2 = s.save_note(&edit).unwrap();
        assert!(b2.updated > b.updated);
        assert!(b2.sync_seq > b.sync_seq);
        assert_eq!(s.notes("картошка", None).unwrap().len(), 1);
        assert_eq!(s.notes("свёкла", None).unwrap().len(), 0);
        s.delete_note(a.id).unwrap();
        assert_eq!(s.notes("молоко", None).unwrap().len(), 0);
        let t: i64 = s.conn.query_row("SELECT count(*) FROM tombstones WHERE kind='note'", [], |r| r.get(0)).unwrap();
        assert_eq!(t, 1);
    }

    #[test]
    fn folders_flow() {
        let s = Store::open_memory().unwrap();
        let f = s.create_folder("  Работа ", false).unwrap();
        assert!(f > 0);
        assert_eq!(s.create_folder("работа", false).unwrap(), f);
        assert_eq!(s.create_folder("Все заметки", false).unwrap(), 0);
        let g = s.create_folder("Дом", false).unwrap();
        assert!(!s.rename_folder(g, "РАБОТА").unwrap());
        assert!(s.rename_folder(g, "Семья").unwrap());
        let n = s.save_note(&input("а", "б")).unwrap();
        s.move_note(n.id, f).unwrap();
        assert_eq!(s.notes("", Some(f)).unwrap().len(), 1);
        assert_eq!(s.folders().unwrap().iter().find(|x| x.id == f).unwrap().notes, 1);
        let before = s.note(n.id).unwrap().unwrap();
        s.delete_folder(f).unwrap();
        let after = s.note(n.id).unwrap().unwrap();
        assert_eq!(after.folder, 0);
        assert_eq!(after.updated, before.updated);
        assert!(after.sync_seq > before.sync_seq);
    }

    #[test]
    fn chats_and_drafts() {
        let s = Store::open_memory().unwrap();
        let c = s.new_chat("Тест").unwrap();
        s.add_message(c, "user", "привет\n[[img:a.jpg]]", &[], None).unwrap();
        let d = serde_json::json!({"title": "Идея", "body": "Текст", "metadata": {"topics": ["план"]}});
        let m = s.add_message(c, "assistant", "Предлагаю", &[], Some(&d)).unwrap();
        assert_eq!(s.messages(c).unwrap()[1].draft["title"], "Идея");
        assert!(s.chat_image_names().unwrap().contains("a.jpg"));
        let n = s.accept_draft(m, "Идея", "Текст").unwrap();
        let meta = policy::metadata_read(&s.note(n.id).unwrap().unwrap().metadata);
        assert_eq!(meta["ai"]["topics"], serde_json::json!(["план"]));
        assert_eq!(s.notes("план", None).unwrap().len(), 1, "подсказки ИИ попали в поиск");
        assert!(s.accept_draft(m, "Идея", "Текст").is_err(), "второй раз не сохраняется");
        let r = serde_json::json!({"kind": "reminders", "items": [
            {"at": now_ms() + 3_600_000, "title": "Первое", "body": ""},
            {"at": now_ms() + 7_200_000, "title": "Второе", "body": "б"}]});
        let m2 = s.add_message(c, "assistant", "Напомню", &[], Some(&r)).unwrap();
        let made = s.accept_reminders(m2, &[1]).unwrap();
        assert_eq!(made.len(), 1);
        assert!(made[0].reminder > 0);
        assert!(s.messages(c).unwrap()[2].body.ends_with("Создано напоминаний: 1."));
        // Подсказки ИИ к уже изменённой заметке не пишутся.
        assert!(!s.apply_metadata(n.id, n.updated - 1, &serde_json::json!({"topics": ["x"]})).unwrap());
        let seq = s.note(n.id).unwrap().unwrap().sync_seq;
        assert!(s.apply_metadata(n.id, n.updated, &serde_json::json!({"topics": ["ещё"]})).unwrap());
        assert_eq!(s.note(n.id).unwrap().unwrap().sync_seq, seq, "подсказки ИИ не меняют метки синхронизации");
        s.delete_chat(c).unwrap();
        assert!(!s.chat_exists(c).unwrap());
        assert!(s.messages(c).unwrap().is_empty());
    }

    #[test]
    fn reminder_options() {
        let s = Store::open_memory().unwrap();
        let mut i = input("т", "т");
        i.reminder = 1_900_000_000_000;
        i.repeat = 2;
        i.lead = 15;
        let n = s.save_note(&i).unwrap();
        assert_eq!((n.repeat, n.lead), (2, 15));
        let mut j = input("т", "т");
        j.id = Some(n.id);
        let n2 = s.save_note(&j).unwrap();
        assert_eq!((n2.reminder, n2.repeat, n2.lead), (0, 0, -1));
    }

    /// База версии 3 с чатами получает uid и номера, а новые строки нумеруют триггеры.
    #[test]
    fn upgrade_v3_to_v4_numbers_existing_chats() {
        let s = Store::open_memory().unwrap();
        s.conn
            .execute_batch(
                "DROP TRIGGER privacy_folder_update; DROP TRIGGER privacy_folder_insert;
                 DROP TRIGGER privacy_folder_delete; DROP TRIGGER privacy_note_move;
                 DROP TRIGGER chats_sync_ins; DROP TRIGGER chats_sync_upd; DROP TRIGGER chats_sync_del;
                 DROP TRIGGER messages_sync_ins; DROP TRIGGER messages_sync_upd;
                 DROP INDEX chats_seq; DROP INDEX messages_seq; DROP TABLE stack_sync;
                 DROP TABLE IF EXISTS phone_offers;
                 DROP TRIGGER notes_embedding_changed; DROP TABLE note_embeddings;
                 ALTER TABLE chats DROP COLUMN uid; ALTER TABLE chats DROP COLUMN sync_ts;
                 ALTER TABLE chats DROP COLUMN sync_seq; ALTER TABLE chats DROP COLUMN sync_from;
                 ALTER TABLE chats DROP COLUMN linked_note_uid;
                 ALTER TABLE folders DROP COLUMN incognito;
                 ALTER TABLE messages DROP COLUMN uid; ALTER TABLE messages DROP COLUMN sync_ts;
                 ALTER TABLE messages DROP COLUMN sync_seq; ALTER TABLE messages DROP COLUMN sync_from;
                 ALTER TABLE notes DROP COLUMN suggestion_times; ALTER TABLE notes DROP COLUMN plan; ALTER TABLE notes DROP COLUMN reminder_times;
                 ALTER TABLE notes DROP COLUMN important; ALTER TABLE notes DROP COLUMN important_done; ALTER TABLE notes DROP COLUMN urgent_lead;
                 ALTER TABLE notes DROP COLUMN attention; ALTER TABLE notes DROP COLUMN attention_at;
                 ALTER TABLE notes DROP COLUMN attention_down; ALTER TABLE notes DROP COLUMN task_kind;
                 PRAGMA user_version=3;
                 INSERT INTO chats(title,created) VALUES('Старый',1000),('Второй',2000);
                 INSERT INTO messages(chat,role,body,created) VALUES(1,'user','a',1100),(1,'assistant','b',1200),(2,'user','c',2100);",
            )
            .unwrap();
        let seq_before = s.current_seq().unwrap();
        s.migrate().unwrap();
        let uids: Vec<String> = {
            let mut st = s.conn.prepare("SELECT uid FROM chats UNION ALL SELECT uid FROM messages").unwrap();
            st.query_map([], |r| r.get(0)).unwrap().map(|r| r.unwrap()).collect()
        };
        assert_eq!(uids.len(), 5);
        assert!(uids.iter().all(|u| u.len() == 32));
        let seqs: std::collections::HashSet<i64> = {
            let mut st = s.conn.prepare("SELECT sync_seq FROM chats UNION ALL SELECT sync_seq FROM messages").unwrap();
            st.query_map([], |r| r.get(0)).unwrap().map(|r| r.unwrap()).collect()
        };
        assert_eq!(seqs.len(), 5, "номера должны быть разными");
        assert!(seqs.iter().all(|q| *q > seq_before));
        assert_eq!(s.current_seq().unwrap(), *seqs.iter().max().unwrap());
        let version: i64 = s.conn.query_row("PRAGMA user_version", [], |r| r.get(0)).unwrap();
        assert_eq!(version, 11);
        // новая строка после миграции нумеруется триггером
        let c = s.new_chat("Новый").unwrap();
        let (uid, seq): (String, i64) = s.conn.query_row("SELECT uid,sync_seq FROM chats WHERE id=?1", params![c], |r| Ok((r.get(0)?, r.get(1)?))).unwrap();
        assert_eq!(uid.len(), 32);
        assert!(seq > *seqs.iter().max().unwrap());
    }
}
