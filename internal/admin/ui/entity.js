/*
 * poisq Studio — страницы трека, альбома и исполнителя.
 *
 * Что делает этот код и для чего он нужен:
 * Всё об одном объекте в одном месте. Трек: /library/track/<id>/<раздел> (обзор, теги, текст, история).
 * Альбом и исполнитель: разделы внутри списка «Медиатеки» (?section=tools, ?section=bio).
 * Правка тегов одна и та же для одного трека и для нескольких (/library/edit): отправляются только изменённые поля.
 */

const TRACK_SECTIONS = [["overview", "Обзор"], ["tags", "Теги"], ["text", "Текст"], ["history", "История"]];

// field — имя поля в документе метаданных, по нему же хранится блокировка.
const TAG_MAIN = [
  { id: "title", label: "Название", field: "title" },
  { id: "artist", label: "Исполнитель", field: "credits", role: "artist" },
  { id: "album", label: "Альбом", field: "album" },
  { id: "albumArtist", label: "Исполнитель альбома", field: "credits", role: "album_artist" },
  { id: "releaseDate", label: "Дата выпуска", field: "release_date", kind: "date", hint: "ГГГГ, ГГГГ-ММ или ГГГГ-ММ-ДД" },
  { id: "genres", label: "Жанры", field: "genres", kind: "list", hint: "Несколько через «;»" },
  { id: "trackNumber", label: "Номер трека", field: "track_number", kind: "int" },
  { id: "discNumber", label: "Номер диска", field: "disc_number", kind: "int" }
];
const TAG_MORE = [
  { id: "subtitle", label: "Подзаголовок", field: "subtitle" },
  { id: "originalReleaseDate", label: "Первая дата выпуска", field: "original_release_date", kind: "date", hint: "ГГГГ, ГГГГ-ММ или ГГГГ-ММ-ДД" },
  { id: "trackTotal", label: "Всего треков", field: "track_total", kind: "int" },
  { id: "discTotal", label: "Всего дисков", field: "disc_total", kind: "int" },
  { id: "composer", label: "Композитор", field: "credits", role: "composer" },
  { id: "lyricist", label: "Автор текста", field: "credits", role: "lyricist" },
  { id: "conductor", label: "Дирижёр", field: "credits", role: "conductor" },
  { id: "performer", label: "Исполнитель роли", field: "credits", role: "performer" },
  { id: "producer", label: "Продюсер", field: "credits", role: "producer" },
  { id: "remixer", label: "Ремиксер", field: "credits", role: "remixer" },
  { id: "label", label: "Лейбл", field: "label" },
  { id: "catalogNumber", label: "Каталожный номер", field: "catalog_number" },
  { id: "barcode", label: "Штрихкод", field: "barcode" },
  { id: "isrc", label: "ISRC", field: "isrc" },
  { id: "grouping", label: "Группа", field: "grouping" },
  { id: "bpm", label: "BPM", field: "bpm", kind: "int" },
  { id: "rating", label: "Рейтинг", field: "rating", kind: "rating", hint: "0–100, пусто — нет рейтинга" },
  { id: "compilation", label: "Сборник", field: "compilation", kind: "bool" },
  { id: "copyright", label: "Авторские права", field: "copyright" },
  { id: "comment", label: "Комментарий", field: "comment", kind: "text" },
  { id: "customTags", label: "Пользовательские теги", field: "custom_tags", kind: "custom", hint: "По одному KEY=значение на строку" },
  { id: "mbRelease", label: "MusicBrainz: релиз", field: "external_ids", ext: "musicbrainz_release" },
  { id: "mbReleaseGroup", label: "MusicBrainz: группа релизов", field: "external_ids", ext: "musicbrainz_release_group" },
  { id: "mbArtist", label: "MusicBrainz: исполнитель", field: "external_ids", ext: "musicbrainz_artist" },
  { id: "mbRecording", label: "MusicBrainz: запись", field: "external_ids", ext: "musicbrainz_recording" },
  { id: "mbReleaseTrack", label: "MusicBrainz: трек релиза", field: "external_ids", ext: "musicbrainz_release_track" }
];
const TAG_DEFS = [...TAG_MAIN, ...TAG_MORE];
const TAG_SOURCES = { manual: "ваша правка", audio_file: "из файла", nfo: "из NFO", musicbrainz: "MusicBrainz", derived: "вычислено", navidrome: "Navidrome", legacy: "из каталога" };

const entity = { track: null, data: null, history: [], historySelected: new Set(), editIds: [], initial: {}, generation: 0, pollTimer: null };

const LOCK_ICON = open => `<svg viewBox="0 0 16 16" width="14" height="14" aria-hidden="true" fill="none" stroke="currentColor" stroke-width="1.4"><rect x="3" y="7" width="10" height="7" rx="1.5"/><path d="${open ? "M5 7V4.5a3 3 0 0 1 5.8-1" : "M5 7V5a3 3 0 0 1 6 0v2"}"/></svg>`;

function trackURL(id, section = "overview") {
  return `/library/track/${encodeURIComponent(id)}${section === "overview" ? "" : `/${section}`}`;
}

function albumURL(t, section) {
  return `/library?${new URLSearchParams({ album: t.album || "", albumArtist: t.albumArtist || t.artist || "", ...(section ? { section } : {}) })}`;
}

function artistURL(name, section) {
  return `/library?${new URLSearchParams({ artist: name || "", ...(section ? { section } : {}) })}`;
}

function coverURL(t) {
  return `/api/v1/navidrome/album-cover?${new URLSearchParams({ album: t.album || "", artist: t.artist || "", path: t.folderPath || "", trackId: t.id || "" })}`;
}

function leaveEntity() {
  clearTimeout(entity.pollTimer);
  entity.generation++;
}

// ---------- Трек ----------

