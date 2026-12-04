//! Ядро «Мимоходом» для Windows и macOS: хранилище, правила, синхронизация с телефоном и
//! другими компьютерами. Без интерфейса: его подключает `src-tauri` (или отладочный сервер).

pub mod ai;
pub mod api;
mod backup;
mod commands;
mod decks;
pub mod app;
mod plans;
pub mod policy;
pub mod reminders;
mod search;
mod semantic;
pub mod store;
pub mod sync;
mod today;
