"use strict";
// Интерфейс «Мимоходом» для компьютера. Вся логика данных — в ядре (Rust), сюда приходят команды `rpc`.

const tauri = window.__TAURI__;
async function rpc(cmd, args = {}) {
  if (tauri && tauri.core) return tauri.core.invoke("rpc", { cmd, args });
  const r = await fetch("/rpc", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ cmd, args }) });
  const j = await r.json();
  if (j.error) throw new Error(j.error);
  return j.ok;
}
const $ = (s, root = document) => root.querySelector(s);
const el = (tag, props = {}, ...kids) => {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(props)) {
    if (k === "class") e.className = v;
    else if (k === "text") e.textContent = v;
    else if (k.startsWith("on")) e.addEventListener(k.slice(2), v);
    else if (v !== false && v != null) e.setAttribute(k, v === true ? "" : v);
  }
  for (const kid of kids.flat()) if (kid != null) e.append(kid.nodeType ? kid : document.createTextNode(kid));
  return e;
};

const S = {
  view: "notes", folder: null, query: "", notes: [], folders: [], draft: null, dirty: false, searchReturn: null, sorting: false,
  draftWrite: Promise.resolve(), draftState: "", editorBusy: false, addingImages: false,
  grid: false, imgCache: new Map(), sync: null, lastStatus: "", lastPeerSync: 0, code: null,
  chat: null, chats: [], messages: [], attach: [], ai: null, assist: null, assistSig: "", assistLog: null, videoWatching: false, modalClose: null,
  chatFilter: "all", chatMatches: [], chatModel: "",
  cal: null, fired: [], firedSig: "", shown: 200,
  todayAnswers: new Map(),
};

// ---------- общие помощники ----------
function toast(text, err = false) {
  const t = $("#toast");
  t.textContent = text; t.className = "toast" + (err ? " err" : "");
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => t.classList.add("hidden"), err ? 6000 : 2800);
}
const fail = (e) => toast(String(e && e.message ? e.message : e), true);

