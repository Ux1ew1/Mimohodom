//! ИИ на компьютере (этап 2): облако Polza.AI, чат по заметкам, заметка по картинкам, фоновый
//! помощник (проверка заметок, стопки, выжимки, папки по темам, вопросы о планах), видео YouTube.

pub mod assistant;
pub mod chat;
pub mod checkin;
mod attention;
pub(crate) mod progress;
pub mod local;
pub mod folders;
pub mod keys;
pub(crate) mod memory;
pub mod polza;
pub mod review;
pub mod store;
pub mod text;
pub mod video;
pub mod video_run;
