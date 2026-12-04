/*
 * poisq Studio — сервисы с ключами и «Начало работы».
 *
 * Что делает этот код и для чего он нужен:
 * Показывает, что открывает каждый ключ и чего без него не будет, и ведёт нового пользователя по четырём шагам.
 */

const SERVICES = [
  { id: "groq", name: "Groq", gives: "Тайминги по звуку, биографии, подбор обложек, проверка текстов", without: "Тайминги не создать, остальное с ИИ берёт на себя Gemini, если он подключён", url: "https://console.groq.com/keys", main: true },
  { id: "gemini", name: "Google Gemini", gives: "Запасной ИИ, когда лимит Groq исчерпан", without: "При исчерпанном лимите Groq задачи подождут его восстановления", url: "https://aistudio.google.com/apikey" },
  { id: "yandex", name: "Яндекс Музыка", gives: "Больше текстов с таймингами и русских биографий. Нужен OAuth-токен аккаунта с Плюсом", without: "Тексты ищутся в LRCLIB, NetEase и Genius" },
  { id: "tavily", name: "Tavily", gives: "Поиск источников для биографий в интернете", without: "Биографии собираются только по музыкальным каталогам", url: "https://app.tavily.com" },
  { id: "lastfm", name: "Last.fm", gives: "Ещё один источник биографий", without: "Обойдёмся другими каталогами", url: "https://www.last.fm/api/account/create" },
  { id: "discogs", name: "Discogs", gives: "Ещё один источник биографий", without: "Обойдёмся другими каталогами", url: "https://www.discogs.com/settings/developers" },
  { id: "acoustid", name: "AcoustID: ключ приложения", gives: "Распознавание треков без тегов по звуку", without: "Треки без тегов останутся неизвестными", url: "https://acoustid.org/new-application" },
  { id: "acoustid_user", name: "AcoustID: ключ пользователя", gives: "Личный ключ AcoustID. С 1 января 2027 года поиск по звуку без него не работает", without: "До 2027 года хватает ключа приложения", url: "https://acoustid.org/api-key" }
];

// Отдельная карточка: согласие на отправку отпечатков и состояние fpcalc. Треки распознаются только по кнопке у трека.
async function loadAcousticPanel() {
  const box = document.getElementById("acoustic-panel");
  if (!box) return;
  let st;
  try { st = (await fetchApi("/acoustic")).status; } catch (err) {
    box.innerHTML = `<div class="cell-empty text-red">Не удалось узнать состояние распознавания: ${escapeHtml(err.message)}</div>`;
    return;
  }
  const c = st.counts || {};
  const badge = !st.available ? `<span class="badge badge-danger">Нет fpcalc</span>` : !st.enabled ? `<span class="badge badge-muted">Выключено</span>`
    : !st.hasAppKey ? `<span class="badge badge-muted">Нужен ключ</span>` : `<span class="badge badge-success">Включено</span>`;
  box.innerHTML = `<article class="cast-card service-card">
    <div class="cast-card-header"><div><h2 class="cast-section-title cast-title-inline">Распознавание по звуку</h2>
      <p class="panel-desc">Трек без тегов можно определить по акустическому отпечатку кнопкой «Распознать по звуку» у трека или в «Исправлениях». Найденные теги приходят в «Исправления».</p>
      <p class="form-hint">В AcoustID уходят только отпечаток звука и длительность: без имён файлов, путей и тегов.</p></div>${badge}</div>
    ${st.available ? `<label class="metadata-checkbox"><input type="checkbox" id="acoustic-enabled" ${st.enabled ? "checked" : ""}> Разрешить отправку отпечатков в AcoustID</label>`
      : `<p class="form-hint text-red">${escapeHtml(st.reason || "fpcalc недоступен")}</p>`}
    <p class="form-hint">${st.chromaprintVersion ? `Chromaprint ${escapeHtml(st.chromaprintVersion)}. ` : ""}Распознано: ${c.matched || 0}, сомнительных: ${c.low_score || 0}, не найдено: ${c.not_found || 0}${c.error ? `, с ошибкой: ${c.error}` : ""}.</p>
  </article>`;
  document.getElementById("acoustic-enabled")?.addEventListener("change", async e => {
    e.target.disabled = true;
    try {
      await fetchApi("/acoustic", "PUT", { enabled: e.target.checked });
      showToast(e.target.checked ? "Распознавание по звуку включено" : "Распознавание по звуку выключено", "success");
    } catch (err) {
      showToast(`Не удалось: ${err.message}`, "error");
    }
    await loadAcousticPanel();
  });
}