function modal(build) {
  return new Promise((resolve) => {
    const m = $("#modal");
    const close = (v) => { S.modalClose = null; m.classList.add("hidden"); m.replaceChildren(); resolve(v); };
    S.modalClose = close;
    m.replaceChildren(el("div", { class: "box" }, build(close)));
    m.classList.remove("hidden");
    m.onclick = (ev) => { if (ev.target === m) close(null); };
  });
}
function askText(title, initial = "", ok = "Готово", maxlength) {
  return modal((close) => {
    const input = el("input", { class: "field", value: initial, style: "width:100%", maxlength });
    input.addEventListener("keydown", (e) => { if (e.key === "Enter" && !e.isComposing) close(input.value); });
    setTimeout(() => { input.focus(); input.select(); }, 0);
    return [el("h3", { text: title }), input, el("div", { class: "btns" },
      el("button", { class: "secondary", text: "Отмена", onclick: () => close(null) }),
      el("button", { class: "primary", text: ok, onclick: () => close(input.value) }))];
  });
}
function confirmBox(title, text, ok = "Удалить") {
  return modal((close) => [el("h3", { text: title }), el("div", { class: "note", text }), el("div", { class: "btns" },
    el("button", { class: "secondary", text: "Отмена", onclick: () => close(false) }),
    el("button", { class: "primary", style: "background:var(--red)", text: ok, onclick: () => close(true) }))]);
}
async function imageUrl(name) {
  if (S.imgCache.has(name)) return S.imgCache.get(name);
  const url = await rpc("image_get", { name });
  if (url) S.imgCache.set(name, url);
  return url;
}
function fmtDate(ms) { return new Date(ms).toLocaleString("ru-RU", { day: "numeric", month: "short", hour: "2-digit", minute: "2-digit" }); }
function toLocalInput(ms) {
  if (!ms) return "";
  const d = new Date(ms), p = (n) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}T${p(d.getHours())}:${p(d.getMinutes())}`;
}
const REPEATS = [["0", "Не повторять"], ["1", "Каждый день"], ["2", "Каждую неделю"], ["3", "Каждый месяц"], ["4", "Каждый год"], ["5", "По списку дат"]];
const LEADS = [["-1", "Как в настройках"], ["0", "В момент события"], ["5", "За 5 минут"], ["15", "За 15 минут"], ["30", "За 30 минут"], ["60", "За час"], ["1440", "За день"], ["2880", "За 2 дня"], ["4320", "За 3 дня"], ["10080", "За неделю"]];
const URGENT_LEADS = [["-1", "Как в настройках"], ["1440", "За день"], ["720", "За 12 часов"], ["180", "За 3 часа"], ["60", "За час"], ["15", "За 15 минут"]];

// ---------- боковая панель ----------
function renderSide() {
  for (const b of document.querySelectorAll(".nav")) b.classList.toggle("active", b.dataset.view === S.view);
  const box = $("#folders"); box.replaceChildren();
  const total = S.folders.reduce((a, f) => a + f.notes, 0);
  const all = el("button", { class: "folder" + (S.folder === null ? " active" : ""), onclick: () => selectFolder(null) },
    el("span", { text: "Все заметки" }));
  box.append(all);
  for (const f of S.folders) {
    const row = el("button", { class: "folder" + (S.folder === f.id ? " active" : ""), onclick: () => selectFolder(f.id),
      oncontextmenu: (e) => { e.preventDefault(); folderMenu(f); } },
      el("span", { text: f.name }), el("span", { class: "count",
        text: f.incognito ? "Инкогнито · " + f.notes : String(f.notes) }));
    box.append(row);
  }
  box.append(el("button", { class: "folder", text: "Корзина", onclick: () => openTrash().catch(fail) }));
}
async function openTrash() {
  const rows = await rpc("trash_list");
  const action = await modal(close => [el("h3", { text: "Корзина" }),
    rows.length ? el("div", { class: "trash-list" }, ...rows.map(([id, title, trashed, count]) => {
      const days = Math.max(1, Math.ceil(30 - (Date.now() - trashed) / 86400000));
      return el("div", { class: "offer" },
        el("div", { text: count > 1 ? title + " · Колода (" + count + ")" : title }),
        el("div", { class: "muted", text: "До удаления: " + days + " дн." }),
        el("div", { class: "btns" },
          el("button", { class: "secondary", text: "Восстановить", onclick: () => close({ cmd: "restore_note", id, count }) }),
          el("button", { class: "danger", text: "Удалить навсегда", onclick: () => close({ cmd: "purge_note", id, count }) })));
    })) : null,
    rows.length ? el("button", { class: "danger", text: "Очистить корзину", onclick: () => close({ cmd: "purge_trash" }) })
      : el("p", { text: "Корзина пуста" }),
    el("button", { class: "secondary", text: "Закрыть", onclick: () => close(null) })
  ]);
  if (!action) return;
  const { cmd, id, count } = action;
  if (cmd === "purge_trash" && !(await confirmBox("Очистить корзину?", "Все заметки в корзине будут удалены навсегда.", "Очистить"))) return;
  if (cmd === "purge_note" && !(await confirmBox("Удалить навсегда?",
    count > 1 ? "Будет удалена вся колода из корзины." : "Заметку будет невозможно восстановить.", "Удалить"))) return;
  await rpc(cmd, { id });
  await reload();
  toast(cmd === "restore_note" ? (count > 1 ? "Колода восстановлена" : "Заметка восстановлена")
    : cmd === "purge_trash" ? "Корзина очищена" : "Удалено навсегда");
  await openTrash();
}
async function folderMenu(f) {
  const act = await modal((close) => [el("h3", { text: f.name }),
    el("div", { class: "btns", style: "justify-content:flex-start;flex-wrap:wrap" },
      el("button", { class: "secondary", text: "Переименовать", onclick: () => close("rename") }),
      el("button", { class: "secondary", text: f.incognito ? "Выключить инкогнито" : "Включить инкогнито", onclick: () => close("incognito") }),
      el("button", { class: "danger", text: "Удалить папку", onclick: () => close("delete") }),
      el("button", { class: "secondary", text: "Закрыть", onclick: () => close(null) }))]);
  try {
    if (act === "rename") {
      const name = await askText("Новое имя папки", f.name, "Переименовать");
      if (name) { await rpc("rename_folder", { id: f.id, name }); await reload(); }
    } else if (act === "incognito") {
      ++searchGeneration;
      S.notes = S.notes.filter(n => !n.related);
      renderList();
      await rpc("folder_incognito", { id: f.id, on: !f.incognito });
      await reload();
      if (S.dirty) renderEditor();
      else if (S.draft?.id) await refreshOpen();
      toast(f.incognito ? "Инкогнито выключено" : "Инкогнито включено");
    } else if (act === "delete") {
      if (await confirmBox("Удалить папку?", "Заметки не удалятся, они останутся в «Все заметки».")) {
        await rpc("delete_folder", { id: f.id });
        if (S.folder === f.id) S.folder = null;
        await reload();
      }
    }
  } catch (e) { fail(e); }
}
async function selectFolder(id) {
  if (!(await leaveEditor())) return;
  S.shown = SHOW_STEP;
  S.searchReturn = null;
  $("#notes").scrollTop = 0;
  S.folder = id; S.view = "notes"; showView(); await reload();
}

// ---------- список заметок ----------
const SHOW_STEP = 200;
let searchGeneration = 0;
async function loadNotes() {
  const generation = ++searchGeneration;
  const args = { query: S.query, folder: S.folder };
  const exact = await rpc("notes", args);
  if (generation !== searchGeneration) return;
  S.notes = exact;
  if (args.query.trim()) rpc("related_notes", { ...args, exclude: exact.map(n => n.id) }).then(related => {
    if (generation !== searchGeneration || $("#search").value !== args.query) return;
    const ids = new Set(exact.map(n => n.id));
    S.notes = exact.concat(related.filter(n => !ids.has(n.id)).map(n => ({ ...n, related: true })));
    renderList();
  }).catch(fail);
}
async function reload() {
  S.folders = await rpc("folders");
  if (S.folder !== null && !S.folders.some((f) => f.id === S.folder)) S.folder = null;
  await loadNotes();
  renderSide(); renderList();
}
function renderList() {
  const box = $("#notes");
  const scroll = box.scrollTop;
  box.classList.toggle("grid", S.grid);
  box.replaceChildren();
  if (!S.notes.length) {
    box.append(el("div", { class: "empty", text: S.query ? "Ничего не найдено" : "Здесь пока нет заметок. Нажмите «Новая заметка»." }));
    return;
  }
  // Рисуем по частям: на десятках тысяч заметок сразу все карточки подвесили бы окно.
  const shown = S.notes.slice(0, S.shown);
  for (const n of shown) {
    const card = el("button", { class: "card" + (n.member_of ? " member" : "") + (S.draft && S.draft.id === n.id ? " active" : ""), onclick: () => openNote(n.id, S.query).catch(fail),
      oncontextmenu: e => { e.preventDefault(); deckMenu(n).catch(fail); }, "data-note-id": n.id });
    if (n.images.length) {
      const img = el("img", { class: "thumb", alt: "" });
      imageUrl(n.images[0]).then((u) => { if (u) img.src = u; else img.remove(); });
      card.append(img);
    }
    const meta = el("div", { class: "m" }, el("span", { text: fmtDate(n.updated) }));
    if (n.related) meta.append(el("span", { class: "tag", text: "По смыслу" }));
    if (n.important) meta.append(el("span", { class: "tag", text: n.importantDone ? "Важно · Выполнено" : "Важно · В работе" }));
    if (n.reminder) meta.append(el("span", { class: "tag", text: "⏰ " + fmtDate(n.reminder) }));
    if (n.images.length > 1) meta.append(el("span", { text: n.images.length + " фото" }));
    if (n.suggestion) meta.append(el("span", { class: "tag suggest", title: n.suggestion_reason, text: "💡 напомнить " + fmtDate(n.suggestion) }));
    if (n.stack) meta.append(el("span", { class: "tag stack", role: "button", title: "Показать или скрыть исходные заметки", text: "Колода · " + n.stack.count + (n.stack.expanded ? " ▾" : " ▸"), onclick: (e) => { e.stopPropagation(); toggleStack(n.id); } }));
    card.append(el("div", { class: "t" }, highlightText(n.title, n.titleHighlights)),
      el("div", { class: "b" }, highlightText(n.body, n.bodyHighlights)), meta);
    box.append(card);
  }
  if (S.notes.length > shown.length) {
    box.append(el("button", { class: "secondary", style: "grid-column:1/-1", text: "Показать ещё (" + (S.notes.length - shown.length) + ")", onclick: () => { S.shown += SHOW_STEP; renderList(); } }));
  }
  box.scrollTop = scroll;
}

function highlightText(text, ranges = []) {
  const nodes = [];
  let at = 0;
  for (const [start, end] of ranges) {
    nodes.push(text.slice(at, start), el("mark", { text: text.slice(start, end) }));
    at = end;
  }
  nodes.push(text.slice(at));
  return nodes;
}

// ---------- редактор ----------
function draftFromNote(n) {
  return {
    id: n.id, uid: n.uid, stamp: n.sync_ts, seq: n.sync_seq, updated: n.updated,
    title: n.title_auto ? "" : n.title, body: n.body, images: [...n.images], folder: n.folder,
    reminder: n.reminder, repeat: n.repeat, lead: n.lead, reminderTimes: n.reminderTimes,
    plan: n.plan, stack: n.stack, member_of: n.member_of, suggestion: n.suggestion || 0, suggestionDates: n.suggestionDates,
    important: n.important, importantDone: n.importantDone, urgentLead: n.urgentLead, attention: n.attention,
    reason: n.suggestion_reason || "",
  };
}
let openGeneration = 0;
async function openNote(id, query = "") {
  const generation = ++openGeneration;
  const returnTo = query ? { query, folder: S.folder, scroll: $("#notes").scrollTop, id } : null;
  if (!(await leaveEditor())) return;
  const previous = S.draft;
  const n = await rpc("note", { id, query, opened: true });
  if (openGeneration !== generation || S.draft !== previous || S.dirty || S.editorBusy || S.addingImages
      || (returnTo && (returnTo.query !== $("#search").value || returnTo.query !== S.query || returnTo.folder !== S.folder))) return;
  if (!n) { await reload(); return; }
  S.draft = draftFromNote(n);
  S.searchReturn = returnTo;
  S.dirty = false; renderEditor(); renderList();
  if (n.searchLocation) revealMatch(n);
}
function revealMatch(note) {
  const { field, range } = note.searchLocation;
  const input = $(field === "body" ? "#e-body" : "#e-title");
  if (!input?.value) return;
  const source = field === "body" ? note.body : note.title;
  const [start, end] = range.map(i => source.slice(0, i).replace(/\r\n?/g, "\n").length);
  input.focus({ preventScroll: true });
  input.setSelectionRange(start, end);
  if (field !== "body") return;
  const style = getComputedStyle(input);
  const measure = el("div", { class: "search-measure" });
  for (const name of ["font", "letterSpacing", "lineHeight", "padding", "tabSize"]) measure.style[name] = style[name];
  measure.style.width = input.clientWidth + "px";
  const anchor = el("span", { text: input.value.slice(start, end) });
  measure.append(input.value.slice(0, start), anchor);
  document.body.append(measure);
  input.scrollTop = Math.max(0, anchor.offsetTop - input.clientHeight / 3);
  measure.remove();
}
async function newNote({ body = "", fromSystem = false } = {}) {
  if (!(await leaveEditor())) return false;
  ++openGeneration;
  S.searchReturn = null;
  S.draft = { id: null, title: "", body, reminder: 0, repeat: 0, lead: -1, images: [], folder: fromSystem ? 0 : S.folder || 0 };
  if (fromSystem) { S.view = "notes"; showView(); }
  S.dirty = false; renderEditor(); renderList();
  if (body) markDirty();
  setTimeout(() => { const t = $("#e-body"); if (t) t.focus(); }, 0);
  return true;
}
async function deckMenu(item) {
  if (!await leaveEditor()) return;
  const note = await rpc("note", { id: item.id });
  if (!note) return;
  const action = await modal(close => [el("h3", { text: note.title }),
    el("div", { class: "btns deck-actions" },
      note.member_of ? el("button", { class: "secondary", text: "Открыть сводку", onclick: () => close("top") }) : null,
      note.member_of ? el("button", { class: "secondary", text: "Убрать из колоды", onclick: () => close("remove") })
        : el("button", { class: "primary", text: note.stack ? "Изменить состав колоды" : "Собрать колоду",
          onclick: () => close("members") }),
      note.stack ? el("button", { class: "secondary", text: "Разобрать колоду", onclick: () => close("dissolve") }) : null,
      el("button", { class: "secondary", text: "Закрыть", onclick: () => close(null) }))]);
  if (action === "top") return openNote(note.member_of);
  if (action === "members") return editDeck(note.id);
  if (action === "remove") {
    await rpc("deck_remove_member", { top: note.member_of, id: note.id });
  } else if (action === "dissolve") {
    const fate = await modal(close => [
      el("h3", { text: "Разобрать колоду?" }),
      el("div", { class: "note", text: "Исходные заметки вернутся в список." }),
      el("div", { class: "btns deck-actions" },
        el("button", { class: "secondary", text: "Отмена", onclick: () => close(null) }),
        el("button", { class: "secondary", text: "Оставить сводку", onclick: () => close("keep") }),
        el("button", { class: "danger", text: "Сводку в корзину", onclick: () => close("trash") }))]);
    if (!fate) return;
    await rpc("deck_dissolve", { top: note.id, trash: fate === "trash" });
  } else {
    return;
  }
  await reload();
  await refreshDeckEditor();
}

async function refreshDeckEditor() {
  const current = S.draft;
  if (!current?.id || S.dirty) return;
  const note = await rpc("note", { id: current.id });
  if (S.draft !== current || S.dirty) return;
  if (!note) { closeEditor(); return; }
  S.draft = draftFromNote(note);
  renderEditor();
}

async function editDeck(top) {
  const data = await rpc("deck_editor", { top });
  const selected = new Set(data.members);
  const chosen = await modal(close => {
    const count = el("span", { class: "note", role: "status" });
    const filter = el("input", { type: "search", class: "field", placeholder: "Найти заметку",
      "aria-label": "Найти заметку для колоды", oninput: render });
    const list = el("div", { class: "modal-scroll" });
    const save = el("button", { class: "primary", text: "Сохранить состав",
      onclick: () => close([...selected]) });
    function updateCount() {
      count.textContent = "Исходных заметок: " + selected.size;
      save.disabled = !data.members.length && !selected.size;
    }
    function render() {
      const query = filter.value.trim().toLocaleLowerCase("ru");
      const shown = data.entries.filter(entry => !query || entry.title.toLocaleLowerCase("ru").includes(query));
      const first = shown.filter(entry => selected.has(entry.id));
      const rest = shown.filter(entry => !selected.has(entry.id));
      list.replaceChildren(...first.concat(rest).slice(0, 150).map(entry => el("div", { class: "row" },
        el("label", {}, el("input", { type: "checkbox", checked: selected.has(entry.id), onchange: e => {
          if (e.target.checked) selected.add(entry.id);
          else selected.delete(entry.id);
          updateCount();
        } }), entry.title, el("small", { class: "muted",
          text: S.folders.find(folder => folder.id === entry.folder)?.name || "Все заметки" })))));
      if (shown.length > 150) list.append(el("p", { class: "note", text: "Уточните поиск, чтобы увидеть остальные заметки." }));
      if (!shown.length) list.append(el("p", { text: "Подходящих заметок нет" }));
    }
    render(); updateCount();
    return [el("h3", { text: "Состав колоды" }), el("p", { class: "note", text: "Сводка · " + data.title }),
      filter, list, el("div", { class: "btns" }, count,
        el("button", { class: "secondary", text: "Отмена", onclick: () => close(null) }), save)];
  });
  if (!chosen) return;
  await rpc("deck_set_members", { top, expected: data.members, members: chosen });
  await reload();
  await refreshDeckEditor();
  toast("Состав колоды сохранён");
}
async function leaveEditor() {
  if (S.editorBusy || S.addingImages) return false;
  if (S.draft && S.dirty) {
    const d = S.draft;
    try {
      if (d.id || d.title.trim() || d.body.trim() || d.images.length || d.reminder) {
        return await saveDraft(true);
      }
      await editorAction(discardDraft);
    } catch (e) {
      fail(e);
      return false;
    }
  }
  return true;
}
function closeEditor() {
  ++openGeneration;
  const returnTo = S.searchReturn;
  S.searchReturn = null;
  S.draft = null; S.dirty = false; renderEditor(); renderList();
  if (returnTo?.query === S.query && returnTo.folder === S.folder) {
    $("#notes").scrollTop = returnTo.scroll;
    $(`.card[data-note-id="${returnTo.id}"]`)?.focus({ preventScroll: true });
  }
}
function queueDraftWrite(cmd, args) {
  const write = () => rpc(cmd, args);
  S.draftWrite = S.draftWrite.then(write, write);
  return S.draftWrite;
}
async function discardDraft() {
  if (!S.dirty) return;
  await queueDraftWrite("editor_draft_discard");
  S.dirty = false;
  updateFoot();
}
async function editorAction(action) {
  if (S.editorBusy || S.addingImages) return false;
  const editor = $("#editor");
  S.editorBusy = editor.inert = true;
  try { return await action(); }
  finally { S.editorBusy = editor.inert = false; }
}
const PLAN_KINDS = { step: "Шаг", item: "Взять", time: "Когда", person: "Кто", place: "Где", note: "Заметка" };
function readPlan(raw) {
  try { const plan = JSON.parse(raw); if (Array.isArray(plan?.nodes)) return plan; } catch { /* Пустой план. */ }
  return { v: 1, nodes: [] };
}
function planLabel(step) {
  return [step.t, step.w, step.at && fmtDate(step.at)].filter(Boolean).join(" · ");
}
function planList(nodes, depth = 1) {
  if (!Array.isArray(nodes) || !nodes.length || depth > 3) return null;
  return el("ol", {}, nodes.filter(step => step?.t).map(step =>
    el("li", {}, (step.d ? "✓ " : "") + planLabel(step), planList(step.c, depth + 1))));
}
function editPlanStep(step = {}) {
  return modal(close => {
    const text = el("input", { class: "field", maxlength: 200, value: step.t, "aria-label": "Пункт плана" });
    const who = el("input", { class: "field", maxlength: 60, value: step.w, "aria-label": "Ответственный" });
    const at = el("input", { class: "field", type: "datetime-local", value: toLocalInput(step.at) });
    const kind = el("select", { class: "field", onchange: update },
      Object.entries(PLAN_KINDS).map(([value, name]) => el("option", { value, text: name })));
    kind.value = PLAN_KINDS[step.k] ? step.k : "step";
    function update() { at.disabled = !["step", "item", "time"].includes(kind.value); }
    update();
    return [el("h3", { text: step.id ? "Изменить пункт" : "Новый пункт" }),
      el("label", {}, "Тип ", kind), el("p", {}, el("label", {}, "Пункт ", text)),
      el("p", {}, el("label", {}, "Ответственный ", who)), el("p", {}, el("label", {}, "Срок ", at)),
      el("div", { class: "btns" },
        el("button", { class: "secondary", text: "Отмена", onclick: () => close(null) }),
        el("button", { class: "primary", text: "Готово", onclick: () => {
          if (!text.value.trim()) { text.focus(); return; }
          const date = !at.disabled && at.value ? new Date(at.value).getTime() : 0;
          close({ k: kind.value, t: text.value.trim(), w: who.value.trim(), at: date || 0,
            d: ["step", "item"].includes(kind.value) && !!step.d });
        } }))];
  });
}

async function saveDraft(silent = false) {
  return editorAction(() => commitDraft(silent));
}
async function commitDraft(silent) {
  const d = S.draft;
  if (!d || (!S.dirty && d.id)) return true;
  // В новую заметку вставили только ссылки на видео: предложим сводку вместо заметки-ссылки (не при автосохранении).
  if (!silent && !d.id && !d.images.length && !d.title.trim()) {
    let info = null;
    try { info = await rpc("video_info", { text: d.body }); } catch (_) { /* сохраняем как обычную заметку */ }
    if (info && info.only_links) {
      const choice = await offerVideo(info.links, true);
      if (choice === null) return false;
      if (choice === "start") {
        if (await startVideo(info.links)) { await discardDraft(); closeEditor(); }
        return false;
      }
    }
  }
  try {
    await queueDraftWrite("editor_draft_set", { ...d });
    S.draftState = "Черновик сохранён";
  } catch (e) {
    S.draftState = "Не удалось сохранить черновик";
    throw e;
  } finally {
    updateFoot();
  }
  let result = await rpc("editor_draft_save");
  if (result.conflict) {
    const copy = await modal((close) => [
      el("h3", { text: "Исходная заметка изменилась" }),
      el("div", { class: "note", text: "Сохраните свои правки отдельной заметкой. Текущая версия исходной заметки сохранится." }),
      el("div", { class: "btns" },
        el("button", { class: "secondary", text: "Продолжить редактирование", onclick: () => close(false) }),
        el("button", { class: "primary", text: "Сохранить отдельной заметкой", onclick: () => close(true) })),
    ]);
    if (!copy) return false;
    result = await rpc("editor_draft_save", { copy: true });
  }
  const saved = result.note;
  S.draft = draftFromNote({ ...saved, stack: saved.id === d.id ? d.stack : null });
  S.dirty = false;
  renderEditor();
  if (!silent) toast("Сохранено");
  await reload().catch(fail);
  return true;
}
function markDirty() {
  const d = S.draft;
  S.dirty = true;
  S.draftState = "Сохраняем черновик…";
  updateFoot();
  const write = queueDraftWrite("editor_draft_set", { ...d, images: [...d.images] });
  function showState(text) {
    if (S.draft !== d || S.draftWrite !== write) return;
    S.draftState = text;
    updateFoot();
  }
  write.then(() => showState("Черновик сохранён"), () => showState("Не удалось сохранить черновик"));
}
function updateFoot() {
  const f = $("#e-state");
  if (f) f.textContent = S.dirty ? S.draftState : S.draft?.id ? "Сохранено" : "Новая заметка";
  $("#e-discard")?.classList.toggle("hidden", !S.dirty);
}

function shrinkToJpeg(file) {
  return new Promise((resolve, reject) => {
    const url = URL.createObjectURL(file), img = new Image();
    img.onload = () => {
      const max = 2048, k = Math.min(1, max / Math.max(img.width, img.height));
      const c = document.createElement("canvas");
      c.width = Math.max(1, Math.round(img.width * k)); c.height = Math.max(1, Math.round(img.height * k));
      const g = c.getContext("2d"); g.fillStyle = "#fff"; g.fillRect(0, 0, c.width, c.height); g.drawImage(img, 0, 0, c.width, c.height);
      URL.revokeObjectURL(url);
      c.toBlob((b) => b ? resolve(b) : reject(new Error("Не удалось сжать картинку")), "image/jpeg", 0.86);
    };
    img.onerror = () => { URL.revokeObjectURL(url); reject(new Error("Не удалось открыть картинку")); };
    img.src = url;
  });
}
function blobToBase64(blob) {
  return new Promise((res, rej) => { const r = new FileReader(); r.onload = () => res(String(r.result).split(",")[1]); r.onerror = rej; r.readAsDataURL(blob); });
}
async function addImages(files) {
  const d = S.draft;
  if (!d || S.editorBusy || S.addingImages) return;
  S.addingImages = true;
  try {
    for (const f of files) {
      if (d.images.length >= 8) { toast("В заметке не больше 8 картинок", true); break; }
      if (!f.type.startsWith("image/")) continue;
      try {
        const data = await blobToBase64(await shrinkToJpeg(f));
        d.images.push(await rpc("image_add", { data }));
        markDirty();
      } catch (e) { fail(e); }
    }
    renderStrip();
  } finally {
    S.addingImages = false;
  }
}
async function editPhoto(draft, index) {
  const name = draft.images[index];
  if (S.editorBusy || S.addingImages) return;
  S.addingImages = true;
  try {
    const url = await imageUrl(name);
    if (!url) throw new Error("Картинка пока недоступна на этом компьютере");
    const image = new Image();
    image.src = url;
    await image.decode();
    const rotated = document.createElement("canvas");
    const preview = el("canvas", { class: "photo-preview", "aria-label": "Предпросмотр фотографии" });
    const crop = ["Слева", "Сверху", "Справа", "Снизу"].map(label =>
      el("input", { type: "range", min: 0, max: 99, value: 0, "aria-label": "Обрезать " + label.toLowerCase(), oninput: draw }));
    let turns = 0;
    function rotate() {
      rotated.width = turns % 2 ? image.naturalHeight : image.naturalWidth;
      rotated.height = turns % 2 ? image.naturalWidth : image.naturalHeight;
      const ctx = rotated.getContext("2d");
      ctx.translate(rotated.width / 2, rotated.height / 2);
      ctx.rotate(turns * Math.PI / 2);
      ctx.drawImage(image, -image.naturalWidth / 2, -image.naturalHeight / 2);
      draw();
    }
    function draw() {
      const [left, top, right, bottom] = crop.map((input, i) => {
        input.max = 99 - Number(crop[(i + 2) % 4].value);
        return Math.floor(Number(input.value) * (i % 2 ? rotated.height : rotated.width) / 100);
      });
      preview.width = rotated.width - left - right;
      preview.height = rotated.height - top - bottom;
      const ctx = preview.getContext("2d", { alpha: false });
      ctx.fillStyle = "#fff";
      ctx.fillRect(0, 0, preview.width, preview.height);
      ctx.drawImage(rotated, -left, -top);
    }
    rotate();
    const save = await modal(close => [
      el("h3", { text: "Обработка фотографии" }), preview,
      el("div", { class: "row" }, ...[-1, 1].map(step => el("button", {
        class: "secondary", text: step < 0 ? "Повернуть влево" : "Повернуть вправо",
        onclick: () => { turns = (turns + step + 4) % 4; rotate(); }
      }))),
      el("fieldset", { class: "photo-crop" }, el("legend", { text: "Обрезка" }),
        crop.map((input, i) => el("label", {}, ["Слева", "Сверху", "Справа", "Снизу"][i], input))),
      el("div", { class: "btns" },
        el("button", { class: "secondary", text: "Отмена", onclick: () => close(false) }),
        el("button", { class: "primary", text: "Применить к заметке", onclick: () => close(true) })),
    ]);
    if (!save || (!turns && crop.every(input => Number(input.value) === 0))) return;
    const blob = await new Promise((resolve, reject) => preview.toBlob(
      b => b ? resolve(b) : reject(new Error("Не удалось обработать картинку")), "image/jpeg", 0.9));
    const data = await blobToBase64(blob);
    const edited = await rpc("image_add", { data });
    if (S.draft === draft && draft.images[index] === name) {
      draft.images[index] = edited;
      markDirty();
    }
  } finally {
    S.addingImages = false;
    renderStrip();
  }
}

function renderStrip() {
  const box = $("#e-strip"); if (!box || !S.draft) return;
  const draft = S.draft;
  box.replaceChildren();
  draft.images.forEach((name, i) => {
    const img = el("img", { alt: "" });
    imageUrl(name).then((u) => { if (u) img.src = u; }).catch(fail);
    const move = step => {
      if (S.addingImages || S.editorBusy) return;
      [draft.images[i], draft.images[i + step]] = [draft.images[i + step], draft.images[i]];
      markDirty(); renderStrip();
    };
    box.append(el("div", { class: "img" },
      el("button", { class: "photo-edit", title: "Обработать фото " + (i + 1), "aria-label": "Обработать фото " + (i + 1),
        onclick: () => editPhoto(draft, i).catch(fail) }, img),
      el("button", { class: "x", title: "Убрать", "aria-label": "Убрать фото " + (i + 1), onclick: () => {
        if (S.addingImages || S.editorBusy) return;
        draft.images.splice(i, 1); markDirty(); renderStrip();
      } }, "×"),
      el("div", { class: "photo-order" }, ...[-1, 1].map(step => el("button", {
        class: "compact", disabled: !draft.images[i + step],
        "aria-label": "Фото " + (i + 1) + (step < 0 ? " левее" : " правее"),
        onclick: () => move(step)
      }, step < 0 ? "←" : "→")))));
  });
}

function renderNotePreview(preview, body) {
  const focused = document.activeElement?.dataset.checkAt;
  const fragment = document.createDocumentFragment();
  let offset = 0, formatted = false;
  for (const line of body.value.split("\n")) {
    const { indent, marker, kind, body: content } = NoteFormat.prefix(line);
    const { text, flags } = NoteFormat.parse(content);
    formatted ||= !!marker || text !== content;
    const row = el("div", { class: "note-preview-line" }, indent);
    if (kind === "check") {
      const at = offset + indent.length + 3;
      const check = el("input", { type: "checkbox", checked: marker[3].toLowerCase() === "x",
        "data-check-at": at, "aria-label": text || "Пункт списка", onchange: e => {
          body.setRangeText(e.target.checked ? "x" : " ", at, at + 1, "preserve");
          body.dispatchEvent(new Event("input"));
        } });
      row.append(check, " ");
    } else {
      row.append(kind === "bullet" ? "• " : marker);
    }
    for (let at = 0; at < text.length;) {
      let end = at + 1;
      while (flags[at] === flags[end]) end++;
      let part = document.createTextNode(text.slice(at, end));
      for (const [bit, tag] of [[1, "em"], [2, "strong"], [4, "del"]]) {
        if (flags[at] & bit) part = el(tag, {}, part);
      }
      row.append(part);
      at = end;
    }
    fragment.append(row);
    offset += line.length + 1;
  }
  preview.classList.toggle("hidden", !formatted);
  preview.replaceChildren(formatted ? fragment : "");
  if (focused !== undefined) preview.querySelector(`[data-check-at="${focused}"]`)?.focus({ preventScroll: true });
}
function renderEditor() {
  const host = $("#editor"), split = $(".split");
  if (!S.draft) { host.classList.add("hidden"); split.classList.add("no-editor"); host.replaceChildren(); return; }
  host.classList.remove("hidden"); split.classList.remove("no-editor");
  const d = S.draft;
  const privateFolder = S.folders.some(f => f.id === d.folder && f.incognito);
  const title = el("input", { class: "title", id: "e-title", placeholder: "Название (необязательно)", value: d.title, oninput: (e) => { d.title = e.target.value; markDirty(); } });
  const preview = el("div", { class: "note-preview hidden", role: "region", "aria-label": "Текст с форматированием" });
  const body = el("textarea", { id: "e-body", placeholder: "Что записать?", oninput: (e) => {
    d.body = e.target.value; markDirty(); renderNotePreview(preview, body);
    clearTimeout(refreshVideo.timer); refreshVideo.timer = setTimeout(refreshVideo, 400);
  } });
  body.value = d.body;
  const planBox = el("div", { class: "note-plan" });
  const plan = readPlan(d.plan);
  function updatePlan() {
    d.plan = d.changedPlan = plan.nodes.length ? JSON.stringify(plan) : "";
    markDirty();
    drawPlan();
  }
  async function addStep(nodes, parent = null) {
    const ids = new Set();
    let count = 0;
    const gather = (list, depth) => {
      if (!Array.isArray(list) || depth > 3) return;
      for (const step of list) {
        count++; ids.add(step?.id); gather(step?.c, depth + 1);
      }
    };
    gather(plan.nodes, 1);
    if (count >= 120) { toast("В плане может быть до 120 пунктов"); return; }
    const data = await editPlanStep();
    if (!data || S.draft !== d) return;
    if (parent) nodes = parent.c ??= [];
    let number = 1;
    while (ids.has("n" + number)) number++;
    nodes.push({ ...data, id: "n" + number });
    updatePlan();
  }
  async function makePlan(checklist) {
    if (!await leaveEditor()) return;
    await editorAction(async () => {
      const current = S.draft;
      const preview = await rpc("plan_preview", { id: current.id, stamp: current.stamp, checklist });
      const use = await modal(close => [el("h3", { text: "Предпросмотр плана" }),
        el("div", { class: "modal-scroll" },
          el("p", { text: "Текущий план" }), planList(readPlan(preview.before).nodes) || el("p", { text: "План пуст" }),
          el("p", { text: checklist ? "Предложенный чек-лист" : "Предложенный план" }), planList(preview.plan.nodes)),
        el("div", { class: "btns" },
          el("button", { class: "secondary", text: "Отмена", onclick: () => close(false) }),
          el("button", { class: "primary", text: "Применить к черновику", onclick: () => close(true) }))]);
      if (!use) return;
      const latest = await rpc("note", { id: current.id });
      if (latest?.sync_ts !== preview.stamp || !latest.aiAllowed) {
        toast("Заметка изменилась или стала недоступна для ИИ. Запросите новый план.", true);
        return;
      }
      current.plan = current.changedPlan = JSON.stringify(preview.plan);
      markDirty(); renderEditor();
    });
  }
  function showSteps(nodes, depth) {
    if (!Array.isArray(nodes) || depth > 2) return;
    for (const [index, step] of nodes.entries()) {
      if (!step || typeof step.t !== "string") continue;
      const row = el("div", { style: "padding-left:" + depth * 14 + "px" });
      const label = el("label");
      if (["step", "item"].includes(step.k)) {
        label.append(el("input", { type: "checkbox", checked: step.d, onchange: e => {
          step.d = e.target.checked; d.plan = d.changedPlan = JSON.stringify(plan); markDirty();
        } }));
      }
      label.append(document.createTextNode(planLabel(step)));
      row.append(label, el("button", { class: "compact", text: "Изменить", onclick: async () => {
        const change = await editPlanStep(step);
        if (change && S.draft === d) { Object.assign(step, change); updatePlan(); }
      } }),
      el("button", { class: "compact", text: "↑", "aria-label": "Выше", disabled: index === 0, onclick: () => {
        [nodes[index - 1], nodes[index]] = [step, nodes[index - 1]]; updatePlan();
      } }),
      el("button", { class: "compact", text: "↓", "aria-label": "Ниже", disabled: index === nodes.length - 1, onclick: () => {
        [nodes[index + 1], nodes[index]] = [step, nodes[index + 1]]; updatePlan();
      } }),
      depth < 2 ? el("button", { class: "compact", text: "Подпункт", onclick: () => addStep(null, step).catch(fail) }) : null,
      el("button", { class: "compact", text: "Удалить пункт", onclick: async () => {
        if (await confirmBox("Удалить пункт?", step.c?.length ? "Будут удалены и его подпункты." : step.t)) {
          nodes.splice(index, 1); updatePlan();
        }
      } }));
      planBox.append(row); showSteps(step.c, depth + 1);
    }
  }
  function drawPlan() {
    planBox.replaceChildren();
    showSteps(plan.nodes, 0);
    planBox.append(el("div", { class: "opts" }, el("button", { class: "secondary", text: "Добавить пункт плана",
      onclick: () => addStep(plan.nodes).catch(fail) }),
      d.id && !privateFolder ? el("button", { class: "secondary", text: "Разобрать план", onclick: () => makePlan(false).catch(fail) }) : null,
      d.id && !privateFolder ? el("button", { class: "secondary", text: "Собрать чек-лист", onclick: () => makePlan(true).catch(fail) }) : null));
  }
  drawPlan();
  const formatBar = el("div", { class: "opts" });
  for (const [label, style] of [["Жирный", 2], ["Курсив", 1], ["Зачеркнуть", 4], ["Список", "bullet"], ["Нумерация", "number"], ["Чекбокс", "check"]]) {
    formatBar.append(el("button", { class:"secondary", text:label, onmousedown:e => e.preventDefault(), onclick:() => {
      const change = NoteFormat.change(body.value, body.selectionStart, body.selectionEnd, style);
      const direction = body.selectionDirection, scroll = body.scrollTop;
      body.focus();
      if (change.text === body.value) return;
      body.value = change.text;
      body.setSelectionRange(change.start, change.end, direction);
      body.scrollTop = scroll;
      body.dispatchEvent(new Event("input"));
    } }));
  }
  let videoLinks = [];
  const videoBtn = el("button", { class: "secondary hidden", text: "Сводка видео", title: "Сделать отдельную заметку-сводку по ссылке на YouTube из текста", onclick: async () => {
    if (await offerVideo(videoLinks, false) === "start") await startVideo(videoLinks);
  } });
  async function refreshVideo() {
    try { videoLinks = (await rpc("video_info", { text: d.body })).links; videoBtn.classList.toggle("hidden", !videoLinks.length); } catch (_) { /* кнопка просто не появится */ }
  }
  const rem = el("input", { type: "datetime-local", value: toLocalInput(d.reminder), onchange: (e) => {
    d.reminder = e.target.value ? new Date(e.target.value).getTime() : 0; markDirty(); syncOpts();
  } });
  const clearRem = el("button", { class: "danger", text: "Сбросить", onclick: () => { d.reminder = 0; rem.value = ""; markDirty(); syncOpts(); } });
  const rep = el("select", { onchange: (e) => { d.repeat = +e.target.value; syncOpts(); markDirty(); } }, REPEATS.map(([v, t]) => el("option", { value: v, text: t })));
  rep.value = String(d.repeat);
  const lead = el("select", { onchange: (e) => { d.lead = +e.target.value; markDirty(); } }, LEADS.map(([v, t]) => el("option", { value: v, text: t })));
  lead.value = String(d.lead);
  const important = el("input", { type: "checkbox", checked: d.important, onchange: e => {
    d.important = e.target.checked;
    if (!d.important) d.importantDone = false;
    markDirty(); syncOpts();
  } });
  const urgent = el("select", { onchange: e => { d.urgentLead = +e.target.value; markDirty(); } },
    URGENT_LEADS.map(([value, text]) => el("option", { value, text })));
  urgent.value = String(d.urgentLead ?? -1);
  const urgentLabel = el("label", {}, "Предупредить о сроке", urgent);
  const status = el("button", { class: "secondary", onclick: () => {
    d.importantDone = !d.importantDone; markDirty(); syncOpts();
  } });
  const taskState = el("span", { class: "note", role: "status" });
  const reminderLabel = document.createTextNode("");
  const fold = el("select", { onchange: (e) => { d.folder = +e.target.value; markDirty(); } },
    el("option", { value: "0", text: "Все заметки" }), S.folders.map((f) => el("option", { value: String(f.id), text: f.name })));
  fold.value = String(d.folder);
  const pick = el("input", { type: "file", accept: "image/*", multiple: true, class: "hidden", onchange: (e) => { addImages([...e.target.files]); e.target.value = ""; } });
  const listDates = el("div", { class: "opts" });
  function renderDates() {
    listDates.replaceChildren();
    if (d.repeat !== 5 || !d.reminder) return;
    let stored;
    try { stored = JSON.parse(d.reminderTimes || "[]"); } catch { stored = []; }
    const dates = [...new Set([d.reminder, ...(Array.isArray(stored) ? stored : []).filter(t => t >= d.reminder)])].sort((a,b) => a-b);
    function change(next) {
      next = [...new Set(next)].sort((a,b) => a-b);
      if (next.length > 40) { toast("В серии может быть до 40 дат"); return; }
      d.reminder = next[0] || 0; rem.value = toLocalInput(d.reminder);
      d.reminderTimes = d.changedTimes = JSON.stringify(next);
      markDirty(); syncOpts();
    }
    for (const date of dates) listDates.append(el("button", { class: "secondary", title: "Убрать дату", text: fmtDate(date) + " ×", onclick: () => change(dates.filter(t => t !== date)) }));
    const extra = el("input", { type: "datetime-local", "aria-label": "Ещё одна дата" });
    listDates.append(extra, el("button", { class: "secondary", text: "Добавить дату", onclick: () => {
      const t = new Date(extra.value).getTime(); if (t > Date.now()) change([...dates, t]); else toast("Выберите будущую дату");
    } }));
  }
  function syncOpts() {
    renderDates();
    const on = !!d.reminder;
    rep.disabled = !on; lead.disabled = !on; clearRem.classList.toggle("hidden", !on);
    reminderLabel.textContent = d.important ? "Срок сдачи" : "Напомнить";
    urgentLabel.classList.toggle("hidden", !d.important);
    urgent.disabled = !on;
    status.classList.toggle("hidden", !d.important);
    taskState.classList.toggle("hidden", !d.important);
    taskState.textContent = d.importantDone ? "Выполнено" : "В работе";
    status.textContent = d.importantDone ? "Вернуть в работу" : "Отметить выполненной";
  }
  const foot = el("div", { class: "foot" }, el("div", { class: "grow", id: "e-state", role: "status" }),
    !privateFolder && d.attention >= 0 ? el("span", { class: "note", text: "Внимание помощника · " + d.attention + " из 8" }) : null,
    d.id && !privateFolder ? el("button", { class: "secondary", text: "Обсудить", onclick: async () => {
      try {
        if (!(await leaveEditor())) return;
        S.chat = await rpc("note_chat", { id: S.draft.id }); S.attach = []; S.view = "chat"; showView();
      } catch (e) { fail(e); }
    } }) : null,
    d.id ? el("button", { class: "secondary", text: "Колода", onclick: () => deckMenu(d).catch(fail) }) : null,
    d.id ? el("button", { class: "danger", text: "В корзину", onclick: () => editorAction(async () => {
      const message = S.dirty ? "Заметку можно будет восстановить. Черновик будет удалён." : "Заметку можно будет восстановить.";
      const latest = await rpc("note", { id: d.id });
      if (!latest) return;
      const choice = latest.stack ? await modal(close => [
        el("h3", { text: "Что переместить в корзину?" }),
        el("p", { text: message }),
        el("div", { class: "btns" },
          el("button", { class: "secondary", text: "Отмена", onclick: () => close(null) }),
          el("button", { class: "secondary", text: "Только сводку, исходные вернуть в список", onclick: () => close("summary") }),
          el("button", { class: "danger", text: "Колоду целиком", onclick: () => close("whole") })),
      ]) : await confirmBox("Переместить в корзину?", message, "В корзину");
      if (choice) {
        await rpc("trash_note", { id: d.id, wholeStack: choice === "whole" });
        await discardDraft();
        closeEditor();
        await reload();
      }
    }).catch(fail) }) : null,
    el("button", { class: "secondary hidden", id: "e-discard", text: "Удалить черновик", onclick: () => editorAction(async () => {
      if (await confirmBox("Удалить черновик?", "Правки из черновика будут удалены.")) {
        await discardDraft();
        closeEditor();
        await reload();
      }
    }).catch(fail) }),
    el("button", { class: "secondary", text: "Закрыть", onclick: async () => { if (await leaveEditor()) closeEditor(); } }),
    el("button", { class: "save", text: "Сохранить", onclick: () => saveDraft().catch(fail) }));
  const banner = el("div", { class: "banner" + (d.suggestion && !privateFolder ? "" : " hidden") }, el("span", { class: "txt", text: d.suggestion ? "Помощник предлагает: " + (d.suggestionDates || [d.suggestion]).map(fmtDate).join(", ") + (d.reason ? " — " + d.reason : "") : "" }),
    el("button", { class: "compact main", text: "Поставить напоминание", onclick: () => { const dates = (d.suggestionDates || [d.suggestion]).filter(t => t > Date.now());
      if (!dates.length) { toast("Предложенные даты прошли"); return; }
      d.reminder = dates[0]; d.repeat = dates.length > 1 ? 5 : 0; rep.value = String(d.repeat);
      d.reminderTimes = d.changedTimes = JSON.stringify(dates); rem.value = toLocalInput(d.reminder); d.suggestion = 0; banner.classList.add("hidden"); markDirty(); syncOpts(); } }),
    el("button", { class: "compact", text: "Скрыть", onclick: async () => { try { await rpc("suggestion_dismiss", { id: d.id }); d.suggestion = 0; banner.classList.add("hidden"); await reload(); } catch (e) { fail(e); } } }));
  host.replaceChildren(title, el("hr"), banner, formatBar, body, preview, planBox, el("div", { class: "strip", id: "e-strip" }),
    el("div", { class: "opts" },
      el("button", { class: "secondary", text: "+ Картинка", onclick: () => pick.click() }), pick, videoBtn,
      el("label", {}, reminderLabel, rem, clearRem), el("label", {}, rep), el("label", {}, lead),
      el("label", {}, "Папка", fold)),
    el("div", { class: "opts" }, el("label", {}, important, "Важно"), urgentLabel, taskState, status),
    listDates, foot);
  syncOpts(); renderStrip(); renderNotePreview(preview, body); updateFoot(); refreshVideo();
  host.onpaste = (e) => { const files = [...(e.clipboardData?.files || [])].filter((f) => f.type.startsWith("image/")); if (files.length) { e.preventDefault(); addImages(files); } };
  host.ondragover = (e) => e.preventDefault();
  host.ondrop = (e) => { e.preventDefault(); addImages([...e.dataTransfer.files]); };
}

// ---------- видео YouTube ----------
// Сводки по ссылкам: платный запрос к модели, которая сама смотрит ролик. Как на телефоне: окно с ценой,
// отдельная заметка на ролик, затем предложение добавить её в общую заметку по той же теме.
const VIDEO_QUEUE = [];
function infoBox(title, text) {
  return modal((close) => [el("h3", { text: title }), el("div", { class: "note", style: "white-space:pre-line", text }),
    el("div", { class: "btns" }, el("button", { class: "primary", text: "Понятно", onclick: () => close(true) }))]);
}
/** Окно с ценой. Возвращает "start", "keep" (сохранить ссылку как есть) или null (отмена). */
async function offerVideo(links, canKeep) {
  await loadAi();
  const ai = S.ai, model = ai.videoModel || ai.defaultVideoModel, many = links.length > 1;
  return modal((close) => {
    const keep = canKeep ? el("button", { class: "secondary", text: "Сохранить как есть", onclick: () => close("keep") }) : null;
    const cancel = el("button", { class: "secondary", text: "Отмена", onclick: () => close(null) });
    if (!ai.hasKey) {
      return [el("h3", { text: "Подключите Polza.AI" }),
        el("div", { class: "note", text: "Сводку видео делает модель Polza.AI. Укажите ключ API в настройках ИИ" + (canKeep ? " или сохраните ссылку как обычную заметку." : ".") }),
        el("div", { class: "btns" }, cancel, keep)];
    }
    const text = (many ? "Ссылок на видео: " + links.length + ", каждая — отдельный запрос. Модель " : "Ссылка на видео будет отправлена в Polza.AI, и модель ") + model +
      " посмотрит ролик. Запрос оплачивается с вашего баланса Polza.AI, цена растёт с длиной видео. Ориентир: ролик на 10 минут обошёлся примерно в 2 ₽ на " + ai.defaultVideoModel +
      ". Результат появится отдельной заметкой; повтор после ошибки — только вручную.";
    return [el("h3", { text: many ? "Сделать сводки видео?" : "Сделать сводку видео?" }), el("div", { class: "note", text }),
      el("div", { class: "btns" }, cancel, keep, el("button", { class: "primary", text: "Сделать сводку", onclick: () => close("start") }))];
  });
}
async function startVideo(links) {
  try { await rpc("video_start", { links }); toast("Видео отправлено на анализ. Это может занять до минуты."); watchVideo(); return true; }
  catch (e) { fail(e); return false; }
}
/** Следит за запуском, пока он идёт, и забирает результат один раз. */
async function watchVideo() {
  if (S.videoWatching) return;
  S.videoWatching = true;
  const pill = $("#video-pill");
  let outcome = null;
  try {
    for (;;) {
      const p = await rpc("video_poll");
      if (!p.running) { outcome = p.outcome; break; }
      pill.classList.remove("hidden");
      pill.textContent = p.kind === "merge" ? "Объединяю видео в одну заметку…" : "Сводка видео: " + p.done + " из " + p.total + "…";
      await new Promise((r) => setTimeout(r, 1500));
    }
  } catch (e) { fail(e); }
  pill.classList.add("hidden");
  S.videoWatching = false;
  if (outcome) await videoFinished(outcome).catch(fail);
}
async function videoFinished(o) {
  await reload();
  if (S.draft && S.draft.id && !S.dirty) await refreshOpen();
  const idle = S.view === "notes" && !S.draft;
  if (o.kind === "merge") {
    if (o.merge_error) await infoBox("Объединить не удалось", o.merge_error); else toast("Видео добавлено в общую заметку");
    const asked = await askNextMerge();
    if (o.merged && !asked && idle) await openNote(o.merged);
    return;
  }
  const made = o.created.length;
  if (o.error) await infoBox("Сводка видео не готова", (made ? "Готово заметок: " + made + ".\n\n" : "") + o.error);
  else {
    VIDEO_QUEUE.push(...o.created);
    toast(made > 1 ? "Готово сводок: " + made : made === 1 ? "Сводка видео готова" : "Это видео уже есть в заметках");
  }
  const asked = !o.error && (await askNextMerge());
  const open = made === 1 ? o.created[0] : !made && o.existing.length === 1 ? o.existing[0] : 0;
  if (open && !asked && !o.error && idle) await openNote(open);
}
/** Предлагает добавить свежую сводку в заметку по той же теме; true — объединение запущено. */
async function askNextMerge() {
  while (VIDEO_QUEUE.length) {
    const id = VIDEO_QUEUE.shift();
    let target = null;
    try { target = await rpc("video_merge_candidate", { id }); } catch (_) { continue; }
    if (!target) continue;
    const yes = await modal((close) => [el("h3", { text: "Добавить в общую заметку?" }),
      el("div", { class: "note", text: "Видео «" + target.fresh_title + "» похоже на тему заметки «" + target.title + "». Добавить его отдельным разделом туда и обновить общую сводку? Нужен ещё один небольшой платный запрос (только текст, без видео). Отдельная заметка о видео после этого удаляется." }),
      el("div", { class: "btns" }, el("button", { class: "secondary", text: "Оставить отдельно", onclick: () => close(false) }), el("button", { class: "primary", text: "Объединить", onclick: () => close(true) }))]);
    if (!yes) continue;
    if (S.draft && (S.draft.id === id || S.draft.id === target.id)) {
      if (S.dirty) { toast("Заметка открыта с несохранёнными правками, сводка осталась отдельной.", true); continue; }
      closeEditor();
    }
    try { await rpc("video_merge", { src: id, dst: target.id }); toast("Объединяю видео в одну заметку…"); watchVideo(); return true; }
    catch (e) { fail(e); }
  }
  return false;
}

// ---------- ИИ-чат ----------
const HINTS = ["Что у меня запланировано на неделю?", "Найди рецепт в моих заметках", "Создай заметку со списком покупок"];
const MAX_ATTACH = 6;

async function loadAi() { S.ai = await rpc("ai_state"); return S.ai; }
function localAi() { return S.ai?.local?.mode === "local"; }
function aiReady(model = "") {
  return localAi() ? S.ai.local.runner && !!S.ai.local.model : S.ai?.hasKey && (model || S.ai.model);
}

let chatSearchGeneration = 0;
async function searchChats() {
  const generation = ++chatSearchGeneration;
  const query = $("#chat-search").value.trim();
  const matches = query ? await rpc("chat_search", { query }) : [];
  if (generation !== chatSearchGeneration || query !== $("#chat-search").value.trim()) return;
  S.chatMatches = matches;
  renderChatList();
}

async function renderChatView() {
  await loadAi();
  S.chats = await rpc("chats");
  if (S.chat !== null && !S.chats.some((c) => c.id === S.chat)) S.chat = null;
  await Promise.all([searchChats(), refreshChat()]);
  if (S.chat === null) renderChat();
  if (S.ai.state.running) watchChat();
}
function renderChatList() {
  const box = $("#chats"); box.replaceChildren();
  $(".chat-split").classList.toggle("open", S.chat !== null);
  const searching = !!$("#chat-search").value.trim();
  const chats = (searching ? S.chatMatches : S.chats).filter(c =>
    S.chatFilter === "all" || (S.chatFilter === "notes" ? c.by_note : !c.by_note && !c.by_agent));
  const question = !searching && S.chatFilter === "all" && S.chats.find(c => c.progress || c.question);
  if (question) box.append(assistantReplyCard(question));
  if (!chats.length) box.append(el("div", { class: "chat-note", text: searching ? "Совпадений нет" : "Чатов пока нет" }));
  let previousDay = null;
  const now = new Date(), yesterday = new Date(now.getFullYear(), now.getMonth(), now.getDate() - 1);
  for (const c of chats) {
    const date = new Date(c.last), day = dayKey(date);
    if (day !== previousDay) {
      const label = day === dayKey(now) ? "Сегодня" : day === dayKey(yesterday) ? "Вчера"
        : date.toLocaleDateString("ru-RU", { day: "numeric", month: "long", year: date.getFullYear() === now.getFullYear() ? undefined : "numeric" });
      box.append(el("h3", { class: "chat-day", text: label }));
      previousDay = day;
    }
    box.append(el("button", { class: "chat-item" + (c.id === S.chat ? " active" : ""), onclick: () => openChat(c.id).catch(fail) },
      el("div", { class: "t", text: c.title }), el("div", { class: "d", text: fmtDate(c.last) })));
  }
}
async function openChat(id) {
  S.chat = id; S.attach = []; S.messages = []; S.chatModel = "";
  $("#chat-main").replaceChildren();
  await refreshChat();
  if (S.chat === id) { renderChatList(); $("#chat-text")?.focus(); }
}
async function newChat(text) {
  try {
    const id = await rpc("chat_new", {});
    S.chats = await rpc("chats");
    await openChat(id);
    if (typeof text === "string" && text) { $("#chat-text").value = text; sendChat(); }
  } catch (e) { fail(e); }
}
function assistantReplyCard(chat) {
  if (chat.progress) return el("div", { class: "assist-card chat-question" },
    el("div", { class: "kind", text: "Как продвигается?" }),
    el("div", { class: "why", text: chat.progress.body }), progressOffer(chat.progress));
  const question = chat.question.replace(/\[\[memo]][\s\S]*?(\[\[\/memo]]|$)/g, "").replace(/\[\[[^\]\n]*]]/g, "").trim();
  return el("div", { class: "offer assist-card chat-question" },
    el("div", { class: "kind", text: "Помощник ждёт ответа" }),
    el("div", { class: "why", text: question || chat.title }),
    el("button", { class: "compact main", text: "Ответить", onclick: async () => {
      const answer = await askText("Ответ помощнику", "", "Отправить");
      if (!answer?.trim()) return;
      try {
        await rpc("chat_send", { chat: chat.id, text: answer });
        S.chat = chat.id; S.attach = []; S.view = "chat";
        $("#chat-main").replaceChildren();
        showView();
      } catch (e) { fail(e); }
    } }));
}

function progressOffer(message) {
  const d = message.draft;
  const box = el("div", { class: "offer" });
  const refresh = async () => {
    if (S.view === "assistant") { await afterAssistChange(); return; }
    S.chats = await rpc("chats");
    if (S.chat === message.chat) await refreshChat();
    if (S.view === "chat") renderChatList();
  };
  const button = (label, cmd, args) => el("button", { class: "compact", text: label, onclick: async e => {
    const clicked = e.currentTarget;
    for (const btn of box.querySelectorAll("button")) btn.disabled = true;
    try {
      if (args.action === "rename") {
        const title = await askText("Уточнить название заметки", message.sources?.[0]?.title || "", "Сохранить");
        if (!title?.trim()) return;
        args = { ...args, title };
      }
      await rpc(cmd, { message: message.id, chat: message.chat, ...args });
      await refresh();
      if (cmd === "progress_action" && !["dismiss", "rename"].includes(args.action)) await reload();
    } catch (error) { fail(error); }
    finally { if (clicked.isConnected) for (const btn of box.querySelectorAll("button")) btn.disabled = false; }
  } });
  const act = (label, action) => button(label, "progress_action", { action });
  const buttons = d.phase === "question" ? [
    ...(d.options || []).map(answer => button(answer, "progress_answer", { answer })),
    act("Уточнить название", "rename"),
  ] : d.phase === "later" ? [act("На день", "day"), act("На неделю", "week"), act("Не переносить", "dismiss")]
    : [...(d.phase === "done" ? [act("Выполнено", "complete")] : []), act("В корзину", "trash"), act("Оставить", "dismiss")];
  box.append(el("div", { class: "btns" }, buttons));
  return box;
}

async function selectChatModel() {
  const chat = S.chat;
  const model = await modal(close => {
    const models = el("datalist", { id: "in-chat-models" });
    const input = el("input", { class: "field", list: "in-chat-models", value: S.chatModel,
      maxlength: 240, "aria-label": "Идентификатор модели", placeholder: S.ai.model || "Идентификатор модели" });
    return [el("h3", { text: "Модель этого чата" }), input, models,
      el("div", { class: "row" }, el("button", { class: "secondary", text: "Загрузить модели", disabled: !S.ai.hasKey, onclick: async e => {
        e.target.disabled = true;
        try {
          const ids = await rpc("ai_models");
          models.replaceChildren(...ids.map(id => el("option", { value: id })));
          input.focus();
        } catch (error) { fail(error); }
        finally { e.target.disabled = false; }
      } })),
      el("div", { class: "btns" },
        el("button", { class: "secondary", text: "Из настроек", onclick: () => close("") }),
        el("button", { class: "primary", text: "Сохранить", onclick: () => close(input.value) }))];
  });
  if (model === null || S.chat !== chat) return;
  await rpc("chat_model", { chat, model });
  await refreshChat();
}
async function chatMenu() {
  const c = S.chats.find((x) => x.id === S.chat); if (!c) return;
  const act = await modal((close) => [el("h3", { text: c.title }),
    el("div", { class: "btns", style: "justify-content:flex-start;flex-wrap:wrap" },
      el("button", { class: "secondary", text: "Переименовать", onclick: () => close("rename") }),
      el("button", { class: "danger", text: "Удалить чат", onclick: () => close("delete") }),
      el("button", { class: "secondary", text: "Закрыть", onclick: () => close(null) }))]);
  try {
    if (act === "rename") {
      const t = await askText("Название чата", c.title, "Переименовать");
      if (t) { await rpc("chat_rename", { id: c.id, title: t }); await renderChatView(); }
    } else if (act === "delete") {
      if (await confirmBox("Удалить чат?", "Переписка и картинки этого чата удалятся. Заметки, созданные из чата, останутся.")) {
        await rpc("chat_delete", { id: c.id }); S.chat = null; await renderChatView();
      }
    }
  } catch (e) { fail(e); }
}

// Текст ответа: ссылки [[note:ID]] на показанные заметки — кликабельные «названия».
function richText(text) {
  const out = [];
  const tokens = /(\*\*([^*\n]+)\*\*|~~([^~\n]+)~~|`([^`\n]+)`|\*([^*\n]+)\*)/g;
  let previous = 0;
  for (const match of text.matchAll(tokens)) {
    out.push(text.slice(previous,match.index));
    const tag = match[2] ? "strong" : match[3] ? "del" : match[4] ? "code" : "em";
    out.push(el(tag,{text:match[2] || match[3] || match[4] || match[5]}));
    previous = match.index+match[0].length;
  }
  out.push(text.slice(previous));
  return out;
}
function answerNodes(body, sources) {
  const titles = new Map((sources || []).map((s) => [s.id, s.title]));
  const out = []; const re = /\[\[note:(\d+)]]/g; let last = 0, m;
  while ((m = re.exec(body))) {
    out.push(...richText(body.slice(last, m.index))); last = re.lastIndex;
    const id = +m[1];
    if (titles.has(id)) {
      let t = titles.get(id) || "Заметка"; if (t.length > 44) t = t.slice(0, 44) + "…";
      out.push(el("a", { class: "ref", href: "#", onclick: (e) => { e.preventDefault(); goNote(id); } }, "«" + t + "»"));
    }
  }
  out.push(...richText(body.slice(last)));
  return out;
}
function splitImages(body) {
  const names = []; const text = body.replace(/\n?\[\[img:([A-Za-z0-9_.,\-]*)]]/g, (_, list) => { for (const n of list.split(",")) if (n && !names.includes(n)) names.push(n); return ""; }).trim();
  return { text, names };
}
async function goNote(id) {
  S.view = "notes"; showView(); await reload(); return openNote(id);
}
function thumbs(names) {
  const box = el("div", { class: "imgs" });
  for (const name of names) {
    const img = el("img", { alt: "Картинка", onclick: async () => { const u = await imageUrl(name); if (u) modal((close) => [el("img", { class: "big", src: u, onclick: () => close(null) })]); } });
    imageUrl(name).then((u) => { if (u) img.src = u; else img.alt = "Картинка не найдена"; });
    box.append(img);
  }
  return box;
}
function draftOffer(m) {
  const title = el("input", { value: m.draft.title || "", "aria-label": "Название заметки" });
  const body = el("textarea", { "aria-label": "Текст заметки" }); body.value = m.draft.body || "";
  return el("div", { class: "offer" }, el("div", { class: "chat-note", style: "margin-bottom:6px", text: m.draft.kind === "linked_edit" ? "Предложение правки открытой заметки" : "Предложение заметки — проверьте и сохраните" }), title, body,
    el("div", { class: "btns" },
      el("button", { class: "compact main", text: m.draft.kind === "linked_edit" ? "Применить правку" : "Сохранить заметку", onclick: async () => {
        try { await rpc("draft_accept", { message: m.id, title: title.value, body: body.value }); toast("Заметка сохранена"); await refreshChat(); await reload(); } catch (e) { fail(e); }
      } }),
      el("button", { class: "compact", text: "Не сохранять", onclick: async () => { try { await rpc("draft_dismiss", { message: m.id }); await refreshChat(); } catch (e) { fail(e); } } })));
}
function remindersOffer(m) {
  const items = m.draft.items || []; const skip = new Set();
  const count = el("span");
  const create = el("button", { class: "compact main", onclick: async () => {
    try { const n = await rpc("reminders_accept", { message: m.id, skip: [...skip] }); toast("Создано напоминаний: " + n); await refreshChat(); await reload(); } catch (e) { fail(e); }
  } }, count);
  const upd = () => { count.textContent = "Создать: " + (items.length - skip.size); create.disabled = skip.size === items.length; };
  const list = items.map((it, i) => {
    const box = el("input", { type: "checkbox", checked: true, "aria-label": fmtDate(it.at) + ", " + it.title, onchange: (e) => { if (e.target.checked) skip.delete(i); else skip.add(i); upd(); } });
    return el("label", {}, box, el("span", {}, el("b", { text: fmtDate(it.at) + " · " + it.title }), it.body ? el("div", { class: "chat-note", text: it.body }) : null));
  });
  upd();
  return el("div", { class: "offer" }, el("div", { class: "chat-note", style: "margin-bottom:4px", text: "Напоминания по датам: снимите лишние" + (m.draft.skipped ? " · пропущено строк: " + m.draft.skipped : "") }), ...list,
    el("div", { class: "btns" }, create,
      el("button", { class: "compact", text: "Не создавать", onclick: async () => { try { await rpc("draft_dismiss", { message: m.id }); await refreshChat(); } catch (e) { fail(e); } } })));
}
function commandOffer(m) {
  const d = m.draft;
  const box = el("div", { class: "offer" });
  if (d.kind === "desktop_undo") {
    box.append(el("span", { text: "Изменения применены" }));
    if (Date.now() < d.until) box.append(el("button", { text: "Отменить", onclick: async () => {
      try { await rpc("command_undo", { message: m.id }); await reload(); await refreshChat(); } catch (e) { fail(e); }
    } }));
    return box;
  }
  const rows = d.rows || [];
  const create = d.action === "create";
  const selected = new Set(d.selected ?? rows.map(r => r.id));
  const inputs = [];
  let busy = false;
  const update = () => {
    apply.disabled = busy || (!create && !selected.size);
    dismiss.disabled = busy;
    for (const input of inputs) input.disabled = busy;
  };
  const apply = el("button", { class: "primary", text: "Применить", onclick: async () => {
    busy = true;
    update();
    try { await rpc("command_apply", { message: m.id }); await reload(); await refreshChat(); }
    catch (e) { fail(e); }
    finally { busy = false; update(); }
  } });
  const dismiss = el("button", { text: "Отклонить", onclick: async () => {
    busy = true;
    update();
    try { await rpc("draft_dismiss", { message: m.id }); await refreshChat(); } catch (e) { fail(e); }
    finally { busy = false; update(); }
  } });
  if (create) {
    box.append(el("p", { text: "Важная задача · " + fmtDate(d.deadline) }), el("b", { text: d.title }));
    if (d.body) box.append(el("div", { class: "txt", text: d.body }));
  } else {
    const description = {
      folder: () => "Перенести в папку «" + d.folder + "»",
      remind: () => "Добавить даты: " + d.times.map(fmtDate).join(", "),
      clear_reminders: () => "Снять напоминания у завершённых планов",
    };
    box.append(el("p", { text: description[d.action]?.() }));
  }
  for (const r of rows) {
    const input = el("input", { type: "checkbox", checked: selected.has(r.id), onchange: async e => {
      const next = new Set(selected);
      if (e.target.checked) next.add(r.id); else next.delete(r.id);
      busy = true;
      update();
      try {
        await rpc("command_select", { message: m.id, selected: [...next] });
        if (e.target.checked) selected.add(r.id); else selected.delete(r.id);
        d.selected = [...next];
      } catch (e) {
        input.checked = selected.has(r.id);
        fail(e);
      } finally { busy = false; update(); }
    } });
    const reminder = d.action === "clear_reminders" && r.reminder ? " · " + fmtDate(r.reminder) : "";
    inputs.push(input);
    box.append(el("label", {}, input, r.title + reminder));
  }
  box.append(apply, dismiss);
  update();
  return box;
}
function bubble(m) {
  const b = el("div", { class: "bubble " + (m.role === "user" ? "user" : "assistant") });
  b.append(el("div", { class: "who", text: m.role === "user" ? "Вы" : "Помощник" }));
  if (m.role === "user") {
    const { text, names } = splitImages(m.body);
    if (text) b.append(el("div", { class: "txt", text }));
    if (names.length) b.append(thumbs(names));
  } else {
    const clean = m.body.replace(/\[\[memo]][\s\S]*?(\[\[\/memo]]|$)/g, "").replace(/\[\[recap]]/g, "").trim();
    b.append(el("div", { class: "txt" }, answerNodes(clean, m.sources)));
    const memo = /\[\[memo]]([\s\S]*?)(\[\[\/memo]]|$)/.exec(m.body);
    if (memo) for (const line of memo[1].split("\n").map((x) => x.trim()).filter(Boolean)) b.append(el("div", { class: "memo", text: "✓ Запомнил: " + line }));
    for (const s of m.sources || []) {
      if (s.contextOnly) continue;
      b.append(el("button", { class: "src", title: "Открыть заметку", onclick: () => goNote(s.id) },
        el("span", { "aria-hidden": "true", text: "▤" }), el("span", { class: "n", text: s.title }), el("span", { class: "arrow", text: "›" })));
    }
    if (m.draft?.device) b.append(el("div", { class: "muted" }, "Черновик доступен на исходном устройстве."));
    else if (m.draft?.kind === "desktop_progress" && S.messages.at(-1)?.id === m.id) b.append(progressOffer(m));
    else if (["desktop_command","desktop_undo"].includes(m.draft?.kind)) b.append(commandOffer(m));
    else if (m.draft && m.draft.kind === "reminders") b.append(remindersOffer(m));
    else if (m.draft && m.draft.title) b.append(draftOffer(m));
  }
  return b;
}
function renderAttach() {
  const box = $("#chat-attach"); if (!box) return;
  box.replaceChildren();
  S.attach.forEach((name, i) => {
    const img = el("img", { alt: "Вложение " + (i + 1) });
    imageUrl(name).then((u) => { if (u) img.src = u; });
    box.append(el("div", { class: "img" }, img, el("button", { class: "x", title: "Убрать", "aria-label": "Убрать картинку", onclick: () => { S.attach.splice(i, 1); renderAttach(); } }, "×")));
  });
}
async function attachFiles(files) {
  for (const f of files) {
    if (!f.type.startsWith("image/")) continue;
    if (S.attach.length >= MAX_ATTACH) { toast("К сообщению — не больше " + MAX_ATTACH + " картинок", true); break; }
    try { S.attach.push(await rpc("image_add", { data: await blobToBase64(await shrinkToJpeg(f)) })); } catch (e) { fail(e); }
  }
  renderAttach();
}
function renderChat() {
  const host = $("#chat-main"); host.replaceChildren();
  if (S.chat === null) {
    host.append(el("div", { class: "chat-empty" }, el("h2", { text: "Спросите о своих заметках" }),
      el("div", { class: "chat-note", style: "margin-bottom:12px", text: localAi()
        ? (aiReady() ? "Текстовые ответы готовятся на этом компьютере." : "Импортируйте модель GGUF в настройках ИИ.")
        : aiReady() ? "Помощник отвечает по вашим заметкам и может создать новую. Запросы идут в Polza.AI и оплачиваются с вашего баланса." : "Чтобы начать, укажите ключ Polza.AI и модель в настройках." }),
      aiReady() ? el("div", { class: "hints" }, el("button", { class: "compact main", text: "Новый чат", onclick: () => newChat() }), HINTS.map((h) => el("button", { class: "compact", text: h, onclick: () => newChat(h) })))
        : el("button", { class: "compact main", text: "Открыть настройки ИИ", onclick: () => { S.view = "settings"; showView(); } })));
    return;
  }
  const c = S.chats.find((x) => x.id === S.chat);
  const st = S.ai.state;
  host.append(el("div", { class: "chat-head" },
    el("button", { class: "more back", title: "К списку чатов", "aria-label": "К списку чатов", onclick: () => { S.chat = null; renderChatList(); renderChat(); } }, "‹"),
    el("div", { class: "t", text: c ? c.title : "Чат" }),
    el("button", { class: "compact chat-model", disabled: localAi(), text: localAi() ? S.ai.local.model || "Локальная GGUF" : S.chatModel || S.ai.model || "Модель",
      title: "Выбрать модель чата", "aria-label": "Выбрать модель чата", onclick: () => selectChatModel().catch(fail) }),
    el("button", { class: "more", title: "Меню чата", "aria-label": "Меню чата", onclick: chatMenu }, "⋮")));
  const list = el("div", { class: "msgs", id: "chat-msgs" });
  if (!S.messages.length) {
    list.append(el("div", { class: "chat-empty" }, el("h2", { text: "Новый чат" }),
      el("div", { class: "hints" }, HINTS.map((h) => el("button", { class: "compact", text: h, onclick: () => { $("#chat-text").value = h; sendChat(); } })))));
  }
  for (const m of S.messages) list.append(bubble(m));
  if (st.running === S.chat) {
    list.append(el("div", { class: "waiting" }, el("div", { class: "spinner", role: "status", "aria-label": "Ждём ответ" }),
      st.local_running ? "Локальная модель готовит ответ…" : "Помощник думает…", st.local_running
        ? el("button", { class: "compact", text: "Отменить", onclick: () => rpc("chat_cancel_local",{chat:S.chat}).catch(fail) }) : null));
    list.append(el("div", { id: "chat-partial", class: "bubble assistant txt" + (st.partial ? "" : " hidden"), text: st.partial || "" }));
  }
  else if (st.error && st.error_chat === S.chat) {
    const last = S.messages.at(-1);
    list.append(el("div", { class: "chat-error" }, el("span", { text: st.error }),
      last?.role === "user" && last.id === st.failed_message ? el("button", { class: "compact",
        text: !localAi() && S.ai.fallbackModel ? "Повторить на " + S.ai.fallbackModel : "Повторить",
        onclick: () => retryChat().catch(fail) }) : null));
  } else if (st.usage && st.usage_chat === S.chat && S.messages.length) list.append(el("div", { class: "chat-note", text: st.usage }));
  if (!aiReady(S.chatModel) && S.messages.at(-1)?.draft?.kind !== "desktop_progress") list.append(el("div", { class: "chat-error" },
    localAi() ? "Импортируйте модель GGUF." : "Нет ключа Polza.AI или модели.", el("button", { class: "compact", text: "Настройки ИИ", onclick: () => { S.view = "settings"; showView(); } })));
  host.append(list);
  const text = el("textarea", { id: "chat-text", rows: 1, placeholder: "Сообщение", "aria-label": "Сообщение",
    oninput: (e) => { e.target.style.height = "auto"; e.target.style.height = Math.min(180, e.target.scrollHeight) + "px"; },
    onkeydown: (e) => { if (e.key === "Enter" && !e.shiftKey && !e.isComposing) { e.preventDefault(); sendChat(); } } });
  const pick = el("input", { type: "file", accept: "image/*", multiple: true, class: "hidden", onchange: (e) => { attachFiles([...e.target.files]); e.target.value = ""; } });
  const busy = !!st.running;
  host.append(el("div", { class: "chat-input" },
    el("div", { class: "strip", id: "chat-attach", style: "padding:0 0 8px" }),
    el("div", { class: "row2" },
      localAi() ? null : el("button", { class: "round attach", title: "Приложить картинки", "aria-label": "Приложить картинки", onclick: () => pick.click() }, "+"), pick,
      text,
      el("button", { class: "round send", id: "chat-send", title: "Отправить", "aria-label": "Отправить", disabled: busy, onclick: () => sendChat() }, "➤")),
    el("div", { class: "chat-note", style: "margin-top:4px", text: localAi() ? "Enter — отправить, Shift+Enter — новая строка."
      : "Enter — отправить, Shift+Enter — новая строка. Картинки можно вставить или перетащить." })));
  host.onpaste = (e) => { const files = [...(e.clipboardData?.files || [])].filter((f) => f.type.startsWith("image/")); if (files.length && !localAi()) { e.preventDefault(); attachFiles(files); } };
  host.ondragover = (e) => e.preventDefault();
  host.ondrop = (e) => { e.preventDefault(); if (!localAi()) attachFiles([...e.dataTransfer.files]); };
  renderAttach();
  list.scrollTop = list.scrollHeight;
}
async function refreshChat() {
  const chat = S.chat;
  if (chat === null) return;
  const [messages, model] = await Promise.all([rpc("chat_messages", { chat }), rpc("chat_model", { chat })]);
  if (S.chat !== chat) return;
  S.messages = messages;
  S.chatModel = model;
  const keep = $("#chat-text") ? $("#chat-text").value : "";
  renderChat();
  if (keep && $("#chat-text")) $("#chat-text").value = keep;
}
async function retryChat() {
  await rpc("chat_retry", { chat: S.chat });
  await loadAi();
  await refreshChat();
  watchChat();
}
async function sendChat() {
  const box = $("#chat-text");
  const text = box?.value || "";
  const images = S.attach, chat = S.chat;
  if (!text.trim() && !images.length) return;
  try {
    await rpc("chat_send", { chat, text, images });
    if (S.chat === chat && box === $("#chat-text")) { S.attach = []; box.value = ""; }
    await loadAi(); S.chats = await rpc("chats"); await searchChats(); await refreshChat();
    watchChat();
  } catch (e) { fail(e); }
}
function watchChat() {
  clearTimeout(watchChat.timer);
  watchChat.timer = setTimeout(async () => {
    try {
      const before = S.ai.state.created_note;
      await loadAi();
      if (S.ai.state.running) {
        if (S.view === "chat" && S.chat === S.ai.state.running) {
          const partial = $("#chat-partial");
          if (partial) {
            const text = S.ai.state.partial || "";
            const list = $("#chat-msgs");
            const atEnd = list.scrollHeight - list.scrollTop - list.clientHeight < 48;
            partial.textContent = text;
            partial.classList.toggle("hidden", !text);
            if (atEnd) list.scrollTop = list.scrollHeight;
          }
        }
        watchChat(); return;
      }
      if (S.view === "chat") { S.chats = await rpc("chats"); await searchChats(); await refreshChat(); }
      if (S.ai.state.created_note !== before) await reload();
    } catch (_) { watchChat(); }
  }, S.ai?.stream ? 200 : 700);
}