async function openTrackPage(id, section) {
  leaveEntity();
  const generation = entity.generation;
  const body = document.getElementById("track-body");
  if (!TRACK_SECTIONS.some(([key]) => key === section)) return navigate(trackURL(id), true);
  if (entity.track?.id !== id) {
    entity.track = null;
    document.getElementById("track-head").replaceChildren();
    body.innerHTML = `<p class="metadata-empty">Загрузка трека...</p>`;
  }
  try {
    const data = await fetchApi(`/metadata/track?id=${encodeURIComponent(id)}`);
    if (generation !== entity.generation) return;
    entity.data = data;
    entity.track = data.track;
    document.title = `${data.track.title || "Без названия"} — poisq Studio`;
    renderTrackHead(section);
    if (section === "overview") await renderTrackOverview(generation);
    else if (section === "tags") renderTagForm(body, [data.track], data);
    else if (section === "text") renderTrackText(body);
    else await loadTrackHistory(generation);
  } catch (err) {
    if (generation !== entity.generation) return;
    body.innerHTML = `<p class="metadata-empty text-red">Не удалось открыть трек: ${escapeHtml(err.message)}</p>`;
  }
}

function reloadTrackPage() {
  if (state.activeTab !== "track" || !entity.track) return;
  return openTrackPage(entity.track.id, currentTrackSection());
}

function currentTrackSection() {
  return location.pathname.split("/")[4] || "overview";
}

function renderTrackHead(section) {
  const t = entity.track;
  document.getElementById("track-head").innerHTML = `
    <a class="back-link" href="${escapeHtml(state.libraryHref || "/library")}">← Медиатека</a>
    <div class="entity-head">
      ${entityCover(coverURL(t))}
      <div class="entity-name">
        <h1 class="panel-title">${escapeHtml(t.title || "Без названия")}</h1>
        <p class="panel-desc"><a href="${escapeHtml(artistURL(t.artist))}">${escapeHtml(t.artist || "Неизвестный исполнитель")}</a> · <a href="${escapeHtml(albumURL(t))}">${escapeHtml(t.album || "Без альбома")}</a></p>
      </div>
    </div>
    ${entityTabs("Разделы трека", TRACK_SECTIONS.map(([key, label]) => [trackURL(t.id, key), label, key === section]))}`;
}

function entityCover(src, round = false) {
  return `<div class="entity-cover ${round ? "round" : ""}"><img src="${escapeHtml(src)}" alt="" onerror="this.remove()"></div>`;
}

function entityTabs(label, tabs) {
  return `<nav class="segmented-control entity-tabs" aria-label="${label}">${tabs.map(([href, text, on]) =>
    `<a class="seg-btn ${on ? "active" : ""}" ${on ? `aria-current="page"` : ""} href="${escapeHtml(href)}">${text}</a>`).join("")}</nav>`;
}

async function renderTrackOverview(generation) {
  const [{ job }, acoustic] = await Promise.all([
    fetchApi(`/jobs?trackId=${encodeURIComponent(entity.track.id)}`),
    fetchApi(`/acoustic?trackId=${encodeURIComponent(entity.track.id)}`).catch(() => null)
  ]);
  if (generation !== entity.generation) return;
  const t = entity.track, media = entity.data.mediaInfo || {}, loud = entity.data.analysis || {};
  const active = job && ["pending", "running", "waiting_quota", "paused"].includes(job.status);
  const id = escapeHtml(t.id);
  const has = t.lyricsStatus && t.lyricsStatus !== "none";
  let lyrics;
  if (active) lyrics = `<p>${job.status === "paused" ? "Задача на паузе" : escapeHtml(job.errorLog || "Задача в очереди")}</p><a class="btn btn-secondary" href="/lyrics/queue">Открыть очередь</a>`;
  else if (!has) lyrics = `<p>${job?.status === "not_found" ? "Текст искали, но не нашли." : "Текста нет."}</p><button type="button" class="btn btn-primary" data-do="lyrics">Найти текст</button>`;
  else if (t.lyricsStatus === "plain") lyrics = `<p>Есть текст без таймингов.</p><button type="button" class="btn btn-primary" data-do="timings">Создать тайминги</button>`;
  else lyrics = `<p>${t.lyricsStatus === "instrumental" ? "Инструментальный трек, слов нет." : t.lyricsStatus === "verified" ? "Текст с таймингами, проверен." : "Текст с таймингами."}</p><a class="btn btn-secondary" href="/lyrics/${encodeURIComponent(t.id)}">Открыть в плеере</a>`;
  const loudText = entity.loudnessRunning ? "Измеряется..." : loud.integratedLufs != null ? `${loud.integratedLufs.toFixed(1)} LUFS, пик ${loud.truePeakDb != null ? `${loud.truePeakDb.toFixed(1)} dBFS` : "—"}` : "Не измерена";
  const facts = [
    ["Год", String(entity.data.document?.releaseDate?.value || t.year || "—").slice(0, 4)],
    ["Номер", t.trackNumber || "—"],
    ["Длительность", formatDuration(t.duration || 0)],
    ["Формат", [media.container, media.audioCodec].filter(Boolean).join(" · ") || "—"],
    ["Звук", media.sampleRate ? `${media.sampleRate / 1000} кГц${media.bitDepth ? ` · ${media.bitDepth} бит` : ""} · ${media.channels || "—"} кан.` : "—"],
    ["Громкость", loudText],
    ["Источник текста", formatLyricsSource(t.activeSource) || "—"],
    ["Файл", t.filePath || "—"]
  ];
  document.getElementById("track-body").innerHTML = `
    <div class="entity-cards" data-id="${id}">
      <section class="entity-card"><h2>Текст</h2>${lyrics}${active || !has ? "" : `<button type="button" class="btn btn-danger-outline" data-do="delete-lyrics">Удалить текст</button>`}</section>
      <section class="entity-card"><h2>Теги и обложка</h2><p>${entity.data.pendingDocument ? `Ваша правка <a href="/fixes?track=${encodeURIComponent(t.id)}">ждёт решения</a>.` : t.isMojibake ? "Названия записаны в сломанной кодировке." : trackNeedsCover(t) ? "Нет обложки или она маленькая." : "Обложка на месте."}</p>
        <a class="btn btn-secondary" href="${escapeHtml(t.isMojibake ? `/fixes?track=${encodeURIComponent(t.id)}` : trackURL(t.id, "tags"))}">${t.isMojibake ? "Исправить кодировку" : "Изменить теги"}</a>
        <button type="button" class="btn btn-secondary" data-do="audit">Проверить по MusicBrainz</button></section>
      <section class="entity-card"><h2>Громкость</h2><p>${loudText}</p>
        <button type="button" class="btn btn-secondary" data-do="measure" ${entity.loudnessRunning ? "disabled" : ""}>Измерить</button>
        ${loud.integratedLufs != null ? `<a class="btn btn-secondary" href="${escapeHtml(albumURL(t, "tools"))}">ReplayGain альбома</a>` : ""}</section>
      ${acoustic ? acousticCard(t, acoustic) : ""}
    </div>
    <dl class="entity-facts">${facts.map(([k, v]) => `<div><dt>${k}</dt><dd>${escapeHtml(String(v))}</dd></div>`).join("")}</dl>`;
  if (active || entity.loudnessRunning) entity.pollTimer = setTimeout(() => pollTrack(generation), 3000);
}

