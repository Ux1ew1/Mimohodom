use crate::{
    ai::{folders, review, text},
    app::App,
    policy,
    semantic::{self, Vector},
    store::{folder_uid, random_hex, Folder, Note, SaveInput, Store},
};
use anyhow::{anyhow, ensure, Result};
use rusqlite::params;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, BTreeSet, HashMap, HashSet},
    sync::LazyLock,
};

const ARCHIVE_NAME: &str = "Архив сводок колод";
static ARCHIVE_PREFIX: LazyLock<String> =
    LazyLock::new(|| folder_uid("global-sort-archive:")[..24].to_owned());

fn is_archive(folder: &Folder) -> bool {
    folder.uid.starts_with(ARCHIVE_PREFIX.as_str())
}

fn live_note(st: &Store, id: i64) -> Result<Note> {
    ensure!(!st.is_trashed(id)?, "Заметка перемещена в корзину");
    st.note(id)?.ok_or_else(|| anyhow!("Заметка удалена"))
}

pub(crate) fn members(st: &Store, top: i64) -> Result<Vec<i64>> {
    let mut query = st
        .conn
        .prepare("SELECT note FROM note_members WHERE top=?1 ORDER BY note")?;
    let rows = query.query_map([top], |row| row.get(0))?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
}

fn attach(st: &Store, top: i64, members: &[i64]) -> Result<()> {
    st.conn
        .execute("INSERT OR IGNORE INTO note_groups(top) VALUES(?1)", [top])?;
    let mut insert = st
        .conn
        .prepare("INSERT INTO note_members(note,top) VALUES(?1,?2)")?;
    for member in members {
        insert.execute(params![member, top])?;
    }
    Ok(())
}

fn may_add(top: i64, folder: i64, protected: &HashSet<i64>) -> bool {
    if protected.contains(&top) || protected.contains(&folder) {
        return top == folder;
    }
    true
}

pub(crate) fn editor(st: &Store, top: i64) -> Result<Value> {
    let note = live_note(st, top)?;
    let parent = st.top_of(top);
    ensure!(parent == 0 || parent == top, "Заметка уже входит в колоду");
    let current = members(st, top)?;
    let protected = protected_folders(&st.folders()?);
    let assigned: HashSet<_> = memberships(st)?
        .into_iter()
        .flat_map(|(top, members)| std::iter::once(top).chain(members))
        .collect();
    let mut statement = st.conn.prepare(
        "SELECT id,title,folder FROM notes WHERE coalesce(trashed,0)=0 AND id<>?1 ORDER BY updated DESC,id DESC",
    )?;
    let mut rows = statement.query([top])?;
    let mut entries = Vec::new();
    while let Some(row) = rows.next()? {
        let id = row.get::<_, i64>(0)?;
        let folder = row.get::<_, i64>(2)?;
        let selected = current.binary_search(&id).is_ok();
        if selected || (!assigned.contains(&id) && may_add(note.folder, folder, &protected)) {
            entries.push(json!({"id":id,"title":row.get::<_, String>(1)?,"folder":folder}));
        }
    }
    Ok(json!({"top":top,"title":note.title,"members":current,"entries":entries}))
}

pub(crate) fn set_members(st: &Store, top: i64, expected: &[i64], chosen: &[i64]) -> Result<()> {
    let tx = st.conn.unchecked_transaction()?;
    let note = live_note(st, top)?;
    let parent = st.top_of(top);
    let current = members(st, top)?;
    ensure!(
        (parent == 0 || parent == top) && current == expected,
        "Состав колоды изменился. Откройте её заново."
    );
    let selected: BTreeSet<_> = chosen.iter().copied().collect();
    let existing: BTreeSet<_> = current.into_iter().collect();
    let protected = protected_folders(&st.folders()?);
    let mut additions = Vec::new();
    for id in selected.difference(&existing) {
        let member = live_note(st, *id)?;
        ensure!(
            top != *id && st.top_of(*id) == 0 && may_add(note.folder, member.folder, &protected),
            "Одна из заметок перемещена или уже входит в колоду"
        );
        additions.push(*id);
    }
    for id in existing.difference(&selected) {
        tx.execute(
            "DELETE FROM note_members WHERE top=?1 AND note=?2",
            params![top, id],
        )?;
    }
    if !additions.is_empty() {
        attach(st, top, &additions)?;
    }
    st.stacks_cleanup()?;
    tx.commit()?;
    Ok(())
}