// ---------- фоновый помощник ----------
const KINDS = { merge: "Объединение", link: "Стопка по теме", task: "Возможное дело", question: "Уточнение" };
const EVERY = [[1, "Каждый день"], [2, "Раз в 2 дня"], [3, "Раз в 3 дня"], [7, "Раз в неделю"]];
const hhmm = (m) => String(Math.floor(m / 60)).padStart(2, "0") + ":" + String(m % 60).padStart(2, "0");

async function toggleStack(top) { try { await rpc("stack_toggle", { top }); await reload(); } catch (e) { fail(e); } }
async function afterAssistChange() { await reload(); await renderAssist(true); }

async function renderAssist(force = false) {
  const root = $("#assistant"); if (!root) return;
  const [a, chats] = await Promise.all([rpc("assist_state"), rpc("chats")]);
  const question = chats.find(chat => chat.progress || chat.question);
  S.assist = a;
  const sig = JSON.stringify([a, question]);
  if (!force && sig === S.assistSig) return;
  // Не перерисовываем, пока пользователь правит текст предложения.
  const active = document.activeElement;
  if (!force && root.contains(active) && /^(INPUT|TEXTAREA|SELECT)$/.test(active.tagName)) return;
  S.assistSig = sig;
  root.replaceChildren();
  const run = a.running;
  root.append(el("h1", { text: "Помощник" }));
  if (question) root.append(assistantReplyCard(question));
  root.append(el("h2", { text: "Предложения с телефона" }));
  if (a.phone_offers.length) {
    for (const offer of a.phone_offers) root.append(phoneOfferCard(offer));
  } else {
    root.append(el("div", { class: "note", text: "Предложения появятся после обмена с телефоном по Wi-Fi." }));
  }
  root.append(el("div", { class: "note", text: "Проверка на компьютере использует Polza.AI, чтобы подобрать названия и подсказки для поиска, найти даты и предложить объединения. Запросы оплачиваются с вашего баланса." }));
  if (!a.ready) root.append(el("div", { class: "chat-error", style: "margin:10px 0" }, "Нет ключа Polza.AI или модели.", el("button", { class: "compact", text: "Настройки ИИ", onclick: () => { S.view = "settings"; showView(); } })));

  // Проверка
  root.append(el("h2", { text: "Проверка заметок" }));
  const status = a.log.length ? a.log[0].text : "Проверок ещё не было.";
  root.append(el("div", { class: "status-line" }, run.review_running ? el("div", { class: "spinner", role: "status", "aria-label": "Идёт проверка" }) : null, el("span", { text: status })));
  root.append(el("div", { class: "row" },
    el("button", { class: "primary", text: "Проверить сейчас", disabled: !a.ready || !!run.review_running, onclick: async () => { try { await rpc("assist_review"); await renderAssist(true); } catch (e) { fail(e); } } }),
    a.failed > 0 ? el("button", { class: "secondary", text: "Повторить после ошибок (" + a.failed + ")", disabled: !a.ready || !!run.review_running, onclick: async () => { try { await rpc("assist_retry_failed"); await renderAssist(true); } catch (e) { fail(e); } } }) : null,
    el("span", { class: "note", text: a.unlimited ? "Запросов сегодня: " + a.used + " (лимит снят)" : "Запросов сегодня: " + a.used + " из " + a.limit })));
  const bg = el("input", { type: "checkbox", onchange: async (e) => { try { await rpc("setting_set", { key: "assistant.background", value: e.target.checked ? "1" : "0" }); toast(e.target.checked ? "Фоновая проверка включена" : "Фоновая проверка выключена"); } catch (er) { fail(er); } } });
  bg.checked = a.background;
  const unl = el("input", { type: "checkbox", onchange: async (e) => {
    if (e.target.checked && !(await confirmBox("Снять дневной лимит?", "Без лимита помощник может отправлять сколько угодно платных запросов проверки и выжимки.", "Снять"))) { e.target.checked = false; return; }
    try { await rpc("setting_set", { key: "ai.unlimited", value: e.target.checked ? "1" : "0" }); await renderAssist(true); } catch (er) { fail(er); }
  } });
  unl.checked = a.unlimited;
  root.append(el("div", { class: "row" }, el("label", { class: "toggle" }, bg, "Проверять новые и изменённые заметки в фоне (раз в 6 часов, пока приложение открыто)")),
    el("div", { class: "row" }, el("label", { class: "toggle" }, unl, "Снять дневной лимит (" + a.limit + " запроса)")));
  root.append(el("label", { class: "row toggle" }, el("input", { type: "checkbox", checked: a.attention, onchange: async e => {
    try { await rpc("setting_set", { key: "attention.enabled", value: e.target.checked ? "1" : "0" }); await renderAssist(true); }
    catch (error) { e.target.checked = !e.target.checked; fail(error); }
  } }), "Баллы внимания для новых заметок (эксперимент)"));

  // Вопросы о планах
  root.append(el("h2", { text: "Вопросы о планах" }));
  root.append(el("div", { class: "note", text: "Помощник задаёт вопросы о текущих делах без облачного запроса. С Polza.AI также доступны общие вопросы о планах." }));
  const ci = a.checkin;
  const on = el("input", { type: "checkbox", onchange: async (e) => { try { await rpc("checkin_set", { on: e.target.checked }); await renderAssist(true); } catch (er) { fail(er); } } });
  on.checked = ci.on;
  const time = el("input", { type: "time", class: "field", style: "min-width:0", value: hhmm(ci.minutes), onchange: async (e) => {
    const [h, m] = (e.target.value || "18:00").split(":").map(Number);
    try { await rpc("checkin_set", { on: ci.on, minutes: h * 60 + m }); await renderAssist(true); } catch (er) { fail(er); }
  } });
  const every = el("select", { class: "field", style: "min-width:0", onchange: async (e) => { try { await rpc("checkin_set", { on: ci.on, every: +e.target.value }); await renderAssist(true); } catch (er) { fail(er); } } },
    EVERY.map(([v, t]) => el("option", { value: String(v), text: t })));
  every.value = String(ci.every);
  root.append(el("div", { class: "row" }, el("label", { class: "toggle" }, on, "Задавать вопросы"), ci.on ? [el("span", { text: "в" }), time, every] : null,
    el("button", { class: "secondary", text: "Спросить о делах", onclick: async () => {
      try { const count = await rpc("progress_now"); if (!count) toast("Сейчас нет дел, о которых пора спросить"); await renderAssist(true); } catch (error) { fail(error); }
    } }),
    a.ready ? el("button", { class: "secondary", text: "Спросить о планах через ИИ", disabled: !!run.checkin_running, onclick: async () => {
      try { await rpc("checkin_now"); toast("Помощник готовит вопрос…"); await renderAssist(true); } catch (e) { fail(e); }
    } }) : null));
  const ciNote = ci.paused ? "Помощник замолчал: вы не отвечали на последние вопросы. Ответьте на любой из них в чате или нажмите «Спросить сейчас»."
    : ci.on && ci.next > 0 ? "Следующий вопрос: " + fmtDate(ci.next) + (ci.status ? ". " + ci.status : "") : ci.status;
  if (ciNote) root.append(el("div", { class: "note", text: ciNote }));
  if (run.checkin_running) root.append(el("div", { class: "status-line" }, el("div", { class: "spinner" }), "Помощник составляет вопрос…"));

  // Напоминания, найденные в заметках
  if (a.suggestions.length) {
    root.append(el("h2", { text: "Напоминания из заметок (" + a.suggestions.length + ")" }));
    for (const s of a.suggestions) {
      root.append(el("div", { class: "offer assist-card" },
        el("div", { class: "kind plain", text: "Поставить напоминание на " + fmtDate(s.at) + "?" }),
        el("div", { class: "why", text: s.reason }),
        el("div", { class: "chips" }, el("button", { class: "chip", text: s.title, onclick: () => goNote(s.id) })),
        el("div", { class: "btns" },
          el("button", { class: "compact main", text: "Поставить", onclick: async () => { try { await rpc("suggestion_accept", { id: s.id }); toast("Напоминание поставлено"); await afterAssistChange(); } catch (e) { fail(e); await renderAssist(true); } } }),
          el("button", { class: "compact", text: "Скрыть", onclick: async () => { try { await rpc("suggestion_dismiss", { id: s.id }); await afterAssistChange(); } catch (e) { fail(e); } } }))));
    }
  }

  // Предложения менеджера
  if (a.proposals.length) {
    root.append(el("h2", { text: "Предложения по заметкам (" + a.proposals.length + ")" }));
    for (const p of a.proposals) root.append(proposalCard(p, a));
  }

  // Папки по темам
  if (a.folders.length) {
    root.append(el("h2", { text: "Папки по темам" }));
    root.append(el("div", { class: "note", text: "Темы взяты из подсказок помощника. Папка создаётся только после вашего согласия." }));
    for (const f of a.folders) {
      root.append(el("div", { class: "offer assist-card" },
        el("div", { class: "kind plain", text: (f.existing ? "Перенести в папку «" : "Создать папку «") + f.name + "»" }),
        el("div", { class: "why", text: "Заметок: " + f.notes.length }),
        el("div", { class: "btns" },
          el("button", { class: "compact main", text: f.existing ? "Перенести" : "Создать и перенести", onclick: async () => {
            try { const r = await rpc("folder_suggestion_accept", { name: f.name, notes: f.notes }); toast("Перенесено заметок: " + r.moved); await afterAssistChange(); } catch (e) { fail(e); }
          } }),
          el("button", { class: "compact", text: "Скрыть тему", onclick: async () => { try { await rpc("folder_suggestion_dismiss", { key: f.key }); await renderAssist(true); } catch (e) { fail(e); } } }))));
    }
  }

  // История
  if (a.log.length) {
    root.append(el("h2", { text: "История" }));
    const det = el("details", {}, el("summary", { class: "note", text: "Последние записи (" + a.log.length + ")" }));
    for (const l of a.log) det.append(el("div", { class: "assist-log" }, el("b", { text: fmtDate(l.time) + " · " }), l.text));
    root.append(det);
  }
}