const ACOUSTIC_TEXT = { not_found: "AcoustID не знает этот трек.", error: "Прошлая попытка не удалась." };

// Карточка «Распознавание по звуку»: итог AcoustID, сомнительные варианты и кнопка проверки.
function acousticCard(t, data) {
  const st = data.status || {}, rec = data.track, candidates = data.candidates || [];
  const pct = v => `${Math.round((v || 0) * 100)}%`;
  const label = c => `${escapeHtml(c.artist)} — ${escapeHtml(c.title)}${c.album ? ` (${escapeHtml(c.album)}${c.year ? `, ${c.year}` : ""})` : ""}`;
  let body;
  if (!st.available) body = `<p>${escapeHtml(st.reason || "Недоступно.")}</p>`;
  else if (!st.enabled || !st.hasAppKey) body = `<p>${st.enabled ? "Нужен ключ приложения AcoustID." : "Выключено."} Включается в разделе «Сервисы и ключи».</p><a class="btn btn-secondary" href="/settings/keys">Настроить</a>`;
  else {
    let text = "Studio определит исполнителя и название по звуку.";
    if (rec?.lookupStatus === "matched") text = `Распознано: ${candidates[0] ? label(candidates[0]) : "запись найдена"}, совпадение ${pct(rec.bestScore)}. Теги <a href="/fixes?track=${encodeURIComponent(t.id)}">ждут решения в «Исправлениях»</a>.`;
    else if (rec?.lookupStatus === "low_score") text = "Совпадение неуверенное. Выберите вариант сами, если он верный:";
    else if (rec && ACOUSTIC_TEXT[rec.lookupStatus]) text = `${ACOUSTIC_TEXT[rec.lookupStatus]}${rec.nextLookupAt ? ` Studio проверит снова ${formatResumeTime(Math.floor(new Date(rec.nextLookupAt).getTime() / 1000))}.` : ""}`;
    const picks = rec?.lookupStatus === "low_score" ? `<ul class="acoustic-candidates">${candidates.map(c =>
      `<li><span>${label(c)} · ${pct(c.score)}</span> <button type="button" class="btn btn-secondary" data-do="acoustic-pick" data-mbid="${escapeHtml(c.recordingMbid)}">Взять этот</button></li>`).join("")}</ul>` : "";
    body = `<p>${text}</p>${picks}<button type="button" class="btn btn-secondary" data-do="acoustic" ${entity.acousticRunning ? "disabled" : ""}>${entity.acousticRunning ? "Слушаю..." : rec ? "Распознать заново" : "Распознать по звуку"}</button>`;
  }
  return `<section class="entity-card"><h2>Распознавание по звуку</h2>${body}</section>`;
}

async function identifyTrackByAudio(id, recordingMbid) {
  entity.acousticRunning = true;
  try {
    const res = await fetchApi("/acoustic/identify", "POST", recordingMbid ? { trackId: id, recordingMbid } : { trackId: id }, 150000);
    const messages = { matched: "Трек распознан, теги ждут решения в «Исправлениях»", low_score: "Совпадение неуверенное, проверьте варианты", not_found: "AcoustID не знает этот трек", skipped: "Проверять нечего" };
    showToast(messages[res.status] || "Готово", res.status === "matched" ? "success" : "info");
  } finally {
    entity.acousticRunning = false;
  }
}

async function pollTrack(generation) {
  if (generation !== entity.generation || state.activeTab !== "track") return;
  if (document.hidden) { entity.pollTimer = setTimeout(() => pollTrack(generation), 3000); return; }
  try {
    const id = entity.track.id;
    const [data, loud] = await Promise.all([
      fetchApi(`/metadata/track?id=${encodeURIComponent(id)}`),
      fetchApi(`/metadata/analyze?trackId=${encodeURIComponent(id)}`)
    ]);
    if (generation !== entity.generation) return;
    entity.data = data;
    entity.track = data.track;
    entity.loudnessRunning = loud.trackRunning;
    await renderTrackOverview(generation);
  } catch {
    if (generation === entity.generation) entity.pollTimer = setTimeout(() => pollTrack(generation), 5000);
  }
}

async function onTrackBodyClick(e) {
  const btn = e.target.closest("[data-do]");
  if (!btn || !entity.track) return;
  const id = entity.track.id, action = btn.dataset.do;
  btn.disabled = true;
  try {
    if (action === "lyrics" || action === "timings") await runTrackNeed(action, id);
    else if (action === "audit") await auditSingleTrack(id);
    else if (action === "delete-lyrics") await deleteTrackLyrics(id);
    else if (action === "acoustic") await identifyTrackByAudio(id);
    else if (action === "acoustic-pick") await identifyTrackByAudio(id, btn.dataset.mbid);
    else if (action === "measure") {
      await fetchApi("/metadata/analyze", "POST", { trackId: id });
      entity.loudnessRunning = true;
    }
    if (action !== "audit" && state.activeTab === "track") await reloadTrackPage();
  } catch (err) {
    showToast(`Не удалось: ${err.message}`, "error");
  } finally {
    btn.disabled = false;
  }
}

