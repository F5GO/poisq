/*
 * poisq Studio — «Тексты».
 *
 * Что делает этот код и для чего он нужен:
 * Слева список треков, с которыми надо что-то сделать (фильтр и поиск хранятся в адресе), справа трек: плеер,
 * текст и одно главное действие по его состоянию. На телефоне это два экрана: список → трек.
 */

const LYRICS_FILTERS = [
  ["none", "Без текста"], ["plain", "Без таймингов"], ["uncertain", "Проверить"], ["ready", "Готовые"], ["all", "Все"]
];
const LYRICS_PAGE = 100;
const JOB_ACTIVE = ["pending", "running", "waiting_quota", "paused"];

const lyr = { filter: "", q: "", tracks: [], total: 0, key: "", generation: 0, timed: false, plain: [], job: null, pollTimer: null, searchTimer: null, rawOriginal: "" };

function lyricsURL(id = null, changes = {}) {
  const cur = { filter: lyr.filter, q: lyr.q, ...changes };
  const p = new URLSearchParams();
  for (const [k, v] of Object.entries(cur)) if (v) p.set(k, v);
  const query = p.toString();
  return `/lyrics${id ? `/${encodeURIComponent(id)}` : ""}${query ? `?${query}` : ""}`;
}

function isPhone() { return window.matchMedia("(max-width: 720px)").matches; }

// Открывает список (и трек, если он в адресе). Возвращает false, если переход отменён.
async function openLyrics(id) {
  const p = new URLSearchParams(location.search);
  lyr.filter = LYRICS_FILTERS.some(([k]) => k === p.get("filter")) ? p.get("filter") : "";
  lyr.q = (p.get("q") || "").trim();
  document.getElementById("karaoke-layout").classList.toggle("has-track", Boolean(id));
  const input = document.getElementById("karaoke-search-input");
  if (document.activeElement !== input) input.value = lyr.q;
  document.querySelector(".karaoke-back").href = lyricsURL(null);
  const list = loadLyricsList();
  if (id && id !== state.selectedTrack?.id) {
    await openTrackInKaraoke(id);
    // Переход отменён (несохранённые правки) или трек не найден: адрес возвращаем к открытому треку.
    if (state.selectedTrack?.id !== id) {
      history.replaceState(null, "", lyricsURL(state.selectedTrack?.id));
      state.routeHref = location.href;
      document.getElementById("karaoke-layout").classList.toggle("has-track", Boolean(state.selectedTrack));
    }
  }
  await list;
}

// ---------- Список ----------

async function loadLyricsList(append = false) {
  const generation = ++lyr.generation;
  try {
    const health = append ? null : await fetchApi("/health");
    if (generation !== lyr.generation) return;
    if (health) {
      state.libraryIssues = health.issues || {};
      lyr.counts = { ...health.issues, all: health.stats?.totalTracks || 0 };
      setStagingCount(health.stats?.pendingStaging || 0);
    }
    // Без явного выбора открываем первый раздел, где есть работа.
    const filter = lyr.filter || (lyr.q ? "all" : LYRICS_FILTERS.find(([k]) => lyr.counts[k] > 0)?.[0] || "all");
    lyr.shownFilter = filter;
    renderLyricsFilters();
    const key = JSON.stringify([filter, lyr.q]);
    const keep = key === lyr.key && !append;
    const limit = keep ? Math.min(Math.max(lyr.tracks.length, LYRICS_PAGE), 2000) : LYRICS_PAGE;
    const query = new URLSearchParams({ limit, offset: append ? lyr.tracks.length : 0, status: filter });
    if (lyr.q) query.set("q", lyr.q);
    const res = await fetchApi(`/tracks?${query}`);
    if (generation !== lyr.generation) return;
    const known = new Set(append ? lyr.tracks.map(t => t.id) : []);
    lyr.tracks = (append ? lyr.tracks : []).concat((res.tracks || []).filter(t => !known.has(t.id)));
    lyr.total = res.total || 0;
    lyr.jobs = append ? { ...lyr.jobs, ...res.jobs } : (res.jobs || {});
    lyr.key = key;
    renderKaraokeSidebar();
  } catch (err) {
    if (generation !== lyr.generation) return;
    if (append || lyr.key) return showToast(`Не удалось загрузить список: ${err.message}`, "error");
    document.getElementById("karaoke-tracks-list").innerHTML = `<div class="cell-empty text-red">Не удалось загрузить список: ${escapeHtml(err.message)}</div>`;
  }
}