function phoneOfferCard(p, refresh = () => renderAssist(true)) {
  const kinds = {
    reminder: "Напоминание", group: "Собрать колоду", merge: "Собрать колоду",
    link: "Собрать колоду", extend: "Добавить в колоду", task: "Идея для дела",
    clarify: "Вопрос помощника", clarify_answered: "Ответ помощнику",
    plan: p.planMode === "checklist" ? "Собрать чек-лист" : "Разобрать план",
  };
  const card = el("div", { class: "offer assist-card" },
    el("div", { class: "kind", text: kinds[p.type] || "Предложение" }),
    el("div", { class: "note", text: p.device }));
  if (p.reason) card.append(el("div", { class: "why", text: p.reason }));
  if (p.type === "clarify_answered") card.append(el("div", { class: "note", text: "Ваш ответ · " + p.answer }));
  if (p.sources) card.append(el("div", { class: "chips" }, p.sources.map(s => s.id
    ? el("button", { class: "chip", text: s.title, onclick: () => goNote(s.id) })
    : el("span", { class: "chip", text: s.title }))));
  if (p.type === "reminder") {
    card.append(el("div", { class: "why", text: (p.dates || []).map(fmtDate).join(" · ") }));
    if (p.lead > 0) card.append(el("div", { class: "note", text: "Предупредить заранее, мин: " + p.lead }));
  }
  const target = { peer: p.peer, uid: p.uid, version: p.version };
  const answerKey = JSON.stringify([p.peer, p.uid, p.version]);
  if (p.error) {
    card.append(el("div", { class: "chat-error", text: p.error }),
      el("button", { class: "compact", text: "Закрыть сообщение", onclick: async () => {
        try { await rpc("phone_offer_clear_error", target); await refresh(); } catch (e) { fail(e); }
      } }));
  }
  if (p.pending) {
    card.append(el("div", { class: "note", text: "Решение отправится автоматически, когда телефон будет на связи." }));
    return card;
  }
  if (!p.type) return card;
  const actions = el("div", { class: "btns" });
  let sending = false;
  const send = async (action, text = "", title = "") => {
    if (sending) return;
    sending = true;
    try {
      await rpc("phone_offer_decide", { ...target, action, text, title });
      S.todayAnswers.delete(answerKey);
      await refresh();
    } catch (e) { fail(e); }
    finally { sending = false; }
  };
  const button = (text, onclick, main = false) => el("button", { class: "compact" + (main ? " main" : ""), text, onclick });
  const field = (tag, label, value = "", maxlength) => {
    const input = el(tag, { class: "field", placeholder: label, "aria-label": label, maxlength });
    input.value = value;
    return input;
  };
  if (p.type === "reminder") {
    actions.append(button("Поставить", () => send("accept"), true));
  } else if (p.type === "clarify") {
    for (const option of p.options || []) actions.append(button(option, () => send("answer", option)));
    const answer = field("input", "Свой ответ", S.todayAnswers.get(answerKey) || "", 300);
    answer.addEventListener("input", () => { S.todayAnswers.set(answerKey, answer.value); });
    card.append(answer);
    actions.append(button("Ответить", () => send("answer", answer.value), true));
  } else if (p.type === "clarify_answered") {
    actions.append(button("Изменить ответ", async () => {
      const answer = await askText("Ваш ответ", p.answer, "Сохранить", 300);
      if (answer?.trim()) await send("edit_answer", answer);
    }, true));
  } else if (p.type === "plan") {
    const steps = field("textarea", "Шаги, по одному в строке", "", 24000);
    card.append(steps);
    actions.append(button("Сохранить чек-лист", () => send("plan", steps.value), true));
  } else if (kinds[p.type]) {
    const title = field("input", "Заголовок", p.title || "", 200);
    const body = field("textarea", "Текст заметки", p.text || "", 16000);
    const preview = el("details", {}, el("summary", { text: "Черновик" }), title, body);
    preview.append(button(p.type === "task" ? "Сохранить заметку" : kinds[p.type],
      () => send("accept", body.value, title.value), true));
    card.append(preview);
  }
  if (p.type !== "clarify_answered") actions.append(button("Отклонить", () => send("dismiss")));
  card.append(actions);
  return card;
}