function renderTrackText(body) {
  const t = entity.track;
  const text = (t.activeLyrics || "").trim();
  const [, label] = LYRICS_LABELS[t.lyricsStatus] || ["none", "Нет"];
  body.innerHTML = text ? `
    <div class="entity-actions"><span class="panel-desc">${label}${t.activeSource ? ` · источник: ${escapeHtml(formatLyricsSource(t.activeSource))}` : ""}</span>
      <a class="btn btn-primary" href="/lyrics/${encodeURIComponent(t.id)}">Открыть в плеере</a>
      <button type="button" class="btn btn-danger-outline" data-do="delete-lyrics">Удалить текст</button></div>
    <pre class="entity-lyrics">${escapeHtml(text)}</pre>` : `
    <p class="panel-desc">Текста нет.</p>
    <div class="entity-actions"><button type="button" class="btn btn-primary" data-do="lyrics">Найти текст</button><a class="btn btn-secondary" href="/lyrics/${encodeURIComponent(t.id)}">Вставить вручную</a></div>`;
}

// ---------- Теги: один трек или несколько ----------

function tagValue(def, doc) {
  if (def.role) return (doc.credits || []).filter(c => c.role === def.role).map(c => c.name).join("; ");
  if (def.ext) return (doc.externalIds || []).find(i => i.type === def.ext)?.value || "";
  const v = doc[METADATA_VALUE_KEYS[def.field]];
  if (def.kind === "date") return v?.value || "";
  if (def.kind === "list") return (v || []).join("; ");
  if (def.kind === "custom") return (v || []).map(i => `${i.key}=${i.value}`).join("\n");
  if (def.kind === "bool") return Boolean(v);
  if (def.kind === "int") return v ? String(v) : "";
  return v == null ? "" : String(v);
}

function tagInput(def, value) {
  const common = `id="tag-${def.id}" data-tag="${def.id}" class="form-input"`;
  if (def.kind === "bool") return `<label class="metadata-checkbox"><input type="checkbox" id="tag-${def.id}" data-tag="${def.id}" ${value ? "checked" : ""}> Да</label>`;
  if (def.kind === "text" || def.kind === "custom") return `<textarea ${common}>${escapeHtml(value)}</textarea>`;
  const number = def.kind === "int" || def.kind === "rating";
  return `<input ${common} ${number ? `type="number" min="0" max="${def.kind === "rating" ? 100 : 99999}"` : `type="text"`} autocomplete="off" value="${escapeHtml(value)}">`;
}

function tagRow(def, doc, states, bulk, lockShown) {
  const source = states[def.field] || {};
  const showLock = !bulk && !lockShown.has(def.field);
  lockShown.add(def.field);
  const note = bulk ? "" : [TAG_SOURCES[source.source] || source.source, def.hint].filter(Boolean).join(" · ");
  return `<div class="form-group tag-row ${def.kind === "text" || def.kind === "custom" ? "wide" : ""}">
    <div class="tag-row-head"><label class="form-label" for="tag-${def.id}">${def.label}</label>
      ${bulk ? `<label class="tag-toggle"><input type="checkbox" data-change="${def.id}"> Изменить</label>` : ""}
      ${showLock ? tagLockButton(def.field, source.locked) : ""}</div>
    ${tagInput(def, bulk ? (def.kind === "bool" ? false : "") : tagValue(def, doc))}
    <span class="form-hint">${escapeHtml(bulk ? (def.hint || "") : note)}</span>
  </div>`;
}

function tagLockButton(field, locked) {
  const what = field === "credits" ? "участников" : field === "external_ids" ? "ID" : "поле";
  return `<button type="button" class="tag-lock ${locked ? "locked" : ""}" data-lock="${field}" data-what="${what}" aria-pressed="${Boolean(locked)}" title="${locked ? "Автоматические источники не меняют значение" : "Не давать автоматическим источникам менять значение"}">${LOCK_ICON(!locked)} ${locked ? "Защищено" : `Защитить ${what}`}</button>`;
}

function renderTagForm(root, tracks, data) {
  const bulk = tracks.length > 1;
  const doc = bulk ? {} : (data.pendingDocument || data.document || {});
  const states = bulk ? {} : (data.document?.fieldStates || {});
  const lockShown = new Set();
  const rows = defs => defs.map(d => tagRow(d, doc, states, bulk, lockShown)).join("");
  entity.editIds = tracks.map(t => t.id);
  entity.editTitles = Object.fromEntries(tracks.map(t => [t.id, t.title || "Без названия"]));
  root.innerHTML = `
    ${!bulk && data.pendingDocument ? `<p class="entity-note">Показана ваша правка, которая <a href="/fixes?track=${encodeURIComponent(tracks[0].id)}">ждёт решения</a>. Новые изменения дополнят её.</p>` : ""}
    <form id="tag-form" novalidate>
      <div class="tag-grid">${rows(TAG_MAIN)}</div>
      <details class="tag-more"><summary>Ещё поля</summary><div class="tag-grid">${rows(TAG_MORE)}</div></details>
      <div class="tag-save"><button type="submit" class="btn btn-primary">Подготовить правку</button>
        <span class="form-hint">Файл${bulk ? "ы изменятся" : " изменится"} после подтверждения в «Исправлениях».</span></div>
    </form>`;
  const form = document.getElementById("tag-form");
  const read = () => Object.fromEntries([...form.querySelectorAll("[data-tag]")].map(el => [el.dataset.tag, el.type === "checkbox" ? el.checked : el.value]));
  entity.initial = read();
  const toggled = id => form.querySelector(`[data-change="${id}"]`)?.checked;
  const changed = () => { const now = read(); return TAG_DEFS.filter(d => bulk ? toggled(d.id) : now[d.id] !== entity.initial[d.id]); };
  form.addEventListener("input", e => {
    const box = e.target.dataset.tag && form.querySelector(`[data-change="${e.target.dataset.tag}"]`);
    if (box) box.checked = true; // начали вводить значит хотят изменить
  });
  form.addEventListener("click", onTagLock);
  form.addEventListener("submit", e => { e.preventDefault(); saveTagForm(form, changed(), read()); });
  state.unsaved = () => form.isConnected && changed().length > 0 ? "Изменения тегов не сохранены." : "";
}