// Корень медиатеки: где лежат папки исполнителей. Сюда раскладываются файлы «Исполнитель/Альбом/трек».
async function loadLayoutPanel() {
  const box = document.getElementById("layout-panel");
  if (!box) return;
  let roots;
  try { roots = (await fetchApi("/layout")).roots || []; } catch (err) {
    box.innerHTML = `<div class="cell-empty text-red">Не удалось узнать корень медиатеки: ${escapeHtml(err.message)}</div>`;
    return;
  }
  box.innerHTML = `<article class="cast-card">
    <div class="cast-card-header"><div><h2 class="cast-section-title cast-title-inline">Корень медиатеки</h2>
      <p class="panel-desc">Здесь лежат папки исполнителей. Файлы не на своём месте Studio предлагает перенести в «Исполнитель/Альбом/трек» — в «Исправлениях», раздел «Расположение». Без вашего подтверждения ничего не переносится.</p></div></div>
    ${roots.length ? roots.map(r => `<div class="settings-row layout-root" data-library="${escapeHtml(r.library)}">
      <div><strong class="mono">${escapeHtml(r.root || r.library)}</strong>
        <span class="form-hint">${r.problem ? `<span class="text-red">${escapeHtml(r.problem)}</span>` : `${r.override ? "Задан вручную" : "Определён автоматически"} · ${pluralRu(r.tracks || 0, "трек", "трека", "треков")}`}${r.library !== r.root ? ` · библиотека Navidrome: <span class="mono">${escapeHtml(r.library)}</span>` : ""}${r.copyTrees?.length ? ` · копии не трогаются: ${r.copyTrees.map(c => `<span class="mono">${escapeHtml(c.split("/").pop())}</span>`).join(", ")}` : ""}</span></div>
      <div class="service-actions">${r.override ? `<button type="button" class="btn btn-secondary" data-layout-reset>Определять автоматически</button>` : ""}<button type="button" class="btn btn-secondary" data-layout-edit>Изменить</button></div>
    </div>`).join("") : `<p class="form-hint">Библиотеки Navidrome ещё не найдены: обновите каталог музыки.</p>`}
  </article>`;
  const save = async (library, root) => {
    try {
      await fetchApi("/layout", "PUT", { library, root });
      showToast(root ? "Корень медиатеки сохранён" : "Корень медиатеки определяется автоматически", "success");
    } catch (err) {
      showToast(`Не удалось: ${err.message}`, "error");
    }
    loadLayoutPanel();
  };
  box.querySelectorAll("[data-layout-reset]").forEach(btn => btn.addEventListener("click", () => save(btn.closest("[data-library]").dataset.library, "")));
  box.querySelectorAll("[data-layout-edit]").forEach(btn => btn.addEventListener("click", () => {
    const row = btn.closest("[data-library]"), library = row.dataset.library;
    const current = roots.find(r => r.library === library);
    row.innerHTML = `<form class="settings-row-form" data-layout-form>
      <label class="form-hint" for="layout-root-input">Папка, в которой лежат папки исполнителей</label>
      <input id="layout-root-input" class="form-input mono" name="root" maxlength="4096" value="${escapeHtml(current?.root || library)}">
      <div class="service-actions"><button type="button" class="btn btn-secondary" data-layout-cancel>Отмена</button><button type="submit" class="btn btn-primary">Сохранить</button></div>
    </form>`;
    const form = row.querySelector("form");
    form.querySelector("input").focus();
    form.querySelector("[data-layout-cancel]").addEventListener("click", loadLayoutPanel);
    form.addEventListener("submit", e => { e.preventDefault(); save(library, form.root.value.trim()); });
  }));
}