function proposalCard(p, a) {
  const card = el("div", { class: "offer assist-card" });
  card.append(el("div", { class: "kind" + (p.type === "task" || p.type === "question" ? " plain" : ""), text: KINDS[p.type] || p.type }), el("div", { class: "why", text: p.reason }));
  card.append(el("div", { class: "chips" }, (p.source_notes || []).map((s) => el("button", { class: "chip", title: s.title, text: s.title, onclick: () => goNote(s.id) }))));
  const dismiss = el("button", { class: "compact", text: "Скрыть", onclick: async () => { try { await rpc("proposal_dismiss", { id: p.id }); await renderAssist(true); } catch (e) { fail(e); } } });
  if (p.type === "question") {
    const input = el("input",{class:"field",maxlength:300,placeholder:"Ваш ответ","aria-label":"Ответ помощнику"});
    card.append(el("p",{text:p.body}), input, el("div",{class:"btns"},
      el("button",{class:"compact main",text:"Ответить",onclick:async () => {
        try { await rpc("proposal_answer",{id:p.id,answer:input.value}); await renderAssist(true); } catch (error) { fail(error); }
      }}), dismiss));
    return card;
  }
  const running = a.running.summary_running === p.id;
  const sum = p._summary;
  let draftTitle = p.title, draftBody = p.body, canCreate = p.type !== "link";
  if (p.type === "link") {
    if (sum && sum.ready) { draftTitle = sum.title; draftBody = sum.body; canCreate = true; }
    else {
      card.append(el("div", { class: "chat-note", text: running ? "Готовим выжимку… обработано фрагментов: " + ((sum && sum.cursor) || 0) : sum ? "Выжимка не закончена: обработано фрагментов " + sum.cursor + ". Готовая часть сохранена." : "Выжимка стоит платных запросов (по одному на несколько тысяч знаков). Из исходных заметок получится одна стопка." }));
      if (a.running.summary_error_id === p.id) card.append(el("div", { class: "chat-error", text: a.running.summary_error }));
      card.append(el("div", { class: "btns" },
        el("button", { class: "compact main", disabled: running || !a.ready, text: running ? "Готовим…" : sum ? "Продолжить выжимку" : "Подготовить выжимку", onclick: async () => { try { await rpc("proposal_summary", { id: p.id }); await renderAssist(true); } catch (e) { fail(e); } } }), dismiss));
      return card;
    }
  }
  const title = el("input", { value: draftTitle || "", "aria-label": "Название заметки" });
  const body = el("textarea", { "aria-label": "Текст заметки" }); body.value = draftBody || "";
  const stackNote = p.type === "merge" || p.type === "link" ? "Исходные заметки уйдут в стопку под новой; в списке останется итог." : "";
  card.append(title, body, stackNote ? el("div", { class: "chat-note", style: "margin-top:4px", text: stackNote }) : null,
    el("div", { class: "btns" },
      el("button", { class: "compact main", text: p.type === "merge" || p.type === "link" ? "Создать стопку" : "Сохранить заметку", disabled: !canCreate, onclick: async () => {
        try { await rpc("proposal_accept", { id: p.id, title: title.value, body: body.value }); toast("Заметка создана"); await afterAssistChange(); } catch (e) { fail(e); await renderAssist(true); }
      } }), dismiss));
  return card;
}