pub(crate) fn remove_member(st: &Store, top: i64, id: i64) -> Result<()> {
    let tx = st.conn.unchecked_transaction()?;
    live_note(st, top)?;
    live_note(st, id)?;
    ensure!(
        tx.execute(
            "DELETE FROM note_members WHERE top=?1 AND note=?2",
            params![top, id]
        )? == 1,
        "Состав колоды изменился"
    );
    st.stacks_cleanup()?;
    tx.commit()?;
    Ok(())
}

pub(crate) fn dissolve(st: &Store, top: i64, trash: bool) -> Result<()> {
    let tx = st.conn.unchecked_transaction()?;
    live_note(st, top)?;
    ensure!(!members(st, top)?.is_empty(), "Колода уже разобрана");
    if trash {
        st.write_trashed(top, true, false)?;
    } else {
        st.unstack(top)?;
    }
    tx.commit()?;
    Ok(())
}

fn protected_folders(folders: &[Folder]) -> HashSet<i64> {
    folders
        .iter()
        .filter(|f| f.incognito || is_archive(f))
        .map(|f| f.id)
        .collect()
}

#[derive(Clone, Copy, PartialEq)]
enum Scope {
    Notes,
    Folders,
    All,
}

struct Summary {
    id: i64,
    title: String,
    members: usize,
}

struct Placement {
    notes: Vec<Note>,
    folder: String,
}

pub(crate) struct SortPreview {
    token: String,
    revision: String,
    scope: Scope,
    summaries: Vec<Summary>,
    placements: Vec<Placement>,
}

fn revision(st: &Store, groups: &BTreeMap<i64, Vec<i64>>) -> Result<String> {
    let data = serde_json::to_string(groups)?;
    Ok(format!(
        "{:x}",
        Sha256::digest(format!("{}:{}:{data}", st.current_seq()?, st.revision()?))
    ))
}

fn memberships(st: &Store) -> Result<BTreeMap<i64, Vec<i64>>> {
    let mut statement = st
        .conn
        .prepare("SELECT top,note FROM note_members ORDER BY top,note")?;
    let rows = statement.query_map([], |row| Ok((row.get::<_, i64>(0)?, row.get::<_, i64>(1)?)))?;
    let mut groups = BTreeMap::<i64, Vec<i64>>::new();
    for row in rows {
        let (top, note) = row?;
        groups.entry(top).or_default().push(note);
    }
    Ok(groups)
}

pub(crate) fn prepare(app: &App, mode: &str) -> Result<Value> {
    let scope = match mode {
        "notes" => Scope::Notes,
        "folders" => Scope::Folders,
        "all" => Scope::All,
        _ => return Err(anyhow!("Неизвестный режим сортировки")),
    };
    let (notes, folders, groups, revision) = {
        let st = app.store.lock().unwrap();
        let groups = memberships(&st)?;
        let stamp = revision(&st, &groups)?;
        (st.notes("", None)?, st.folders()?, groups, stamp)
    };
    let excluded = protected_folders(&folders);
    let locations: HashMap<_, _> = notes.iter().map(|n| (n.id, n.folder)).collect();
    let mut assigned = HashSet::new();
    let mut summaries = Vec::new();
    for (top, members) in groups {
        let allowed = scope == Scope::All
            && std::iter::once(&top).chain(&members).all(|id| {
                locations
                    .get(id)
                    .is_some_and(|folder| !excluded.contains(folder))
            });
        assigned.insert(top);
        if allowed {
            summaries.push((top, members.len()));
        } else {
            assigned.extend(members);
        }
    }
    let mut summary_ids: HashMap<_, _> = summaries.into_iter().collect();
    let mut summaries = Vec::new();
    let mut eligible = Vec::new();
    for note in notes {
        if let Some(members) = summary_ids.remove(&note.id) {
            summaries.push(Summary {
                id: note.id,
                title: note.title,
                members,
            });
        } else if !assigned.contains(&note.id) && !excluded.contains(&note.folder) {
            eligible.push(note);
        }
    }
    let placements = plan(eligible, &folders, &excluded, scope != Scope::Notes);
    let preview = SortPreview {
        token: random_hex(12),
        revision,
        scope,
        summaries,
        placements,
    };
    let result = json!({"token":preview.token,
        "eligible":preview.placements.iter().map(|p| p.notes.len()).sum::<usize>(),
        "decks":preview.placements.iter().filter(|p| p.notes.len()>1).count(),
        "summaries":preview.summaries.iter().map(|s| json!({"id":s.id,"title":s.title,"members":s.members})).collect::<Vec<_>>(),
    });
    *app.sort_preview.lock().unwrap() = Some(preview);
    Ok(result)
}