async function onTagLock(e) {
  const btn = e.target.closest("[data-lock]");
  if (!btn) return;
  const locked = btn.getAttribute("aria-pressed") !== "true";
  btn.disabled = true;
  try {
    await fetchApi("/metadata/lock", "POST", { trackId: entity.track.id, field: btn.dataset.lock, locked });
    btn.outerHTML = tagLockButton(btn.dataset.lock, locked); // форму не перерисовываем: в ней могут быть правки
    document.querySelector(`[data-lock="${CSS.escape(btn.dataset.lock)}"]`)?.focus();
  } catch (err) {
    btn.disabled = false;
    showToast(`Не удалось изменить защиту: ${err.message}`, "error");
  }
}

function tagList(value) {
  return String(value).split(";").map(v => v.trim()).filter(Boolean);
}

function tagPatch(defs, values) {
  const patch = {}, clear = [];
  for (const def of defs) {
    const raw = values[def.id], value = typeof raw === "string" ? raw.trim() : raw;
    if (def.role) (patch.creditRoles ||= {})[def.role] = tagList(value);
    else if (def.ext) (patch.externalIdTypes ||= {})[def.ext] = value;
    else if (def.kind === "custom") patch.customTags = parseMetadataCustomTags(value);
    else if (def.kind === "list") patch[def.id] = tagList(value);
    else if (def.kind === "bool") patch[def.id] = value;
    else if (def.kind === "int") {
      if (value !== "" && !/^\d{1,5}$/.test(value)) throw new Error(`${def.label}: нужно целое число`);
      patch[def.id] = Number(value) || 0;
    } else if (def.kind === "rating") {
      if (value === "") clear.push(def.field);
      else if (!/^\d{1,3}$/.test(value) || Number(value) > 100) throw new Error("Рейтинг: число от 0 до 100");
      else patch.rating = Number(value);
    } else if (def.kind === "date") {
      if (value === "") clear.push(def.field);
      else patch[def.id] = value;
    } else patch[def.id] = value;
  }
  if (clear.length) patch.clear = clear;
  return patch;
}

async function saveTagForm(form, defs, values) {
  const submit = form.querySelector("[type=submit]");
  const ids = entity.editIds;
  if (!defs.length) return showToast(ids.length > 1 ? "Отметьте хотя бы одно поле" : "Вы ничего не изменили", "info");
  submit.disabled = true;
  try {
    const patch = tagPatch(defs, values);
    const name = id => entity.editTitles[id] || id;
    const preview = await fetchApi("/metadata/tags/preview", "POST", { trackIds: ids, patch }, 60000);
    const items = preview.items || [];
    const changed = items.filter(i => !i.unchanged && !i.error), errors = items.filter(i => i.error);
    // Правка могла вернуть исходное значение: тогда ждущее предложение надо снять, и это тоже действие.
    if (!changed.length && errors.length) throw new Error(errors[0].error);
    if (!changed.length && !entity.data?.pendingDocument) return showToast("Такие значения уже записаны", "info");
    const line = i => `${ids.length > 1 ? `${name(i.trackId)}: ` : ""}${(i.changes || []).map(c => `${stagingFieldLabel(c.field)}: ${historyValueLabel(c.before)} → ${historyValueLabel(c.after)}`).join("; ")}`;
    const details = [...changed.slice(0, 20).map(line), ...(changed.length > 20 ? [`и ещё ${pluralRu(changed.length - 20, "трек", "трека", "треков")}`] : []), ...errors.map(i => `${name(i.trackId)}: не получится, ${i.error}`)];
    if (changed.length && !await confirmDialog({
      title: ids.length > 1 ? `Изменить теги: ${pluralRu(changed.length, "трек", "трека", "треков")}?` : "Подготовить правку?",
      message: "Файлы пока не меняются: правка появится в «Исправлениях».", details, confirmLabel: "Подготовить"
    })) return;
    const result = await fetchApi("/metadata/tags/apply", "POST", { trackIds: ids, patch }, 60000);
    const failed = (result.items || []).filter(i => i.error);
    state.unsaved = null;
    showToast(result.created ? `Правка ждёт подтверждения в «Исправлениях»${ids.length > 1 ? `: ${pluralRu(result.created, "трек", "трека", "треков")}` : ""}` : "Правка снята: значения совпадают с файлом", failed.length ? "info" : "success");
    if (failed.length) await confirmDialog({
      title: "Часть треков не подготовлена", message: "Остальные правки сохранены.",
      details: failed.map(i => `${name(i.trackId)}: ${i.error}`), confirmLabel: "Понятно", cancelLabel: "Закрыть"
    });
    refreshStagingCount();
    if (ids.length > 1) navigate(state.libraryHref || "/library");
    else await reloadTrackPage();
  } catch (err) {
    showToast(`Не удалось подготовить правку: ${err.message}`, "error");
  } finally {
    submit.disabled = false;
  }
}

const MAX_EDIT_TRACKS = 500;

// Список для общей правки собирает «Медиатека»; после обновления страницы он теряется.
function openBulkEdit(tracks) {
  if (tracks.length > MAX_EDIT_TRACKS) return showToast(`За раз можно изменить теги не больше чем у ${MAX_EDIT_TRACKS} треков`, "info");
  if (tracks.length === 1) return navigate(trackURL(tracks[0].id, "tags"));
  entity.bulkTracks = tracks;
  navigate("/library/edit");
}

function renderBulkEdit() {
  leaveEntity();
  if (!entity.bulkTracks?.length) return navigate("/library", true);
  entity.track = entity.data = null;
  document.title = "Изменить теги — poisq Studio";
  document.getElementById("track-head").innerHTML = `
    <a class="back-link" href="${escapeHtml(state.libraryHref || "/library")}">← Медиатека</a>
    <h1 class="panel-title">Изменить теги: ${pluralRu(entity.bulkTracks.length, "трек", "трека", "треков")}</h1>
    <p class="panel-desc">Меняются только отмеченные поля, остальное в каждом треке останется своим. Отмеченное пустое поле очистится.</p>`;
  renderTagForm(document.getElementById("track-body"), entity.bulkTracks, {});
}

