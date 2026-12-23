/**
 * poisq Studio — общая часть интерфейса: состояние, запросы, диалоги, адреса страниц, «Медиатека» и настройки.
 * Остальные экраны: entity.js (трек, альбом, исполнитель), lyrics.js («Тексты»), fixes.js («Исправления»),
 * tasks.js («Задачи»), settings.js (ключи и «Начало работы»), timeline-editor.js (редактор таймингов).
 */

// Глобальное состояние веб-интерфейса
const state = {
  activeTab: null, // выставляет applyRoute по адресу страницы
  viewMode: "tracks",     // "tracks" | "artists" | "albums"
  filterMode: "all",      // "all" | "synced" | "plain" | "none" | "mojibake" | "no_cover"
  searchQuery: "",
  librarySort: "artist",
  libraryDesc: false,
  libraryScope: { artist: null, album: null, albumArtist: null },
  libraryIssues: {},
  selectedIds: new Set(),
  selectedAll: false,     // отмечены все треки под фильтром, а не только показанные
  trackJobs: {},

  tracks: [],
  selectedTrack: null,
  stagingItems: [],
  keys: [],
  workerPaused: false,
  stagingBusy: false,
  stagingGeneration: 0,
  auditTimer: null,
  auditWasRunning: false,
  selectedBiography: null,
  biographyBusy: false,
  metadataPolicy: null,

  // Караоке плеер
  audioEl: null,
  isPlaying: false,
  currentSec: 0,
  totalSec: 0,
  lyrics: [],
  activeLyricIndex: -1,
  editorMode: "karaoke",

  // Дебаунс
  searchDebounceTimer: null,
};

// -----------------------------------------------------------------------------
// Вспомогательные утилиты и Toast-уведомления
// -----------------------------------------------------------------------------

async function fetchApi(endpoint, method = "GET", payload = null, timeoutMs = 20000) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);

  const options = {
    method,
    headers: { "Content-Type": "application/json" },
    signal: controller.signal
  };
  if (payload !== null) {
    options.body = JSON.stringify(payload);
  }

  try {
    const res = await fetch("/api/v1" + endpoint, options);
    clearTimeout(timer);
    const data = await res.json().catch(() => ({}));
    if (!res.ok) {
      throw new Error(friendlyError(data.error || "", res.status));
    }
    return data;
  } catch (err) {
    clearTimeout(timer);
    if (err.name === "AbortError") {
      throw new Error("сервер не ответил вовремя, попробуйте ещё раз");
    }
    if (err instanceof TypeError) throw new Error("нет связи со Studio");
    throw err;
  }
}

// Ответы сервера на понятном языке. Незнакомый английский текст показывается вместе с общим пояснением:
// по нему можно найти причину.
const API_ERRORS = [
  ["no ready track analysis", "сначала измерьте громкость"], ["analysis is not ready", "сначала измерьте громкость"],
  ["folder has no tracks", "в папке нет треков из каталога"], ["track not found", "такого трека нет в медиатеке"],
  ["artist not found", "такого исполнителя нет в Navidrome"], ["audio file not found", "файл трека не найден на диске"],
  ["analysis is already running", "трек уже измеряется"], ["worker limit reached", "сейчас измеряются другие треки, попробуйте позже"],
  ["audit is already running", "проверка уже идёт"], ["metadata changed", "теги изменились, откройте страницу заново"],
  ["already match their historical", "прежние значения уже записаны"], ["invalid ReplayGain target", "целевая громкость: от −30 до −5 LUFS"],
  ["must be verified Russian text", "нужен связный текст на русском"], ["invalid manual biography or source URL", "проверьте текст и ссылку на источник"],
  ["invalid partial date", "дата: ГГГГ, ГГГГ-ММ или ГГГГ-ММ-ДД"], ["is reserved", "это имя тега занято служебным полем"],
  ["inventory is unavailable", "каталог Navidrome недоступен"], ["biography queue is full", "очередь биографий заполнена, попробуйте позже"],
  ["service unavailable", "эта возможность не подключена"], ["request body too large", "слишком много данных за один раз"]
];
const HTTP_ERRORS = { 400: "запрос не принят", 403: "доступ запрещён", 404: "не найдено", 405: "действие недоступно", 409: "сейчас выполняется другое действие", 413: "слишком много данных за один раз", 429: "слишком много запросов, попробуйте позже", 503: "эта возможность сейчас недоступна" };

function friendlyError(message, status) {
  const known = API_ERRORS.find(([part]) => message.includes(part))?.[1];
  if (known) return known;
  if (/[а-яё]/i.test(message)) return message;
  return `${HTTP_ERRORS[status] || "ошибка сервера"}${message ? ` (${message})` : ""}`;
}

// -----------------------------------------------------------------------------
// Диалог подтверждения: замена системного window.confirm
// -----------------------------------------------------------------------------

const DIALOG_ICONS = {
  danger: '<path d="m21.73 18-8-14a2 2 0 0 0-3.48 0l-8 14A2 2 0 0 0 4 21h16a2 2 0 0 0 1.73-3"/><path d="M12 9v4"/><path d="M12 17h.01"/>',
  default: '<circle cx="12" cy="12" r="10"/><path d="M9.09 9a3 3 0 0 1 5.83 1c0 2-3 3-3 3"/><path d="M12 17h.01"/>'
};

let dialogQueue = Promise.resolve();

/**
 * Показывает модальное окно подтверждения и возвращает Promise<boolean>.
 * Параметры: title, message, details (список коротких пунктов), confirmLabel,
 * cancelLabel, tone ("danger" — необратимое действие, фокус на «Отмене»).
 * Окна встают в очередь, поэтому два вызова подряд не перекрывают друг друга.
 * Весь текст вставляется через textContent, HTML из данных не исполняется.
 */
function confirmDialog({ title, message = "", details = [], confirmLabel = "Подтвердить", cancelLabel = "Отмена", tone = "default" }) {
  const run = () => new Promise((resolve) => {
    const danger = tone === "danger";
    const opener = document.activeElement;
    const uid = "dlg" + Date.now().toString(36);
    const make = (tag, cls, text) => {
      const el = document.createElement(tag);
      if (cls) el.className = cls;
      if (text !== undefined) el.textContent = text;
      return el;
    };

    const overlay = make("div", "modal-overlay dialog-overlay");
    const card = make("div", "modal-card dialog-card" + (danger ? " dialog-danger" : ""));
    card.setAttribute("role", danger ? "alertdialog" : "dialog");
    card.setAttribute("aria-modal", "true");
    card.setAttribute("aria-labelledby", uid + "-t");

    const body = make("div", "dialog-body");
    const icon = make("div", "dialog-icon");
    icon.setAttribute("aria-hidden", "true");
    icon.innerHTML = `<svg viewBox="0 0 24 24">${DIALOG_ICONS[danger ? "danger" : "default"]}</svg>`;
    const text = make("div", "dialog-text");
    const heading = make("h2", "dialog-title", title);
    heading.id = uid + "-t";
    text.appendChild(heading);
    if (message) {
      const p = make("p", "dialog-message", message);
      p.id = uid + "-d";
      card.setAttribute("aria-describedby", p.id);
      text.appendChild(p);
    }
    if (details.length) {
      const ul = make("ul", "dialog-list");
      details.forEach((d) => ul.appendChild(make("li", "", d)));
      text.appendChild(ul);
    }
    body.append(icon, text);

    const actions = make("div", "dialog-actions");
    const cancelBtn = make("button", "btn btn-secondary", cancelLabel + " ");
    cancelBtn.type = "button";
    cancelBtn.appendChild(make("kbd", "", "Esc"));
    const okBtn = make("button", "btn " + (danger ? "btn-danger" : "btn-primary"), confirmLabel);
    okBtn.type = "button";
    actions.append(cancelBtn, okBtn);

    card.append(body, actions);
    overlay.appendChild(card);
    document.body.appendChild(overlay);

    let done = false;
    const finish = (result) => {
      if (done) return;
      done = true;
      document.removeEventListener("keydown", onKey, true);
      overlay.classList.add("closing");
      setTimeout(() => overlay.remove(), 130);
      if (opener && typeof opener.focus === "function" && document.contains(opener)) opener.focus();
      resolve(result);
    };
    const onKey = (e) => {
      if (e.key === "Escape") {
        e.preventDefault();
        e.stopImmediatePropagation();
        finish(false);
      } else if (e.key === "Tab") {
        const first = cancelBtn, last = okBtn;
        if (e.shiftKey && document.activeElement === first) { e.preventDefault(); last.focus(); }
        else if (!e.shiftKey && document.activeElement === last) { e.preventDefault(); first.focus(); }
        else if (!card.contains(document.activeElement)) { e.preventDefault(); first.focus(); }
      }
    };
    document.addEventListener("keydown", onKey, true);
    cancelBtn.addEventListener("click", () => finish(false));
    okBtn.addEventListener("click", () => finish(true));
    overlay.addEventListener("mousedown", (e) => { if (e.target === overlay) finish(false); });

    // Для необратимых действий по умолчанию стоит безопасный выбор
    (danger ? cancelBtn : okBtn).focus();
  });
  const result = dialogQueue.then(run);
  dialogQueue = result.catch(() => {});
  return result;
}
window.confirmDialog = confirmDialog;

function showToast(message, type = "info") {
  const container = document.getElementById("toast-container");
  if (!container) return;

  const toast = document.createElement("div");
  toast.className = `toast toast-${type}`;
  toast.textContent = message;

  if (type === "error") {
    toast.style.borderColor = "var(--color-crimson, #f43f5e)";
    toast.style.color = "var(--color-red)";
  } else if (type === "success") {
    toast.style.borderColor = "var(--color-emerald, #10b981)";
    toast.style.color = "var(--color-emerald)";
  }

  container.appendChild(toast);

  setTimeout(() => {
    toast.style.opacity = "0";
    toast.style.transform = "translateY(8px)";
    toast.style.transition = "all 0.3s ease";
    setTimeout(() => toast.remove(), 300);
  }, 4000);
}

function escapeHtml(str) {
  if (!str) return "";
  return String(str)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#039;");
}

