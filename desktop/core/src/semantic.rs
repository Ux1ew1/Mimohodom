//! Локальный векторный индекс. Формат и веса совпадают с Android SemanticEmbedding v1.
use crate::{app::App, policy, store::Store};
use anyhow::Result;
use regex::Regex;
use rusqlite::params;
use std::{collections::HashSet, sync::LazyLock};

const DIMENSIONS: usize = 256;
const CONCEPTS: usize = 32;
const MIN_SCORE: f64 = 0.16;
const TOPIC_NAMES: [&str; CONCEPTS] = [
    "Путешествия",
    "Ремонт",
    "Здоровье",
    "Покупки",
    "Рецепты",
    "Работа",
    "Финансы",
    "Семья",
    "Праздники",
    "Учёба",
    "Автомобиль",
    "Документы",
    "Технологии",
    "Спорт",
    "Питомцы",
    "Сад",
    "Жильё",
    "Домашние дела",
    "Культура",
    "Книги",
    "Переезд",
    "Право",
    "Сон",
    "Звонки",
    "Планы",
    "Фото и видео",
    "Одежда",
    "Банк",
    "Погода",
    "Транспорт",
    "Доставка",
    "Хобби",
];
static WORDS: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"[\p{L}\p{N}]+").unwrap());

pub(crate) const SCHEMA: &str = "
CREATE TABLE note_embeddings (
  note INTEGER PRIMARY KEY REFERENCES notes(id) ON DELETE CASCADE,
  vector BLOB NOT NULL CHECK(length(vector)=1024)
);
CREATE TRIGGER notes_embedding_changed AFTER UPDATE OF title,body,search_text ON notes
WHEN new.title<>old.title OR new.body<>old.body OR new.search_text<>old.search_text BEGIN
  DELETE FROM note_embeddings WHERE note=new.id;
END;";

pub(crate) type Vector = [f32; DIMENSIONS];

pub(crate) fn note_vector(title: &str, body: &str, search_text: &str) -> Vector {
    embed(&format!("{title}\n{title}\n{body}\n{search_text}"))
}

pub(crate) fn embed(raw: &str) -> Vector {
    let mut vector = [0.0; DIMENSIONS];
    let text = policy::normalize(raw);
    let tokens: HashSet<_> = WORDS
        .find_iter(&text)
        .filter_map(|word| {
            let token = word.as_str();
            let len = token.encode_utf16().count();
            if len < 2 {
                return None;
            }
            let stem_len = if len > 5 { len - 2 } else { len };
            let hash = "w:"
                .encode_utf16()
                .chain(token.encode_utf16().take(stem_len))
                .fold(0x811c_9dc5u32, |hash, ch| {
                    (hash ^ u32::from(ch)).wrapping_mul(0x0100_0193)
                });
            vector[CONCEPTS + ((hash & 0x7fff_ffff) as usize) % (DIMENSIONS - CONCEPTS)] += 1.0;
            Some(token)
        })
        .collect();
    for (axis, keywords) in policy::topic_axes().iter().enumerate() {
        let hits = keywords
            .iter()
            .filter(|stem| tokens.iter().any(|token| token.starts_with(**stem)))
            .count();
        if hits > 0 {
            vector[axis] = 2.5 + (hits - 1).min(3) as f32 * 0.5;
        }
    }
    let norm: f64 = vector.iter().map(|value| f64::from(value * value)).sum();
    if norm > 0.0 {
        let scale = (1.0 / norm.sqrt()) as f32;
        for value in &mut vector {
            *value *= scale;
        }
    }
    vector
}

pub(crate) fn similarity(a: &Vector, b: &Vector) -> f64 {
    a.iter()
        .zip(b)
        .map(|(a, b)| f64::from(a * b))
        .sum::<f64>()
        .max(0.0)
}

pub(crate) fn primary_topic(vector: &Vector) -> Option<&'static str> {
    let mut best = None;
    let mut weight = 0.15;
    for (index, value) in vector[..CONCEPTS].iter().enumerate() {
        if *value > weight {
            weight = *value;
            best = Some(TOPIC_NAMES[index]);
        }
    }
    best
}

fn encode(vector: &Vector) -> Vec<u8> {
    vector.iter().flat_map(|x| x.to_le_bytes()).collect()
}

fn decode(bytes: &[u8]) -> Vector {
    let mut vector = [0.0; DIMENSIONS];
    for (value, raw) in vector.iter_mut().zip(bytes.chunks_exact(4)) {
        *value = f32::from_le_bytes(raw.try_into().unwrap());
    }
    vector
}

struct Document {
    id: i64,
    updated: i64,
    cached: Option<Vec<u8>>,
    text: Option<(String, String, String)>,
}

fn documents(st: &Store, folder: Option<i64>) -> Result<Vec<Document>> {
    let mut stmt = st.conn.prepare(
        "SELECT n.id,n.updated,e.vector,
         CASE WHEN e.vector IS NULL THEN n.title END,
         CASE WHEN e.vector IS NULL THEN n.body END,
         CASE WHEN e.vector IS NULL THEN n.search_text END
         FROM notes n LEFT JOIN note_embeddings e ON e.note=n.id
         WHERE coalesce(n.trashed,0)=0 AND (?1 IS NULL OR n.folder=?1)
           AND n.folder NOT IN (SELECT id FROM folders WHERE incognito=1)",
    )?;
    let rows = stmt.query_map([folder], |row| {
        let title: Option<String> = row.get(3)?;
        let text = match title {
            Some(title) => Some((title, row.get(4)?, row.get(5)?)),
            None => None,
        };
        Ok(Document {
            id: row.get(0)?,
            updated: row.get(1)?,
            cached: row.get(2)?,
            text,
        })
    })?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
}