// ---------- История ----------

function historyValueLabel(value) {
  if (value == null || value === "") return "пусто";
  if (Array.isArray(value)) return value.map(i => typeof i === "object" ? (i.name || (i.type ? `${i.type}: ${i.value}` : `${i.key}=${i.value}`)) : i).join("; ") || "пусто";
  if (typeof value === "object") return value.value || "пусто";
  if (typeof value === "boolean") return value ? "да" : "нет";
  return String(value);
}

async function loadTrackHistory(generation) {
  const res = await fetchApi(`/metadata/history?trackId=${encodeURIComponent(entity.track.id)}&limit=100`);
  if (generation !== entity.generation) return;
  entity.history = res.items || [];
  entity.historySelected.clear();
  renderTrackHistory();
}

function renderTrackHistory() {
  const root = document.getElementById("track-body");
  if (!entity.history.length) {
    root.innerHTML = `<p class="metadata-empty">История появится после первой применённой правки.</p>`;
    return;
  }
  const n = entity.historySelected.size;
  root.innerHTML = `<div class="entity-actions"><span class="panel-desc">${n ? `Отмечено: ${n}` : "Отметьте изменения, чтобы вернуть прежние значения"}</span>
    <button type="button" class="btn btn-secondary" id="btn-revert-history" ${n ? "" : "disabled"}>Вернуть прежние</button></div>
    <div class="metadata-history">${entity.history.map(item => {
      const reverted = Boolean(item.revertedByProposalId);
      return `<label class="metadata-history-row ${reverted ? "is-reverted" : ""}"><input type="checkbox" data-history="${item.id}" ${entity.historySelected.has(item.id) ? "checked" : ""} ${reverted ? "disabled" : ""}><span><strong>${escapeHtml(stagingFieldLabel(item.field))}</strong><span class="metadata-history-diff">${escapeHtml(historyValueLabel(item.oldValue))} → ${escapeHtml(historyValueLabel(item.newValue))}</span><small>${escapeHtml(TAG_SOURCES[item.source] || item.source || "ваша правка")} · ${new Date(item.createdAt * 1000).toLocaleString("ru-RU")}${reverted ? " · возврат подготовлен" : ""}</small></span></label>`;
    }).join("")}</div>`;
}

function onHistoryChange(e) {
  const id = Number(e.target.dataset.history);
  if (!id) return;
  if (e.target.checked) { // для одного поля можно вернуть только одно значение
    const field = entity.history.find(i => i.id === id)?.field;
    entity.history.filter(i => i.field === field).forEach(i => entity.historySelected.delete(i.id));
    entity.historySelected.add(id);
  } else entity.historySelected.delete(id);
  renderTrackHistory();
  document.querySelector(`[data-history="${id}"]`)?.focus({ preventScroll: true });
}

async function revertTrackHistory() {
  const historyIds = [...entity.historySelected];
  try {
    const preview = await fetchApi("/metadata/history/revert/preview", "POST", { historyIds });
    if (!(preview.changes || []).length) return showToast("Прежние значения уже записаны", "info");
    if (!await confirmDialog({
      title: "Вернуть прежние значения?",
      message: preview.diverged ? "С тех пор поля меняли ещё раз. Проверьте, что вернётся." : "Возврат появится в «Исправлениях».",
      details: preview.changes.map(c => `${stagingFieldLabel(c.field)}: ${historyValueLabel(c.before)} → ${historyValueLabel(c.after)}`),
      confirmLabel: "Подготовить возврат", tone: preview.diverged ? "danger" : "default"
    })) return;
    await fetchApi("/metadata/history/revert/apply", "POST", { historyIds, fingerprint: preview.fingerprint });
    showToast("Возврат ждёт подтверждения в «Исправлениях»", "success");
    refreshStagingCount();
    await reloadTrackPage();
  } catch (err) {
    showToast(`Не удалось подготовить возврат: ${err.message}`, "error");
  }
}

// ---------- Альбом и исполнитель ----------

function libraryKind() {
  const s = state.libraryScope || {};
  return s.album != null ? "album" : s.artist != null ? "artist" : "";
}

const SCOPE_SECTIONS = { album: [["", "Треки"], ["tools", "Инструменты"]], artist: [["", "Треки"], ["bio", "Биография"], ["tools", "Фото и похожие"]] };

function renderLibraryScope() {
  const box = document.getElementById("library-scope");
  const kind = libraryKind();
  const section = kind && SCOPE_SECTIONS[kind].some(([key]) => key === state.librarySection) ? state.librarySection : "";
  state.librarySection = section;
  document.getElementById("panel-library").classList.toggle("in-section", Boolean(section));
  document.getElementById("panel-library").classList.toggle("in-scope", Boolean(kind));
  box.classList.toggle("hidden", !kind);
  document.getElementById("library-bio").classList.toggle("hidden", section !== "bio");
  document.getElementById("library-tools").classList.toggle("hidden", section !== "tools");
  if (!kind) return box.replaceChildren();
  const { artist, album, albumArtist } = state.libraryScope;
  const title = kind === "album" ? (album || "Без альбома") : (artist || "Неизвестный исполнитель");
  const key = JSON.stringify([kind, artist, album, albumArtist, section]);
  if (box.dataset.key === key && box.firstChild) return;
  box.dataset.key = key;
  const img = kind === "album" ? coverURL({ album, artist: albumArtist }) : `/api/v1/navidrome/artist-image?artist=${encodeURIComponent(artist)}`;
  box.innerHTML = `
    <a class="back-link" href="/library?view=${kind === "album" ? "albums" : "artists"}">← ${kind === "album" ? "Альбомы" : "Исполнители"}</a>
    <div class="entity-head">${entityCover(img, kind === "artist")}
      <div class="entity-name"><h1 class="panel-title">${escapeHtml(title)}</h1>
      ${kind === "album" && albumArtist != null ? `<p class="panel-desc"><a href="${escapeHtml(artistURL(albumArtist))}">${escapeHtml(albumArtist || "Неизвестный исполнитель")}</a></p>` : ""}</div>
      ${kind === "album" ? `<div class="entity-actions"><button type="button" class="btn btn-secondary" data-scope-do="edit">Изменить теги альбома</button><button type="button" class="btn btn-secondary" data-scope-do="audit">Проверить теги и обложку</button></div>` : ""}
    </div>
    ${entityTabs(kind === "album" ? "Разделы альбома" : "Разделы исполнителя", SCOPE_SECTIONS[kind].map(([k, label]) => [libraryURL({ section: k || null }), label, k === section]))}`;
}