function renderLyricsFilters() {
  const box = document.getElementById("lyrics-filters");
  const html = LYRICS_FILTERS.map(([k, label]) => {
    const on = k === lyr.shownFilter;
    return `<a class="filter-pill ${on ? "active" : ""}" ${on ? `aria-current="true"` : ""} href="${escapeHtml(lyricsURL(isPhone() ? null : state.selectedTrack?.id, { filter: k }))}">${label} <span class="mono">${(lyr.counts?.[k] || 0).toLocaleString("ru-RU")}</span></a>`;
  }).join("");
  if (box.dataset.html !== html) { box.innerHTML = html; box.dataset.html = html; }
}

function renderKaraokeSidebar() {
  const container = document.getElementById("karaoke-tracks-list");
  if (!lyr.tracks.length) {
    const empty = { none: "Текст есть у всех треков.", plain: "Треков без таймингов нет.", uncertain: "Сомнительных таймингов нет.", ready: "Готовых текстов пока нет.", all: "Треков пока нет." };
    container.innerHTML = `<div class="cell-empty">${lyr.q ? `По запросу ничего не нашлось.${lyr.shownFilter === "all" ? "" : ` <a href="${escapeHtml(lyricsURL(null, { filter: "all" }))}">Искать во всех</a>`}` : empty[lyr.shownFilter]}</div>`;
    return;
  }
  const scroll = container.scrollTop;
  container.innerHTML = lyr.tracks.map(t => {
    const on = state.selectedTrack?.id === t.id;
    const label = lyr.jobs?.[t.id] ? "В работе" : (LYRICS_LABELS[t.lyricsStatus]?.[1] || "Нет текста");
    return `<a class="sidebar-track-item ${on ? "active" : ""}" ${on ? `aria-current="true"` : ""} href="${escapeHtml(lyricsURL(t.id))}">
      <span class="sidebar-track-title">${escapeHtml(t.title || "Без названия")}</span>
      <span class="sidebar-track-artist">${escapeHtml(t.artist || "Неизвестный исполнитель")} · ${label}</span></a>`;
  }).join("") + (lyr.tracks.length < lyr.total && !lyr.q ? `<button type="button" class="btn btn-secondary load-more" data-more>Показать ещё</button>` : "");
  container.scrollTop = scroll;
}

// Следующий по списку трек: после готового сразу к очередному.
function nextLyricsTrack() {
  const i = lyr.tracks.findIndex(t => t.id === state.selectedTrack?.id);
  return lyr.tracks[i + 1] && i >= 0 ? lyr.tracks[i + 1] : lyr.tracks.find(t => t.id !== state.selectedTrack?.id) || null;
}

// ---------- Трек ----------

function rawDirty() {
  return state.editorMode === "raw" && document.getElementById("raw-lrc-textarea").value !== lyr.rawOriginal;
}

function lyricsDirty() {
  return Boolean(window.TimelineEditor?.isDirty()) || rawDirty();
}

async function openTrackInKaraoke(trackId) {
  if (lyricsDirty() && state.selectedTrack && state.selectedTrack.id !== trackId && !await confirmDialog({
    title: "Есть несохранённые изменения", message: "Если перейти к другому треку, правки текста будут потеряны.",
    confirmLabel: "Перейти без сохранения", cancelLabel: "Остаться", tone: "danger"
  })) return;
  let res;
  try {
    res = await fetchApi(`/lyrics/cache?trackId=${encodeURIComponent(trackId)}`);
  } catch (err) {
    return showToast(`Не удалось открыть трек: ${err.message}`, "error");
  }
  clearTimeout(lyr.pollTimer);
  lyr.job = null;
  hideKaraokeJobBanner();
  state.totalSec = res.track.duration || 0;
  state.currentSec = 0;
  if (state.audioEl) { // без автозапуска: воспроизведение только по нажатию
    state.audioEl.src = `/api/v1/tracks/stream?id=${encodeURIComponent(res.track.id)}`;
    state.audioEl.preload = "none";
    state.audioEl.load();
    state.isPlaying = false;
    updatePlayIcons();
  }
  document.getElementById("player-cover").innerHTML = `<img src="${escapeHtml(coverURL(res.track))}" class="player-cover-img" alt="" onerror="this.remove()">`;
  document.getElementById("player-title").textContent = res.track.title || "Без названия";
  document.getElementById("player-artist").innerHTML = `<a href="${escapeHtml(artistURL(res.track.artist))}">${escapeHtml(res.track.artist || "Неизвестный исполнитель")}</a> · <a href="${escapeHtml(albumURL(res.track))}">${escapeHtml(res.track.album || "Без альбома")}</a>`;
  document.getElementById("time-total").textContent = formatDuration(state.totalSec);
  document.getElementById("karaoke-more").open = false;
  applyTrackLyrics(res.track, res.confidence || null, res.candidates || []);
  setEditorMode("karaoke");
  renderKaraokeSidebar();
  document.querySelector("#karaoke-tracks-list .active")?.scrollIntoView({ block: "nearest" });
  pollTrackJob();
}