// ---------- настройки ИИ ----------
function renderAiSettings(root) {
  const ai = S.ai;
  root.append(el("h2", { text: "ИИ" }));
  const mode = el("select",{class:"field",disabled:!!ai.state.running,onchange:async e => {
    try {
      await rpc("ai_local_mode",{mode:e.target.value});
      S.attach = [];
      await loadAi(); await renderSettings();
    } catch (error) { e.target.value = ai.local?.mode || "cloud"; fail(error); }
  }}, el("option",{value:"cloud",text:"Polza.AI"}), el("option",{value:"local",text:"Локальная модель GGUF"}));
  mode.value = ai.local?.mode || "cloud";
  root.append(el("label",{class:"row"},"Режим ИИ",mode));
  if (localAi()) {
    root.append(el("p",{class:"note",text:"Текстовый чат работает на компьютере без ключа Polza.AI. Фоновые облачные запросы приостановлены."}),
      el("p",{class:"note",text:ai.local.model || "Модель ещё не импортирована."}));
    if (tauri?.core && ai.local.runner) {
      root.append(el("button",{class:"secondary",text:"Импортировать GGUF",onclick:async e => {
        const button = e.currentTarget;
        button.disabled = true;
        button.textContent = "Импорт GGUF…";
        try {
          const model = await tauri.core.invoke("import_gguf");
          if (model) { toast("Модель импортирована"); await loadAi(); await renderSettings(); }
        } catch (error) { fail(error); }
        finally { button.disabled = false; button.textContent = "Импортировать GGUF"; }
      }}));
    } else if (!ai.local.runner) root.append(el("p",{class:"note",text:"Движок GGUF отсутствует в этой сборке."}));
    return;
  }
  root.append(el("div", { class: "note", text: "Чат отвечает по вашим заметкам через облако Polza.AI; запросы оплачиваются с вашего баланса. Ключ хранится в системном хранилище (Диспетчер учётных данных Windows или Связка ключей macOS), не попадает в экспорт и не передаётся на телефон." }));
  const key = el("input", { class: "field grow", type: "password", autocomplete: "off", placeholder: ai.hasKey ? "Ключ сохранён · введите новый, чтобы заменить" : "Ключ API Polza.AI" });
  root.append(el("div", { class: "row" }, key,
    el("button", { class: "secondary", text: "Сохранить ключ", onclick: async () => {
      if (!key.value.trim()) { toast("Введите ключ", true); return; }
      try { await rpc("ai_key_set", { key: key.value }); key.value = ""; toast("Ключ сохранён"); await loadAi(); renderSettings(); } catch (e) { fail(e); }
    } }),
    ai.hasKey ? el("button", { class: "danger", text: "Удалить ключ", onclick: async () => {
      if (await confirmBox("Удалить ключ?", "Чат перестанет работать, пока вы не введёте ключ снова.", "Удалить")) { await rpc("ai_key_set", { key: "" }); await loadAi(); renderSettings(); }
    } }) : null));
  const balance = el("span", { class: "note" });
  if (ai.hasKey) root.append(el("div", { class: "row" }, el("button", { class: "secondary", text: "Проверить баланс", onclick: async () => {
    balance.textContent = "Проверяю…";
    try { const b = await rpc("ai_balance"); balance.textContent = "Доступно " + b.available + " ₽ из " + b.amount + " ₽"; } catch (e) { balance.textContent = ""; fail(e); }
  } }), balance));
  const list = el("datalist", { id: "ai-models" });
  const model = el("input", { class: "field grow", list: "ai-models", value: ai.model, placeholder: "Например, openai/gpt-4o-mini" });
  const fallback = el("input", { class: "field grow", list: "ai-models", value: ai.fallbackModel, "aria-label": "Резервная модель" });
  const image = el("input", { class: "field grow", list: "ai-models", value: ai.imageModel, placeholder: ai.defaultImageModel });
  const video = el("input", { class: "field grow", list: "ai-models", value: ai.videoModel, placeholder: ai.defaultVideoModel });
  const save = async (k, v) => { try { await rpc("setting_set", { key: k, value: v.trim() }); await loadAi(); toast("Сохранено"); } catch (e) { fail(e); } };
  model.addEventListener("change", () => save("ai.model", model.value));
  fallback.addEventListener("change", () => save("ai.fallbackModel", fallback.value));
  image.addEventListener("change", () => save("ai.imageModel", image.value));
  video.addEventListener("change", () => save("ai.videoModel", video.value));
  root.append(list,
    el("div", { class: "row" }, el("span", { text: "Модель чата" }), model,
      ai.hasKey ? el("button", { class: "secondary", text: "Загрузить список", onclick: async () => {
        try { const ids = await rpc("ai_models"); list.replaceChildren(...ids.map((id) => el("option", { value: id }))); toast("Моделей: " + ids.length + ". Начните вводить название."); } catch (e) { fail(e); }
      } }) : null),
    el("label", { class: "row" }, "Резервная модель для ручного повтора", fallback),
    el("div", { class: "row" }, el("span", { text: "Модель для картинок" }), image),
    el("div", { class: "note", text: "Если поле пустое — " + ai.defaultImageModel + ". Запросы с картинками идут этой моделью весь остаток чата, они дороже обычных." }),
    el("div", { class: "row" }, el("span", { text: "Модель для видео YouTube" }), video),
    el("div", { class: "note", text: "Если поле пустое — " + ai.defaultVideoModel + ". Модель сама смотрит ролик по ссылке, поэтому нужна модель Gemini; ролик на 10 минут обходится примерно в 2 ₽. Самые новые модели могут резервировать крупную сумму и отвечать «недостаточно средств»: тогда оставьте поле пустым." }));
  const tokens = el("select", { class: "field", onchange: (e) => save("ai.maxTokens", e.target.value) },
    [["300", "Короткие (300 токенов)"], ["600", "Обычные (600)"], ["1000", "Подробные (1000)"], ["2000", "Длинные (2000)"], ["4000", "Очень длинные (4000)"], ["0", "Без ограничения"]].map(([v, t]) => el("option", { value: v, text: t })));
  tokens.value = String(ai.maxTokens);
  if (tokens.value !== String(ai.maxTokens)) tokens.append(el("option", { value: String(ai.maxTokens), text: ai.maxTokens + " токенов" })), tokens.value = String(ai.maxTokens);
  root.append(el("div", { class: "row" }, el("span", { text: "Длина ответа" }), tokens));
  root.append(el("label", { class: "row toggle" },
    el("input", { type: "checkbox", checked: ai.stream, onchange: e => save("ai.stream", e.target.checked ? "1" : "0") }),
    "Показывать ответы по мере генерации"));
}

// ---------- календарь и сработавшие напоминания ----------
// Календарь показывает напоминания заметок по дням (серии развёрнуты на видимый месяц). Уведомления
// показывает система (оболочка), а здесь список сработавших: открыть, отложить, закрыть.
const DOW = ["пн", "вт", "ср", "чт", "пт", "сб", "вс"];
const dayStart = (d) => new Date(d.getFullYear(), d.getMonth(), d.getDate());
const dayKey = (d) => d.getFullYear() * 10000 + (d.getMonth() + 1) * 100 + d.getDate();
const fmtTime = (ms) => new Date(ms).toLocaleTimeString("ru-RU", { hour: "2-digit", minute: "2-digit" });
function updateCalBadge() {
  const b = $("#cal-badge"); if (!b) return;
  b.textContent = String(S.fired.length); b.classList.toggle("hidden", !S.fired.length);
}
async function snoozeFired(id, kind) {
  try { await rpc("reminder_snooze", { id, kind }); toast("Отложено"); await refreshFired(true); } catch (e) { fail(e); }
}
async function dismissFired(id) {
  try { await rpc("reminder_dismiss", { id }); await refreshFired(true); } catch (e) { fail(e); }
}
/** Забирает список сработавших; обновляет значок и, если открыт календарь, перерисовывает его. */
async function refreshFired(force = false) {
  const list = await rpc("reminders_active");
  const sig = JSON.stringify(list.map((f) => [f.id, f.reminder]));
  const changed = sig !== S.firedSig;
  S.fired = list; S.firedSig = sig; updateCalBadge();
  if ((changed || force) && S.view === "calendar") await renderCalendar();
}
function firedPanel() {
  if (!S.fired.length) return null;
  const box = el("div", { class: "fired" }, el("h2", { text: "Сработало: " + S.fired.length }));
  for (const f of S.fired) {
    box.append(el("div", { class: "fired-item" },
      el("div", { class: "what" }, el("b", { text: f.title }), el("span", { text: f.line })),
      el("button", { class: "compact main", text: "Открыть", onclick: () => goNote(f.id) }),
      el("button", { class: "compact", text: "Через 10 мин", onclick: () => snoozeFired(f.id, 0) }),
      el("button", { class: "compact", text: "Через час", onclick: () => snoozeFired(f.id, 1) }),
      el("button", { class: "compact", text: "Завтра", onclick: () => snoozeFired(f.id, 2) }),
      el("button", { class: "compact", text: "Готово", onclick: () => dismissFired(f.id) })));
  }
  return box;
}
async function newReminderOn(day) {
  S.view = "notes"; showView();
  await newNote();
  if (!S.draft) return;
  const now = new Date(), d = new Date(day.getFullYear(), day.getMonth(), day.getDate(), 9, 0);
  // На сегодня после девяти: ближайший час, чтобы напоминание не оказалось в прошлом.
  S.draft.reminder = (d.getTime() > now.getTime() ? d : new Date(now.getTime() + 3600000 - (now.getTime() % 3600000))).getTime();
  markDirty(); renderEditor();
}
async function renderToday() {
  const from = dayStart(new Date()), to = new Date(from);
  to.setDate(to.getDate() + 1);
  const [items, moved, questions] = await Promise.all([
    rpc("today", { from: +from, to: +to }), rpc("today_last_move"), rpc("today_questions", { from: +from, to: +to }),
  ]);
  if (S.view !== "today") return;
  const questionKeys = new Set(questions.map(p => JSON.stringify([p.peer, p.uid, p.version])));
  for (const key of S.todayAnswers.keys()) if (!questionKeys.has(key)) S.todayAnswers.delete(key);
  $("#today").replaceChildren(el("h1", { text: "Сегодня" }), el("p", { text: fmtDate(+from).split(",")[0] }),
    ...items.map(e => {
      const status = e.important ? (e.importantDone ? " · Выполнено" : " · Важно") : "";
      const row = el("div", { class: "row" }, el("button", { class: "cal-item", onclick: () => goNote(e.id) },
        fmtTime(e.at) + " · " + (e.step ? e.step + " — " : "") + e.title + status));
      const cmd = e.stepId ? "today_step_done" : !e.step && e.important ? "important_done" : null;
      if (cmd) row.append(el("button", { class: "secondary", text: e.importantDone ? "В работу" : "Выполнено", onclick: async ev => {
        const button = ev.currentTarget;
        button.disabled = true;
        try {
          if (!await leaveEditor()) return;
          await rpc(cmd, { id: e.id, stamp: e.stamp, step: e.stepId, done: !e.importantDone });
          await refreshOpen();
          await renderToday();
        } catch (error) { fail(error); }
        finally { button.disabled = false; }
      } }));
      if (!e.step && !e.importantDone) row.append(el("button", { class: "secondary",
        text: e.repeat && e.repeat !== 5 ? "Перенести серию" : "Перенести",
        onclick: async () => {
          try {
            if (!await leaveEditor()) return;
            const target = await modal(close => {
              const time = el("input", { class: "field", type: "datetime-local", value: toLocalInput(Math.max(Date.now(), e.at)),
                "aria-label": "Новое время" });
              return [el("h3", { text: e.repeat && e.repeat !== 5 ? "Перенести серию" : "Перенести событие" }),
                time, el("div", { class: "btns" },
                  el("button", { class: "secondary", text: "Отмена", onclick: () => close(null) }),
                  el("button", { class: "primary", text: "Перенести", onclick: () => {
                    const target = new Date(time.value).getTime();
                    if (!(target > Date.now())) { toast("Выберите будущее время"); return; }
                    close(target);
                  } }))];
            });
            if (!target || target === e.at) return;
            await rpc("today_move", { id: e.id, stamp: e.stamp, at: e.at, target });
            await refreshOpen();
            await renderToday();
          } catch (error) { fail(error); }
        } }));
      return row;
    }),
    ...(items.length || questions.length || moved ? [] : [el("p", { text: "На сегодня напоминаний нет" })]));
  if (moved) $("#today").append(el("div", { class: "offer" },
    el("div", { text: moved.title + " · " + fmtDate(moved.at) }),
    el("button", { class: "secondary", text: "Отменить перенос", onclick: async () => {
      try {
        if (!await leaveEditor()) return;
        await rpc("today_undo_move", { stamp: moved.stamp });
        await refreshOpen();
        await renderToday();
      } catch (error) { fail(error); }
    } })));
  if (questions.length) $("#today").append(el("h2", { text: "Помощник" }),
    ...questions.map(question => phoneOfferCard(question, renderToday)));
  if (items.length) {
    const summary = el("div", { class: "note" });
    const button = el("button", { class: "secondary", text: "Сводка дня с ИИ", onclick: async () => {
      if (!(await confirmBox("Сводка дня", "Отправить события дня в Polza.AI? Один запрос оплачивается по тарифу выбранной модели.", "Получить сводку"))) return;
      button.disabled = true;
      try {
        const d = await rpc("day_digest", { from:+from, to:+to });
        summary.replaceChildren(el("p", { text:d.summary }));
        for (const id of new Set(d.sources)) {
          const e = items.find(row => row.id === id);
          if (e) summary.append(el("button", { class:"secondary", text:e.title, onclick:() => goNote(id) }));
        }
      } catch (e) { fail(e); } finally { button.disabled = false; }
    } });
    $("#today").append(button,summary);
  }

}
async function renderCalendar() {
  const root = $("#calendar");
  const today = dayStart(new Date());
  if (!S.cal) S.cal = { month: new Date(today.getFullYear(), today.getMonth(), 1), day: today };
  const first = S.cal.month;
  const gridStart = new Date(first.getFullYear(), first.getMonth(), 1 - ((first.getDay() + 6) % 7));
  const gridEnd = new Date(gridStart.getFullYear(), gridStart.getMonth(), gridStart.getDate() + 42);
  const events = await rpc("calendar", { from: gridStart.getTime(), to: gridEnd.getTime() });
  if (S.view !== "calendar") return;
  const byDay = new Map();
  for (const e of events) { const k = dayKey(new Date(e.at)); if (!byDay.has(k)) byDay.set(k, []); byDay.get(k).push(e); }
  const go = (delta) => { S.cal.month = new Date(first.getFullYear(), first.getMonth() + delta, 1); renderCalendar().catch(fail); };
  const head = el("div", { class: "cal-head" },
    el("h1", { text: first.toLocaleString("ru-RU", { month: "long", year: "numeric" }) }),
    el("button", { class: "icon-btn", title: "Прошлый месяц", "aria-label": "Прошлый месяц", onclick: () => go(-1) }, "‹"),
    el("button", { class: "icon-btn", title: "Следующий месяц", "aria-label": "Следующий месяц", onclick: () => go(1) }, "›"),
    el("button", { class: "secondary", text: "Сегодня", onclick: () => { S.cal = null; renderCalendar().catch(fail); } }));
  const grid = el("div", { class: "cal-grid" }, DOW.map((d) => el("div", { class: "cal-dow", text: d })));
  for (let i = 0; i < 42; i++) {
    const d = new Date(gridStart.getFullYear(), gridStart.getMonth(), gridStart.getDate() + i);
    const list = byDay.get(dayKey(d)) || [];
    const cell = el("button", { class: "cal-day" + (d.getMonth() !== first.getMonth() ? " other" : "") + (dayKey(d) === dayKey(today) ? " today" : "") + (dayKey(d) === dayKey(S.cal.day) ? " sel" : ""),
      onclick: () => { S.cal.day = d; renderCalendar().catch(fail); }, ondblclick: () => newReminderOn(d) }, el("span", { class: "n", text: String(d.getDate()) }));
    for (const e of list.slice(0, 3)) cell.append(el("span", { class: "ev" + (e.repeat ? " series" : ""), title: e.title, text: fmtTime(e.at) + " " + e.title }));
    if (list.length > 3) cell.append(el("span", { class: "more", text: "и ещё " + (list.length - 3) }));
    grid.append(cell);
  }
  const sel = S.cal.day, items = byDay.get(dayKey(sel)) || [];
  const side = el("div", { class: "cal-side" }, el("h2", { text: sel.toLocaleString("ru-RU", { weekday: "long", day: "numeric", month: "long" }) }));
  if (!items.length) side.append(el("div", { class: "note", text: "На этот день напоминаний нет." }));
  for (const e of items) {
    side.append(el("button", { class: "cal-item", onclick: () => goNote(e.id) },
      el("span", { class: "time", text: fmtTime(e.at) }), el("span", { class: "t", text: e.title }),
      e.repeat ? el("span", { class: "tag", text: REPEATS.find(([v]) => v === String(e.repeat))?.[1] || "Повтор" }) : null));
  }
  side.append(el("div", { class: "row" }, el("button", { class: "primary", text: "Добавить напоминание", onclick: () => newReminderOn(sel) })),
    el("div", { class: "note", text: "Двойной щелчок по дню тоже создаёт заметку с напоминанием. Повторяющиеся события развёрнуты вперёд от ближайшего срока." }));
  root.replaceChildren(...[firedPanel(), head, el("div", { class: "cal-body" }, grid, side)].filter(Boolean));
}