// Все треки открытого альбома или исполнителя: список на странице может быть отфильтрован.
async function scopeTracks() {
  const p = new URLSearchParams({ limit: 2000 });
  for (const [k, v] of Object.entries(state.libraryScope)) if (v != null) p.set(k, v);
  return (await fetchApi(`/tracks?${p}`)).tracks || [];
}

async function onScopeClick(e) {
  const btn = e.target.closest("[data-scope-do]");
  if (!btn) return;
  btn.disabled = true;
  try {
    const tracks = await scopeTracks();
    if (btn.dataset.scopeDo === "edit") openBulkEdit(tracks);
    else await runBulk("audit", { ids: tracks.map(t => t.id) }, tracks.length);
  } catch (err) {
    showToast(`Не удалось: ${err.message}`, "error");
  } finally {
    btn.disabled = false;
  }
}

async function loadLibrarySection() {
  if (state.activeTab !== "library") return; // стартовая подгрузка счётчиков на других страницах
  leaveEntity();
  const generation = entity.generation;
  try {
    if (state.librarySection === "bio") await openArtistBiography(state.libraryScope.artist, generation);
    else if (state.librarySection === "tools") await renderScopeTools(generation);
  } catch (err) {
    if (generation !== entity.generation) return;
    const root = document.getElementById(state.librarySection === "bio" ? "library-bio-message" : "library-tools");
    root.classList.remove("hidden");
    root.textContent = `Не удалось загрузить раздел: ${err.message}`;
  }
}

async function openArtistBiography(name, generation) {
  const message = document.getElementById("library-bio-message"), editor = document.getElementById("biography-editor");
  state.selectedBiography = null;
  editor.classList.add("hidden");
  message.classList.remove("hidden");
  message.textContent = "Загрузка биографии...";
  const found = (await fetchApi(`/artist-biographies?name=${encodeURIComponent(name)}`)).artists?.[0];
  if (generation !== entity.generation) return;
  if (!found) {
    message.textContent = "В Navidrome нет отдельного исполнителя с таким именем, поэтому биографии у него нет. Так бывает, когда в теге записано несколько имён.";
    return;
  }
  await loadBiographyDetail(found.id, generation);
  if (generation === entity.generation) message.classList.add("hidden");
}

async function renderScopeTools(generation) {
  const root = document.getElementById("library-tools");
  root.innerHTML = `<p class="metadata-empty">Загрузка...</p>`;
  const tracks = await scopeTracks();
  if (generation !== entity.generation) return;
  if (!tracks.length) { root.innerHTML = `<p class="metadata-empty">Треков нет.</p>`; return; }
  const detail = await fetchApi(`/metadata/track?id=${encodeURIComponent(tracks[0].id)}`);
  if (generation !== entity.generation) return;
  const ext = type => (detail.document?.externalIds || []).find(i => i.type === type)?.value || "";
  const kind = libraryKind();
  const tools = entity.tools = {
    kind, ids: tracks.map(t => t.id), folder: tracks[0].folderPath,
    folders: [...new Set(tracks.map(t => t.folderPath).filter(Boolean))],
    mbid: ext("musicbrainz_artist"),
    scopeId: kind === "artist" ? (ext("musicbrainz_artist") || tracks[0].albumArtist || tracks[0].artist) : (ext("musicbrainz_release") || tracks[0].folderPath || tracks[0].album)
  };
  const roles = kind === "artist" ? [["artist_primary", "Фото исполнителя"], ["logo", "Логотип"], ["banner", "Баннер"], ["backdrop", "Фон"]]
    : [["album_primary", "Обложка альбома"], ["disc", "Диск"], ["logo", "Логотип"], ["banner", "Баннер"], ["backdrop", "Фон"]];
  const images = `<section class="entity-card"><h2>Изображения</h2><p>Сохраняются отдельными файлами после подтверждения в «Исправлениях».</p>
    <div id="tools-artwork" class="metadata-artwork-list"></div>
    <div class="form-group"><label class="form-label" for="tools-art-role">Что это</label><select id="tools-art-role" class="form-select">${roles.map(([v, l]) => `<option value="${v}">${l}</option>`).join("")}</select></div>
    <div class="form-group"><label class="form-label" for="tools-art-url">Прямая ссылка на изображение</label><input id="tools-art-url" class="form-input" type="url" placeholder="https://..."></div>
    <button type="button" class="btn btn-secondary" data-tool="artwork">Подготовить изображение</button></section>`;
  root.innerHTML = `<div class="entity-cards">${kind === "album" ? `
    <section class="entity-card"><h2>Громкость и ReplayGain</h2><p id="tools-loudness">Сначала измерьте громкость, затем подготовьте теги.</p>
      <button type="button" class="btn btn-secondary" data-tool="loudness">Измерить громкость</button>
      <div class="form-group"><label class="form-label" for="tools-lufs">Целевая громкость, LUFS</label><input id="tools-lufs" class="form-input" type="number" min="-30" max="-5" step="0.1" value="-14"></div>
      <button type="button" class="btn btn-secondary" data-tool="replaygain">Подготовить ReplayGain</button></section>
    <section class="entity-card"><h2>NFO для Jellyfin и Kodi</h2><p>Импорт не трогает защищённые поля.</p>
      <button type="button" class="btn btn-secondary" data-tool="nfo-import">Импортировать NFO</button>
      <button type="button" class="btn btn-secondary" data-tool="nfo-export">Подготовить NFO</button></section>` : `
    <section class="entity-card"><h2>Похожие исполнители</h2><p>${tools.mbid ? "Данные ListenBrainz." : "Нужен MusicBrainz ID исполнителя. Он появится после проверки тегов."}</p>
      <div id="tools-similar" class="metadata-similar-list"></div>
      <button type="button" class="btn btn-secondary" data-tool="similar" ${tools.mbid ? "" : "disabled"}>Обновить список</button></section>`}${images}</div>`;
  if (kind === "album") pollLoudness(generation);
  await Promise.all([loadToolsArtwork(generation), kind === "artist" && tools.mbid && loadToolsSimilar(generation)]);
}