// Показывает текст трека во всех местах сразу: суфлёр, редактор, сырой текст, кнопки.
function applyTrackLyrics(track, confidence, candidates) {
  state.selectedTrack = track;
  lyr.candidates = candidates ?? lyr.candidates ?? [];
  const text = (track.activeLyrics || "").trim();
  const timed = text ? parseLRC(text) : [];
  lyr.timed = timed.length > 0;
  lyr.plain = lyr.timed ? [] : text.split("\n").map(l => l.trim()).filter(Boolean);
  state.lyrics = timed;
  state.activeLyricIndex = -1;
  lyr.rawOriginal = text;
  document.getElementById("raw-lrc-textarea").value = text;
  document.getElementById("raw-file-path").textContent = track.filePath ? track.filePath.replace(/\.[^/.]+$/, ".lrc") : "";
  const src = formatLyricsSource(track.activeSource);
  document.getElementById("provider-info-label").textContent = text ? (src ? `Источник: ${src}` : "Есть текст") : "Текста нет";
  // Редактору нужны строки со временем: без таймингов он расставит их условно и предупредит об этом.
  window.TimelineEditor?.load(track, lyr.timed ? timed : lyr.plain.map((line, i) => ({ sec: i * 5, text: line })), lyr.timed, confidence);
  renderLyricsTeleprompter();
  renderLyricsActions();
  updatePlayerUI();
}

async function refreshCurrentKaraokeTrack(trackId) {
  try {
    const res = await fetchApi(`/lyrics/cache?trackId=${encodeURIComponent(trackId)}`);
    if (state.selectedTrack?.id !== trackId) return;
    if (lyricsDirty()) return showToast("Найден новый текст. Сохраните или отмените правки и откройте трек заново, чтобы его увидеть.", "info");
    applyTrackLyrics(res.track, res.confidence || null, res.candidates || []);
  } catch (err) {
    showToast(`Не удалось обновить текст: ${err.message}`, "error");
  }
}

function lyricsStage() {
  const t = state.selectedTrack;
  if (!t) return "";
  if (t.lyricsStatus === "instrumental") return "instrumental";
  return lyr.timed ? (t.lyricsStatus === "verified" ? "verified" : "synced") : lyr.plain.length ? "plain" : "none";
}