// ---------- настройки и синхронизация ----------
async function renderSettings() {
  const st = await rpc("sync_state"); S.sync = st;
  await loadAi();
  const theme = (await rpc("setting_get", { key: "theme" })) || "system";
  const root = $("#settings"); root.replaceChildren();
  root.append(el("h1", { text: "Настройки" }));
  root.append(el("label", { class: "row toggle" },
    el("input", { type: "checkbox", checked: document.documentElement.classList.contains("large-notes"), onchange: async e => {
      const on = e.target.checked;
      try {
        await rpc("setting_set", { key: "notes.largeText", value: on ? "1" : "0" });
        document.documentElement.classList.toggle("large-notes", on);
      } catch (error) { e.target.checked = !on; fail(error); }
    } }), "Крупный текст заметок"));
  renderAiSettings(root);
  await renderAgentMemory(root);

  root.append(el("h2", { text: "Синхронизация" }));
  root.append(el("div", { class: "note", text: "Заметки, папки и картинки обмениваются с телефоном и другими компьютерами напрямую по Wi-Fi, без сервера. Устройства должны быть в одной сети." }));
  const tgl = el("input", { type: "checkbox", onchange: async (e) => { try { await rpc("sync_enable", { on: e.target.checked }); S.code = null; await renderSettings(); } catch (er) { fail(er); e.target.checked = !e.target.checked; } } });
  tgl.checked = st.enabled;
  root.append(el("div", { class: "row" }, el("label", { class: "toggle" }, tgl, "Включить синхронизацию на этом компьютере")));
  const nameInput = el("input", { class: "field", value: st.name });
  root.append(el("div", { class: "row" }, el("span", { text: "Имя устройства" }), nameInput,
    el("button", { class: "secondary", text: "Сохранить имя", onclick: async () => { try { await rpc("device_rename", { name: nameInput.value }); toast("Имя сохранено"); } catch (e) { fail(e); } } })));
  if (st.enabled) {
    root.append(el("div", { class: "note", text: st.running ? `Компьютер доступен по адресам: ${st.hosts.join(", ") || "нет сети"}` : "Сервер не запущен" }));
    root.append(el("h2", { text: "Подключить телефон или другой компьютер" }));
    const codeBox = el("div", { id: "code-box" });
    root.append(el("div", { class: "row" },
      el("button", { class: "primary", text: "Показать код сопряжения", onclick: showCode }),
      el("span", { class: "note", text: "Код действует 10 минут и срабатывает один раз." })), codeBox);
    if (S.code) paintCode(codeBox);
    const paste = el("input", { class: "field grow", placeholder: "mimohodom://pair?…" });
    root.append(el("div", { class: "note", style: "margin-top:12px", text: "Или введите код, показанный на другом компьютере:" }),
      el("div", { class: "row" }, paste, el("button", { class: "secondary", text: "Сопрячь", onclick: async () => {
        try { const n = await rpc("sync_accept_code", { text: paste.value }); toast("Подключаюсь к «" + n + "»…"); paste.value = ""; setTimeout(renderSettings, 1500); } catch (e) { fail(e); }
      } })));
  }
  root.append(el("h2", { text: "Устройства" }));
  if (!st.peers.length) root.append(el("div", { class: "note", text: "Пока нет сопряжённых устройств." }));
  for (const p of st.peers) {
    root.append(el("div", { class: "peer" },
      el("div", { class: "grow", style: "flex:1" }, el("div", { class: "name", text: p.name }),
        el("div", { class: "note", text: p.last_sync ? "Последний обмен: " + fmtDate(p.last_sync) : "Обмена ещё не было" })),
      p.hosts.length ? el("button", { class: "secondary", text: "Обменяться", onclick: () => rpc("sync_now", { device: p.device }).then(() => toast("Обмен запущен")).catch(fail) }) : null,
      el("button", { class: "danger", text: "Забыть", onclick: async () => {
        if (await confirmBox("Забыть устройство?", "Чтобы подключить его снова, понадобится новый код сопряжения.", "Забыть")) { await rpc("sync_remove_peer", { device: p.device }); renderSettings(); }
      } })));
  }
  if (st.peers.some((p) => p.hosts.length)) root.append(el("div", { class: "row" }, el("button", { class: "primary", text: "Обменяться со всеми", onclick: () => rpc("sync_now", {}).then(() => toast("Обмен запущен")).catch(fail) })));
  if (st.status) root.append(el("div", { class: "note", style: "white-space:pre-line", text: st.status }));

  await renderReminderSettings(root);

  root.append(el("h2", { text: "Оформление" }));
  const sel = el("select", { class: "field", onchange: async (e) => { await rpc("setting_set", { key: "theme", value: e.target.value }); applyTheme(e.target.value); } },
    el("option", { value: "system", text: "Как в системе" }), el("option", { value: "light", text: "Светлая" }), el("option", { value: "dark", text: "Тёмная" }));
  sel.value = theme;
  root.append(el("div", { class: "row" }, el("span", { text: "Тема" }), sel));

  root.append(el("h2", { text: "Данные" }));
  root.append(el("div", { class: "row" }, el("button", { class: "secondary", text: "Экспорт заметок в JSON", onclick: exportJson }),
    el("span", { class: "note", text: "Ключ ИИ и настройки в экспорт не попадают." })));
  const backup = el("input", { type: "file", accept: ".json,application/json", class: "hidden", onchange: async () => {
    try {
      const file = backup.files[0]; if (!file) return;
      if (file.size > 32 * 1024 * 1024) throw Error("Файл больше 32 МБ");
      const data = JSON.parse(await file.text());
      if (!Array.isArray(data.notes) || !data.notes.length) throw Error("В файле нет заметок");
      if (await confirmBox("Импорт заметок", "Записей в файле: " + data.notes.length + ". Совпадающие записи будут пропущены.", "Импортировать")) {
        const result = await rpc("import_backup", data);
        await reload(); toast("Добавлено: " + result.added + ", пропущено: " + result.duplicates);
      }
    } catch (e) { fail(e); } finally { backup.value = ""; }
  } });
  root.append(backup, el("button", { class: "secondary", text: "Импорт заметок из JSON", onclick: () => backup.click() }));
  if (tauri?.core) root.append(updateSettings());
  root.append(el("button", { class: "secondary", text: "История изменений", onclick: () => showChangelog().catch(fail) }));
  root.append(el("h2", { text: "Горячие клавиши" }), el("div", { class: "keys" }, HOTKEYS.map(([k, t]) => el("div", { class: "key-row" }, el("kbd", { text: k }), el("span", { text: t })))));
  root.append(el("div", { class: "note", style: "margin-top:24px", text: "Мимоходом 0.11.11.9 для компьютера. Заметки, папки, картинки, чаты и стопки обмениваются с телефоном." }));
}

async function globalSort() {
  if (!await leaveEditor() || S.sorting) return;
  S.sorting = true;
  const launch = $("#global-sort");
  launch.disabled = true;
  try {
    const scope = await modal(close => [
      el("h3", { text: "Глобальная сортировка" }),
      el("p", { class: "note", text: "Похожие заметки объединяются на этом компьютере. Колоды с приватными или архивными заметками сохраняются." }),
      el("div", { class: "deck-options" },
        el("button", { class: "secondary", text: "Только заметки · в пределах своих папок", onclick: () => close("notes") }),
        el("button", { class: "secondary", text: "Заметки и папки · сохранить старые колоды", onclick: () => close("folders") }),
        el("button", { class: "secondary", text: "Всё · разобрать старые колоды", onclick: () => close("all") })),
      el("div", { class: "btns" }, el("button", { class: "secondary", text: "Отмена", onclick: () => close(null) }))]);
    if (!scope) return;
    launch.textContent = "Готовим предпросмотр…";
    const preview = await rpc("global_sort_preview", { scope });
    const summaries = preview.summaries;
    const result = await modal(close => [
      el("h3", { text: "Предпросмотр сортировки" }),
      el("p", { text: "Заметок в обработке: " + preview.eligible + " · новых колод: " + preview.decks }),
      summaries.length ? el("div", { class: "modal-scroll" },
        el("p", { class: "note", text: "Эти сводки уйдут в выбранное место. Исходные заметки снова участвуют в сортировке." }),
        el("ul", {}, summaries.map(summary => el("li", { text: summary.title + " · исходных: " + summary.members })))) : null,
      el("div", { class: "btns deck-actions" },
        el("button", { class: "secondary", text: "Отмена", onclick: () => close(null) }),
        el("button", { class: "primary", text: summaries.length ? "Сортировать и убрать сводки в архив" : "Применить сортировку",
          onclick: () => close("archive") }),
        summaries.length ? el("button", { class: "danger", text: "Сортировать и убрать сводки в корзину",
          onclick: () => close("trash") }) : null)]);
    if (!result) return;
    launch.textContent = "Сортируем…";
    const applied = await rpc("global_sort_apply", { token: preview.token, summaries: result });
    await reload();
    await refreshDeckEditor();
    toast("Новых колод: " + applied.decks + " · перемещено заметок: " + applied.moved
      + (applied.summaries ? " · убрано сводок: " + applied.summaries : ""));
  } finally {
    launch.disabled = false;
    launch.textContent = "Глобальная сортировка";
    S.sorting = false;
  }
}
let desktopUpdate = null;
let updateCheck = null;
let updateCheckError = "";
let updateDownload = null;

async function showChangelog() {
  const text = await rpc("desktop_changelog");
  const entries = el("div", { class: "changelog" });
  let list = null;
  for (const line of text.split(/\r?\n/)) {
    if (line.startsWith("- ")) {
      if (!list) { list = el("ul"); entries.append(list); }
      list.append(el("li", { text: line.slice(2).replace(/\[([^\]]+)\]\([^)]+\)/g, "$1") }));
    } else {
      list = null;
      if (line.startsWith("## ")) entries.append(el("h4", { text: line.slice(3) }));
      else if (line.startsWith("### ")) entries.append(el("h5", { text: line.slice(4) }));
      else if (line && !line.startsWith("# ")) entries.append(el("p", { text: line }));
    }
  }
  await modal(close => [el("h3", { text: "История изменений" }), entries,
    el("div", { class: "btns" }, el("button", { class: "secondary", text: "Закрыть", onclick: () => close(null) }))]);
}

function repaintUpdateSettings() {
  $("#desktop-updates")?.replaceWith(updateSettings());
}

function checkDesktopUpdate() {
  if (!updateCheck) {
    updateCheckError = "";
    updateCheck = tauri.core.invoke("check_update").then(result => {
      desktopUpdate = result;
      if (updateDownload?.version !== result.version && !updateDownload?.busy) updateDownload = null;
      $("#update-available").classList.toggle("hidden", result.status !== "available");
    }).catch(error => {
      updateCheckError = "Не удалось проверить обновления. " + String(error);
      throw error;
    }).finally(() => { updateCheck = null; repaintUpdateSettings(); });
  }
  return updateCheck;
}

function updateSettings() {
  const status = el("p", { class: "note", text: updateCheckError || (desktopUpdate?.status === "current" ? "Установлена последняя версия."
    : desktopUpdate?.status === "unconfigured" ? "Для этой сборки канал обновлений не настроен." : "") });
  const check = el("button", { class: "secondary", text: "Проверить обновления", disabled: !!updateDownload?.busy, onclick: async () => {
    check.disabled = true;
    status.textContent = "Проверяем обновления…";
    try { await checkDesktopUpdate(); }
    catch (error) { status.textContent = "Не удалось проверить обновления. " + String(error); }
    finally { check.disabled = false; }
  } });
  const section = el("section", { id: "desktop-updates" }, el("h2", { text: "Обновления" }), check, status);
  if (desktopUpdate?.status === "available") {
    const update = desktopUpdate;
    const version = update.version.replace("-", ".");
    section.append(el("p", { text: "Доступна версия " + version }),
      update.notes ? el("p", { class: "note", style: "white-space:pre-wrap", text: update.notes }) : null);
    const download = updateDownload?.version === update.version ? updateDownload : null;
    if (update.ready) {
      section.append(el("p", { class: "note", text: "Подпись проверена. Пакет готов к установке до выхода из приложения." }),
        el("button", { class: "primary", text: "Установить обновление", onclick: () => installDesktopUpdate(update).catch(fail) }));
    } else if (download?.busy) {
      section.append(el("progress", { "aria-label": "Загрузка обновления", max: download.total || 1,
        value: download.total ? download.received : null }),
        el("p", { class: "note", role: "status", text: downloadProgress(download) }));
    } else {
      if (download?.error) section.append(el("p", { class: "chat-error", text: download.error }));
      section.append(el("button", { class: "primary", text: download?.error ? "Повторить загрузку" : "Скачать обновление",
        disabled: !!updateCheck, onclick: () => downloadDesktopUpdate(update) }));
    }
  }
  return section;
}

function downloadProgress(download) {
  if (download.verifying) return "Проверяем подпись пакета…";
  const mb = bytes => (bytes / 1048576).toLocaleString("ru-RU", { maximumFractionDigits: 1 }) + " МБ";
  if (!download.total) return download.received ? "Загружено " + mb(download.received) : "Подключаемся к каналу обновлений…";
  const percent = Math.min(100, Math.floor(100 * download.received / download.total));
  return percent + "% · " + mb(download.received) + " из " + mb(download.total);
}

