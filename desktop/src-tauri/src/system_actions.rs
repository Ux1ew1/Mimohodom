use base64::{engine::general_purpose::STANDARD, Engine};
use image::{DynamicImage, ImageReader, RgbaImage};
use serde_json::{json, Value};
use std::{
    fs::File,
    io::{Cursor, Read},
    path::Path,
    sync::Mutex,
};
use tauri::{AppHandle, Emitter, Manager, State};

const MAX_TEXT: usize = 256 * 1024;
const MAX_IMAGE: usize = 32 * 1024 * 1024;

#[derive(Default)]
pub struct PendingAction(Mutex<Option<&'static str>>);

pub fn request(app: &AppHandle, action: &'static str) {
    *app.state::<PendingAction>().0.lock().unwrap() = Some(action);
    super::show_main(app);
    let _ = app.emit_to("main", "system-action", ());
}

#[tauri::command]
pub fn take_system_action(state: State<'_, PendingAction>) -> Option<&'static str> {
    state.0.lock().unwrap().take()
}

#[tauri::command]
pub async fn clipboard_note() -> Result<Value, String> {
    tauri::async_runtime::spawn_blocking(read_clipboard)
        .await
        .map_err(|error| error.to_string())?
}

fn read_clipboard() -> Result<Value, String> {
    let mut clipboard = arboard::Clipboard::new().map_err(|error| error.to_string())?;
    if let Ok(files) = clipboard.get().file_list() {
        match files.as_slice() {
            [file] => return open_file(file),
            [] => {}
            _ => return Err("Скопируйте один текстовый файл или одну фотографию".into()),
        }
    }
    if let Ok(image) = clipboard.get_image() {
        let width = u32::try_from(image.width).map_err(|_| "Картинка слишком большая")?;
        let height = u32::try_from(image.height).map_err(|_| "Картинка слишком большая")?;
        if image.bytes.len() > 128 * 1024 * 1024 {
            return Err("Картинка слишком большая".into());
        }
        let rgba = RgbaImage::from_raw(width, height, image.bytes.into_owned())
            .ok_or("Не удалось прочитать картинку")?;
        return encode_image(DynamicImage::ImageRgba8(rgba));
    }
    match clipboard.get_text() {
        Ok(text) => text_note(text),
        Err(arboard::Error::ContentNotAvailable) => {
            Err("Скопируйте текст или картинку в буфер обмена".into())
        }
        Err(error) => Err(error.to_string()),
    }
}

fn text_note(text: String) -> Result<Value, String> {
    if text.len() > MAX_TEXT {
        return Err("Текст больше 256 КБ".into());
    }
    if text.trim().is_empty() {
        return Err("В буфере пустой текст".into());
    }
    Ok(json!({"body":text}))
}

fn open_file(path: &Path) -> Result<Value, String> {
    let ext = path
        .extension()
        .and_then(|ext| ext.to_str())
        .unwrap_or("")
        .to_ascii_lowercase();
    let limit = match ext.as_str() {
        "txt" | "md" => MAX_TEXT,
        "jpg" | "jpeg" | "png" => MAX_IMAGE,
        _ => return Err("Скопируйте файл TXT, MD, JPG или PNG".into()),
    };
    if !path.is_file() {
        return Err("Файл недоступен".into());
    }
    let mut bytes = Vec::new();
    File::open(path)
        .and_then(|file| file.take(limit as u64 + 1).read_to_end(&mut bytes))
        .map_err(|error| error.to_string())?;
    if bytes.len() > limit {
        return Err("Файл слишком большой".into());
    }
    if limit == MAX_TEXT {
        return text_note(
            String::from_utf8(bytes).map_err(|_| "Текстовый файл должен быть в UTF-8")?,
        );
    }
    let mut reader = ImageReader::new(Cursor::new(bytes))
        .with_guessed_format()
        .map_err(|error| error.to_string())?;
    let mut limits = image::Limits::default();
    limits.max_image_width = Some(16_384);
    limits.max_image_height = Some(16_384);
    limits.max_alloc = Some(128 * 1024 * 1024);
    reader.limits(limits);
    encode_image(reader.decode().map_err(|error| error.to_string())?)
}

fn encode_image(image: DynamicImage) -> Result<Value, String> {
    if image.width() == 0 || image.height() == 0 {
        return Err("Не удалось прочитать картинку".into());
    }
    let image = image.thumbnail(1600, 1600).into_rgb8();
    let mut bytes = Vec::new();
    image::codecs::jpeg::JpegEncoder::new_with_quality(&mut bytes, 88)
        .encode_image(&image)
        .map_err(|error| error.to_string())?;
    Ok(json!({"image":STANDARD.encode(bytes)}))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn clipboard_preserves_text_and_converts_images_to_note_attachments() {
        assert_eq!(
            text_note("Строка\nТекст".into()).unwrap(),
            json!({"body":"Строка\nТекст"})
        );
        assert!(text_note("   ".into()).is_err());
        let value = encode_image(DynamicImage::new_rgba8(1800, 900)).unwrap();
        let bytes = STANDARD.decode(value["image"].as_str().unwrap()).unwrap();
        let decoded =
            image::load_from_memory_with_format(&bytes, image::ImageFormat::Jpeg).unwrap();
        assert_eq!((decoded.width(), decoded.height()), (1600, 800));
    }
}
