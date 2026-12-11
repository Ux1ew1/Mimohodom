use crate::{app::App, store::Store};
use anyhow::{anyhow, ensure, Context, Result};
use serde_json::{json, Value};
use std::{
    fs::{self, File, OpenOptions},
    io::{self, Read, Write},
    path::{Path, PathBuf},
    process::{Child, Command, Stdio},
    sync::{atomic::{AtomicBool, Ordering}, Arc, Mutex},
    time::Duration,
};

#[derive(Default)]
pub struct Runtime {
    pub runner: Mutex<Option<PathBuf>>,
    operation: Mutex<()>,
    running: Mutex<Option<(i64, Arc<AtomicBool>)>>,
}

impl Runtime {
    pub(crate) fn new() -> Self {
        Self { runner: Mutex::new(std::env::var_os("MIMO_GGUF_RUNNER").map(PathBuf::from)), ..Default::default() }
    }
}

pub(crate) fn selected(st: &Store) -> bool { st.setting("ai.mode").as_deref() == Some("local") }

fn model_dir(app: &App) -> PathBuf { app.dir.join("gguf") }

pub(crate) fn info(app: &App, st: &Store) -> Value {
    let runner = app.local.runner.lock().unwrap().as_ref().is_some_and(|p| p.is_file());
    let installed = model_dir(app).join("model.gguf").is_file();
    json!({"mode":if selected(st) {"local"} else {"cloud"}, "runner":runner,
        "model":if installed { st.setting("ai.localName").unwrap_or_else(|| "model.gguf".into()) } else { String::new() }})
}

pub fn import(app: &App, source: &Path) -> Result<String> {
    let _operation = app.local.operation.try_lock().map_err(|_| anyhow!("Дождитесь окончания работы локальной модели"))?;
    ensure!(source.extension().is_some_and(|ext| ext.eq_ignore_ascii_case("gguf")), "Выберите файл GGUF");
    let mut input = File::open(source).context("Файл модели недоступен")?;
    let mut header = [0;24];
    input.read_exact(&mut header).context("Файл GGUF повреждён")?;
    let version = u32::from_le_bytes(header[4..8].try_into().unwrap());
    let tensors = u64::from_le_bytes(header[8..16].try_into().unwrap());
    ensure!(&header[..4] == b"GGUF" && matches!(version,2 | 3) && tensors > 0, "Файл GGUF повреждён или не содержит весов");
    let dir = model_dir(app);
    fs::create_dir_all(&dir)?;
    let part = dir.join(format!("{}.part", crate::store::random_hex(8)));
    let result = (|| -> Result<()> {
        let mut file = OpenOptions::new().write(true).create_new(true).open(&part)?;
        file.write_all(&header)?;
        io::copy(&mut input, &mut file).context("Не удалось скопировать модель. Проверьте свободное место")?;
        file.sync_all()?;
        drop(file);
        fs::rename(&part, dir.join("model.gguf")).context("Не удалось сохранить модель")?;
        Ok(())
    })();
    if result.is_err() { let _ = fs::remove_file(&part); }
    result?;
    let name = source.file_name().unwrap_or_default().to_string_lossy().into_owned();
    app.store.lock().unwrap().set_setting("ai.localName",&name)?;
    Ok(name)
}

pub(crate) fn verify_ready(app: &App) -> Result<()> {
    ensure!(app.local.runner.lock().unwrap().as_ref().is_some_and(|file| file.is_file()), "Движок GGUF не установлен в этой сборке");
    ensure!(model_dir(app).join("model.gguf").is_file(), "Импортируйте локальную модель GGUF");
    Ok(())
}

pub(crate) fn cancel(app: &App, chat: i64) -> Result<()> {
    let active = app.local.running.lock().unwrap();
    let (_, flag) = active.as_ref().filter(|(id,_)| *id == chat).ok_or_else(|| anyhow!("Локальный запрос уже завершён"))?;
    flag.store(true, Ordering::Release);
    Ok(())
}