// escapeJsArg безопасно экранирует строку для передачи внутрь JS-строки '...' в HTML-атрибуте onclick/onsubmit.
function escapeJsArg(str) {
  if (str == null) return "";
  const jsEscaped = String(str)
    .replace(/\\/g, "\\\\")
    .replace(/'/g, "\\'")
    .replace(/"/g, "\\\"")
    .replace(/\r/g, "\\r")
    .replace(/\n/g, "\\n")
    .replace(/\u2028/g, "\\u2028")
    .replace(/\u2029/g, "\\u2029");
  return escapeHtml(jsEscaped);
}

function formatDuration(sec) {
  const sTotal = Math.round(sec);
  const m = Math.floor(sTotal / 60);
  const s = Math.floor(sTotal % 60);
  return `${m < 10 ? "0" : ""}${m}:${s < 10 ? "0" : ""}${s}`;
}

function parseLRC(lrcText) {
  if (!lrcText) return [];
  const lines = [];
  const tagRegex = /\[(\d{1,2}):(\d{2})(?:\.(\d{2,3}))?\](.*)/;

  for (const raw of lrcText.split("\n")) {
    const trimmed = raw.trim();
    if (!trimmed) continue;
    const match = trimmed.match(tagRegex);
    if (match) {
      const min = parseInt(match[1], 10);
      const sec = parseInt(match[2], 10);
      const ms = match[3] ? parseInt(match[3].padEnd(3, "0").slice(0, 3), 10) : 0;
      const totalSec = min * 60 + sec + ms / 1000;
      const text = match[4].trim();
      if (text) {
        lines.push({ sec: totalSec, text });
      }
    }
  }

  return lines.sort((a, b) => a.sec - b.sec);
}

// -----------------------------------------------------------------------------
// Инициализация при загрузке документа
// -----------------------------------------------------------------------------
document.addEventListener("DOMContentLoaded", () => {
  state.audioEl = document.getElementById("audio-stream");

  initTheme();
  initNavigation();
  initViewControls();
  initPlayerControls();
  initEntityPages();
  initKeyModal();
  initSetup();
  initCastForm();
  initNavidromeAccountForm();
  initPublicAccessForm();
  initSecureTransportForm();
  initSharingForm();
  initBiographyStudio();
  initSourcesSettings();
  window.addEventListener("popstate", applyRoute);
  applyRoute();
  if (state.activeTab !== "library") loadLibraryHealth(); // счётчик исправлений в шапке нужен на любой странице
  loadKeysData();
  pollAILimits();
  setInterval(() => { if (!document.hidden) pollAILimits(); }, 30000);
  document.addEventListener("visibilitychange", () => { if (!document.hidden) pollAILimits(); });
});

// -----------------------------------------------------------------------------
// Лимиты ИИ: одна строка под шапкой, пока ждать дольше двух минут
// -----------------------------------------------------------------------------
const AI_LIMIT_NOTICE_SEC = 120;

// Время, а если это не сегодня, то и дата: дневной лимит часто возвращается уже завтра.
function formatResumeTime(unix) {
  const at = new Date(unix * 1000);
  const time = at.toLocaleTimeString("ru-RU", { hour: "2-digit", minute: "2-digit" });
  return at.toDateString() === new Date().toDateString() ? time : `${at.toLocaleDateString("ru-RU", { day: "numeric", month: "long" })} в ${time}`;
}

function aiLimitText(limits, shown = false) {
  const now = limits.serverTime || 0;
  const active = until => until > now + (shown ? 0 : AI_LIMIT_NOTICE_SEC);
  const text = active(limits.textUntil), audio = active(limits.audioUntil);
  if (!text && !audio) return "";
  const what = text && audio ? "Лимит ИИ исчерпан" : text ? "Лимит текстового ИИ исчерпан" : "Лимит распознавания голоса исчерпан";
  const until = text && audio ? Math.min(limits.textUntil, limits.audioUntil) : text ? limits.textUntil : limits.audioUntil;
  const waits = [];
  if (limits.waitingJobs) waits.push(pluralRu(limits.waitingJobs, "задача", "задачи", "задач"));
  if (limits.deferredFolders) waits.push(pluralRu(limits.deferredFolders, "папка", "папки", "папок"));
  return `${what}. Остальное работает, отложенное продолжится ${formatResumeTime(until)}${waits.length ? `. Ждут: ${waits.join(", ")}` : ""}.`;
}

async function pollAILimits() {
  const bar = document.getElementById("ai-limit-bar");
  if (!bar) return;
  let limits;
  try { limits = await fetchApi("/ai-limits"); } catch { return; } // связи нет: прежнее состояние лучше ложного «восстановлено»
  const text = aiLimitText(limits, Boolean(state.aiLimitText));
  if (text !== (state.aiLimitText || "")) document.getElementById("ai-limit-text").textContent = text;
  bar.classList.toggle("hidden", !text);
  if (state.aiLimitText && !text) showToast("ИИ снова доступен, работа продолжается", "success");
  state.aiLimitText = text;
}

// -----------------------------------------------------------------------------
// 0. Управление цветовой темой и брендингом
// -----------------------------------------------------------------------------
function initTheme() {
  const savedTheme = localStorage.getItem("poisq_theme") || "light";
  applyTheme(savedTheme);

  const toggleBtn = document.getElementById("btn-toggle-theme");
  if (toggleBtn) {
    toggleBtn.addEventListener("click", () => {
      const currentTheme = document.documentElement.getAttribute("data-theme") || "light";
      const newTheme = currentTheme === "dark" ? "light" : "dark";
      applyTheme(newTheme);
      localStorage.setItem("poisq_theme", newTheme);
    });
  }
}

function applyTheme(theme) {
  document.documentElement.setAttribute("data-theme", theme);
  const sunIcon = document.getElementById("theme-icon-sun");
  const moonIcon = document.getElementById("theme-icon-moon");
  if (theme === "dark") {
    sunIcon?.classList.remove("hidden");
    moonIcon?.classList.add("hidden");
  } else {
    sunIcon?.classList.add("hidden");
    moonIcon?.classList.remove("hidden");
  }
}

// -----------------------------------------------------------------------------
// 1. Навигация и переключение вкладок
// -----------------------------------------------------------------------------
function initNavigation() {
  // Внутренние ссылки (шапка, подразделы настроек) меняют адрес без перезагрузки; Cmd/Ctrl-клик открывает новую вкладку как обычно.
  document.addEventListener("click", (e) => {
    const link = e.target.closest("a[href^='/']");
    if (!link || link.target || e.defaultPrevented || e.button !== 0 || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return;
    e.preventDefault();
    navigate(link.getAttribute("href"));
  });

  // Действия в медиатеке
  document.getElementById("btn-sync-navidrome")?.addEventListener("click", syncNavidrome);
  document.getElementById("btn-run-audit")?.addEventListener("click", toggleLibraryAudit);

  initFixes();
  document.getElementById("btn-reset-db")?.addEventListener("click", resetFullDatabase);


  initTasks();

  // Инициализация Lightbox для обложек
  initCoverLightboxEvents();
}

// Адреса страниц: первая часть пути → вкладка. /lyrics/<id> открывает трек, /settings/<раздел> — подраздел настроек.
// Очередь задач живёт внутри «Текстов» (/lyrics/queue), поэтому в шапке подсвечиваются «Тексты».
const ROUTE_TABS = { library: "library", lyrics: "karaoke", fixes: "staging", settings: "keys" };
const TAB_PATHS = { library: "/library", karaoke: "/lyrics", staging: "/fixes", jobs: "/lyrics/queue", keys: "/settings/access" };
const TAB_TITLES = { library: "Медиатека", track: "Трек", karaoke: "Тексты", staging: "Исправления", jobs: "Задачи", keys: "Настройки" };
const SETTINGS_SECTIONS = ["access", "library", "speakers", "keys", "system"];
const OLD_SETTINGS = { secure: "access", navidrome: "library", sources: "library", cast: "speakers", service: "system" };

function navigate(path, replace = false) {
  if (location.pathname + location.search !== path) history[replace ? "replaceState" : "pushState"](null, "", path);
  applyRoute();
}

function lyricsURLWith(search, id) {
  return `/lyrics/${encodeURIComponent(id)}${search}`;
}

function switchTab(tabName) {
  navigate(TAB_PATHS[tabName] || "/library");
}

async function applyRoute() {
  // Несохранённая правка: уход с места сначала спрашивает, отказ возвращает прежний адрес.
  if (state.unsaved && state.routeHref && location.href !== state.routeHref) {
    const reason = state.unsaved();
    if (reason) {
      const target = location.href;
      history.replaceState(null, "", state.routeHref);
      if (state.leavePrompt) return;
      state.leavePrompt = true;
      const leave = await confirmDialog({ title: "Уйти без сохранения?", message: reason, confirmLabel: "Уйти", cancelLabel: "Остаться", tone: "danger" });
      state.leavePrompt = false;
      if (!leave) return;
      history.pushState(null, "", target);
    }
    state.unsaved = null;
  }
  state.routeHref = location.href;
  const parts = location.pathname.split("/").filter(Boolean).map(decodeURIComponent);
  if (parts[0] === "jobs") return navigate("/lyrics/queue", true); // старый адрес очереди
  if (parts[0] === "metadata") return navigate("/library", true); // прежние отдельные вкладки
  if (parts[0] === "biographies") return navigate("/library?view=artists", true);
  let tab = ROUTE_TABS[parts[0]];
  if (!tab) return navigate("/library", true);
  if (tab === "karaoke" && parts[1] === "queue") tab = "jobs";

  if (tab === "keys") {
    if (!SETTINGS_SECTIONS.includes(parts[1])) return navigate(`/settings/${OLD_SETTINGS[parts[1]] || "access"}`, true);
    document.querySelectorAll("[data-settings-section]").forEach(el => { el.hidden = el.dataset.settingsSection !== parts[1]; });
    document.querySelectorAll("[data-settings]").forEach(el => el.classList.toggle("active", el.dataset.settings === parts[1]));
  }
  document.title = `${TAB_TITLES[tab]} — poisq Studio`;

  if (tab === "library" && (parts[1] === "track" && parts[2] || parts[1] === "edit")) {
    if (state.activeTab !== "track") activateTab("track");
    return parts[1] === "edit" ? renderBulkEdit() : openTrackPage(parts[2], parts[3] || "overview");
  }
  if (tab === "library") {
    readLibraryURL();
    state.libraryHref = location.pathname + location.search;
  }
  if (tab === "staging") readFixesURL();
  if (tab === "karaoke") {
    // На широком экране рядом со списком остаётся открытый трек, на телефоне /lyrics — сам список.
    if (!parts[1] && state.selectedTrack && !isPhone()) return navigate(lyricsURLWith(location.search, state.selectedTrack.id), true);
    if (state.activeTab !== tab) activateTab(tab);
    return openLyrics(parts[1]);
  }
  if (state.activeTab !== tab) activateTab(tab);
  else if (tab === "staging") await loadStagingData();
  else if (tab === "jobs") await openJobs();
  else if (tab === "library") { syncLibraryControls(); await Promise.all([loadTracks(), loadLibrarySection()]); }
}

function activateTab(tabName) {
  state.activeTab = tabName;
  if (state.activeTab !== tabName) leaveEntity();
  state.activeTab = tabName;
  const navTab = { jobs: "karaoke", track: "library" }[tabName] || tabName;
  document.querySelectorAll(".nav-tab").forEach(tab => {
    tab.classList.toggle("active", tab.dataset.tab === navTab);
  });

  document.querySelectorAll(".tab-panel").forEach(panel => {
    panel.classList.toggle("active", panel.id === `panel-${tabName}`);
  });

  clearTimeout(tasks.jobsTimer);
  clearTimeout(lyr.pollTimer);
  clearInterval(state.auditTimer);
  state.auditTimer = null;

  if (tabName === "library") loadLibraryData();
  if (tabName === "karaoke") pollTrackJob();
  if (tabName === "staging") openFixes();
  if (tabName === "jobs") openJobs();
  if (tabName === "keys") {
    loadKeysData();
    loadCastSettings();
    loadNavidromeAccount();
    loadPublicAccess();
    loadSecureTransport().then(() => loadSharing());
    loadSecureDevices();
    loadServiceStatus();
    loadSourcesSettings();
    loadMetadataRecovery();
  }
}

// -----------------------------------------------------------------------------
// 1.1. Биографии: необязательный ручной приоритет над автоматическим результатом
// -----------------------------------------------------------------------------
function initBiographyStudio() {
  document.getElementById("biography-manual-form")?.addEventListener("submit", saveManualBiography);
  document.getElementById("btn-reset-biography")?.addEventListener("click", resetManualBiography);
	document.getElementById("btn-rebuild-biography")?.addEventListener("click", rebuildBiography);
  document.getElementById("btn-reset-biography-cache")?.addEventListener("click", resetBiographyCache);
}

async function loadBiographyDetail(artistId, generation = entity.generation) {
  const detail = await fetchApi(`/artist-biographies/detail?id=${encodeURIComponent(artistId)}`);
  if (generation === entity.generation) renderBiographyDetail(detail);
}

function renderBiographyDetail(detail) {
  const keepDraft = state.selectedBiography?.artistId === detail.artistId && state.biographyDirty?.();
  state.selectedBiography = detail;
  document.getElementById("biography-editor-empty")?.classList.add("hidden");
  document.getElementById("biography-editor")?.classList.remove("hidden");
  const name = document.getElementById("biography-artist-name");
  const stateText = document.getElementById("biography-effective-state");
  const badge = document.getElementById("biography-state-badge");
  const automaticMeta = document.getElementById("biography-automatic-meta");
  const automaticPreview = document.getElementById("biography-automatic-preview");
  const manualText = document.getElementById("biography-manual-text");
  const sourceURL = document.getElementById("biography-source-url");
	const jobStatus = document.getElementById("biography-job-status");

  if (name) name.textContent = detail.artistName || "Исполнитель";
  if (stateText) {
    stateText.textContent = detail.manualActive
      ? "Сейчас клиентам отдаётся ручное описание."
      : detail.hasBiography ? "Сейчас клиентам отдаётся автоматическое описание." : "Готового описания пока нет.";
  }
  if (badge) {
    badge.textContent = detail.manualActive ? "Ручное" : detail.hasBiography ? "Автоматическое" : "Нет описания";
    badge.classList.toggle("manual", Boolean(detail.manualActive));
  }
  if (automaticMeta) {
    automaticMeta.textContent = detail.automatic
      ? `Источник: ${detail.automatic.source}${detail.automatic.translated ? " · перевод на русский" : ""}`
      : "Автоматическое описание пока не найдено.";
  }
  if (automaticPreview) automaticPreview.textContent = detail.automatic?.text || "Нет автоматического описания.";
  // Опрос состояния не должен стирать то, что человек сейчас пишет.
  const saved = [detail.manualActive ? (detail.manualText || "") : "", detail.manualActive ? (detail.manualSourceUrl || "") : ""];
  if (!keepDraft) { manualText.value = saved[0]; sourceURL.value = saved[1]; }
  state.biographyDirty = () => state.selectedBiography === detail && (manualText.value !== saved[0] || sourceURL.value !== saved[1]);
  state.unsaved = () => state.biographyDirty?.() ? "Описание исполнителя не сохранено." : "";
	if (jobStatus) jobStatus.textContent = biographyJobStatusText(detail);
  const reset = document.getElementById("btn-reset-biography");
  if (reset) reset.disabled = !detail.manualActive;
	const rebuild = document.getElementById("btn-rebuild-biography");
	if (rebuild) rebuild.disabled = detail.jobStatus === "queued" || detail.jobStatus === "running";
  setBiographyBusy(false);
	if ((detail.jobStatus === "queued" || detail.jobStatus === "running") && state.librarySection === "bio") {
		clearTimeout(state.biographyPollTimer);
		state.biographyPollTimer = setTimeout(() => {
			if (state.selectedBiography?.artistId === detail.artistId) loadBiographyDetail(detail.artistId).catch(() => {});
		}, 2000);
	}
}

function biographyJobStatusText(detail) {
	if (!detail.jobStatus) return "Описание ещё не запрашивалось.";
	const labels = { queued: "В очереди", running: "Собираем и проверяем источники", ready: "Готово", no_data: "Недостаточно подтверждённых данных", retryable: "Временная ошибка" };
	const parts = [detail.jobStatus === "running" && detail.jobStageText ? detail.jobStageText : (labels[detail.jobStatus] || detail.jobStatus)];
	if (detail.jobStatus === "running") {
		if (detail.jobStageDetail) parts.push(detail.jobStageDetail);
		const since = Date.parse(detail.jobStageSince || "");
		if (Number.isFinite(since) && since > 0) parts.push(`${Math.max(0, Math.round((Date.now() - since) / 1000))} с`);
	}
	if (detail.jobStatus === "retryable") {
		if (detail.lastErrorText) parts.push(detail.lastErrorText);
		const retry = Date.parse(detail.nextRetryAt || "");
		if (Number.isFinite(retry) && retry > Date.now()) {
			parts.push(`повтор после ${new Date(retry).toLocaleTimeString("ru-RU", { hour: "2-digit", minute: "2-digit" })}`);
		}
	}
	return `Состояние: ${parts.join(" · ")}`;
}

function setBiographyBusy(busy) {
  state.biographyBusy = busy;
  const save = document.getElementById("btn-save-biography");
  const reset = document.getElementById("btn-reset-biography");
	const rebuild = document.getElementById("btn-rebuild-biography");
  if (save) save.disabled = busy;
  if (reset) reset.disabled = busy || !state.selectedBiography?.manualActive;
	if (rebuild) rebuild.disabled = busy || state.selectedBiography?.jobStatus === "queued" || state.selectedBiography?.jobStatus === "running";
}

async function rebuildBiography() {
	if (state.biographyBusy || !state.selectedBiography) return;
	if (!await confirmDialog({
		title: "Пересобрать описание?",
		message: "Описание исполнителя будет заново собрано из проверенных источников.",
		confirmLabel: "Пересобрать"
	})) return;
	setBiographyBusy(true);
	try {
		await fetchApi("/artist-biographies/rebuild", "POST", { artistId: state.selectedBiography.artistId });
		await loadBiographyDetail(state.selectedBiography.artistId);
		showToast("Пересборка поставлена в очередь", "success");
	} catch (err) {
		setBiographyBusy(false);
		showToast(err.message, "error");
	}
}

async function saveManualBiography(event) {
  event.preventDefault();
  if (state.biographyBusy || !state.selectedBiography) return;
  const text = document.getElementById("biography-manual-text")?.value || "";
  const sourceUrl = document.getElementById("biography-source-url")?.value || "";
  setBiographyBusy(true);
  try {
    const detail = await fetchApi("/artist-biographies/detail", "PUT", {
      artistId: state.selectedBiography.artistId,
      text,
      sourceUrl
    });
    state.biographyDirty = null; // сохранено: форма показывает ответ сервера
    renderBiographyDetail(detail);
    showToast("Ручное описание сохранено", "success");
  } catch (err) {
    setBiographyBusy(false);
    showToast(`Не удалось сохранить: ${err.message}`, "error");
  }
}

async function resetManualBiography() {
  if (state.biographyBusy || !state.selectedBiography?.manualActive) return;
  if (!await confirmDialog({
    title: "Удалить ручное описание?",
    message: "Снова будет использоваться автоматическое описание.",
    confirmLabel: "Удалить",
    tone: "danger"
  })) return;
  setBiographyBusy(true);
  try {
    const detail = await fetchApi(`/artist-biographies/detail?id=${encodeURIComponent(state.selectedBiography.artistId)}`, "DELETE");
    state.biographyDirty = null; // сохранено: форма показывает ответ сервера
    renderBiographyDetail(detail);
    showToast("Восстановлено автоматическое описание", "success");
  } catch (err) {
    setBiographyBusy(false);
    showToast(err.message, "error");
  }
}

async function resetBiographyCache() {
  if (state.biographyBusy) return;
  if (!await confirmDialog({
    title: "Собрать все биографии заново?",
    message: "Автоматические описания удалятся у всех исполнителей. Новые соберутся при открытии страницы исполнителя или ручной пересборке.",
    details: [
      "Удалятся найденные источники, переводы и автоматические описания",
      "Ручные описания сохранятся"
    ],
    confirmLabel: "Удалить автоматические",
    tone: "danger"
  })) return;
  setBiographyBusy(true);
  const button = document.getElementById("btn-reset-biography-cache");
  if (button) button.disabled = true;
  try {
    const result = await fetchApi("/artist-biographies/reset", "POST", {});
    state.selectedBiography = null;
    document.getElementById("biography-editor")?.classList.add("hidden");
    document.getElementById("biography-editor-empty")?.classList.remove("hidden");
    const cleared = result.cleared || {};
    showToast(`Автоматические описания удалены: ${cleared.candidates || 0}`, "success");
  } catch (err) {
    showToast(err.message, "error");
  } finally {
    setBiographyBusy(false);
    if (button) button.disabled = false;
  }
}

// -----------------------------------------------------------------------------
// 2. Медиатека: режимы просмотра (Все треки, Исполнители, Альбомы), фильтры
// -----------------------------------------------------------------------------
function initViewControls() {
  document.querySelectorAll("#view-mode-selector .seg-btn").forEach(btn => {
    btn.addEventListener("click", () => setLibrary({ view: btn.dataset.view, bio: null, section: null, artist: null, album: null, albumArtist: null }));
  });
  document.querySelectorAll("#lyrics-filter-pills .filter-pill").forEach(pill => {
    pill.addEventListener("click", () => setLibrary({ filter: pill.dataset.filter }));
  });

  const searchInput = document.getElementById("track-search-input");
  const clearBtn = document.getElementById("btn-clear-track-search");
  searchInput?.addEventListener("input", () => {
    clearBtn?.classList.toggle("hidden", !searchInput.value.trim());
    clearTimeout(state.searchDebounceTimer);
    // Каждая буква не должна становиться отдельным шагом «Назад».
    state.searchDebounceTimer = setTimeout(() => {
      if (state.activeTab === "library") setLibrary({ q: searchInput.value.trim() }, Boolean(state.searchQuery));
    }, 250);
  });
  searchInput?.addEventListener("keydown", (e) => { if (e.key === "Escape") clearTrackSearch(); });
  clearBtn?.addEventListener("click", clearTrackSearch);

  const content = document.getElementById("library-view-content");
  content?.addEventListener("click", onLibraryClick);
  content?.addEventListener("change", onLibraryCheck);
  document.getElementById("library-issues")?.addEventListener("click", onIssueCardClick);
  document.getElementById("library-bulk-bar")?.addEventListener("click", onBulkBarClick);

}

// Состояние «Медиатеки» живёт в адресе: его сохраняют «Назад», обновление страницы и закладка.
const LIBRARY_VIEWS = ["tracks", "artists", "albums"];
const LIBRARY_FILTERS = ["all", "synced", "plain", "none", "mojibake", "no_cover"];
const LIBRARY_SORTS = ["artist", "title", "album", "duration", "lyrics", "updated"];

function readLibraryURL() {
  const p = new URLSearchParams(location.search);
  const pick = (name, allowed) => allowed.includes(p.get(name)) ? p.get(name) : allowed[0];
  state.viewMode = pick("view", LIBRARY_VIEWS);
  state.filterMode = pick("filter", LIBRARY_FILTERS);
  state.librarySort = pick("sort", LIBRARY_SORTS);
  state.libraryDesc = p.get("dir") === "desc";
  state.searchQuery = (p.get("q") || "").trim();
  state.librarySection = p.get("section") || "";
  state.libraryBio = p.get("bio") === "none";
  state.libraryScope = { artist: p.get("artist"), album: p.get("album"), albumArtist: p.get("albumArtist") };
}

function libraryURL(changes = {}) {
  const cur = { view: state.viewMode, filter: state.filterMode, sort: state.librarySort, dir: state.libraryDesc ? "desc" : "asc", q: state.searchQuery, bio: state.libraryBio ? "none" : null, section: state.librarySection || null, ...state.libraryScope, ...changes };
  const p = new URLSearchParams();
  const defaults = { view: "tracks", filter: "all", sort: "artist", dir: "asc", q: "" };
  for (const [key, value] of Object.entries(cur)) {
    // Пустые исполнитель и альбом — настоящие значения («не указан»), а не отсутствие условия.
    if (value != null && value !== defaults[key]) p.set(key, value);
  }
  const query = p.toString();
  return query ? `/library?${query}` : "/library";
}

function setLibrary(changes, replace = false) {
  navigate(libraryURL(changes), replace);
}

function syncLibraryControls() {
  renderSetup();
  document.querySelectorAll("#view-mode-selector .seg-btn").forEach(b => b.classList.toggle("active", b.dataset.view === state.viewMode));
  document.querySelectorAll("#lyrics-filter-pills .filter-pill").forEach(b => {
    b.classList.toggle("active", b.dataset.filter === state.filterMode);
    b.setAttribute("aria-pressed", String(b.dataset.filter === state.filterMode));
  });
  const input = document.getElementById("track-search-input");
  if (input && input.value.trim() !== state.searchQuery) input.value = state.searchQuery;
  document.getElementById("btn-clear-track-search")?.classList.toggle("hidden", !state.searchQuery);
  renderLibraryScope();
  renderLibraryIssues();
}

function libraryScoped() {
  return Object.values(state.libraryScope || {}).some(v => v != null);
}

async function loadLibraryData() {
  syncLibraryControls();
  await Promise.all([loadLibraryHealth(), loadTracks(), loadLibrarySection(), loadSetup()]);
  pollAuditStatus().then(() => { if (state.audit?.running && state.activeTab === "library") watchAudit(); });
}

async function loadLibraryHealth() {
  try {
    const health = await fetchApi("/health");
    const stats = health.stats || {};
    const total = stats.totalTracks || 0;
    const synced = (stats.lyricsSynced || 0) + (stats.lyricsVerified || 0);
    const summary = document.getElementById("library-summary-desc");
    if (summary) {
      summary.textContent = total ? `${pluralRu(total, "трек", "трека", "треков")}, из них с таймингами ${synced.toLocaleString("ru-RU")}` : "Музыка из Navidrome появится здесь автоматически";
    }
    state.libraryTotal = total;
    state.libraryIssues = health.issues || {};
    renderLibraryIssues();
    setStagingCount(stats.pendingStaging || 0);
  } catch (err) {
    console.warn("Ошибка получения статистики медиатеки:", err);
  }
}

// Что не так с медиатекой: название, действие сразу для всех таких треков.
const LIBRARY_ISSUES = [
  { filter: "none", title: "Без текста", action: "lyrics", label: "Найти тексты" },
  { filter: "plain", title: "Без таймингов", action: "timings", label: "Создать тайминги" },
  { filter: "no_cover", title: "Нужна обложка", action: "audit", label: "Найти обложки" },
  { filter: "mojibake", title: "Сломана кодировка", action: "fixes", label: "Исправить" }
];

function renderLibraryIssues() {
  const box = document.getElementById("library-issues");
  if (!box) return;
  const found = LIBRARY_ISSUES.filter(i => state.libraryIssues?.[i.filter] > 0);
  box.classList.toggle("hidden", libraryScoped() || !state.libraryTotal);
  if (!state.libraryTotal) return;
  const html = found.length ? found.map(i => `
    <div class="issue-card ${state.filterMode === i.filter ? "active" : ""}">
      <button type="button" class="issue-show" data-filter="${i.filter}" aria-pressed="${state.filterMode === i.filter}">
        <span class="issue-count mono">${state.libraryIssues[i.filter].toLocaleString("ru-RU")}</span>
        <span>${i.title}</span>
      </button>
      <button type="button" class="btn btn-secondary" data-fix="${i.filter}">${i.label}</button>
    </div>`).join("") : `<p class="issue-none">Всё в порядке: тексты, обложки и кодировка на месте.</p>`;
  if (box.dataset.html !== html) { box.innerHTML = html; box.dataset.html = html; }
}

function onIssueCardClick(e) {
  const show = e.target.closest("[data-filter]")?.dataset.filter;
  if (show) return setLibrary({ view: "tracks", filter: state.filterMode === show ? "all" : show, q: "" });
  const issue = LIBRARY_ISSUES.find(i => i.filter === e.target.closest("[data-fix]")?.dataset.fix);
  if (!issue) return;
  if (issue.action === "fixes") return navigate("/fixes?type=encoding");
  runBulk(issue.action, { all: true, status: issue.filter }, state.libraryIssues[issue.filter]);
}

const BULK_ACTIONS = {
  lyrics: {
    title: n => `Найти тексты: ${pluralRu(n, "трек", "трека", "треков")}?`,
    message: "Тексты ищутся в фоне по одному. Найденный сохраняется сразу, рядом с треком появляется .lrc, если есть тайминги.",
    details: ["Треки, у которых текст уже есть, не изменятся"], confirmLabel: "Найти"
  },
  timings: {
    title: n => `Создать тайминги: ${pluralRu(n, "трек", "трека", "треков")}?`,
    message: "Тайминги создаются в фоне, на трек уходят минуты.",
    details: ["Возьмутся только треки с обычным текстом", "Расходуется лимит Groq. Если он кончится, работа продолжится позже сама"], confirmLabel: "Создать"
  },
  audit: {
    title: n => `Проверить обложки и теги: ${pluralRu(n, "трек", "трека", "треков")}?`,
    message: "Проверяются папки этих треков целиком. Файлы не изменятся: найденное появится в «Исправлениях».",
    details: ["Для спорных обложек расходуется лимит ИИ"], confirmLabel: "Проверить"
  }
};

// scope: { ids } — отмеченные треки, { all, ...условия } — все под фильтром. Возвращает true, если действие выполнено.
async function runBulk(action, scope, count) {
  if (state.bulkBusy) return false;
  const text = BULK_ACTIONS[action];
  if (action === "timings" && !await requireGroqKey()) return false;
  if (!await confirmDialog({ title: text.title(count), message: text.message, details: text.details, confirmLabel: text.confirmLabel })) return false;
  state.bulkBusy = true;
  try {
    const res = await fetchApi("/tracks/bulk", "POST", { action, ...scope }, 60000);
    if (action === "audit") {
      showToast(res.folders ? `Проверка запущена: ${pluralRu(res.folders, "папка", "папки", "папок")}` : "Проверять нечего", "info");
      if (res.folders) { state.auditWasRunning = true; watchAudit(); }
    } else {
      const rest = [
        res.active && `уже в работе ${res.active}`,
        res.unneeded && `не требуется ${res.unneeded}`,
        res.notFound && `раньше не нашлось ${res.notFound} (чтобы повторить, отметьте треки)`
      ].filter(Boolean).join(", ");
      showToast(`Поставлено в очередь: ${res.queued}${rest ? `. Пропущено: ${rest}` : ""}${res.queued && res.paused ? ". Очередь на паузе" : ""}`, res.queued ? "success" : "info");
    }
    await Promise.all([loadLibraryHealth(), refreshTracks()]);
    return true;
  } catch (err) {
    showToast(`Не удалось: ${err.message}`, "error");
    return false;
  } finally {
    state.bulkBusy = false;
  }
}

function pluralRu(n, one, few, many) {
  const d = n % 10, h = n % 100;
  return `${n.toLocaleString("ru-RU")} ${d === 1 && h !== 11 ? one : d >= 2 && d <= 4 && (h < 12 || h > 14) ? few : many}`;
}

function setStagingCount(n) {
  const badge = document.getElementById("badge-staging-count");
  if (badge) badge.textContent = n;
}

const TRACKS_PAGE = 250;

function tracksQuery(limit, offset) {
  const p = new URLSearchParams({ limit, offset, sort: state.librarySort, dir: state.libraryDesc ? "desc" : "asc" });
  if (state.filterMode !== "all") p.set("status", state.filterMode);
  if (state.searchQuery) p.set("q", state.searchQuery);
  for (const [key, value] of Object.entries(state.libraryScope)) if (value != null) p.set(key, value);
  return p;
}

// Отметки относятся к показанному списку: со сменой условий они снимаются, чтобы не действовать над невидимым.
function tracksKey() {
  const p = tracksQuery(0, 0);
  p.delete("sort");
  p.delete("dir");
  return p.toString();
}

async function loadTracks(append = false, keepLoaded = false) {
  const generation = state.tracksGeneration = (state.tracksGeneration || 0) + 1;
  clearTimeout(state.tracksRefreshTimer);
  const key = tracksKey();
  if (key !== state.tracksLoadedKey) { state.selectedIds.clear(); state.selectedAll = false; }
  try {
    const limit = keepLoaded && key === state.tracksLoadedKey ? Math.min(Math.max(state.tracks.length, TRACKS_PAGE), 2000) : TRACKS_PAGE;
    const query = tracksQuery(limit, append ? state.tracks.length : 0);
    const res = await fetchApi(`/tracks?${query}`);
    // Исполнители и альбомы считаются по всей медиатеке, а не по загруженной странице.
    let groups = null;
    if (state.viewMode !== "tracks" && !state.searchQuery) {
      query.set("kind", state.viewMode);
      groups = (await fetchApi(`/tracks/groups?${query}`)).groups;
    }
    if (generation !== state.tracksGeneration) return; // пришёл ответ на более новый запрос
    const known = new Set(append ? state.tracks.map(t => t.id) : []);
    state.tracks = (append ? state.tracks : []).concat((res.tracks || []).filter(t => !known.has(t.id)));
    state.tracksTotal = res.total || 0;
    state.trackJobs = append ? { ...state.trackJobs, ...res.jobs } : (res.jobs || {});
    state.groups = groups;
    state.tracksLoadedKey = key;
    const shown = new Set(state.tracks.map(t => t.id));
    for (const id of state.selectedIds) if (!shown.has(id)) state.selectedIds.delete(id);
    renderCurrentLibraryView();
    // Пока у показанных треков есть задачи, статусы обновляются сами.
    if (Object.keys(state.trackJobs).length) state.tracksRefreshTimer = setTimeout(refreshTracks, 5000);
  } catch (err) {
    if (generation !== state.tracksGeneration) return;
    console.error("Ошибка загрузки треков:", err);
    if (append || keepLoaded) return showToast(`Не удалось загрузить треки: ${err.message}`, "error");
    const content = document.getElementById("library-view-content");
    if (content) {
      content.innerHTML = `<div class="cell-empty text-red">Не удалось загрузить треки: ${escapeHtml(err.message)}</div>`;
    }
  }
}

async function refreshTracks() {
  clearTimeout(state.tracksRefreshTimer);
  if (state.activeTab !== "library") return;
  if (document.hidden) { state.tracksRefreshTimer = setTimeout(refreshTracks, 5000); return; }
  await Promise.all([loadTracks(false, true), loadLibraryHealth()]);
}

function renderCurrentLibraryView() {
  const container = document.getElementById("library-view-content");
  if (!container) return;
  const label = document.getElementById("tracks-count-label");
  const shown = state.tracks.length;
  renderBulkBar();

  if (shown === 0) {
    if (label) label.textContent = "";
    container.innerHTML = state.searchQuery || state.filterMode !== "all" || libraryScoped()
      ? `<div class="cell-empty">Ничего не найдено. <a href="${libraryScoped() ? escapeHtml(libraryURL({ q: "", filter: "all" })) : "/library"}">Сбросить условия</a></div>`
      : `<div class="cell-empty">Треков пока нет. Обновить каталог из Navidrome можно в <a href="/settings/library">настройках</a>.</div>`;
    return;
  }

  if (state.viewMode === "tracks") {
    if (label) label.textContent = shown < state.tracksTotal ? `${shown} из ${state.tracksTotal}` : pluralRu(shown, "трек", "трека", "треков");
    renderTracksTable(container, state.tracks);
    if (shown < state.tracksTotal && !state.searchQuery) {
      container.insertAdjacentHTML("beforeend", `<button type="button" class="btn btn-secondary load-more" data-more>Показать ещё</button>`);
    }
  } else if (state.viewMode === "artists") {
    renderArtistsGrid(container, state.groups || groupTracks(state.tracks, false));
  } else if (state.viewMode === "albums") {
    renderAlbumsGrid(container, state.groups || groupTracks(state.tracks, true));
  }
}

function groupTracks(tracks, byAlbum) {
  const map = new Map();
  for (const t of tracks) {
    const artist = byAlbum ? (t.albumArtist || t.artist) : t.artist;
    const key = JSON.stringify([artist, byAlbum ? t.album : ""]);
    if (!map.has(key)) map.set(key, { artist, album: t.album, folderPath: t.folderPath, count: 0 });
    map.get(key).count++;
  }
  return [...map.values()];
}

function trackNeedsCover(t) {
  return !t.hasCover || (t.coverWidth > 0 && t.coverWidth < 500);
}

// Все проблемы трека; каждая кнопка сразу делает то, что на ней написано.
function trackNeedsHtml(t) {
  const btn = (action, label, hint) => `<button type="button" class="need-btn" data-need="${action}" title="${hint}">${label}</button>`;
  const job = state.trackJobs?.[t.id];
  const out = [];
  if (t.isMojibake) out.push(btn("fixes", "Кодировка", "Открыть исправление кодировки"));
  if (job) out.push(`<a class="need-busy" href="/lyrics/queue">${job === "whisper_karaoke" ? "Тайминги в очереди" : "Текст в очереди"}</a>`);
  else if (!t.lyricsStatus || t.lyricsStatus === "none") out.push(btn("lyrics", "Найти текст", "Найти текст в базах"));
  else if (t.lyricsStatus === "plain") out.push(btn("timings", "Создать тайминги", "Создать тайминги по звуку"));
  if (trackNeedsCover(t)) out.push(btn("audit", "Найти обложку", "Проверить обложку и теги, результат появится в «Исправлениях»"));
  return out.length ? `<div class="needs">${out.join("")}</div>` : `<span class="badge-audit-ok">Всё есть</span>`;
}

const LYRICS_LABELS = { verified: ["verified", "Проверен"], synced: ["synced", "С таймингами"], plain: ["plain", "Без таймингов"], instrumental: ["synced", "Без слов"] };

function renderTracksTable(container, tracks) {
  const sortable = !state.searchQuery; // поиск упорядочен по совпадению
  const th = (key, label, cls = "") => {
    if (!sortable) return `<th class="${cls}">${label}</th>`;
    const on = state.librarySort === key;
    return `<th class="${cls}" aria-sort="${on ? (state.libraryDesc ? "descending" : "ascending") : "none"}"><button type="button" class="th-sort" data-sort="${key}">${label}<span aria-hidden="true">${on ? (state.libraryDesc ? " ↓" : " ↑") : ""}</span></button></th>`;
  };
  const scroll = container.querySelector(".table-wrapper")?.scrollLeft || 0;
  const focus = focusedLibraryControl(container);
  container.innerHTML = `
    <div class="table-wrapper">
      <table class="data-table tracks-table">
        <thead>
          <tr>
            <th class="col-check"><input type="checkbox" id="check-all-tracks" aria-label="Отметить все показанные" /></th>
            ${sortable ? `<th><button type="button" class="th-sort" data-sort="title">Трек<span aria-hidden="true">${state.librarySort === "title" ? (state.libraryDesc ? " ↓" : " ↑") : ""}</span></button> <button type="button" class="th-sort" data-sort="artist">Исполнитель<span aria-hidden="true">${state.librarySort === "artist" ? (state.libraryDesc ? " ↓" : " ↑") : ""}</span></button></th>` : `<th>Трек</th>`}
            ${th("album", "Альбом", "col-album")}
            ${th("duration", "Время", "col-time")}
            ${th("lyrics", "Текст", "col-lyrics")}
            <th>Что нужно</th>
          </tr>
        </thead>
        <tbody id="tracks-tbody"></tbody>
      </table>
    </div>
  `;

  document.getElementById("tracks-tbody").innerHTML = tracks.map(t => {
    const id = escapeHtml(t.id);
    const [cls, text] = LYRICS_LABELS[t.lyricsStatus] || ["none", "Нет"];
    const checked = state.selectedAll || state.selectedIds.has(t.id);
    return `
      <tr data-id="${id}" class="${checked ? "selected" : ""}">
        <td class="col-check"><input type="checkbox" data-check="${id}" ${checked ? "checked" : ""} aria-label="Отметить «${escapeHtml(t.title || "Без названия")}»" /></td>
        <td>
          <a class="row-title" href="${escapeHtml(trackURL(t.id))}">${escapeHtml(t.title || "Без названия")}</a>
          <a class="row-artist" href="${escapeHtml(artistURL(t.artist))}">${escapeHtml(t.artist || "Неизвестный исполнитель")}</a>
        </td>
        <td class="col-album"><a class="row-link" href="${escapeHtml(albumURL(t))}">${escapeHtml(t.album || "Без альбома")}</a></td>
        <td class="mono col-time">${formatDuration(t.duration || 0)}</td>
        <td class="col-lyrics"><a class="badge-lyric-btn ${cls}" href="/lyrics/${encodeURIComponent(t.id)}">${text}</a></td>
        <td>${trackNeedsHtml(t)}</td>
      </tr>
    `;
  }).join("");
  container.querySelector(".table-wrapper").scrollLeft = scroll;
  updateCheckAll();
  restoreLibraryFocus(container, focus);
}

// Автообновление перерисовывает таблицу; фокус клавиатуры остаётся на том же месте.
function focusedLibraryControl(container) {
  const el = document.activeElement;
  if (!container.contains(el)) return null;
  const row = el.closest("tr[data-id]");
  for (const attr of ["data-check", "data-need", "data-sort", "href"]) {
    if (el.hasAttribute(attr)) return { row: row?.dataset.id, attr, value: el.getAttribute(attr) };
  }
  return el.id ? { id: el.id } : null;
}

function restoreLibraryFocus(container, focus) {
  if (!focus) return;
  if (focus.id) return document.getElementById(focus.id)?.focus({ preventScroll: true });
  const root = focus.row ? container.querySelector(`tr[data-id="${CSS.escape(focus.row)}"]`) : container;
  [...(root?.querySelectorAll(`[${focus.attr}]`) || [])].find(el => el.getAttribute(focus.attr) === focus.value)?.focus({ preventScroll: true });
}

async function onLibraryClick(e) {
  if (e.target.closest("[data-more]")) {
    e.target.closest("[data-more]").disabled = true;
    return loadTracks(true);
  }
  const sort = e.target.closest("[data-sort]")?.dataset.sort;
  if (sort) return setLibrary({ sort, dir: state.librarySort === sort && !state.libraryDesc ? "desc" : "asc" }, true);
  const id = e.target.closest("tr[data-id]")?.dataset.id;
  if (!id) return;
  const need = e.target.closest("[data-need]");
  if (need) {
    need.disabled = true;
    await runTrackNeed(need.dataset.need, id);
    need.disabled = false;
    return;
  }
  if (e.target.closest("a, input, .col-check")) return;
  if (window.getSelection()?.toString()) return; // выделение текста мышью — не открытие карточки
  navigate(trackURL(id));
}

async function runTrackNeed(action, id) {
  if (action === "fixes") return navigate(`/fixes?track=${encodeURIComponent(id)}`);
  if (action === "audit") return auditSingleTrack(id);
  if (action === "timings" && !await requireGroqKey()) return;
  try {
    const res = await fetchApi("/tracks/bulk", "POST", { action, ids: [id] });
    showToast(res.queued ? (action === "lyrics" ? "Текст ищется" : "Тайминги создаются") : "Задача уже в работе или больше не нужна", res.queued ? "success" : "info");
    await refreshTracks();
  } catch (err) {
    showToast(`Не удалось: ${err.message}`, "error");
  }
}

function onLibraryCheck(e) {
  if (e.target.id === "check-all-tracks") {
    state.selectedAll = false;
    state.tracks.forEach(t => e.target.checked ? state.selectedIds.add(t.id) : state.selectedIds.delete(t.id));
  } else if (e.target.dataset.check) {
    if (state.selectedAll) { // снятая отметка превращает «все» в явный список показанных
      state.selectedAll = false;
      state.tracks.forEach(t => state.selectedIds.add(t.id));
    }
    if (e.target.checked) state.selectedIds.add(e.target.dataset.check);
    else state.selectedIds.delete(e.target.dataset.check);
  } else return;
  syncSelection();
}

function syncSelection() {
  document.querySelectorAll("#tracks-tbody tr[data-id]").forEach(row => {
    const on = state.selectedAll || state.selectedIds.has(row.dataset.id);
    row.classList.toggle("selected", on);
    row.querySelector("[data-check]").checked = on;
  });
  updateCheckAll();
  renderBulkBar();
}

function updateCheckAll() {
  const box = document.getElementById("check-all-tracks");
  if (!box) return;
  const n = state.selectedAll ? state.tracks.length : state.selectedIds.size;
  box.checked = n > 0 && n === state.tracks.length;
  box.indeterminate = n > 0 && n < state.tracks.length;
}

function renderBulkBar() {
  const bar = document.getElementById("library-bulk-bar");
  if (!bar) return;
  const n = state.selectedAll ? state.tracksTotal : state.selectedIds.size;
  const show = state.viewMode === "tracks" && n > 0;
  bar.classList.toggle("hidden", !show);
  if (!show) return;
  const canAll = !state.selectedAll && !state.searchQuery && n === state.tracks.length && n < state.tracksTotal;
  bar.querySelector("#bulk-count").textContent = `Отмечено: ${n.toLocaleString("ru-RU")}`;
  const all = bar.querySelector("[data-bulk='all']");
  all.classList.toggle("hidden", !canAll);
  all.textContent = `Отметить все ${state.tracksTotal.toLocaleString("ru-RU")}`;
}

async function onBulkBarClick(e) {
  const action = e.target.closest("[data-bulk]")?.dataset.bulk;
  if (!action) return;
  if (action === "all") { state.selectedAll = true; return syncSelection(); }
  if (action === "edit") {
    try {
      const tracks = state.selectedAll ? (await fetchApi(`/tracks?${tracksQuery(2000, 0)}`)).tracks : state.tracks.filter(t => state.selectedIds.has(t.id));
      return openBulkEdit(tracks);
    } catch (err) { return showToast(`Не удалось: ${err.message}`, "error"); }
  }
  if (action !== "clear") {
    const { artist, album, albumArtist } = state.libraryScope;
    const scope = state.selectedAll ? { all: true, status: state.filterMode, artist, album, albumArtist } : { ids: [...state.selectedIds] };
    const count = state.selectedAll ? state.tracksTotal : state.selectedIds.size;
    if (count > 2000 && !state.selectedAll) return showToast("За раз можно отметить не больше 2000 треков. Отметьте все по фильтру или меньше.", "info");
    if (!await runBulk(action, scope, count)) return;
  }
  state.selectedAll = false;
  state.selectedIds.clear();
  syncSelection();
}

function clearTrackSearch() {
  clearTimeout(state.searchDebounceTimer);
  const input = document.getElementById("track-search-input");
  if (input) { input.value = ""; input.focus(); }
  setLibrary({ q: "" }, true);
}

function renderArtistsGrid(container, groups) {
  const artists = groups.filter(g => !state.libraryBio || !g.described).sort((a, b) => a.artist.localeCompare(b.artist, "ru"));
  const label = document.getElementById("tracks-count-label");
  if (label) label.textContent = pluralRu(artists.length, "исполнитель", "исполнителя", "исполнителей");
  const canBio = !state.searchQuery;
  container.innerHTML = `
    ${canBio ? `<div class="filter-pills entity-pills"><a class="filter-pill ${state.libraryBio ? "" : "active"}" href="${escapeHtml(libraryURL({ bio: null }))}">Все</a><a class="filter-pill ${state.libraryBio ? "active" : ""}" href="${escapeHtml(libraryURL({ bio: "none" }))}">Без биографии</a></div>` : ""}
    <div class="artist-grid">
      ${artists.map(g => {
        const name = g.artist || "Неизвестный исполнитель";
        return `
        <a class="artist-card" href="${escapeHtml(libraryURL({ view: "tracks", artist: g.artist, q: "", bio: null, section: state.libraryBio ? "bio" : null }))}">
          <div class="artist-avatar-wrap">
            <img
              src="/api/v1/navidrome/artist-image?artist=${encodeURIComponent(g.artist)}"
              class="artist-avatar-img"
              alt=""
              loading="lazy"
              onerror="this.style.display='none'; const p = this.nextElementSibling; if(p) p.style.display='flex';"
            />
            <div class="artist-avatar-placeholder" style="display:none;">♪</div>
          </div>
          <div class="group-title">${escapeHtml(name)}</div>
          <div class="group-desc">${pluralRu(g.count, "трек", "трека", "треков")}</div>
        </a>`;
      }).join("")}
    </div>
  `;
}

function renderAlbumsGrid(container, groups) {
  const albums = [...groups].sort((a, b) => (a.album || "").localeCompare(b.album || "", "ru"));
  const label = document.getElementById("tracks-count-label");
  if (label) label.textContent = pluralRu(albums.length, "альбом", "альбома", "альбомов");
  container.innerHTML = `
    <div class="album-grid">
      ${albums.map(g => {
        const coverSrc = `/api/v1/navidrome/album-cover?album=${encodeURIComponent(g.album || "")}&artist=${encodeURIComponent(g.artist)}&path=${encodeURIComponent(g.folderPath || "")}`;
        return `
          <a class="album-card" href="${escapeHtml(libraryURL({ view: "tracks", album: g.album || "", albumArtist: g.artist, q: "", bio: null }))}">
            <img
              src="${coverSrc}"
              class="album-cover-img"
              alt=""
              loading="lazy"
              onerror="this.style.display='none'; const p = this.nextElementSibling; if(p) p.style.display='flex';"
            />
            <div class="album-cover-img" style="display:none;align-items:center;justify-content:center;color:var(--text-muted);font-size:24px;">♪</div>
            <div class="group-title">${escapeHtml(g.album || "Без альбома")}</div>
            <div class="group-desc">${escapeHtml(g.artist || "Неизвестный исполнитель")} · ${pluralRu(g.count, "трек", "трека", "треков")}</div>
          </a>
        `;
      }).join("")}
    </div>
  `;
}

// -----------------------------------------------------------------------------
// 3. Общие подписи
// -----------------------------------------------------------------------------
const LYRICS_SOURCES = { poisq: "poisq", whisper_gemini: "poisq", gemini_consensus: "poisq", lrclib: "LRCLIB", yandex: "Яндекс Музыка", netease: "NetEase", genius: "Genius", local_lrc: "файл .lrc", studio_lrc: "файл .lrc от Studio", manual_edit: "ваш текст", custom: "свой источник" };

function formatLyricsSource(src) {
  return src ? LYRICS_SOURCES[String(src).toLowerCase()] || String(src) : "";
}

// -----------------------------------------------------------------------------
// 3.1. Рабочее место метаданных
// -----------------------------------------------------------------------------
const METADATA_FIELDS = [
  ["title", "Название"], ["subtitle", "Подзаголовок"], ["album", "Альбом"],
  ["sort_title", "Название для сортировки"], ["sort_album", "Альбом для сортировки"],
  ["release_date", "Дата выпуска"], ["original_release_date", "Первая дата выпуска"],
  ["track_number", "Номер трека"], ["track_total", "Треков на диске"],
  ["disc_number", "Номер диска"], ["disc_total", "Всего дисков"],
  ["compilation", "Сборник"], ["label", "Лейбл"], ["catalog_number", "Каталожный номер"],
  ["barcode", "Штрихкод"], ["isrc", "ISRC"], ["grouping", "Группа"],
  ["comment", "Комментарий"], ["copyright", "Авторские права"],
  ["bpm", "BPM"], ["rating", "Рейтинг"], ["credits", "Участники"],
  ["genres", "Жанры"], ["external_ids", "Внешние ID"], ["custom_tags", "Пользовательские теги"]
];

const METADATA_VALUE_KEYS = {
  title: "title", subtitle: "subtitle", album: "album", sort_title: "sortTitle", sort_album: "sortAlbum",
  release_date: "releaseDate", original_release_date: "originalReleaseDate", track_number: "trackNumber",
  track_total: "trackTotal", disc_number: "discNumber", disc_total: "discTotal", compilation: "compilation",
  label: "label", catalog_number: "catalogNumber", barcode: "barcode", isrc: "isrc", grouping: "grouping",
  comment: "comment", copyright: "copyright", bpm: "bpm", rating: "rating", credits: "credits",
  genres: "genres", external_ids: "externalIds", custom_tags: "customTags"
};

function parseMetadataCustomTags(value) {
  return String(value || "").split(/\r?\n/).map(line => line.trim()).filter(Boolean).map((line, index) => {
    const separator = line.indexOf("=");
    if (separator < 1) throw new Error(`Строка ${index + 1}: ожидается KEY=value`);
    return { key: line.slice(0, separator).trim(), value: line.slice(separator + 1).trim() };
  });
}

function initSourcesSettings() {
  document.getElementById("btn-save-metadata-policy")?.addEventListener("click", saveMetadataPolicy);
}

async function loadSourcesSettings() {
  try {
    state.metadataPolicy = await fetchApi("/metadata/policy");
    renderMetadataPolicy();
  } catch (err) {
    showToast(`Не удалось загрузить источники: ${err.message}`, "error");
  }
}

function renderMetadataPolicy() {
  const root = document.getElementById("metadata-policy-rules");
  if (!root) return;
  const labels = { manual: "Ручные правки", audio_file: "Теги файла", nfo: "NFO", musicbrainz: "MusicBrainz", derived: "Расчётные", navidrome: "Navidrome", legacy: "Совместимость" };
  root.innerHTML = (state.metadataPolicy?.rules || []).map((rule, index) => `<div class="metadata-policy-row" data-policy-index="${index}">
    <span>${escapeHtml(labels[rule.source] || rule.source)}${rule.provider ? ` · ${escapeHtml(rule.provider)}` : ""}</span>
    <input class="form-input mono" data-policy="priority" aria-label="Приоритет: ${escapeHtml(labels[rule.source] || rule.source)}" type="number" min="0" max="100000" value="${rule.priority}">
    <select class="form-select" data-policy="mode" aria-label="Режим обновления: ${escapeHtml(labels[rule.source] || rule.source)}"><option value="priority" ${rule.refreshMode === "priority" ? "selected" : ""}>По приоритету</option><option value="missing_only" ${rule.refreshMode === "missing_only" ? "selected" : ""}>Только пустые</option><option value="newer" ${rule.refreshMode === "newer" ? "selected" : ""}>Только новее</option><option value="never" ${rule.refreshMode === "never" ? "selected" : ""}>Не обновлять</option></select>
    <input class="form-input mono" data-policy="confidence" aria-label="Минимальная уверенность: ${escapeHtml(labels[rule.source] || rule.source)}" type="number" min="0" max="1" step="0.05" value="${rule.minConfidence}">
    <label class="metadata-checkbox"><input data-policy="enabled" type="checkbox" ${rule.enabled ? "checked" : ""}> Вкл.</label>
  </div>`).join("");
}

async function saveMetadataPolicy() {
  const rows = Array.from(document.querySelectorAll("[data-policy-index]"));
  const original = state.metadataPolicy?.rules || [];
  const rules = rows.map((row, index) => ({
    source: original[index].source, provider: original[index].provider || "", priority: parseInt(row.querySelector('[data-policy="priority"]').value, 10),
    refreshMode: row.querySelector('[data-policy="mode"]').value, enabled: row.querySelector('[data-policy="enabled"]').checked,
    minConfidence: parseFloat(row.querySelector('[data-policy="confidence"]').value)
  }));
  try { state.metadataPolicy = await fetchApi("/metadata/policy", "PUT", { rules }); renderMetadataPolicy(); showToast("Порядок источников сохранён", "success"); }
  catch (err) { showToast(`Порядок не сохранён: ${err.message}`, "error"); }
}

async function loadMetadataRecovery() {
  const root = document.getElementById("service-writeback");
  if (!root) return;
  try {
    const result = await fetchApi("/metadata/writeback");
    root.textContent = result.healthy ? "Всё записано, восстановление не требуется." : `Незавершённых записей: ${result.incomplete}, ждут сверки: ${result.unreconciled}. Они восстановятся при перезапуске.`;
  } catch (err) { root.textContent = `Нет данных: ${err.message}`; }
}

// Проверка медиатеки: одна на всё приложение, её ход показывают «Исправления» и «Метаданные».
function watchAudit() {
  clearInterval(state.auditTimer);
  state.auditTimer = setInterval(pollAuditStatus, 2000);
  pollAuditStatus();
}

function auditStatusText(s) {
  const text = auditBaseText(s);
  return s.deferred ? `${text}. Ждут лимита ИИ: ${pluralRu(s.deferred, "папка", "папки", "папок")}` : text;
}

function auditBaseText(s) {
  if (s.running) {
    if (s.resumed) return "Проверяются отложенные папки";
    if (s.trackId) return "Проверяется трек";
    const progress = s.total ? `: папка ${Math.min(s.done + 1, s.total)} из ${s.total}` : "";
    return `Проверяется медиатека${progress}. Найдено: ${s.created || 0}`;
  }
  if (!s.finishedAt) return "Проверка не запускалась";
  const found = `найдено: ${s.created || 0}`;
  if (s.error) return `Проверка прервана (${found}): ${s.error}`;
  if (s.stopped) return `Проверка остановлена на папке ${s.done} из ${s.total}, ${found}`;
  return `Проверка завершена, ${found}`;
}

async function pollAuditStatus() {
  let status;
  try { status = await fetchApi("/scan/audit"); }
  catch { document.querySelectorAll(".audit-status").forEach(el => { el.textContent = "Состояние проверки недоступно"; }); return; }
  state.audit = status;
  const text = auditStatusText(status);
  document.querySelectorAll(".audit-status").forEach(el => { if (el.textContent !== text) el.textContent = text; });
  document.getElementById("library-audit-status")?.classList.toggle("hidden", !status.running && !status.deferred);
  {
    const btn = document.getElementById("btn-run-audit");
    if (btn) btn.textContent = status.running && !status.trackId ? "Остановить проверку" : status.deferred ? "Отменить отложенное" : "Проверить медиатеку";
  }
  const finished = state.auditWasRunning && !status.running;
  state.auditWasRunning = status.running;
  if (!finished) return;
  if (state.activeTab === "library") loadSetup();
  if (state.activeTab === "library") clearInterval(state.auditTimer);
  // Во время применения список перечитает само применение.
  if (state.activeTab === "staging" && !state.stagingBusy) await loadStagingData();
  else refreshStagingCount();
}

async function toggleLibraryAudit() {
  try {
    if (!state.audit?.running && state.audit?.deferred) {
      await fetchApi("/scan/audit", "DELETE");
      showToast("Отложенные папки сняты с проверки", "info");
      pollAILimits();
    } else if (state.audit?.running && !state.audit.trackId) {
      await fetchApi("/scan/audit", "DELETE");
      showToast("Проверка останавливается. Найденное сохранится.", "info");
    } else {
      if (!await confirmDialog({
        title: "Проверить всю медиатеку?",
        message: "Файлы не изменятся: найденное появится в «Исправлениях». Большая медиатека проверяется долго, проверку можно остановить.",
        details: ["Теги и обложки сверяются с MusicBrainz, iTunes и Cover Art Archive", "Для спорных обложек расходуется квота ИИ-ключей. Если она кончится, такие папки проверятся позже сами"],
        confirmLabel: "Проверить"
      })) return;
      await fetchApi("/scan/audit", "POST", {});
      state.auditWasRunning = true;
    }
    watchAudit();
  } catch (err) { showToast(`Не удалось: ${err.message}`, "error"); }
}

async function refreshStagingCount() {
  try { setStagingCount((await fetchApi("/health")).stats?.pendingStaging || 0); } catch { /* счётчик обновится при следующем открытии вкладки */ }
}

async function deleteTrackLyrics(trackId) {
  if (!trackId) return;
  const track = state.tracks.find(t => t.id === trackId) || state.selectedTrack;
  const titleName = track ? `«${track.artist || ""} — ${track.title || ""}»` : trackId;

  if (!await confirmDialog({
    title: "Удалить текст песни?",
    message: `Текст и файл .lrc будут удалены с диска для трека ${titleName}.`,
    confirmLabel: "Удалить",
    tone: "danger"
  })) {
    return;
  }

  try {
    await fetchApi("/lyrics/delete", "POST", { trackId });
    showToast("Текст удалён", "success");

    if (state.selectedTrack?.id === trackId) {
      Object.assign(state.selectedTrack, { activeLyrics: "", lyricsStatus: "none", activeSource: "" });
      applyTrackLyrics(state.selectedTrack, null, []);
      setEditorMode("karaoke");
      if (state.activeTab === "karaoke") loadLyricsList();
    }
    await loadTracks();
  } catch (err) {
    showToast(`Не удалось удалить: ${err.message}`, "error");
  }
}

async function auditSingleTrack(trackId) {
  try {
    await fetchApi("/scan/audit", "POST", { trackId });
    showToast("Проверка трека запущена в фоне — предложения появятся в «Исправлениях»", "info");
    watchAudit();
  } catch (err) {
    showToast(`Ошибка запуска проверки: ${err.message}`, "error");
  }
}

// -----------------------------------------------------------------------------
// 4. Караоке и LRC Плеер (Реальное аудио + Синхронизация + Громкость)
// -----------------------------------------------------------------------------
// Экран «Тексты» и плеер: lyrics.js

// -----------------------------------------------------------------------------
// 5. Staging-буфер рефакторинга: Side-by-Side обложки и чистый диф тегов
// -----------------------------------------------------------------------------
function stagingFieldLabel(field) {
  if (field.startsWith("custom:")) return field.slice(7);
  return METADATA_FIELDS.find(([key]) => key === field)?.[1] || field;
}

// Участники и внешние ID приходят списками: показываем только то, что в них изменилось.
function stagingValue(field, value, other) {
  if (!Array.isArray(value)) return value == null || value === "" || value === 0 || (typeof value === "object" && !value.value) ? "—"
    : typeof value === "boolean" ? (value ? "Да" : "Нет") : historyValueLabel(value);
  const same = new Set((Array.isArray(other) ? other : []).map(v => JSON.stringify(v)));
  const list = field === "credits" || field === "external_ids" ? value.filter(v => !same.has(JSON.stringify(v))) : value;
  const roles = { artist: "исполнитель", album_artist: "исполнитель альбома", composer: "композитор", lyricist: "автор текста", conductor: "дирижёр", performer: "исполнитель роли", producer: "продюсер", remixer: "ремиксер" };
  return list.map(v => field === "credits" ? `${v.name} (${roles[v.role] || v.role})` : field === "external_ids" ? `${v.type}: ${v.value}` : historyValueLabel(v)).join("; ") || "—";
}

// -----------------------------------------------------------------------------
// Выбор альтернативных вариантов обложек
// -----------------------------------------------------------------------------
window.selectedCovers = window.selectedCovers || {};
window.coverCandidatesCache = window.coverCandidatesCache || {};

async function toggleCoverCandidates(itemId, artist, album, path) {
  const container = document.getElementById(`candidates-container-${itemId}`);
  if (!container) return;

  if (!container.classList.contains("hidden")) {
    container.classList.add("hidden");
    return;
  }

  container.classList.remove("hidden");
  if (container.children.length > 0) return;

  container.innerHTML = `<div style="grid-column: 1/-1; padding: 12px; color: var(--text-muted); font-size: 12px; text-align: center;">Поиск доступных обложек в Apple Music и Cover Art Archive...</div>`;

  try {
    const item = (state.stagingItems || []).find(it => it.id === itemId);
    let candidates = [];

    // Запрашиваем актуальные варианты обложек через /api/v1/covers/candidates
    const q = new URLSearchParams();
    if (artist) q.set("artist", artist);
    if (album) q.set("album", album);
    if (path) q.set("path", path);

    const resp = await fetchApi(`/covers/candidates?${q.toString()}`);
    if (resp && Array.isArray(resp.candidates) && resp.candidates.length > 0) {
      candidates = resp.candidates;
    }

    // Если кандидаты не найдены по запросу, но в предложении были альтернативы
    if (candidates.length === 0 && item && item.proposedJson) {
      try {
        const prop = JSON.parse(item.proposedJson);
        if (Array.isArray(prop.alternatives) && prop.alternatives.length > 0) {
          candidates = prop.alternatives;
        }
      } catch (e) {}
    }

    window.coverCandidatesCache[itemId] = candidates;

    if (!candidates || candidates.length === 0) {
      container.innerHTML = `<div style="grid-column: 1/-1; padding: 12px; color: var(--text-muted); font-size: 12px; text-align: center;">Других вариантов обложек не найдено.</div>`;
      return;
    }

    renderCoverCandidatesGrid(itemId, candidates, album, artist);

    const countBadge = document.getElementById(`cand-count-${itemId}`);
    if (countBadge) countBadge.innerText = `(${candidates.length})`;

  } catch (err) {
    container.innerHTML = `<div style="grid-column: 1/-1; padding: 12px; color: var(--accent-danger); font-size: 12px; text-align: center;">Ошибка поиска вариантов: ${escapeHtml(err.message)}</div>`;
  }
}

function renderCoverCandidatesGrid(itemId, candidates, defaultAlbum = "", defaultArtist = "") {
  const container = document.getElementById(`candidates-container-${itemId}`);
  if (!container) return;

  const item = (state.stagingItems || []).find(it => it.id === itemId);
  let activeUrl = window.selectedCovers[itemId];
  if (!activeUrl && item && item.proposedJson) {
    try {
      activeUrl = JSON.parse(item.proposedJson).coverUrl;
    } catch (e) {}
  }

  container.innerHTML = candidates.map((cand, idx) => {
    const isSel = cand.url === activeUrl;
    const resText = cand.width && cand.height ? `${cand.width}×${cand.height} px` : "размер неизвестен";
    const srcText = coverSourceName(cand.source);
    const title = cand.title || defaultAlbum || "Альбом";
    const artist = cand.artist || defaultArtist || "";

    return `
      <div class="cover-cand-card ${isSel ? 'active' : ''}" id="cand-card-${itemId}-${idx}">
        <div class="cover-cand-thumb-wrap" onclick="openCoverLightboxForCandidate(${itemId}, ${idx})" title="Нажмите для полноэкранного просмотра">
          <img src="${escapeHtml(cand.url)}" class="cover-cand-thumb" alt="Вариант" loading="lazy" />
          <span class="cover-cand-zoom-hint">Увеличить</span>
        </div>
        <div class="cover-cand-title" title="${escapeHtml(title)}">${escapeHtml(title)}</div>
        <div class="cover-cand-meta">${escapeHtml(artist)}</div>
        <div class="cover-cand-meta">${resText} · ${srcText}</div>
        <button class="btn btn-secondary cover-cand-btn" onclick="selectCoverCandidate(${itemId}, ${idx})">${isSel ? 'Выбрано' : 'Выбрать'}</button>
      </div>
    `;
  }).join("");
}

async function resolveCoverViaAI(itemId, folderPath) {
  const btn = document.getElementById(`btn-ai-resolve-${itemId}`);
  const origBtnText = btn ? btn.innerHTML : "Подобрать с ИИ";
  if (btn) {
    btn.disabled = true;
    btn.innerHTML = `<span class="spinner-inline"></span> Подбираем...`;
  }

  try {
    const res = await fetchApi("/covers/ai-resolve", "POST", {
      id: itemId,
      path: folderPath
    });

    if (!res.success || !res.decision) {
      throw new Error(res.error || "Не удалось получить решение AI");
    }

    const dec = res.decision;
    showToast(`ИИ определил альбом: ${dec.canonical_album}`, "success");

    // Обновляем бейдж AI в карточке
    let badge = document.getElementById(`ai-badge-${itemId}`);
    if (badge) {
badge.textContent = `Подобрано ИИ: «${dec.canonical_album}». ${dec.explanation || ""}`;
      badge.classList.remove("hidden");
    }

    // Если есть кандидаты обложек канонического альбома
    if (res.candidates && res.candidates.length > 0) {
      const best = res.candidates[0];
      if (!window.selectedCovers) window.selectedCovers = {};
      window.selectedCovers[itemId] = best.url;

      // Обновляем превью Станет
      const propImg = document.getElementById(`prop-cover-img-${itemId}`);
      if (propImg) {
        propImg.src = best.url;
      }
      const propMeta = document.getElementById(`prop-cover-meta-${itemId}`);
      if (propMeta) {
        propMeta.textContent = `${best.width}×${best.height} px · ${coverSourceName(best.source)} · ${dec.canonical_album}`;
      }

      // Кэшируем кандидатов для этого itemId
      if (!window.coverCandidatesCache) window.coverCandidatesCache = {};
      window.coverCandidatesCache[itemId] = res.candidates;

      // Перерендерим галерею вариантов, если контейнер открыт
      const candContainer = document.getElementById(`candidates-container-${itemId}`);
      if (candContainer && !candContainer.classList.contains("hidden")) {
        renderCoverCandidatesGrid(itemId, res.candidates, dec.canonical_album, dec.canonical_artist);
      }
      const countBadge = document.getElementById(`cand-count-${itemId}`);
      if (countBadge) countBadge.innerText = `(${res.candidates.length})`;
    } else {
      showToast("ИИ определил альбом, но обложек для него не нашлось", "info");
    }

    // Если на диске была обнаружена обложка, обновляем блок Было
    if (res.hasLocalCover) {
      const curImg = document.getElementById(`cur-cover-img-${itemId}`);
      const curEmpty = document.getElementById(`cur-empty-${itemId}`);
      const curMeta = document.getElementById(`cur-meta-${itemId}`);
      if (curEmpty) curEmpty.style.display = "none";
      if (curImg) {
        curImg.src = `/api/v1/covers/local?path=${encodeURIComponent(folderPath)}&t=${Date.now()}`;
        curImg.style.display = "block";
      }
      if (curMeta) {
        curMeta.textContent = res.localWidth ? `${res.localWidth}×${res.localHeight}` : "Есть";
      }
    }
  } catch (err) {
    console.error("Ошибка при анализе обложки через AI:", err);
    showToast(`Не удалось подобрать: ${err.message}`, "error");
  } finally {
    if (btn) {
      btn.disabled = false;
      btn.innerHTML = `Готово`;
      setTimeout(() => {
        if (btn) btn.innerHTML = origBtnText;
      }, 4000);
    }
  }
}

function openCoverLightboxForCandidate(itemId, candIndex) {
  openCoverLightbox(itemId, 2 + candIndex);
}

function selectCoverCandidate(itemId, candIndex) {
  const candidates = window.coverCandidatesCache[itemId];
  if (!candidates || !candidates[candIndex]) return;

  const cand = candidates[candIndex];
  window.selectedCovers[itemId] = cand.url;

  // Обновляем подсветку карточек вариантов
  candidates.forEach((_, idx) => {
    const el = document.getElementById(`cand-card-${itemId}-${idx}`);
    if (el) {
      if (idx === candIndex) {
        el.classList.add("active");
        const btn = el.querySelector(".cover-cand-btn");
        if (btn) btn.innerText = "Выбрано";
      } else {
        el.classList.remove("active");
        const btn = el.querySelector(".cover-cand-btn");
        if (btn) btn.innerText = "Выбрать";
      }
    }
  });

  // Мгновенно обновляем превью в карточке Staging
  const propImg = document.getElementById(`prop-cover-img-${itemId}`);
  if (propImg) propImg.src = cand.url;
  const propMeta = document.getElementById(`prop-cover-meta-${itemId}`);
  if (propMeta) {
    const resText = cand.width && cand.height ? `${cand.width}×${cand.height} px` : "размер неизвестен";
    const srcText = coverSourceName(cand.source);
    propMeta.innerText = `${resText} · ${srcText}`;
  }

  showToast(`Выбрана обложка: ${cand.title || "Альбом"}`, "info");
}

// -----------------------------------------------------------------------------
// Полноэкранный Lightbox для просмотра и перелистывания обложек
// -----------------------------------------------------------------------------
window.lightboxState = {
  slides: [],
  currentIndex: 0,
};

function openCoverLightbox(itemId, initialIndex) {
  const item = (state.stagingItems || []).find(it => it.id === itemId);
  if (!item) return;

  let curObj = {};
  let propObj = {};
  try { curObj = JSON.parse(item.currentJson || "{}"); } catch (e) {}
  try { propObj = JSON.parse(item.proposedJson || "{}"); } catch (e) {}

  const path = item.folderPath || item.targetId || "";
  const curSrc = curObj.existingFile
    ? `/api/v1/covers/local?path=${encodeURIComponent(curObj.existingFile)}`
    : (path ? `/api/v1/covers/local?path=${encodeURIComponent(path)}` : "");
  const curRes = curObj.width > 0 ? `${curObj.width}×${curObj.height} px` : "Локальный файл";

  const chosenUrl = window.selectedCovers[itemId] || propObj.coverUrl;
  const propRes = propObj.width > 0 ? `${propObj.width}×${propObj.height} px` : "размер неизвестен";
  const propSource = coverSourceName(propObj.source);

  const slides = [
    {
      type: "current",
      badgeTitle: "Сейчас",
      badgeClass: "badge-current",
      res: curRes,
      src: curSrc,
      tabTitle: "Сейчас",
    },
    {
      type: "proposed",
      badgeTitle: "Станет",
      badgeClass: "badge-proposed",
      res: `${propRes} · ${propSource}`,
      src: chosenUrl,
      tabTitle: "Станет",
    }
  ];

  // Добавляем ВСЕ найденные кандидаты в слайды, чтобы их можно было перелистывать!
  const candidates = window.coverCandidatesCache[itemId];
  if (candidates && candidates.length > 0) {
    candidates.forEach((cand, idx) => {
      slides.push({
        type: "candidate",
        badgeTitle: `Вариант ${idx + 1}: ${cand.title || 'Альбом'}`,
        badgeClass: "badge-proposed",
        res: `${cand.width}×${cand.height} px · ${coverSourceName(cand.source)}`,
        src: cand.url,
        tabTitle: `Вариант ${idx + 1}`,
      });
    });
  }

  window.lightboxState.slides = slides;
  window.lightboxState.currentIndex = Math.max(0, Math.min(initialIndex || 0, slides.length - 1));

  renderLightboxSlide();

  const modal = document.getElementById("modal-cover-lightbox");
  if (modal) {
    modal.classList.remove("hidden");
    modal.focus();
  }
}

function renderLightboxSlide() {
  const { slides, currentIndex } = window.lightboxState;
  if (!slides || slides.length === 0) return;

  const slide = slides[currentIndex];
  const typeBadge = document.getElementById("lightbox-badge-type");
  const resBadge = document.getElementById("lightbox-badge-res");
  const counter = document.getElementById("lightbox-counter");
  const img = document.getElementById("lightbox-img");
  const emptyState = document.getElementById("lightbox-empty-state");
  const tabsContainer = document.getElementById("lightbox-tabs");

  if (typeBadge) {
    typeBadge.innerText = slide.badgeTitle;
    typeBadge.className = `lightbox-badge ${slide.badgeClass || ''}`;
  }
  if (resBadge) resBadge.innerText = slide.res;
  if (counter) counter.innerText = `${currentIndex + 1} / ${slides.length}`;

  if (slide.src) {
    img.style.display = "block";
    img.src = slide.src;
    img.onerror = () => {
      img.style.display = "none";
      if (emptyState) emptyState.classList.remove("hidden");
    };
    img.onload = () => {
      if (emptyState) emptyState.classList.add("hidden");
      if (img.naturalWidth && img.naturalHeight && resBadge) {
        const parts = slide.res.split('·');
        const srcPart = parts.length > 1 ? ` · ${parts[1].trim()}` : '';
        resBadge.innerText = `${img.naturalWidth}×${img.naturalHeight} px${srcPart}`;
      }
    };
    if (emptyState) emptyState.classList.add("hidden");
  } else {
    img.style.display = "none";
    if (emptyState) emptyState.classList.remove("hidden");
  }

  // Обновляем нижние переключатели
  if (tabsContainer) {
    tabsContainer.innerHTML = slides.map((s, idx) => `
      <button class="lightbox-tab ${idx === currentIndex ? 'active' : ''}" onclick="setCoverLightboxIndex(${idx})">
        ${escapeHtml(s.tabTitle)}
      </button>
    `).join("");
  }
}

function nextCoverLightbox() {
  const { slides, currentIndex } = window.lightboxState;
  if (!slides || slides.length === 0) return;
  window.lightboxState.currentIndex = (currentIndex + 1) % slides.length;
  renderLightboxSlide();
}

function prevCoverLightbox() {
  const { slides, currentIndex } = window.lightboxState;
  if (!slides || slides.length === 0) return;
  window.lightboxState.currentIndex = (currentIndex - 1 + slides.length) % slides.length;
  renderLightboxSlide();
}

function setCoverLightboxIndex(idx) {
  const { slides } = window.lightboxState;
  if (!slides || idx < 0 || idx >= slides.length) return;
  window.lightboxState.currentIndex = idx;
  renderLightboxSlide();
}

function closeCoverLightbox() {
  const modal = document.getElementById("modal-cover-lightbox");
  if (modal) {
    modal.classList.add("hidden");
  }
}

function initCoverLightboxEvents() {
  document.getElementById("lightbox-btn-close")?.addEventListener("click", closeCoverLightbox);
  document.getElementById("lightbox-btn-next")?.addEventListener("click", nextCoverLightbox);
  document.getElementById("lightbox-btn-prev")?.addEventListener("click", prevCoverLightbox);
  document.getElementById("lightbox-nav-left")?.addEventListener("click", prevCoverLightbox);
  document.getElementById("lightbox-nav-right")?.addEventListener("click", nextCoverLightbox);

  const modal = document.getElementById("modal-cover-lightbox");
  modal?.addEventListener("click", (e) => {
    if (e.target === modal || e.target.classList?.contains("lightbox-container") || e.target.classList?.contains("lightbox-body")) {
      closeCoverLightbox();
    }
  });

  document.addEventListener("keydown", (e) => {
    if (!modal || modal.classList.contains("hidden")) return;
    if (e.key === "Escape") {
      closeCoverLightbox();
    } else if (e.key === "ArrowRight") {
      nextCoverLightbox();
    } else if (e.key === "ArrowLeft") {
      prevCoverLightbox();
    }
  });
}

async function resetFullDatabase() {
  const confirmed = await confirmDialog({
    title: "Удалить данные Studio?",
    message: "Отменить нельзя. Каталог сразу прочитается из Navidrome заново.",
    details: [
      "Исправления, история изменений и блокировки полей",
      "Все биографии, включая написанные вручную",
      "Очередь задач, найденные тексты и правки таймингов",
      "Музыка, файлы .lrc, ключи API, устройства и настройки останутся"
    ],
    confirmLabel: "Удалить данные",
    tone: "danger"
  });
  if (!confirmed) return;

  const btn = document.getElementById("btn-reset-db");
  const origText = btn ? btn.textContent : "Полный сброс БД";
  if (btn) {
    btn.disabled = true;
    btn.textContent = "Удаление...";
  }

  try {
    const res = await fetchApi("/db/reset", "POST", { keepKeys: true });
    showToast(`Данные удалены. Треков прочитано заново: ${res.syncedTracks || 0}`, "success");
    await loadStagingData();
    await loadLibraryData();
    await loadServiceStatus();
  } catch (err) {
    showToast(`Не удалось удалить данные: ${err.message}`, "error");
  } finally {
    if (btn) {
      btn.disabled = false;
      btn.textContent = origText;
    }
  }
}

// -----------------------------------------------------------------------------
// 6. Очередь фоновых задач (Jobs)
// -----------------------------------------------------------------------------
// Панель и страница «Задачи»: tasks.js

// -----------------------------------------------------------------------------
// 7. Пул API-ключей (AES-256-GCM)
// -----------------------------------------------------------------------------
// Ключи и «Начало работы»: settings.js

// -----------------------------------------------------------------------------
// 7.1 Трансляция на колонки через Music Assistant
// -----------------------------------------------------------------------------
function collectCastFormPayload(extra = {}) {
  const boxes = [...document.querySelectorAll("#cast-players-list input[type=checkbox]")];
  const tokenInput = document.getElementById("cast-token");
  const token = tokenInput?.value.trim() || "";
  return {
    url: document.getElementById("cast-url")?.value.trim() || "",
    provider: document.getElementById("cast-provider")?.value || "",
    // MA недоступен и список не построен — не теряем уже выбранные колонки
    players: boxes.length ? boxes.filter(b => b.checked).map(b => b.value) : (state.castPlayers || []),
    ...(token ? { token } : {}),
    ...extra
  };
}

function initCastForm() {
  document.getElementById("form-cast")?.addEventListener("submit", async (e) => {
    e.preventDefault();
    const payload = collectCastFormPayload();
    const btn = document.getElementById("btn-save-cast");
    if (btn) btn.disabled = true;
    const res = await loadCastSettings(payload);
    if (btn) btn.disabled = false;
    const tokenInput = document.getElementById("cast-token");
    if (res && tokenInput) tokenInput.value = "";
    if (res) {
      showToast(
        res.error ? "Сохранено, но Music Assistant не ответил" : "Сохранено",
        res.error ? "info" : "success"
      );
    }
  });

  document.getElementById("btn-clear-cast-token")?.addEventListener("click", async () => {
    if (!await confirmDialog({
      title: "Удалить токен Music Assistant?",
      message: "Сохранённый токен доступа будет удалён.",
      confirmLabel: "Удалить",
      tone: "danger"
    })) return;
    const tokenInput = document.getElementById("cast-token");
    if (tokenInput) tokenInput.value = "";
    const payload = collectCastFormPayload({ token: "", clearToken: true });
    const res = await loadCastSettings(payload);
    if (res) showToast("Токен Music Assistant удален", "info");
  });
}

function initNavidromeAccountForm() {
  const form = document.getElementById("form-navidrome-account");
  form?.addEventListener("submit", async (e) => {
    e.preventDefault();
    const btn = document.getElementById("btn-save-navidrome-account");
    if (btn) btn.disabled = true;
    const res = await loadNavidromeAccount({
      username: document.getElementById("navidrome-username")?.value.trim() || "",
      password: document.getElementById("navidrome-password")?.value || ""
    });
    if (btn) btn.disabled = false;
    if (res) showToast("Учётная запись Navidrome сохранена", "success");
  });
  document.getElementById("btn-clear-navidrome-account")?.addEventListener("click", async () => {
    if (!await confirmDialog({
      title: "Удалить учётную запись Navidrome?",
      message: "Сохранённые данные служебной учётной записи будут удалены.",
      confirmLabel: "Удалить",
      tone: "danger"
    })) return;
    const res = await loadNavidromeAccount({ clear: true });
    if (res) showToast("Учётная запись Navidrome удалена", "info");
  });
}

function accessMode() { return document.querySelector('input[name="access-mode"]:checked')?.value || ""; }

function syncAccessRows() {
  document.getElementById("access-users-row")?.classList.toggle("hidden", accessMode() !== "users");
  document.getElementById("access-web-row")?.classList.toggle("hidden", accessMode() !== "open");
}

function initPublicAccessForm() {
  const form = document.getElementById("form-public-access");
  form?.addEventListener("change", syncAccessRows);
  form?.addEventListener("submit", async (e) => {
    e.preventDefault();
    const mode = accessMode();
    const status = document.getElementById("public-access-status");
    const users = mode === "users" ? (document.getElementById("secure-only-users")?.value || "").split(",").map(s => s.trim()).filter(Boolean) : [];
    const web = mode === "open" && !!document.getElementById("public-access-navidrome-web")?.checked;
    if (!mode) return;
    if (mode === "users" && !users.length) {
      status.textContent = "Укажите хотя бы одно имя пользователя.";
      return;
    }
    const prev = state.publicAccess || {};
    const question = mode === "all" && !prev.secureOnly ? {
      title: "Принимать только защищённый вход?",
      message: "Через интернет перестанут работать сторонние клиенты, веб-интерфейс Navidrome и профили poisq, добавленные без QR.",
      confirmLabel: "Включить"
    } : mode === "open" && (prev.secureOnly || prev.secureOnlyUsers?.length) ? {
      title: "Разрешить обычный вход из интернета?",
      message: "Логины и пароли обычных клиентов будут видны CDN." + (web ? " Из интернета откроются и панель с собственным API Navidrome." : ""),
      confirmLabel: "Разрешить"
    } : web && !prev.navidromeWebOpen ? {
      title: "Открыть веб-интерфейс Navidrome?",
      message: "Панель и собственное API Navidrome станут доступны из интернета, в том числе через CDN.",
      confirmLabel: "Открыть"
    } : null;
    if (question && !await confirmDialog({ ...question, tone: "danger" })) return;
    const btn = document.getElementById("btn-save-access");
    btn.disabled = true;
    const res = await loadPublicAccess({ secureOnly: mode === "all", secureOnlyUsers: users, navidromeWebOpen: web });
    btn.disabled = false;
    if (res) showToast("Режим входа сохранён", "success");
  });
}

function initSecureTransportForm() {
  const origin = document.getElementById("secure-origin");
  const save = document.getElementById("btn-save-secure");
  origin?.addEventListener("input", syncSecureSave);
  document.getElementById("form-secure")?.addEventListener("submit", async (e) => {
    e.preventDefault();
    const current = state.secure || {};
    const next = origin.value.trim();
    if (current.enabled && next !== current.publicOrigin && state.secureDeviceCount > 0 && !await confirmDialog({
      title: "Сменить внешний адрес?",
      message: "Подключённые устройства останутся на прежнем адресе. Если он перестанет работать, подключите их заново по новому QR.",
      confirmLabel: "Сменить"
    })) return;
    save.disabled = true;
    const res = await loadSecureTransport({ enabled: true, publicOrigin: next });
    if (res) showToast(current.enabled ? "Адрес сохранён" : "Защищённое подключение включено", "success");
    else syncSecureSave();
  });

  document.getElementById("btn-copy-pairing")?.addEventListener("click", async () => {
    showToast(await copyText(state.secure?.pairingCode || "") ? "Код скопирован" : "Браузер не дал скопировать код", "info");
  });

  document.getElementById("btn-disable-secure")?.addEventListener("click", async (e) => {
    const btn = e.currentTarget;
    const access = state.publicAccess || {};
    const restricted = access.secureOnly || access.secureOnlyUsers?.length;
    if (!await confirmDialog({
      title: "Выключить защищённое подключение?",
      message: restricted
        ? "Включён режим «только защищённый вход»: через интернет не сможет войти никто, кого он касается. Обычный вход сам не откроется."
        : "Подключения по QR перестанут работать, пока вы не включите его снова.",
      confirmLabel: "Выключить",
      tone: "danger"
    })) return;
    btn.disabled = true;
    if (await loadSecureTransport({ enabled: false, publicOrigin: state.secure?.publicOrigin || "" })) showToast("Защищённое подключение выключено", "info");
    btn.disabled = false;
  });

  document.getElementById("btn-reset-secure-key")?.addEventListener("click", async (e) => {
    const btn = e.currentTarget;
    if (!await confirmDialog({
      title: "Сбросить ключ сервера?",
      message: "Прежний ключ и QR перестанут действовать сразу. Отменить нельзя.",
      details: [
        "Все устройства отключатся и потребуют новый QR и пароль",
        "Загрузки в приложении удалятся, когда вы войдёте заново",
        "Приложение предупредит о смене ключа: подтвердите её, сверив эмодзи",
        "Если могли утечь и пароли, смените их в Navidrome"
      ],
      confirmLabel: "Сбросить ключ",
      tone: "danger"
    })) return;
    btn.disabled = true;
    try {
      const res = await fetchApi("/secure-transport/reset", "POST", {});
      showToast(`Ключ сброшен. Отключено устройств: ${res.revoked || 0}`, "success");
    } catch (err) {
      showToast(`Не удалось: ${err.message}`, "error");
    }
    await Promise.all([loadSecureTransport(), loadSecureDevices()]);
    btn.disabled = false;
  });
}

// По http в домашней сети navigator.clipboard недоступен, поэтому есть запасной способ.
async function copyText(text) {
  try {
    await navigator.clipboard.writeText(text);
    return true;
  } catch (e) {
    const area = document.createElement("textarea");
    area.value = text;
    area.className = "sr-only";
    document.body.append(area);
    area.select();
    const ok = document.execCommand("copy");
    area.remove();
    return ok;
  }
}

function syncSecureSave() {
  const btn = document.getElementById("btn-save-secure");
  const value = document.getElementById("secure-origin")?.value.trim() || "";
  const st = state.secure || {};
  if (!btn) return;
  btn.textContent = st.enabled ? "Сохранить" : "Включить";
  btn.disabled = !value || (st.enabled && value === st.publicOrigin);
}

async function loadSecureTransport(payload = null) {
  const status = document.getElementById("secure-status");
  const badge = document.getElementById("secure-status-badge");
  if (!status) return null;
  let res;
  try {
    res = payload ? await fetchApi("/secure-transport", "POST", payload) : await fetchApi("/secure-transport");
  } catch (err) {
    status.textContent = `Не удалось: ${err.message}`;
    if (!payload) setBadge(badge, "danger", "Нет данных");
    return null;
  }
  state.secure = res;
  status.textContent = "";
  document.getElementById("secure-origin").value = res.publicOrigin || "";
  setBadge(badge, res.enabled ? "success" : "muted", res.enabled ? "Включён" : "Выключен");
  const showQR = !!(res.enabled && res.pairingCode);
  document.getElementById("secure-pairing").classList.toggle("hidden", !showQR);
  document.getElementById("secure-key-card").classList.toggle("hidden", !res.keysCreated);
  document.getElementById("secure-disable-row").classList.toggle("hidden", !res.enabled);
  // Новый адрес на каждую загрузку: QR меняется вместе с адресом и ключом.
  if (showQR) document.getElementById("secure-qr").src = `/api/v1/secure-transport/qr.svg?t=${Date.now()}`;
  else document.getElementById("secure-qr").removeAttribute("src");
  document.getElementById("secure-fingerprint").textContent = res.fingerprint || "";
  document.getElementById("secure-emoji").textContent = res.emoji || "";
  document.getElementById("secure-epoch").textContent = res.certificateExpiresAt
    ? `№ ${res.currentEpoch}, действует до ${new Date(res.certificateExpiresAt * 1000).toLocaleString("ru-RU", { day: "numeric", month: "long", hour: "2-digit", minute: "2-digit" })}` : "";
  syncSecureSave();
  syncAccessAvailability();
  syncSharing();
  return res;
}

function setBadge(el, kind, text) {
  if (!el) return;
  el.className = `badge badge-${kind}`;
  el.textContent = text;
}

// Закрыть обычный вход можно, только когда защищённый работает: иначе через интернет не войдёт никто.
function syncAccessAvailability() {
  document.querySelectorAll('input[name="access-mode"]').forEach(r => {
    r.disabled = r.value !== "open" && !state.secure?.enabled && !r.checked;
  });
  const access = state.publicAccess;
  if (!access || !state.secure) return;
  const badge = document.getElementById("public-access-badge");
  const n = access.secureOnlyUsers?.length || 0;
  if (!state.secure.enabled && (access.secureOnly || n)) setBadge(badge, "danger", "Вход закрыт");
  else if (access.secureOnly) setBadge(badge, "success", "Только защищённый");
  else if (n) setBadge(badge, "success", `Защищённый: ${n}`);
  else if (access.navidromeWebOpen) setBadge(badge, "danger", "Открыт и веб");
  else setBadge(badge, "muted", "Любые клиенты");
}

async function loadSecureDevices(payload = null) {
  const box = document.getElementById("secure-devices");
  if (!box) return null;
  let res;
  try {
    res = payload ? await fetchApi("/secure-transport/devices", "POST", payload) : await fetchApi("/secure-transport/devices");
  } catch (err) {
    if (payload) showToast(`Не удалось: ${err.message}`, "error");
    else box.textContent = `Не удалось: ${err.message}`;
    return null;
  }
  const devices = res.devices || [];
  state.secureDeviceCount = devices.length;
  setBadge(document.getElementById("secure-devices-badge"), "muted", String(devices.length));
  if (!devices.length) {
    box.textContent = "Пока ни одного. Подключите первое по QR.";
    return res;
  }
  const fmt = (v) => new Date(v).toLocaleString("ru-RU");
  box.innerHTML = devices.map(d => `
    <div class="settings-row">
      <div><strong>${escapeHtml(d.name)}</strong> · ${escapeHtml(d.username)}
        <span class="form-hint">Последний вход ${escapeHtml(fmt(d.lastUsedAt))} · подключено ${escapeHtml(fmt(d.createdAt))}</span></div>
      <button type="button" class="btn btn-secondary" data-revoke-device="${escapeHtml(d.id)}">Отозвать</button>
    </div>`).join("");
  box.querySelectorAll("[data-revoke-device]").forEach(btn => btn.addEventListener("click", async () => {
    const device = devices.find(d => d.id === btn.dataset.revokeDevice);
    if (!await confirmDialog({
      title: "Отозвать устройство?",
      message: `«${device?.name || ""}» (${device?.username || ""}) потеряет доступ, его сессии завершатся. Для повторного входа понадобится пароль.`,
      confirmLabel: "Отозвать",
      tone: "danger"
    })) return;
    btn.disabled = true;
    if (await loadSecureDevices({ id: btn.dataset.revokeDevice })) showToast("Устройство отозвано", "success");
    btn.disabled = false;
  }));
  return res;
}

function initSharingForm() {
  const send = document.getElementById("sharing-send");
  const save = document.getElementById("btn-save-sharing");
  const receive = document.getElementById("sharing-receive");
  send?.addEventListener("change", syncSharing);
  receive?.addEventListener("change", syncSharing);
  document.getElementById("form-sharing")?.addEventListener("submit", async (e) => {
    e.preventDefault();
    const prev = state.sharing || {};
    const blocked = document.getElementById("sharing-blocked").value.split(",").map(s => s.trim()).filter(Boolean);
    if (send.checked && !prev.send && !await confirmDialog({
      title: "Разрешить отправку музыки?",
      message: "Ничего не отправится само: каждый раз решает тот, кто делится.",
      details: [
        "Получатель узнает внешний адрес сервера",
        "Скопированную музыку отозвать нельзя",
        "За права на музыку отвечает тот, кто ею делится"
      ],
      confirmLabel: "Разрешить"
    })) return;
    if (!send.checked && prev.send && prev.open && !await confirmDialog({
      title: "Запретить отправку?",
      message: "Начатые передачи остановятся. Открытые раздачи останутся и заработают, если разрешить отправку снова.",
      confirmLabel: "Запретить",
      tone: "danger"
    })) return;
    if (receive.checked && !prev.receive && !await confirmDialog({
      title: "Разрешить приём музыки?",
      message: "Само ничего не добавится: каждый приём разрешает администратор в приложении.",
      details: [
        "Файлы придут с чужого сервера. poisq проверит их, но полной гарантии проверка не даёт",
        "Отправитель узнает внешний IP-адрес этого сервера",
        "Существующие файлы не изменятся"
      ],
      confirmLabel: "Разрешить"
    })) return;
    save.disabled = true;
    const res = await loadSharing({ send: send.checked, blocked, receive: receive.checked });
    syncSharing();
    if (res) showToast("Настройки обмена сохранены", "success");
  });
  document.getElementById("btn-check-sharing")?.addEventListener("click", checkSharingAddress);
  document.getElementById("btn-close-sharing")?.addEventListener("click", async (e) => {
    const btn = e.currentTarget;
    if (!await confirmDialog({
      title: "Остановить весь обмен?",
      message: "Приглашения перестанут действовать, начатые передачи и приём оборвутся. Отменить нельзя, но можно начать заново.",
      confirmLabel: "Остановить",
      tone: "danger"
    })) return;
    btn.disabled = true;
    try {
      applySharing(await fetchApi("/sharing/close-all", "POST", {}));
      showToast("Обмен остановлен", "success");
    } catch (err) {
      showToast(`Не удалось: ${err.message}`, "error");
      btn.disabled = false;
    }
  });
}

// Отправлять можно только через защищённое подключение; выключить отправку можно всегда.
function syncSharing() {
  const send = document.getElementById("sharing-send");
  const secure = !!state.secure?.enabled;
  send.disabled = !secure && !send.checked;
  const receive = document.getElementById("sharing-receive");
  const block = state.sharing?.receiveBlock;
  receive.disabled = !receive.checked && (!secure || !!block);
  document.getElementById("sharing-receive-hint").textContent = {
    root: "Недоступен: poisq работает от root. Задайте обычного пользователя в docker-compose.yml.",
    keys: "Недоступен: ключи poisq лежат в папке Navidrome. Вынесите их в отдельную папку.",
    ffprobe: "Недоступен: не найден ffprobe, без него полученные файлы не проверить."
  }[block] || (block ? "Недоступен на этом сервере." : "Просить может любой пользователь, добавляет музыку только администратор.");
  document.getElementById("btn-save-sharing").disabled = send.disabled && receive.disabled;
  document.getElementById("sharing-need-secure").classList.toggle("hidden", secure);
  document.getElementById("sharing-options").classList.toggle("hidden", !send.checked);
  document.getElementById("sharing-state").classList.toggle("hidden", !state.sharing?.send && !state.sharing?.receive && !state.sharing?.open && !state.sharing?.imports);
  document.getElementById("sharing-address-row").classList.toggle("hidden", !state.sharing?.send);
  const badge = document.getElementById("sharing-badge");
  if (!state.sharing) return;
  const { send: sends, receive: receives } = state.sharing;
  if ((sends || receives) && !secure) setBadge(badge, "danger", "Нет подключения");
  else setBadge(badge, sends || receives ? "success" : "muted", sends && receives ? "Разрешён" : sends ? "Только отправка" : receives ? "Только приём" : "Выключен");
}

function applySharing(res) {
  state.sharing = res;
  document.getElementById("sharing-send").checked = !!res.send;
  document.getElementById("sharing-blocked").value = (res.blocked || []).join(", ");
  document.getElementById("sharing-receive").checked = !!res.receive;
  document.getElementById("sharing-open").textContent = `Раздач: ${res.open || 0}, приёмов: ${res.imports || 0}`;
  document.getElementById("btn-close-sharing").disabled = !res.open && !res.imports;
  syncSharing();
}

async function loadSharing(payload = null) {
  const status = document.getElementById("sharing-status");
  if (!status) return null;
  const wasOn = !!state.sharing?.send;
  let res;
  try {
    res = payload ? await fetchApi("/sharing", "POST", payload) : await fetchApi("/sharing");
  } catch (err) {
    status.textContent = `Не удалось: ${err.message}`;
    if (!payload) setBadge(document.getElementById("sharing-badge"), "danger", "Нет данных");
    return null;
  }
  status.textContent = "";
  applySharing(res);
  const address = document.getElementById("sharing-address");
  if (res.send && !wasOn && payload) checkSharingAddress();
  else if (!address.textContent) address.textContent = "Получатель скачивает через него. Проверьте, что адрес ведёт на этот сервер.";
  return res;
}

async function checkSharingAddress() {
  const btn = document.getElementById("btn-check-sharing");
  const text = document.getElementById("sharing-address");
  btn.disabled = true;
  text.textContent = "Проверяю...";
  try {
    const { address } = await fetchApi("/sharing/address", "POST", {});
    text.textContent = {
      ready: "Работает: по нему отвечает этот сервер.",
      none: "Не задан. Укажите его в «Подключении приложения»."
    }[address] || "По нему не отвечает этот сервер. Проверьте домен и туннель. Пока адрес не заработает, поделиться не получится.";
  } catch (err) {
    text.textContent = `Не удалось проверить: ${err.message}`;
  }
  btn.disabled = false;
}

async function loadPublicAccess(payload = null) {
  const status = document.getElementById("public-access-status");
  if (!status) return null;
  let res;
  try {
    res = payload ? await fetchApi("/public-access", "POST", payload) : await fetchApi("/public-access");
  } catch (err) {
    status.textContent = `Не удалось: ${err.message}`;
    if (!payload) setBadge(document.getElementById("public-access-badge"), "danger", "Нет данных");
    return null;
  }
  state.publicAccess = res;
  status.textContent = "";
  const users = res.secureOnlyUsers || [];
  const mode = res.secureOnly ? "all" : users.length ? "users" : "open";
  document.querySelectorAll('input[name="access-mode"]').forEach(r => { r.checked = r.value === mode; });
  document.getElementById("secure-only-users").value = users.join(", ");
  document.getElementById("public-access-navidrome-web").checked = !!res.navidromeWebOpen;
  syncAccessRows();
  syncAccessAvailability();
  return res;
}

async function loadServiceStatus() {
  loadLayoutPanel();
  const set = (id, text) => { const el = document.getElementById(id); if (el) el.textContent = text; };
  try {
    const h = await fetchApi("/health");
    const st = h.stats || {};
    set("service-library", `${pluralRu(st.totalTracks || 0, "трек", "трека", "треков")} из Navidrome. Обновляется автоматически раз в несколько минут.${h.duplicates ? ` Повторов пропущено: ${h.duplicates} (тот же исполнитель, альбом, название и длительность).` : ""}`);
    set("service-queue", h.workerPaused
      ? `На паузе. Ждут: ${st.pendingJobs || 0}.`
      : st.pendingJobs ? `Работает. В очереди: ${st.pendingJobs}.` : "Задач нет.");
    set("service-aligner", !h.aligner?.configured ? "Не подключён. Это необязательный сервис точной расстановки таймингов."
      : h.aligner.ok ? "Подключён и отвечает." : `Не отвечает: ${h.aligner.error || "причина неизвестна"}`);
  } catch (err) {
    for (const id of ["service-library", "service-queue", "service-aligner"]) set(id, `Нет данных: ${err.message}`);
  }
}

async function loadNavidromeAccount(payload = null) {
  const status = document.getElementById("navidrome-account-status");
  const badge = document.getElementById("navidrome-account-badge");
  if (!status) return null;
  let res;
  try {
    res = payload ? await fetchApi("/navidrome/account", "POST", payload) : await fetchApi("/navidrome/account");
  } catch (err) {
    status.textContent = `Не удалось: ${err.message}`;
    return null;
  }
  status.textContent = "";
  document.getElementById("navidrome-password").value = "";
  document.getElementById("navidrome-username").value = res.username || "";
  document.getElementById("btn-clear-navidrome-account")?.classList.toggle("hidden", !res.configured);
  if (badge) {
    badge.className = res.configured ? "badge badge-success" : "badge badge-muted";
    badge.textContent = res.configured ? "Задана" : "Не задана";
  }
  return res;
}

async function loadCastSettings(payload = null) {
  const status = document.getElementById("cast-status");
  const statusBadge = document.getElementById("cast-status-badge");
  const tokenBadge = document.getElementById("cast-token-badge");
  const clearTokenBtn = document.getElementById("btn-clear-cast-token");
  const tokenInput = document.getElementById("cast-token");
  if (!status) return null;

  let res;
  try {
    res = payload ? await fetchApi("/cast", "POST", payload) : await fetchApi("/cast");
  } catch (err) {
    status.textContent = `Не удалось: ${err.message}`;
    if (statusBadge) {
      statusBadge.className = "badge badge-danger";
      statusBadge.textContent = "Ошибка";
    }
    return null;
  }

  const st = res.settings || {};
  state.castPlayers = st.players || [];
  document.getElementById("cast-url").value = st.url || "";

  if (tokenBadge) {
    if (res.hasToken) {
      tokenBadge.textContent = `Сохранён (${res.tokenMask || "••••"})`;
      tokenBadge.className = "cast-token-meta text-success";
    } else {
      tokenBadge.textContent = "Не задан";
      tokenBadge.className = "cast-token-meta text-muted";
    }
  }
  if (clearTokenBtn) {
    clearTokenBtn.classList.toggle("hidden", !res.hasToken);
  }
  if (tokenInput) {
    tokenInput.placeholder = res.hasToken
      ? "Новый токен заменит текущий"
      : "Вставьте долгосрочный токен";
  }

  const sel = document.getElementById("cast-provider");
  const providers = res.providers || [];
  let options = `<option value="">— выберите источник —</option>` +
    providers.map(p => `<option value="${escapeHtml(p.instance_id)}">${escapeHtml(p.name || p.instance_id)}</option>`).join("");
  if (st.provider && !providers.some(p => p.instance_id === st.provider)) {
    options += `<option value="${escapeHtml(st.provider)}">${escapeHtml(st.provider)} (не найден)</option>`;
  }
  sel.innerHTML = options;
  sel.value = st.provider || "";

  const list = document.getElementById("cast-players-list");
  const enabled = new Set(state.castPlayers);
  const players = res.players || [];
  list.innerHTML = players.length
    ? players.map(p => `
        <label class="cast-player">
          <input type="checkbox" value="${escapeHtml(p.player_id)}" ${enabled.has(p.player_id) ? "checked" : ""} />
          <span>${escapeHtml(p.name || p.player_id)}</span>
          ${p.available ? "" : `<span class="text-muted">(недоступна)</span>`}
        </label>`).join("")
    : "Колонки появятся после подключения к Music Assistant.";

  if (!st.url) {
    status.textContent = "Укажите адрес сервера и токен доступа Music Assistant.";
    if (statusBadge) {
      statusBadge.className = "badge badge-muted";
      statusBadge.textContent = "Не настроен";
    }
  } else if (!res.hasToken) {
    status.textContent = "Укажите токен доступа Music Assistant и нажмите «Проверить и сохранить».";
    if (statusBadge) {
      statusBadge.className = "badge badge-warning";
      statusBadge.textContent = "Нет токена";
    }
  } else if (res.error) {
    status.textContent = `Music Assistant: ${res.error}`;
    if (statusBadge) {
      statusBadge.className = "badge badge-warning";
      statusBadge.textContent = "Нет связи";
    }
  } else if (!st.provider) {
    status.textContent = "Выберите источник музыки и колонки, затем сохраните настройки.";
    if (statusBadge) {
      statusBadge.className = "badge badge-warning";
      statusBadge.textContent = "Выберите источник";
    }
  } else {
    status.textContent = `Подключено к Music Assistant. Активных колонок в приложении: ${state.castPlayers.length}.`;
    if (statusBadge) {
      statusBadge.className = "badge badge-success";
      statusBadge.textContent = "Подключено";
    }
  }
  return res;
}

async function syncNavidrome() {
  const btn = document.getElementById("btn-sync-navidrome");
  const oldText = btn ? btn.textContent : "";
  if (btn) {
    btn.disabled = true;
    btn.textContent = "Обновление...";
  }

  try {
    const res = await fetchApi("/scan/sync", "POST");
    showToast(`Каталог обновлён: ${pluralRu(res.syncedTracks || 0, "трек", "трека", "треков")}${res.duplicates ? `. Повторов пропущено: ${res.duplicates}` : ""}`, "success");
    await loadLibraryData();
    await loadServiceStatus();
  } catch (err) {
    showToast(`Не удалось обновить каталог: ${err.message}`, "error");
  } finally {
    if (btn) {
      btn.disabled = false;
      btn.textContent = oldText;
    }
  }
}