// Одно главное действие по состоянию трека, остальное под «Ещё».
function renderLyricsActions() {
  const stage = lyricsStage();
  const box = document.getElementById("lyrics-actions"), more = document.getElementById("karaoke-more");
  if (!stage) { box.replaceChildren(); more.classList.add("hidden"); return; }
  const busy = Boolean(lyr.job && JOB_ACTIVE.includes(lyr.job.status));
  const mode = state.editorMode || "karaoke";
  const flagged = window.TimelineEditor?._state?.lines?.some(l => l.conf) || false;
  const btn = (action, label, primary, disabled = false) => `<button type="button" class="btn ${primary ? "btn-primary" : "btn-secondary"}" data-lyr="${action}" ${disabled ? "disabled" : ""}>${label}</button>`;
  const next = nextLyricsTrack();
  let html;
  if (mode !== "karaoke") html = btn("view", "К тексту", false);
  else if (stage === "none") html = btn("find", "Найти текст", true, busy) + btn("raw", "Вставить текст", false);
  else if (stage === "plain") html = btn("timings", "Создать тайминги", true, busy) + btn("edit", "Расставить вручную", false);
  else if (stage === "synced") html = btn("edit", flagged ? "Проверить отмеченные строки" : "Проверить тайминги", true) + btn("verify", "Всё верно", false);
  else html = btn("edit", "Редактировать тайминги", false);
  if (mode === "karaoke" && next && (stage === "verified" || stage === "instrumental" || busy)) html += `<a class="btn ${stage === "verified" ? "btn-primary" : "btn-secondary"}" href="${escapeHtml(lyricsURL(next.id))}">Следующий трек</a>`;
  if (box.dataset.html !== html) { box.innerHTML = html; box.dataset.html = html; }
  const items = [
    stage !== "none" && ["find", busy ? "Задача уже идёт" : "Найти текст заново", busy],
    ["synced", "verified"].includes(stage) && ["timings", "Создать тайминги заново", busy],
    ["raw", "Править текстом"],
    lyr.candidates?.length > 0 && ["variants", `Варианты из источников (${lyr.candidates.length})`],
    stage !== "none" && ["delete", "Удалить текст"]
  ].filter(Boolean);
  more.classList.remove("hidden");
  more.querySelector(".menu-items").innerHTML = items.map(([a, l, off]) => `<button type="button" data-lyr="${a}" ${off ? "disabled" : ""}>${l}</button>`).join("") + `<a href="${escapeHtml(trackURL(state.selectedTrack.id))}">Страница трека</a>`;
}

async function onLyricsAction(e) {
  const action = e.target.closest("[data-lyr]")?.dataset.lyr;
  if (!action || !state.selectedTrack) return;
  document.getElementById("karaoke-more").open = false;
  const id = state.selectedTrack.id, stage = lyricsStage();
  if (action === "view") return setEditorMode("karaoke");
  if (action === "edit") return setEditorMode("timeline");
  if (action === "raw") return openRawEditor();
  if (action === "variants") return setEditorMode("variants");
  if (action === "delete") return deleteTrackLyrics(id);
  if (action === "verify") return verifyLyrics();
  if (lyricsDirty() && !await confirmDialog({ title: "Есть несохранённые изменения", message: "Найденный текст заменит сохранённый. Ваши правки останутся в редакторе, пока вы их не сохраните или не закроете трек.", confirmLabel: "Продолжить", cancelLabel: "Отмена" })) return;
  if (action === "timings" && !await requireGroqKey()) return;
  const again = stage !== "none" && !(action === "timings" && stage === "plain");
  if (again && !await confirmDialog({
    title: action === "find" ? "Найти текст заново?" : "Создать тайминги заново?",
    message: stage === "verified" ? "Проверенный вами текст будет заменён новым." : "Текущий текст будет заменён новым, если он найдётся.",
    details: action === "timings" ? ["Расходуется лимит Groq"] : [], confirmLabel: action === "find" ? "Найти" : "Создать", tone: stage === "verified" ? "danger" : "default"
  })) return;
  try {
    await fetchApi("/lyrics/enqueue", "POST", { trackId: id, jobType: action === "find" ? "tournament" : "whisper_karaoke" });
    await pollTrackJob();
    pollTasks();
  } catch (err) {
    showToast(`Не удалось: ${err.message}`, "error");
  }
}

async function verifyLyrics() {
  if (lyricsDirty()) return showToast("Сначала сохраните или отмените правки в редакторе", "info");
  if (await persistLrcContent((state.selectedTrack.activeLyrics || "").trim(), { source: state.selectedTrack.activeSource || "" })) await refreshCurrentKaraokeTrack(state.selectedTrack.id);
}

// ---------- Ход задачи ----------

const JOB_STAGES = {
  init: "Начинаем", tournament: "Ищем текст в базах", consensus_vote: "Сверяем найденные варианты", tournament_skip: "Текст уже есть, переходим к таймингам",
  consensus: "Проверяем текст с помощью ИИ", consensus_failed: "Проверка ИИ не удалась, оставляем найденный текст", aligner: "Расставляем тайминги по звуку, это займёт несколько минут",
  aligner_done: "Тайминги расставлены", aligner_fallback: "Сервис таймингов недоступен, используем облако", whisper: "Распознаём голос", whisper_cached: "Голос уже распознан", whisper_done: "Голос распознан",
  gemini: "Расставляем тайминги по строкам", gemini_retry: "Сервис ИИ перегружен, пробуем ещё раз", low_confidence: "Часть строк неуверенная", saving: "Сохраняем", retry: "Часть источников не ответила, попробуем ещё раз"
};