pub(crate) fn apply(app: &App, token: &str, fate: &str) -> Result<Value> {
    ensure!(
        matches!(fate, "archive" | "trash"),
        "Укажите, куда поместить сводки"
    );
    let mut pending = app.sort_preview.lock().unwrap();
    let preview = pending
        .as_ref()
        .filter(|p| p.token == token)
        .ok_or_else(|| anyhow!("Предпросмотр недоступен. Запустите сортировку заново."))?;
    let st = app.store.lock().unwrap();
    let tx = st.conn.unchecked_transaction()?;
    ensure!(
        revision(&st, &memberships(&st)?)? == preview.revision,
        "Коллекция изменилась. Откройте новый предпросмотр."
    );

    let archive = if fate == "archive" && !preview.summaries.is_empty() {
        archive(&st)?
    } else {
        0
    };
    for summary in &preview.summaries {
        if fate == "trash" {
            st.write_trashed(summary.id, true, false)?;
        } else {
            st.unstack(summary.id)?;
            st.move_note(summary.id, archive)?;
        }
    }
    let mut decks = 0;
    let mut moved = 0;
    let mut destinations = HashMap::new();
    for placement in &preview.placements {
        let first = &placement.notes[0];
        let folder = if preview.scope == Scope::Notes {
            first.folder
        } else if placement.folder.is_empty() {
            0
        } else if let Some(id) = destinations.get(&placement.folder) {
            *id
        } else {
            let id = st.write_folder(&placement.folder, true)?;
            ensure!(id > 0, "Недопустимое имя папки");
            destinations.insert(placement.folder.clone(), id);
            id
        };
        if placement.notes.len() > 1 {
            let top = create_summary(&st, &placement.notes, folder)?;
            let source_ids: Vec<_> = placement.notes.iter().map(|n| n.id).collect();
            attach(&st, top, &source_ids)?;
            decks += 1;
        } else if first.folder != folder {
            st.move_note(first.id, folder)?;
            moved += 1;
        }
    }
    tx.commit()?;
    let result =
        json!({"decks":decks,"moved":moved,"summaries":preview.summaries.len(),"fate":fate});
    *pending = None;
    Ok(result)
}

fn archive(st: &Store) -> Result<i64> {
    let folders = st.folders()?;
    if let Some(folder) = folders.iter().find(|f| is_archive(f) && !f.incognito) {
        return Ok(folder.id);
    }
    for index in 1..=u32::MAX {
        let name = if index == 1 {
            ARCHIVE_NAME.to_owned()
        } else {
            format!("{ARCHIVE_NAME} {index}")
        };
        let key = policy::folder_key(&name);
        let uid = format!("{}{index:08x}", ARCHIVE_PREFIX.as_str());
        if folders.iter().all(|f| f.key != key && f.uid != uid) {
            return st.insert_folder(&name, &key, &uid, true);
        }
    }
    Err(anyhow!("Не удалось создать архив сводок"))
}

fn create_summary(st: &Store, notes: &[Note], folder: i64) -> Result<i64> {
    let mut lines = Vec::new();
    for note in notes {
        let title = note.title.split_whitespace().collect::<Vec<_>>().join(" ");
        let body = note.body.split_whitespace().collect::<Vec<_>>().join(" ");
        let excerpt = text::excerpt(&body, "", 140);
        lines.push(if excerpt.is_empty() || excerpt == title {
            format!("- {title}")
        } else {
            format!("- {title} — {excerpt}")
        });
    }
    let input = SaveInput {
        title: notes[0].title.clone(),
        body: lines.join("\n"),
        folder: Some(folder),
        lead: -1,
        ..Default::default()
    };
    Ok(st.write_note(&input, None, None)?.id)
}

struct Entry {
    vector: Vector,
    topics: BTreeSet<String>,
    theme: String,
    words: BTreeSet<String>,
}