function keyStatus(k) {
  if (k.status === "cooldown") return `Отдыхает${k.cooldownUntil ? ` до ${formatResumeTime(k.cooldownUntil)}` : ""}`;
  if (k.status === "exhausted_daily") return `Лимит исчерпан${k.cooldownUntil ? ` до ${formatResumeTime(k.cooldownUntil)}` : ""}`;
  if (k.status === "invalid") return "Сервис не принял ключ";
  if (k.status === "decrypt_error") return "Не расшифрован: проверьте POISQ_SECRET_KEY";
  return "Работает";
}

function keyBroken(k) { return k.status === "invalid" || k.status === "decrypt_error"; }

async function loadKeysData() {
  const box = document.getElementById("services-list");
  try {
    state.keys = (await fetchApi("/keys")).keys || [];
  } catch (err) {
    box.innerHTML = `<div class="cell-empty text-red">Не удалось загрузить ключи: ${escapeHtml(err.message)}</div>`;
    return;
  }
  box.innerHTML = SERVICES.map(s => {
    const keys = state.keys.filter(k => k.provider === s.id);
    const ok = keys.some(k => !keyBroken(k));
    const badge = !keys.length ? `<span class="badge badge-muted">${s.main ? "Нужен ключ" : "Не подключён"}</span>` : ok ? `<span class="badge badge-success">Подключён</span>` : `<span class="badge badge-danger">Ключ не работает</span>`;
    return `<article class="cast-card service-card" data-service="${s.id}">
      <div class="cast-card-header"><div><h2 class="cast-section-title cast-title-inline">${s.name}${s.main ? "" : ` <span class="form-hint">необязательно</span>`}</h2>
        <p class="panel-desc">${s.gives}.</p>${keys.length ? "" : `<p class="form-hint">Без ключа: ${s.without}.</p>`}</div>${badge}</div>
      ${keys.map(k => `<div class="settings-row"><div><strong>${escapeHtml(k.label || "Ключ")}</strong> <span class="mono form-hint-inline">${escapeHtml(k.keyMask)}</span>
        <span class="form-hint ${keyBroken(k) ? "text-red" : ""}">${keyStatus(k)}. Запросов: ${k.successCount || 0}${k.errorCount ? `, с ошибкой: ${k.errorCount}` : ""}</span></div>
        <button type="button" class="btn btn-secondary" data-key-delete="${k.id}">Удалить</button></div>`).join("")}
      <div class="service-actions"><button type="button" class="btn ${!keys.length && s.main ? "btn-primary" : "btn-secondary"}" data-key-add="${s.id}">${keys.length ? "Добавить ещё ключ" : "Добавить ключ"}</button>
        ${s.url ? `<a href="${s.url}" target="_blank" rel="noopener noreferrer">Где взять ключ</a>` : ""}</div>
    </article>`;
  }).join("");
  loadAcousticPanel();
}

function openKeyModal(provider) {
  const modal = document.getElementById("modal-add-key");
  state.keyOpener = document.activeElement;
  document.getElementById("form-add-key").reset();
  document.getElementById("key-error").textContent = "";
  document.getElementById("key-provider").value = provider;
  modal.classList.remove("hidden");
  document.getElementById("key-secret").focus();
}

function closeKeyModal() {
  document.getElementById("modal-add-key").classList.add("hidden");
  document.getElementById("form-add-key").reset();
  if (document.contains(state.keyOpener)) state.keyOpener?.focus();
}