function jobText(job, stage) {
  if (job.status === "running") return JOB_STAGES[stage] || "Выполняется";
  if (job.status === "waiting_quota") return `Ждёт ИИ${job.nextRetryAt ? ` до ${formatResumeTime(job.nextRetryAt)}` : ""}`;
  if (job.status === "paused") return "На паузе";
  if (job.status === "pending") return job.attemptCount > 0 ? "Повторит попытку" : "Ждёт очереди";
  if (job.status === "done") return "Готово";
  return job.errorLog || (job.status === "not_found" ? "Текст не найден" : "Не получилось");
}

async function pollTrackJob() {
  clearTimeout(lyr.pollTimer);
  const id = state.selectedTrack?.id;
  if (!id || state.activeTab !== "karaoke") return;
  let res;
  try { res = await fetchApi(`/jobs?trackId=${encodeURIComponent(id)}`); } catch { lyr.pollTimer = setTimeout(pollTrackJob, 5000); return; }
  if (state.selectedTrack?.id !== id) return;
  const was = lyr.job, job = res.job;
  lyr.job = job;
  const active = job && JOB_ACTIVE.includes(job.status);
  if (active) {
    showKaraokeJobBanner(jobText(job, res.stage));
    lyr.pollTimer = setTimeout(pollTrackJob, document.hidden ? 5000 : 1500);
  } else if (was && JOB_ACTIVE.includes(was.status)) { // закончилась на наших глазах
    if (job?.status === "done") { showKaraokeJobBanner("Готово", "done"); await refreshCurrentKaraokeTrack(id); }
    else if (job) showKaraokeJobBanner(jobText(job, ""), job.status === "failed" ? "error" : "done");
    else hideKaraokeJobBanner();
    loadLyricsList();
    pollTasks();
  } else if (job && job.status === "not_found" && lyricsStage() === "none") {
    showKaraokeJobBanner("Текст уже искали, но не нашли. Можно попробовать ещё раз или вставить свой.", "done");
  }
  renderLyricsActions();
}

// kind: "progress" (крутится), "done" (итог) или "error" (ошибка).
function showKaraokeJobBanner(text, kind = "progress") {
  const banner = document.getElementById("karaoke-job-banner"), txt = document.getElementById("karaoke-job-text");
  if (txt.textContent !== text) txt.textContent = text;
  txt.title = text;
  banner.classList.toggle("is-final", kind !== "progress");
  banner.classList.toggle("is-error", kind === "error");
  banner.classList.remove("hidden");
}

function hideKaraokeJobBanner() {
  document.getElementById("karaoke-job-banner").classList.add("hidden");
}

// Без ключа Groq тайминги не создать: сразу открываем форму добавления нужного ключа.
async function requireGroqKey() {
  await loadKeysData();
  if (state.keys.some(k => k.provider === "groq" && k.status !== "invalid")) return true;
  navigate("/settings/keys");
  openKeyModal("groq");
  showToast("Для таймингов нужен ключ Groq. Добавьте его и вернитесь к треку.", "info");
  return false;
}

// ---------- Текст и режимы ----------

function renderLyricsTeleprompter() {
  const box = document.getElementById("lyrics-stream");
  if (lyr.timed) {
    box.innerHTML = state.lyrics.map((l, i) => `<button type="button" class="lyric-line inactive" data-index="${i}" data-sec="${l.sec}">${escapeHtml(l.text)}</button>`).join("");
  } else if (lyr.plain.length) {
    // Времени у строк нет, поэтому текст стоит на месте и не притворяется синхронным.
    box.innerHTML = `<p class="lyric-note">Без таймингов: текст не следует за музыкой</p>` + lyr.plain.map(l => `<p class="lyric-static">${escapeHtml(l)}</p>`).join("");
  } else {
    const instrumental = state.selectedTrack?.lyricsStatus === "instrumental";
    box.innerHTML = `<p class="lyric-note">${!state.selectedTrack ? "Выберите трек" : instrumental ? "Инструментальный трек, слов нет" : "Текста пока нет"}</p>`;
  }
  document.getElementById("view-karaoke").scrollTop = 0;
}