pub(crate) fn run<T>(app: &App, chat: i64, work: impl FnOnce(&AtomicBool) -> Result<T>) -> Result<T> {
    let flag = {
        let mut active = app.local.running.lock().unwrap();
        ensure!(active.is_none(), "Локальная модель уже занята");
        let flag = Arc::new(AtomicBool::new(false));
        *active = Some((chat, flag.clone()));
        flag
    };
    let result = work(&flag);
    *app.local.running.lock().unwrap() = None;
    result
}

pub(crate) fn generate(app: &App, input: &[String], max_tokens: i64, cancel: &AtomicBool) -> Result<String> {
    let _operation = app.local.operation.try_lock().map_err(|_| anyhow!("Сейчас импортируется модель GGUF"))?;
    verify_ready(app)?;
    let runner = app.local.runner.lock().unwrap().clone().unwrap();
    let mut command = Command::new(runner);
    command.current_dir(model_dir(app)).stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        command.creation_flags(0x08000000);
    }
    let mut child = Worker(command.spawn().context("Не удалось запустить движок GGUF")?);
    let stdout = drain(child.0.stdout.take().unwrap(), 1024 * 1024);
    let stderr = drain(child.0.stderr.take().unwrap(), 1024 * 1024);
    {
        let mut stdin = child.0.stdin.take().unwrap();
        let tokens = if max_tokens > 0 { max_tokens.min(2048) } else { 2048 };
        let write = (|| -> io::Result<()> {
            writeln!(stdin, "{} {}", tokens, input.len())?;
            for body in input {
                writeln!(stdin, "{}", body.len())?;
                stdin.write_all(body.as_bytes())?;
            }
            Ok(())
        })();
        if let Err(e) = write {
            if e.kind() != io::ErrorKind::BrokenPipe { return Err(e.into()); }
        }
    }
    let status = loop {
        ensure!(!cancel.load(Ordering::Acquire), "Генерация отменена");
        if let Some(status) = child.0.try_wait()? { break status; }
        std::thread::sleep(Duration::from_millis(40));
    };
    let output = stdout.join().map_err(|_| anyhow!("Не удалось получить ответ"))??;
    let errors = stderr.join().map_err(|_| anyhow!("Не удалось получить диагностику модели"))??;
    if !status.success() {
        let log = String::from_utf8_lossy(&errors).to_lowercase();
        if ["mimo_error:memory","out of memory","bad_alloc","failed to allocate","cannot allocate","not enough memory"].iter().any(|hint| log.contains(hint)) {
            return Err(anyhow!("Недостаточно оперативной памяти для этой модели GGUF"));
        }
        if log.contains("mimo_error:context") {
            return Err(anyhow!("Запрос не помещается в контекст модели. Сократите сообщение или начните новый чат"));
        }
        return Err(anyhow!("Не удалось загрузить или запустить модель GGUF. Проверьте формат и совместимость модели"));
    }
    let answer = String::from_utf8_lossy(&output).trim().to_owned();
    ensure!(!answer.is_empty(), "Модель GGUF вернула пустой ответ");
    Ok(answer)
}

fn drain(mut source: impl Read + Send + 'static, cap: usize) -> std::thread::JoinHandle<io::Result<Vec<u8>>> {
    std::thread::spawn(move || {
        let mut output = Vec::new();
        let mut buffer = [0; 4096];
        loop {
            let n = source.read(&mut buffer)?;
            if n == 0 { return Ok(output); }
            let excess = (output.len() + n).saturating_sub(cap);
            if excess > 0 { output.drain(..excess); }
            output.extend_from_slice(&buffer[..n]);
        }
    })
}

struct Worker(Child);
impl Drop for Worker {
    fn drop(&mut self) {
        if self.0.try_wait().ok().flatten().is_none() {
            let _ = self.0.kill();
            let _ = self.0.wait();
        }
    }
}