async function downloadDesktopUpdate(update) {
  if (updateDownload?.busy) return;
  const state = { version: update.version, busy: true, received: 0 };
  updateDownload = state;
  repaintUpdateSettings();
  try {
    const progress = new tauri.core.Channel();
    progress.onmessage = data => {
      if (!state.busy) return;
      Object.assign(state, data);
      const bar = $("#desktop-updates progress");
      if (bar && state.total) { bar.max = state.total; bar.value = state.received; }
      const label = $("#desktop-updates [role=status]");
      if (label) label.textContent = downloadProgress(state);
    };
    desktopUpdate = await tauri.core.invoke("download_update", { version: update.version, progress });
  } catch (error) {
    state.error = "Не удалось скачать обновление. " + String(error);
  } finally {
    state.busy = false;
    repaintUpdateSettings();
  }
}

async function installDesktopUpdate(update) {
  if (S.installingUpdate || !(await confirmBox("Установить обновление?",
    "Приложение сохранит правки и перезапустится после установки.", "Установить"))) return;
  if (!(await leaveEditor())) return;
  S.installingUpdate = true;
  const progress = el("dialog", { oncancel: event => event.preventDefault() },
    el("p", { role: "status", text: "Устанавливаем проверенное обновление…" }));
  document.body.append(progress);
  try {
    progress.showModal();
    await tauri.core.invoke("install_update", { version: update.version });
  } finally {
    progress.remove();
    S.installingUpdate = false;
  }
}

async function renderAgentMemory(root) {
  const memory = await rpc("agent_memory");
  const toggle = el("input", { type: "checkbox", onchange: async () => {
    try {
      await rpc("agent_memory_enable", { on: toggle.checked });
    } catch (e) {
      toggle.checked = !toggle.checked;
      fail(e);
    }
  } });
  toggle.checked = memory.enabled;
  root.append(el("h2", { text: "Память Агента" }),
    el("label", { class: "toggle" }, toggle, "Запоминать сведения между чатами"),
    el("div", { class: "note", text: "Агент запоминает устойчивые сведения из ваших сообщений и заметок. Подходящие факты используются в запросах к Polza.AI. Память передаётся при обмене, если включена на обоих устройствах." }));
  const details = el("details", {}, el("summary", { text: "Что запомнил Агент" }));
  root.append(details);
  if (!memory.facts.length) {
    details.append(el("div", { class: "note", text: "Пока нет сохранённых сведений." }));
  }
  for (const fact of memory.facts) {
    details.append(el("div", { class: "peer" },
      el("div", { class: "grow" }, el("div", { text: fact.text }),
        el("div", { class: "note", text: fact.source })),
      el("button", { class: "secondary", text: "Забыть", onclick: async () => {
        try {
          if (await confirmBox("Забыть сведения?", fact.text, "Забыть")) {
            await rpc("agent_memory_forget", { id: fact.id });
            await renderSettings();
          }
        } catch (e) { fail(e); }
      } })));
  }
  details.append(el("button", { class: "danger", text: "Очистить память", onclick: async () => {
    try {
      if (await confirmBox("Очистить память Агента?",
        "Сохранённые сведения будут удалены. Удаления передадутся при обмене.", "Очистить")) {
        await rpc("agent_memory_clear");
        await renderSettings();
      }
    } catch (e) { fail(e); }
  } }));
}

async function renderReminderSettings(root) {
  const get = async (k) => rpc("setting_get", { key: k }).catch(() => null);
  const popup = (await get("reminder.popup")) !== "0", tray = (await get("app.tray")) !== "0", lead = (await get("reminder.lead")) || "0";
  root.append(el("h2", { text: "Напоминания" }));
  root.append(el("div", { class: "note", text: "Уведомления приходят, пока приложение запущено; при закрытии окно уходит в трей, и напоминания продолжают работать. Время срабатывания и «за N минут» считает этот компьютер; сработавшие и отложенные напоминания на телефон не передаются." }));
  const mk = (label, on, apply) => {
    const c = el("input", { type: "checkbox", onchange: async (e) => { try { await apply(e.target.checked); } catch (er) { fail(er); e.target.checked = !e.target.checked; } } });
    c.checked = on; return el("div", { class: "row" }, el("label", { class: "toggle" }, c, label));
  };
  root.append(mk("Показывать уведомления о напоминаниях", popup, (v) => rpc("setting_set", { key: "reminder.popup", value: v ? "1" : "0" })));
  root.append(mk("Утренняя сводка", (await get("digest.enabled")) === "1",
    v => rpc("setting_set", { key: "digest.enabled", value: v ? "1" : "0" })));
  const digestTime = el("input", { class: "field", type: "time", value: (await get("digest.time")) || "08:00",
    onchange: e => { if (e.target.value) rpc("setting_set", { key: "digest.time", value: e.target.value }).catch(fail); } });
  root.append(el("label", { class: "row" }, "Время сводки по часам компьютера", digestTime));
  const sel = el("select", { class: "field", onchange: (e) => rpc("setting_set", { key: "reminder.lead", value: e.target.value }).catch(fail) },
    LEADS.filter(([v]) => v !== "-1").map(([v, t]) => el("option", { value: v, text: t })));
  sel.value = lead; if (sel.value !== lead) sel.value = "0";
  root.append(el("div", { class: "row" }, el("span", { text: "Напоминать (если у заметки не задано своё)" }), sel));
  root.append(mk("Предупреждать о сроках важных задач", (await get("urgent.enabled")) === "1",
    v => rpc("setting_set", { key: "urgent.enabled", value: v ? "1" : "0" })));
  const urgent = el("select", { class: "field", onchange: e => rpc("setting_set", {
    key: "urgent.lead", value: e.target.value,
  }).catch(fail) }, URGENT_LEADS.slice(1).map(([value, text]) => el("option", { value, text })));
  const urgentLead = await get("urgent.lead");
  urgent.value = URGENT_LEADS.slice(1).some(([v]) => v === urgentLead) ? urgentLead : "1440";
  root.append(el("div", { class: "row" }, el("span", { text: "Предупреждать о сроке по умолчанию" }), urgent));
  root.append(mk("Закрытие окна сворачивает в трей (иначе приложение закрывается)", tray, (v) => rpc("setting_set", { key: "app.tray", value: v ? "1" : "0" })));
  if (tauri && tauri.core) {
    let auto = false;
    try { auto = await tauri.core.invoke("autostart_get"); } catch (_) { /* не поддерживается */ }
    root.append(mk("Запускать при входе в систему (сразу в трей)", auto, (v) => tauri.core.invoke("autostart_set", { on: v })));
  }
  const popupError = await get("reminder.popup_error");
  if (popupError) root.append(el("div", { class: "chat-error", style: "margin:6px 0" }, "Система не показала последнее уведомление: " + popupError));
  root.append(el("div", { class: "row" }, el("button", { class: "secondary", text: "Проверочное уведомление", onclick: () => rpc("reminder_test").then(() => toast("Отправлено. Если ничего не появилось, проверьте уведомления в настройках системы.")).catch(fail) })));
}
async function showCode() {
  try { S.code = await rpc("sync_pair_code"); paintCode($("#code-box")); } catch (e) { fail(e); }
}
function paintCode(box) {
  box.replaceChildren();
  if (!S.code) return;
  const qr = el("div", { class: "qr" }); qr.innerHTML = S.code.svg;
  box.append(el("div", { class: "row" }, qr), el("div", { class: "note", text: "На телефоне: Настройки → Синхронизация → Подключить компьютер, затем наведите камеру на код или вставьте строку ниже." }),
    el("div", { class: "code", text: S.code.uri }),
    el("div", { class: "row" }, el("button", { class: "secondary", text: "Копировать строку", onclick: () => navigator.clipboard.writeText(S.code.uri).then(() => toast("Скопировано")).catch(fail) }),
      el("button", { class: "danger", text: "Скрыть код", onclick: async () => { await rpc("sync_cancel_code"); S.code = null; box.replaceChildren(); } })));
}
async function exportJson() {
  try {
    const name = "mimohodom-" + new Date().toISOString().slice(0, 10) + ".json";
    if (tauri && tauri.dialog) {
      const path = await tauri.dialog.save({ defaultPath: name, filters: [{ name: "JSON", extensions: ["json"] }] });
      if (!path) return;
      await rpc("export_to", { path }); toast("Экспорт сохранён");
      return;
    }
    const text = await rpc("export");
    const a = el("a", { href: URL.createObjectURL(new Blob([text], { type: "application/json" })), download: name });
    document.body.append(a); a.click(); a.remove();
  } catch (e) { fail(e); }
}
function applyTheme(t) {
  if (t === "light" || t === "dark") document.documentElement.dataset.theme = t; else delete document.documentElement.dataset.theme;
}

// ---------- состояние синхронизации в боковой панели ----------
async function pollSync() {
  try {
    const st = await rpc("sync_state"); S.sync = st;
    const pill = $("#sync-pill");
    pill.className = "pill" + (st.enabled ? " on" : "");
    pill.textContent = st.busy ? "Синхронизация…" : st.enabled ? (st.peers.length ? "Синхронизация включена\nустройств: " + st.peers.length : "Синхронизация включена") : "Синхронизация выключена";
    const latest = Math.max(0, ...st.peers.map((p) => p.last_sync));
    if (latest !== S.lastPeerSync || st.status !== S.lastStatus) {
      const first = S.lastPeerSync === 0 && S.lastStatus === "";
      S.lastPeerSync = latest; S.lastStatus = st.status;
      if (!first && !st.busy) {
        if (!S.dirty) { await reload(); if (S.draft && S.draft.id) refreshOpen(); }
        if (S.view === "settings") renderSettings();
        if (S.view === "calendar") renderCalendar().catch(fail);
        if (S.view === "today") renderToday().catch(fail);
          if (S.view === "chat") renderChatView().catch(fail);
      }
    }
  } catch (_) { /* окно закрывается или ядро занято */ }
  try { await refreshFired(); } catch (_) { /* то же */ }
  try {
    const b = await rpc("assist_badge");
    const count = b.suggestions + b.proposals + b.phone_offers, badge = $("#assist-badge");
    badge.textContent = String(count); badge.classList.toggle("hidden", !count);
    // Помощник мог переименовать заметки или найти даты: обновляем список, когда в истории появилась новая запись.
    if (S.assistLog !== null && b.status !== S.assistLog && !S.dirty) await reload();
    S.assistLog = b.status;
    if (S.view === "assistant") await renderAssist();
  } catch (_) { /* то же */ }
}
async function refreshOpen() {
  const d = S.draft;
  if (!d?.id || S.dirty || S.editorBusy || S.addingImages) return;
  const n = await rpc("note", { id: d.id });
  if (S.draft !== d || S.dirty || S.editorBusy || S.addingImages) return;
  if (!n) { closeEditor(); return; }
  if (n.uid !== d.uid || n.sync_ts !== d.stamp || n.sync_seq !== d.seq) {
    S.draft = draftFromNote(n);
    renderEditor();
  }
}

// ---------- горячие клавиши ----------
// Сочетания сравниваются по коду клавиши (KeyS), а не по символу: так они работают и на русской раскладке.
const VIEW_KEYS = { Digit1: "notes", Digit2: "chat", Digit3: "assistant", Digit4: "settings", Digit5: "calendar", Numpad1: "notes", Numpad2: "chat", Numpad3: "assistant", Numpad4: "settings", Numpad5: "calendar" };
const HOTKEYS = [
  ["Esc", "закрыть окно; очистить поиск; закрыть открытую заметку (несохранённые правки сохранятся)"],
  ["Ctrl+S", "сохранить заметку"],
  ["Ctrl+N", "новая заметка"],
  ["Ctrl+F или Ctrl+K", "поиск по заметкам"],
  ["Ctrl+1 … Ctrl+5", "заметки, ИИ-чат, помощник, настройки, календарь"],
  ["Enter в чате", "отправить сообщение (Shift+Enter — новая строка)"],
];
/** Esc закрывает самое верхнее: окно, затем поиск, затем открытую заметку. */
async function onEscape(e) {
  if (S.modalClose) { e.preventDefault(); S.modalClose(null); return; }
  const search = $("#search");
  if (document.activeElement === search) {
    e.preventDefault();
    if (search.value) { search.value = ""; S.query = ""; await loadNotes(); renderList(); } else search.blur();
    return;
  }
  if (S.view === "notes" && S.draft) {
    e.preventDefault();
    if (await leaveEditor()) closeEditor();
  }
}
function onHotkey(e) {
  if (S.installingUpdate) return;
  if (e.isComposing || e.altKey) return;
  if (e.key === "Escape") { onEscape(e).catch(fail); return; }
  if (!(e.ctrlKey || e.metaKey) || S.modalClose) return;
  const k = e.code;
  if (k === "KeyS") { e.preventDefault(); if (S.draft) saveDraft().catch(fail); }
  else if (k === "KeyN") { e.preventDefault(); S.view = "notes"; showView(); newNote(); }
  else if (k === "KeyF" || k === "KeyK") { e.preventDefault(); S.view = "notes"; showView(); $("#search").focus(); $("#search").select(); }
  else if (VIEW_KEYS[k]) { e.preventDefault(); document.querySelector('.nav[data-view="' + VIEW_KEYS[k] + '"]').click(); }
}

// ---------- запуск ----------
let handlingSystemAction = false;
let systemActionRequested = false;
async function handleSystemAction() {
  systemActionRequested = true;
  if (handlingSystemAction) return;
  handlingSystemAction = true;
  try {
    for (;;) {
      systemActionRequested = false;
      const action = await tauri.core.invoke("take_system_action");
      if (!action) {
        if (systemActionRequested) continue;
        break;
      }
      try {
        if (S.modalClose || S.editorBusy || S.addingImages) {
          toast("Закройте диалог или дождитесь сохранения и повторите действие", true);
          continue;
        }
        if (action === "new_note") {
          await newNote({ fromSystem: true });
        } else if (action === "clipboard") {
          const data = await tauri.core.invoke("clipboard_note");
          if (await newNote({ body: data.body, fromSystem: true }) && data.image) {
            await editorAction(async () => {
              S.draft.images.push(await rpc("image_add", { data: data.image }));
              markDirty();
              renderEditor();
            });
          }
        } else if (action === "nearest") {
          const id = await rpc("nearest_reminder");
          if (id) await goNote(id);
          else toast("Ближайших напоминаний нет");
        } else if (action === "today" && await leaveEditor()) {
          S.view = "today"; showView();
        }
      } catch (error) { fail(error); }
    }
  } finally { handlingSystemAction = false; }
}

function showView() {
  for (const v of ["notes", "today", "calendar", "chat", "assistant", "settings"]) $("#view-" + v).classList.toggle("hidden", S.view !== v);
  renderSide();
  if (S.view === "settings") renderSettings().catch(fail);
  if (S.view === "today") renderToday().catch(fail);
  if (S.view === "calendar") refreshFired(true).catch(fail);
  if (S.view === "chat") renderChatView().catch(fail);
  if (S.view === "assistant") renderAssist(true).catch(fail);
}
async function init() {
  applyTheme((await rpc("setting_get", { key: "theme" }).catch(() => null)) || "system");
  document.documentElement.classList.toggle("large-notes", await rpc("setting_get", { key: "notes.largeText" }) === "1");
  S.grid = (await rpc("setting_get", { key: "grid" }).catch(() => null)) === "1";
  const order = $("#note-order");
  const storedOrder = await rpc("setting_get", { key: "notes.order" });
  if (storedOrder && [...order.options].some(option => option.value === storedOrder)) order.value = storedOrder;
  order.addEventListener("change", async () => {
    try {
      await rpc("setting_set", { key: "notes.order", value: order.value });
      S.shown = SHOW_STEP;
      $("#notes").scrollTop = 0;
      await loadNotes(); renderList();
    } catch (error) { fail(error); }
  });
  const recovered = await rpc("editor_draft_get").catch(e => { fail(e); return null; });
  if (recovered) {
    S.draft = recovered;
    S.dirty = true;
    S.draftState = "Черновик восстановлен";
  }
  for (const b of document.querySelectorAll(".nav")) b.addEventListener("click", async () => {
    if (!(await leaveEditor())) return;
    S.view = b.dataset.view; showView();
  });
  $("#new-note").addEventListener("click", () => newNote());
  $("#global-sort").addEventListener("click", () => globalSort().catch(fail));
  watchVideo();
  $("#new-chat").addEventListener("click", () => newChat());
  let chatSearchTimer;
  $("#chat-search").addEventListener("input", () => {
    clearTimeout(chatSearchTimer);
    chatSearchTimer = setTimeout(() => searchChats().catch(fail), 160);
  });
  $("#chat-filters").addEventListener("click", e => {
    const filter = e.target.closest("[data-chat-filter]");
    if (!filter) return;
    S.chatFilter = filter.dataset.chatFilter;
    for (const button of $("#chat-filters").children) button.setAttribute("aria-pressed", String(filter === button));
    renderChatList();
  });
  $("#new-folder").addEventListener("click", async () => {
    const name = await askText("Новая папка", "", "Создать");
    if (!name) return;
    try { const id = await rpc("create_folder", { name }); S.folder = id; await reload(); } catch (e) { fail(e); }
  });
  $("#toggle-layout").addEventListener("click", async () => { S.grid = !S.grid; await rpc("setting_set", { key: "grid", value: S.grid ? "1" : "0" }); renderList(); });
  let timer;
  $("#search").addEventListener("input", (e) => { clearTimeout(timer); timer = setTimeout(async () => {
    S.query = e.target.value; S.shown = SHOW_STEP; $("#notes").scrollTop = 0;
    try { await loadNotes(); renderList(); } catch (error) { fail(error); }
  }, 180); });
  $("#sync-pill").addEventListener("click", () => { S.view = "settings"; showView(); });
  document.addEventListener("keydown", onHotkey);
  rpc("app_version").then((v) => { $("#app-version").textContent = "Версия " + v; }).catch(() => {});
  if (tauri?.core) {
    $("#update-available").onclick = async () => {
      if (await leaveEditor()) { S.view = "settings"; showView(); }
    };
    checkDesktopUpdate().catch(() => {});
  }
  showView(); await reload(); renderEditor(); await pollSync();
  setInterval(pollSync, 3000);
  if (tauri?.event) {
    await tauri.event.listen("system-action", () => handleSystemAction().catch(fail));
    await handleSystemAction();
  }
}
init().catch(fail);