function initKeyModal() {
  const modal = document.getElementById("modal-add-key"), form = document.getElementById("form-add-key");
  const provider = document.getElementById("key-provider");
  provider.innerHTML = SERVICES.map(s => `<option value="${s.id}">${s.name}</option>`).join("");
  document.getElementById("services-list").addEventListener("click", e => {
    const add = e.target.closest("[data-key-add]"), del = e.target.closest("[data-key-delete]");
    if (add) openKeyModal(add.dataset.keyAdd);
    if (del) deleteKey(Number(del.dataset.keyDelete));
  });
  for (const id of ["btn-close-key-modal", "btn-cancel-key"]) document.getElementById(id).addEventListener("click", closeKeyModal);
  modal.addEventListener("mousedown", e => { if (e.target === modal) closeKeyModal(); });
  modal.addEventListener("keydown", e => {
    if (e.key === "Escape") return closeKeyModal();
    if (e.key !== "Tab") return;
    const items = [...modal.querySelectorAll("button, input, select")].filter(el => !el.disabled);
    const edge = e.shiftKey ? items[0] : items.at(-1);
    if (document.activeElement === edge) { e.preventDefault(); (e.shiftKey ? items.at(-1) : items[0]).focus(); }
  });
  form.addEventListener("submit", async e => {
    e.preventDefault();
    const error = document.getElementById("key-error"), submit = document.getElementById("btn-submit-key");
    const apiKey = document.getElementById("key-secret").value.trim();
    if (!apiKey) { error.textContent = "Вставьте ключ."; return; }
    error.textContent = "";
    submit.disabled = true;
    submit.textContent = "Проверяется...";
    try {
      const res = await fetchApi("/keys", "POST", { provider: provider.value, label: document.getElementById("key-label").value.trim(), apiKey });
      closeKeyModal();
      showToast(res.checked ? "Ключ проверен и сохранён" : "Ключ сохранён. Проверить его сразу не удалось, он проверится при первом использовании.", "success");
      await loadKeysData();
      pollAILimits();
      pollTasks();
    } catch (err) {
      error.textContent = err.message;
    } finally {
      submit.disabled = false;
      submit.textContent = "Сохранить ключ";
    }
  });
}

async function deleteKey(id) {
  if (!await confirmDialog({ title: "Удалить ключ?", message: "Studio перестанет им пользоваться. Сам ключ в сервисе останется действующим.", confirmLabel: "Удалить", tone: "danger" })) return;
  try {
    await fetchApi(`/keys?id=${id}`, "DELETE");
    showToast("Ключ удалён", "info");
    await loadKeysData();
    pollAILimits();
  } catch (err) {
    showToast(`Не удалось удалить ключ: ${err.message}`, "error");
  }
}

// ---------- Начало работы ----------

async function loadSetup() {
  try { state.setup = await fetchApi("/setup"); } catch { return; } // без связи экран медиатеки сам покажет ошибку
  renderSetup();
}

function setupSteps(s) {
  const groq = s.services?.groq || {}, ai = groq.working || s.services?.gemini?.working;
  return [
    { done: s.tracks > 0, title: s.tracks > 0 ? `Музыка найдена: ${pluralRu(s.tracks, "трек", "трека", "треков")}` : s.catalogOk ? "Музыка загружается из Navidrome" : "Navidrome не отдаёт каталог",
      text: s.tracks > 0 ? "Каталог обновляется сам." : s.catalogOk ? "Первый раз это занимает до нескольких минут." : "Проверьте, что папка данных Navidrome подключена к poisq (NAVIDROME_DB_PATH) и он хотя бы раз просканировал музыку.",
      action: s.tracks > 0 ? "" : `<button type="button" class="btn btn-secondary" data-setup="sync">Проверить сейчас</button>` },
    { done: ai, optional: true, title: groq.configured && !groq.working ? "Ключ Groq не работает" : "Ключ ИИ", text: ai ? "Тайминги, биографии и обложки доступны." : "Нужен для таймингов, биографий и спорных обложек. Тексты и теги работают и без него.",
      action: ai ? "" : `<a class="btn btn-secondary" href="/settings/keys">Добавить ключ</a>` },
    { done: s.devices > 0, optional: true, title: s.devices > 0 ? "Приложение подключено" : "Подключить приложение", text: s.devices > 0 ? `Устройств: ${s.devices}.` : s.secureEnabled ? "Отсканируйте QR в приложении poisq." : "Чтобы слушать музыку с телефона через защищённое соединение.",
      action: s.devices > 0 ? "" : `<a class="btn btn-secondary" href="/settings/access">Подключить</a>` },
    { done: s.audited, title: "Проверить медиатеку", text: s.audited ? "Найденное ждёт в «Исправлениях»." : state.audit?.running ? "Проверка идёт, найденное появится в «Исправлениях»." : "Studio найдёт сломанные названия, неверные теги и недостающие обложки. Файлы не изменятся без вашего подтверждения.",
      action: s.audited ? `<a class="btn btn-secondary" href="/fixes">Открыть исправления</a>` : s.tracks > 0 && !state.audit?.running ? `<button type="button" class="btn btn-secondary" data-setup="audit">Проверить</button>` : "" }
  ];
}

