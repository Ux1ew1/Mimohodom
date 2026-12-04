use crate::policy;
use regex::Regex;
use serde_json::{json, Value};
use std::{ops::Range, sync::LazyLock};

static WORDS: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"[\p{L}\p{N}]+").unwrap());

pub(crate) struct Highlights(Vec<String>);

impl Highlights {
    pub(crate) fn new(query: &str) -> Self {
        Self(policy::search_prefixes(query))
    }

    fn matches<'a>(&'a self, text: &'a str) -> impl Iterator<Item = Range<usize>> + 'a {
        WORDS
            .find_iter(text)
            .filter(|word| {
                let word = policy::normalize(word.as_str());
                self.0.iter().any(|prefix| word.starts_with(prefix))
            })
            .map(|word| word.range())
    }

    pub(crate) fn ranges(&self, text: &str) -> Vec<[usize; 2]> {
        self.matches(text)
            .map(|range| selection(text, range))
            .collect()
    }

    pub(crate) fn location(&self, title: &str, body: &str) -> Value {
        if self.0.is_empty() {
            return Value::Null;
        }
        if let Some(range) = self.matches(body).next() {
            return json!({"field":"body","range":selection(body,range)});
        }
        if let Some(range) = self.matches(title).next() {
            return json!({"field":"title","range":selection(title,range)});
        }
        Value::Null
    }

    pub(crate) fn snippet(&self, body: &str) -> String {
        if self.0.is_empty() {
            return body.chars().take(400).collect();
        }
        let first = self.matches(body).next();
        let start = first
            .map(|found| {
                let line_start = body[..found.start].rfind('\n').map_or(0, |p| p + 1);
                let context = body[..found.start]
                    .char_indices()
                    .rev()
                    .nth(40)
                    .map_or(0, |(p, _)| p);
                // Сохраняем начало короткого абзаца, а в длинном оставляем до 40 знаков до совпадения.
                line_start.max(context)
            })
            .unwrap_or(0);
        let end = body[start..]
            .char_indices()
            .nth(320)
            .map_or(body.len(), |(p, _)| start + p);
        format!(
            "{}{}{}",
            if start == 0 { "" } else { "…" },
            &body[start..end],
            if end == body.len() { "" } else { "…" }
        )
    }
}

fn selection(text: &str, range: Range<usize>) -> [usize; 2] {
    let start = text[..range.start].encode_utf16().count();
    [start, start + text[range].encode_utf16().count()]
}