/// Снимок SQLite и сохранение индекса держат блокировку, вычисление векторов выполняется вне неё.
pub(crate) fn related(
    app: &App,
    query: &str,
    folder: Option<i64>,
    excluded: &HashSet<i64>,
) -> Result<Vec<i64>> {
    if policy::search_prefixes(query).is_empty() {
        return Ok(Vec::new());
    }
    let documents = documents(&app.store.lock().unwrap(), folder)?;
    let question = embed(query);
    let mut changed = Vec::new();
    let mut matches = Vec::new();
    for document in documents {
        let vector = match document.text.as_ref() {
            Some((title, body, search_text)) => note_vector(title, body, search_text),
            None => decode(document.cached.as_deref().unwrap_or_default()),
        };
        let score = similarity(&question, &vector);
        if score >= MIN_SCORE && !excluded.contains(&document.id) {
            matches.push((score, document.updated, document.id, encode(&vector)));
        }
        if document.text.is_some() {
            changed.push((document, encode(&vector)));
        }
    }
    matches.sort_unstable_by(|a, b| {
        b.0.total_cmp(&a.0)
            .then_with(|| (b.1, b.2).cmp(&(a.1, a.2)))
    });
    let st = app.store.lock().unwrap();
    if !changed.is_empty() {
        let tx = st.conn.unchecked_transaction()?;
        {
            let mut save = tx.prepare(
                "INSERT OR IGNORE INTO note_embeddings(note,vector)
                 SELECT id,?5 FROM notes WHERE id=?1 AND title=?2 AND body=?3 AND search_text=?4
                   AND coalesce(trashed,0)=0
                   AND folder NOT IN (SELECT id FROM folders WHERE incognito=1)",
            )?;
            for (document, vector) in changed {
                let (title, body, search_text) = document.text.unwrap();
                save.execute(params![document.id, title, body, search_text, vector])?;
            }
        }
        tx.commit()?;
    }
    let mut current = st.conn.prepare(
        "SELECT EXISTS(SELECT 1 FROM notes n JOIN note_embeddings e ON e.note=n.id
         WHERE n.id=?1 AND e.vector=?2 AND (?3 IS NULL OR n.folder=?3)
           AND coalesce(n.trashed,0)=0 AND n.folder NOT IN (SELECT id FROM folders WHERE incognito=1))",
    )?;
    let mut ids = Vec::new();
    for (_, _, id, vector) in matches {
        if current.query_row(params![id, vector, folder], |row| row.get::<_, bool>(0))? {
            ids.push(id);
            if ids.len() == 12 {
                break;
            }
        }
    }
    Ok(ids)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::SaveInput;

    #[test]
    fn shared_corpus_matches_android_and_compares_old_fts_results() -> Result<()> {
        let corpus = include_str!("../../../tests/semantic-parity.tsv");
        let app = App::open_memory(&std::env::temp_dir().join("mimo-semantic-parity"))?;
        {
            let st = app.store.lock().unwrap();
            for line in corpus.lines() {
                let columns: Vec<_> = line.split('\t').collect();
                if columns[0] != "note" {
                    continue;
                }
                let note = st.save_note(&SaveInput {
                    title: columns[2].into(),
                    body: columns[3].into(),
                    ..Default::default()
                })?;
                let id: i64 = columns[1].parse()?;
                assert_eq!(note.id, id);
                st.conn.execute(
                    "UPDATE notes SET search_text='',updated=?2 WHERE id=?1",
                    params![id, id * 1000],
                )?;
                st.fts_put(id, &note.title, &note.body, "")?;
            }
        }
        for line in corpus.lines().filter(|line| line.starts_with("query\t")) {
            let columns: Vec<_> = line.split('\t').collect();
            let query = columns[1];
            let expected: Vec<i64> = columns[2]
                .split(',')
                .map(str::parse)
                .collect::<std::result::Result<_, _>>()?;
            let ranked = related(&app, query, None, &HashSet::new())?;
            assert_eq!(ranked, expected, "{query}");
            let legacy = policy::topic_query(query);
            let old = if legacy.is_empty() {
                Vec::<i64>::new()
            } else {
                let st = app.store.lock().unwrap();
                let mut statement = st.conn.prepare(
                    "SELECT rowid FROM notes_fts WHERE notes_fts MATCH ?1 ORDER BY rank,rowid",
                )?;
                let rows = statement.query_map([legacy], |row| row.get(0))?;
                rows.collect::<rusqlite::Result<_>>()?
            };
            if query == "ремонт" {
                assert!(old.contains(&4) && !ranked.contains(&4));
            }
            if query == "обсидиан" {
                assert!(old.is_empty() && ranked == vec![5]);
            }
            println!("{query}: старый FTS={old:?}, Android/Rust={ranked:?}");
        }
        Ok(())
    }
}