function renderSetup() {
  const box = document.getElementById("setup-card"), s = state.setup;
  const on = Boolean(s?.show) && state.activeTab === "library" && !libraryKind();
  box.classList.toggle("hidden", !on);
  if (!on) return;
  const steps = setupSteps(s), next = steps.findIndex(x => !x.done);
  const html = `<div class="setup-head"><h2>Начало работы</h2><button type="button" class="btn btn-secondary" data-setup="hide">${next < 0 ? "Готово" : "Скрыть"}</button></div>
    <ol class="setup-steps">${steps.map((x, i) => `<li class="${x.done ? "done" : i === next ? "current" : ""}"><span class="setup-mark" aria-hidden="true">${x.done ? "✓" : i + 1}</span>
      <div><strong>${escapeHtml(x.title)}</strong>${x.optional && !x.done ? ` <span class="form-hint-inline">можно пропустить</span>` : ""}<span class="sr-only">${x.done ? " (сделано)" : ""}</span><p class="form-hint">${escapeHtml(x.text)}</p></div>${x.action}</li>`).join("")}</ol>`;
  if (box.dataset.html !== html) { box.innerHTML = html; box.dataset.html = html; }
}

async function onSetupClick(e) {
  const btn = e.target.closest("[data-setup]");
  if (!btn) return;
  btn.disabled = true;
  try {
    if (btn.dataset.setup === "hide") {
      state.setup = await fetchApi("/setup", "POST", { show: false });
      renderSetup();
      showToast("Вернуть можно в «Настройки → Система»", "info");
    } else if (btn.dataset.setup === "sync") {
      const res = await fetchApi("/scan/sync", "POST", null, 300000);
      showToast(res.syncedTracks ? `Найдено: ${pluralRu(res.syncedTracks, "трек", "трека", "треков")}` : "Музыка пока не найдена", res.syncedTracks ? "success" : "info");
      await loadLibraryData();
    } else {
      await toggleLibraryAudit();
      await loadSetup();
    }
  } catch (err) {
    showToast(`Не удалось: ${err.message}`, "error");
  } finally {
    btn.disabled = false;
  }
}

function initSetup() {
  document.getElementById("setup-card").addEventListener("click", onSetupClick);
  document.getElementById("btn-clear-lyrics").addEventListener("click", clearAllLyrics);
  document.getElementById("btn-show-setup").addEventListener("click", async () => {
    try {
      state.setup = await fetchApi("/setup", "POST", { show: true });
      navigate("/library");
    } catch (err) { showToast(`Не удалось: ${err.message}`, "error"); }
  });
}

// Очистка текстов: удаляет найденное Studio, собственные .lrc пользователя не трогает.
async function clearAllLyrics() {
  if (!await confirmDialog({
    title: "Очистить все тексты песен?",
    message: "Тексты, которые нашла или сохранила Studio, удалятся у всех треков. Найти их можно будет заново.",
    details: [
      "Удалятся файлы .lrc, записанные Studio, — тексты пропадут и в приложениях",
      "Остановятся поиск и создание таймингов",
      "Ваши собственные .lrc и .lrc, изменённые после записи, останутся"
    ],
    confirmLabel: "Очистить тексты",
    tone: "danger"
  })) return;
  const button = document.getElementById("btn-clear-lyrics");
  button.disabled = true;
  try {
    const res = await fetchApi("/lyrics/clear-all", "POST", {});
    const kept = res.lrcKept ? ` Оставлено изменённых .lrc: ${res.lrcKept}.` : "";
    showToast(`Тексты очищены: ${pluralRu(res.cleared?.tracks || 0, "трек", "трека", "треков")}, удалено .lrc: ${res.lrcDeleted || 0}.${kept}`, "success");
  } catch (err) {
    showToast(`Не удалось очистить тексты: ${err.message}`, "error");
  } finally {
    button.disabled = false;
  }
}