// Режимы: "karaoke" (текст), "timeline" (редактор с волной), "raw" (сырой текст), "variants" (варианты из источников).
function setEditorMode(mode) {
  const leavingRaw = rawDirty() && mode !== "raw";
  state.editorMode = mode;
  if (leavingRaw) { // правка текстом не сохранена: не теряем её молча
    state.editorMode = "raw";
    showToast("Сохраните текст или верните прежний, прежде чем закрыть правку", "info");
    return;
  }
  for (const [name, id] of [["karaoke", "view-karaoke"], ["timeline", "view-timeline"], ["raw", "view-raw-editor"], ["variants", "view-variants"]]) {
    document.getElementById(id).classList.toggle("hidden", mode !== name);
  }
  if (mode === "variants") renderLyricsVariants();
  if (window.TimelineEditor) {
    if (mode === "timeline") {
      // Для перемотки по метке плееру нужны метаданные трека (до первого Play их нет при preload="none").
      const a = state.audioEl;
      if (a && a.src && isNaN(a.duration) && a.preload !== "metadata") { a.preload = "metadata"; a.load(); }
      window.TimelineEditor.show();
    } else window.TimelineEditor.hide();
  }
  renderLyricsActions();
}

function openRawEditor() {
  const ta = document.getElementById("raw-lrc-textarea");
  const draft = window.TimelineEditor?.isDirty(); // несохранённые правки таймингов продолжаем здесь
  ta.value = draft ? window.TimelineEditor.currentLrc() : (state.selectedTrack?.activeLyrics || "").trim();
  lyr.rawOriginal = draft ? null : ta.value;
  setEditorMode("raw");
  ta.focus();
}

function cancelRawEditor() {
  document.getElementById("raw-lrc-textarea").value = lyr.rawOriginal = (state.selectedTrack?.activeLyrics || "").trim();
  setEditorMode("karaoke");
}

// Записывает текст в базу и рядом с аудиофайлом. Возвращает true при успехе.
async function persistLrcContent(content, extra = {}) {
  if (!state.selectedTrack) return false;
  const id = state.selectedTrack.id;
  try {
    const res = await fetchApi("/lyrics/save", "POST", { trackId: id, content, verified: true, ...extra });
    if (state.selectedTrack?.id !== id) return true;
    Object.assign(state.selectedTrack, { activeLyrics: content, lyricsStatus: res.status || "verified", activeSource: extra.source || "manual_edit" });
    const timed = parseLRC(content);
    lyr.timed = timed.length > 0;
    lyr.plain = lyr.timed ? [] : content.split("\n").map(l => l.trim()).filter(Boolean);
    state.lyrics = timed;
    state.activeLyricIndex = -1;
    lyr.rawOriginal = content;
    document.getElementById("raw-lrc-textarea").value = content;
    document.getElementById("provider-info-label").textContent = `Источник: ${formatLyricsSource(state.selectedTrack.activeSource)}`;
    if (res.writeError) showToast(`Текст сохранён в Studio, но файл .lrc записать не удалось: ${res.writeError}`, "error");
    else showToast(lyr.timed ? "Сохранено" : "Сохранён текст без таймингов", "success");
    renderLyricsTeleprompter();
    renderLyricsActions();
    updatePlayerUI();
    loadLyricsList();
    return true;
  } catch (err) {
    showToast(`Не удалось сохранить: ${err.message}`, "error");
    return false;
  }
}

async function saveRawLrc() {
  const content = document.getElementById("raw-lrc-textarea").value.trim();
  if (!state.selectedTrack) return;
  if (!content) return showToast("Текст пустой. Чтобы убрать его совсем, выберите «Удалить текст».", "info");
  if (await persistLrcContent(content)) {
    window.TimelineEditor?.load(state.selectedTrack, lyr.timed ? state.lyrics : lyr.plain.map((text, i) => ({ sec: i * 5, text })), lyr.timed, null);
    setEditorMode("karaoke");
  }
}