async function pollLoudness(generation) {
  if (generation !== entity.generation || state.activeTab !== "library") return;
  try {
    const { batch } = await fetchApi("/metadata/analyze");
    const el = document.getElementById("tools-loudness");
    if (generation !== entity.generation || !el) return;
    if (batch.running) el.textContent = `Измеряется: ${batch.done} из ${batch.total}`;
    else if (entity.loudnessWatched) el.textContent = `Измерено: ${batch.done - batch.failed}${batch.failed ? `, не удалось: ${batch.failed}` : ""}`;
    entity.loudnessWatched = batch.running;
    const btn = document.querySelector("[data-tool='loudness']");
    if (btn) btn.disabled = batch.running;
    if (batch.running) entity.pollTimer = setTimeout(() => pollLoudness(generation), 2000);
  } catch { /* ход покажется при следующем открытии */ }
}

async function loadToolsArtwork(generation) {
  const res = await fetchApi(`/metadata/artwork?scope=${entity.tools.kind}&scopeId=${encodeURIComponent(entity.tools.scopeId)}`);
  const list = document.getElementById("tools-artwork");
  if (generation !== entity.generation || !list) return;
  const names = Object.fromEntries([...document.querySelectorAll("#tools-art-role option")].map(o => [o.value, o.textContent]));
  list.innerHTML = (res.items || []).map(i => `<div class="metadata-list-row"><span>${escapeHtml(names[i.role] || i.role)}</span><span class="mono">${i.width}×${i.height}</span></div>`).join("");
}

async function loadToolsSimilar(generation) {
  const res = await fetchApi(`/metadata/similar?artistMbid=${encodeURIComponent(entity.tools.mbid)}`);
  const list = document.getElementById("tools-similar");
  if (generation !== entity.generation || !list) return;
  list.innerHTML = (res.items || []).map(i => `<div class="metadata-list-row"><span>${escapeHtml(i.name)}</span><span class="mono">${Math.round((i.score || 0) * 100)}%</span></div>`).join("") || `<span class="form-hint">Список ещё не загружен.</span>`;
}

// Размер нужен серверу до скачивания; узнаём его у самой картинки, а не спрашиваем у человека.
function imageSize(url) {
  return new Promise((resolve, reject) => {
    const img = new Image();
    const timer = setTimeout(() => { img.src = ""; reject(new Error("изображение не загрузилось")); }, 15000);
    img.onload = () => { clearTimeout(timer); resolve({ width: img.naturalWidth, height: img.naturalHeight }); };
    img.onerror = () => { clearTimeout(timer); reject(new Error("по ссылке нет изображения")); };
    img.referrerPolicy = "no-referrer";
    img.src = url;
  });
}

async function onToolsClick(e) {
  const btn = e.target.closest("[data-tool]");
  const tools = entity.tools;
  if (!btn || !tools) return;
  const generation = entity.generation, action = btn.dataset.tool;
  btn.disabled = true;
  let keepDisabled = false;
  try {
    if (action === "loudness") {
      await fetchApi("/tracks/bulk", "POST", { action: "loudness", ids: tools.ids });
      entity.loudnessWatched = keepDisabled = true;
      pollLoudness(generation);
    } else if (action === "replaygain") {
      const targetLufs = parseFloat(document.getElementById("tools-lufs").value);
      let created = 0;
      for (const folderPath of tools.folders) created += (await fetchApi("/metadata/replaygain", "POST", { folderPath, targetLufs }, 60000)).created || 0;
      showToast(`Теги ReplayGain ждут подтверждения: ${pluralRu(created, "трек", "трека", "треков")}`, "success");
      refreshStagingCount();
    } else if (action === "nfo-import" || action === "nfo-export") {
      let created = 0;
      for (const folderPath of tools.folders) created += (await fetchApi("/metadata/nfo", "POST", { folderPath, action: action.slice(4) }, 60000)).created || 0;
      showToast(created ? `Ждут подтверждения в «Исправлениях»: ${created}` : "Изменений нет", created ? "success" : "info");
      refreshStagingCount();
    } else if (action === "artwork") {
      const url = document.getElementById("tools-art-url").value.trim();
      if (!/^https?:\/\//i.test(url)) throw new Error("нужна полная ссылка на изображение");
      const size = await imageSize(url);
      await fetchApi("/metadata/artwork", "POST", { scope: tools.kind, scopeId: tools.scopeId, folderPath: tools.folder, role: document.getElementById("tools-art-role").value, candidates: [{ url, source: "manual", ...size, score: 80 }] }, 60000);
      showToast("Изображение ждёт подтверждения в «Исправлениях»", "success");
      refreshStagingCount();
    } else if (action === "similar") {
      await fetchApi("/metadata/similar", "POST", { artistMbid: tools.mbid, limit: 12 }, 30000);
      await loadToolsSimilar(generation);
    }
  } catch (err) {
    showToast(`Не удалось: ${err.message}`, "error");
  } finally {
    if (!keepDisabled) btn.disabled = false;
  }
}

function initEntityPages() {
  const body = document.getElementById("track-body");
  body.addEventListener("click", e => { if (e.target.closest("#btn-revert-history")) revertTrackHistory(); else onTrackBodyClick(e); });
  body.addEventListener("change", onHistoryChange);
  document.getElementById("library-scope").addEventListener("click", onScopeClick);
  document.getElementById("library-tools").addEventListener("click", onToolsClick);
  window.addEventListener("beforeunload", e => { if (state.unsaved?.()) e.preventDefault(); });
}