fn plan(
    notes: Vec<Note>,
    folders: &[Folder],
    excluded: &HashSet<i64>,
    sort_folders: bool,
) -> Vec<Placement> {
    let existing: BTreeMap<_, _> = folders
        .iter()
        .filter(|f| sort_folders && !excluded.contains(&f.id))
        .map(|f| (f.key.clone(), semantic::embed(&f.name)))
        .collect();
    let mut names: HashMap<_, _> = folders
        .iter()
        .map(|f| (f.key.clone(), f.name.clone()))
        .collect();
    let mut blocked: HashSet<_> = folders
        .iter()
        .filter(|f| excluded.contains(&f.id))
        .map(|f| f.key.clone())
        .collect();
    blocked.insert(policy::folder_key(ARCHIVE_NAME));
    let mut features: HashMap<String, Vec<usize>> = HashMap::new();
    let mut counts = HashMap::new();
    let mut entries = Vec::new();
    for (i, note) in notes.iter().enumerate() {
        let search = policy::search_text(&policy::metadata_read(&note.metadata));
        let vector = semantic::note_vector(&note.title, &note.body, &search);
        let theme = semantic::primary_topic(&vector)
            .map(|name| {
                let key = policy::folder_key(name);
                names.entry(key.clone()).or_insert_with(|| name.to_owned());
                key
            })
            .unwrap_or_default();
        let topics: BTreeSet<_> = folders::topics(note)
            .into_iter()
            .map(|topic| {
                let key = policy::folder_key(&topic);
                names
                    .entry(key.clone())
                    .or_insert_with(|| folders::display(&topic));
                key
            })
            .collect();
        let mut categories = topics.clone();
        if !theme.is_empty() {
            categories.insert(theme.clone());
        }
        for key in categories {
            *counts.entry(key.clone()).or_insert(0) += 1;
            features.entry(format!("t:{key}")).or_default().push(i);
        }
        let words = review::words(note);
        for word in &words {
            features.entry(format!("w:{word}")).or_default().push(i);
        }
        entries.push(Entry {
            vector,
            topics,
            theme,
            words,
        });
    }
    let mut placed = vec![false; notes.len()];
    let mut result = Vec::new();
    for (i, seed) in entries.iter().enumerate() {
        if placed[i] {
            continue;
        }
        placed[i] = true;
        let mut vicinity = HashSet::new();
        for topic in seed.topics.iter().chain(std::iter::once(&seed.theme)) {
            if let Some(indices) = features.get(&format!("t:{topic}")) {
                vicinity.extend(indices.iter().copied());
            }
        }
        for word in &seed.words {
            vicinity.extend(features[&format!("w:{word}")].iter().copied());
        }
        let mut candidates: Vec<_> = vicinity
            .into_iter()
            .filter(|&j| !placed[j] && (sort_folders || notes[j].folder == notes[i].folder))
            .map(|j| (j, similarity(seed, &entries[j])))
            .filter(|(_, score)| *score >= 0.52)
            .collect();
        candidates.sort_unstable_by(|(a, x), (b, y)| {
            y.total_cmp(x).then_with(|| notes[*a].id.cmp(&notes[*b].id))
        });
        let mut group = vec![i];
        for (j, _) in candidates {
            if group.len() == 8 {
                break;
            }
            if group[1..]
                .iter()
                .all(|&k| similarity(&entries[k], &entries[j]) >= 0.52)
            {
                group.push(j);
                placed[j] = true;
            }
        }
        let folder = if sort_folders {
            let key = choose_folder(&group, &entries, &existing, &counts, &blocked);
            names.get(&key).cloned().unwrap_or_default()
        } else {
            String::new()
        };
        result.push(Placement {
            notes: group.into_iter().map(|i| notes[i].clone()).collect(),
            folder,
        });
    }
    result
}

fn similarity(a: &Entry, b: &Entry) -> f64 {
    semantic::similarity(&a.vector, &b.vector)
        + if a.topics.is_disjoint(&b.topics) {
            0.0
        } else {
            0.30
        }
        + if a.words.is_disjoint(&b.words) {
            0.0
        } else {
            0.10
        }
}

fn choose_folder(
    group: &[usize],
    entries: &[Entry],
    existing: &BTreeMap<String, Vector>,
    counts: &HashMap<String, usize>,
    blocked: &HashSet<String>,
) -> String {
    let mut votes = BTreeMap::new();
    let valid = |key: &String| {
        !blocked.contains(key)
            && (existing.contains_key(key) || counts.get(key).copied().unwrap_or(0) >= 2)
    };
    for &i in group {
        let entry = &entries[i];
        let mut matches: BTreeMap<_, f64> = entry
            .topics
            .iter()
            .filter(|key| valid(key))
            .map(|key| (key.clone(), 1.0))
            .collect();
        if valid(&entry.theme) {
            matches.entry(entry.theme.clone()).or_insert(0.65);
        }
        for (key, vector) in existing {
            if blocked.contains(key) {
                continue;
            }
            let score = semantic::similarity(&entry.vector, vector);
            if score >= 0.48 {
                matches
                    .entry(key.clone())
                    .and_modify(|v| *v = v.max(score))
                    .or_insert(score);
            }
        }
        for (key, weight) in matches {
            *votes.entry(key).or_insert(0.0) += weight;
        }
    }
    votes
        .into_iter()
        .filter(|(_, score)| *score >= 0.45 * group.len() as f64)
        .max_by(|(a, x), (b, y)| {
            x.total_cmp(y)
                .then_with(|| existing.contains_key(a).cmp(&existing.contains_key(b)))
                .then_with(|| b.cmp(a))
        })
        .map(|(key, _)| key)
        .unwrap_or_default()
}