// Что нашлось в разных базах: можно выбрать другой вариант без нового поиска.
function renderLyricsVariants() {
  const current = (state.selectedTrack?.activeLyrics || "").trim();
  const list = (lyr.candidates || []).filter(c => (c.rawLyrics || "").trim() && c.kind !== "acoustic_json");
  document.getElementById("view-variants").innerHTML = list.length ? list.map((c, i) => {
    const text = c.rawLyrics.trim(), timed = parseLRC(text).length > 0, on = text === current;
    return `<article class="entity-card"><h2>${escapeHtml(formatLyricsSource(c.provider))} <span class="form-hint">${timed ? "с таймингами" : "без таймингов"}</span></h2>
      <pre class="variant-text">${escapeHtml((timed ? parseLRC(text).map(l => l.text).join("\n") : text).slice(0, 600))}</pre>
      ${on ? `<span class="form-hint">Используется сейчас</span>` : `<button type="button" class="btn btn-secondary" data-variant="${i}">Использовать этот</button>`}</article>`;
  }).join("") : `<p class="lyric-note">Других вариантов нет</p>`;
  lyr.variantList = list;
}

async function onVariantClick(e) {
  const i = e.target.closest("[data-variant]")?.dataset.variant;
  if (i == null) return;
  const c = lyr.variantList[Number(i)];
  if (lyricsDirty() && !await confirmDialog({ title: "Есть несохранённые изменения", message: "Они будут потеряны.", confirmLabel: "Заменить", tone: "danger" })) return;
  if (state.selectedTrack.lyricsStatus === "verified" && !await confirmDialog({ title: "Заменить проверенный текст?", message: "Вы отмечали его проверенным.", confirmLabel: "Заменить", tone: "danger" })) return;
  if (await persistLrcContent(c.rawLyrics.trim(), { source: c.provider, verified: false })) {
    applyTrackLyrics(state.selectedTrack, null, lyr.candidates);
    setEditorMode("karaoke");
  }
}

// ---------- Плеер ----------

function initPlayerControls() {
  document.getElementById("btn-play").addEventListener("click", togglePlay);
  document.getElementById("btn-step-back").addEventListener("click", () => seekDelta(-10));
  document.getElementById("btn-step-forward").addEventListener("click", () => seekDelta(10));
  document.getElementById("scrub-bar").addEventListener("input", e => seekTo(Number(e.target.value)));
  initVolume();

  const a = state.audioEl;
  a.addEventListener("timeupdate", () => { state.currentSec = a.currentTime; updatePlayerUI(); });
  a.addEventListener("durationchange", () => {
    if (!Number.isFinite(a.duration) || a.duration <= 0) return;
    state.totalSec = a.duration;
    document.getElementById("time-total").textContent = formatDuration(Math.round(a.duration));
    updatePlayerUI();
  });
  for (const ev of ["play", "playing"]) a.addEventListener(ev, () => { state.isPlaying = true; updatePlayIcons(); });
  for (const ev of ["pause", "ended"]) a.addEventListener(ev, () => { state.isPlaying = false; updatePlayIcons(); });
  a.addEventListener("error", () => {
    if (!a.getAttribute("src")) return;
    state.isPlaying = false;
    updatePlayIcons();
    if (lyr.wantedPlay) showToast("Браузер не может проиграть этот файл", "error");
    lyr.wantedPlay = false;
  });

  window.addEventListener("keydown", e => {
    // На кнопках, ссылках и в полях пробел работает как обычно, плеером он управляет только в «Текстах».
    if (e.code === "Space" && state.activeTab === "karaoke" && state.selectedTrack && !e.target.closest("input, textarea, select, button, a, summary, [contenteditable]")) {
      e.preventDefault();
      togglePlay();
    }
  });

  const input = document.getElementById("karaoke-search-input");
  input.addEventListener("input", () => {
    clearTimeout(lyr.searchTimer);
    lyr.searchTimer = setTimeout(() => { if (state.activeTab === "karaoke") navigate(lyricsURL(isPhone() ? null : state.selectedTrack?.id, { q: input.value.trim() }), Boolean(lyr.q)); }, 250);
  });
  document.getElementById("karaoke-tracks-list").addEventListener("click", e => {
    const more = e.target.closest("[data-more]");
    if (more) { more.disabled = true; loadLyricsList(true); }
  });
  document.getElementById("lyrics-actions").addEventListener("click", onLyricsAction);
  const menu = document.getElementById("karaoke-more");
  menu.addEventListener("click", onLyricsAction);
  document.addEventListener("click", e => { if (!e.target.closest("#karaoke-more")) menu.open = false; });
  menu.addEventListener("keydown", e => { if (e.key === "Escape") { menu.open = false; menu.querySelector("summary").focus(); } });
  document.getElementById("view-variants").addEventListener("click", onVariantClick);
  document.getElementById("lyrics-stream").addEventListener("click", e => {
    const line = e.target.closest("[data-sec]");
    if (line) seekToSecond(Number(line.dataset.sec));
  });
  document.getElementById("btn-save-raw-lrc").addEventListener("click", saveRawLrc);
  document.getElementById("btn-cancel-raw-lrc").addEventListener("click", cancelRawEditor);
}

function initVolume() {
  const slider = document.getElementById("player-volume-slider"), a = state.audioEl;
  const show = v => {
    document.getElementById("icon-vol-on").classList.toggle("hidden", v <= 0.01);
    document.getElementById("icon-vol-muted").classList.toggle("hidden", v > 0.01);
  };
  const set = (v, remember = true) => {
    a.volume = v;
    slider.value = v;
    show(v);
    if (remember) try { localStorage.setItem("poisq_player_volume", v); } catch { /* громкость запомнится до закрытия страницы */ }
  };
  let saved = 1;
  try { saved = parseFloat(localStorage.getItem("poisq_player_volume") ?? "1"); } catch { /* по умолчанию полная */ }
  set(saved >= 0 && saved <= 1 ? saved : 1, false);
  slider.addEventListener("input", () => set(parseFloat(slider.value)));
  document.getElementById("btn-volume-mute").addEventListener("click", () => {
    if (a.volume > 0.01) { state.previousVolume = a.volume; set(0, false); } else set(state.previousVolume || 0.8);
  });
}

function seekTo(sec) {
  state.currentSec = Math.max(0, Math.min(state.totalSec || 0, sec));
  const a = state.audioEl;
  if (!isNaN(a.duration)) a.currentTime = state.currentSec;
  else if (a.src) a.addEventListener("loadedmetadata", () => { a.currentTime = state.currentSec; }, { once: true });
  updatePlayerUI();
}

function seekDelta(delta) { seekTo(state.currentSec + delta); }

function seekToSecond(sec) {
  seekTo(sec);
  if (state.audioEl.paused) togglePlay();
}

function togglePlay() {
  const a = state.audioEl;
  if (!state.selectedTrack || !a) return;
  lyr.wantedPlay = a.paused;
  if (a.paused) a.play().catch(() => { state.isPlaying = false; updatePlayIcons(); });
  else a.pause();
}

function updatePlayIcons() {
  document.getElementById("play-icon").classList.toggle("hidden", Boolean(state.isPlaying));
  document.getElementById("pause-icon").classList.toggle("hidden", !state.isPlaying);
  document.getElementById("btn-play").setAttribute("aria-label", state.isPlaying ? "Пауза" : "Воспроизвести");
}

function updatePlayerUI() {
  document.getElementById("time-current").textContent = formatDuration(Math.floor(state.currentSec || 0));
  const scrub = document.getElementById("scrub-bar");
  scrub.max = state.totalSec || 0;
  scrub.value = state.currentSec || 0;
  scrub.disabled = !state.selectedTrack || !state.totalSec;
  scrub.setAttribute("aria-valuetext", formatDuration(Math.floor(state.currentSec || 0)));
  for (const id of ["btn-play", "btn-step-back", "btn-step-forward"]) document.getElementById(id).disabled = !state.selectedTrack;
  if (!lyr.timed) return;

  let active = -1;
  for (let i = 0; i < state.lyrics.length && state.lyrics[i].sec <= state.currentSec; i++) active = i;
  if (active === state.activeLyricIndex) return;
  state.activeLyricIndex = active;
  document.querySelectorAll("#lyrics-stream .lyric-line").forEach((line, i) => {
    line.classList.toggle("active", i === active);
    line.classList.toggle("inactive", i !== active);
    if (i !== active) return;
    // Прокручиваем только текст, не двигая страницу и плеер.
    const viewport = document.getElementById("view-karaoke");
    viewport.scrollTo({ top: line.offsetTop - viewport.clientHeight / 2 + line.offsetHeight / 2, behavior: window.matchMedia("(prefers-reduced-motion: reduce)").matches ? "auto" : "smooth" });
  });
}
