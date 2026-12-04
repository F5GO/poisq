/*
 * poisq Studio — «Задачи».
 *
 * Что делает этот код и для чего он нужен:
 * Кнопка в шапке показывает, сколько всего делается в фоне, её панель — что именно, с ходом и остановкой.
 * Страница /lyrics/queue — полный список задач по текстам.
 */

const JOB_VIEWS = [["active", "В работе"], ["problems", "Не получилось"], ["done", "Готово"]];
const JOB_TITLES = { tournament: "Найти текст", whisper_karaoke: "Создать тайминги", full_pipeline: "Текст и тайминги", ai_consensus: "Сверить текст с ИИ" };

const tasks = { data: null, timer: null, view: "active", jobs: [], counts: {}, statuses: {}, stages: {}, logs: {}, expanded: new Set(), generation: 0, jobsTimer: null };

// ---------- Панель в шапке ----------

async function pollTasks() {
  clearTimeout(tasks.timer);
  try {
    tasks.data = await fetchApi("/tasks");
    renderTasksButton();
    if (!document.getElementById("tasks-panel").classList.contains("hidden")) renderTasksPanel();
  } catch { /* нет связи: прежнее состояние лучше пустого */ }
  clearTimeout(tasks.timer);
  const open = !document.getElementById("tasks-panel").classList.contains("hidden");
  tasks.timer = setTimeout(pollTasks, document.hidden ? 30000 : open ? 2000 : taskCount() ? 5000 : 15000);
}

function taskCount() {
  const d = tasks.data || {};
  return (d.lyrics?.active || 0) + (d.audit?.running ? 1 : 0) + (d.fixes?.running ? 1 : 0) + (d.loudness?.running ? 1 : 0) + (d.biographies?.active || 0);
}

function renderTasksButton() {
  const n = taskCount();
  const count = document.getElementById("tasks-count");
  count.textContent = n.toLocaleString("ru-RU");
  count.classList.toggle("hidden", !n);
  document.getElementById("btn-tasks").setAttribute("aria-label", n ? `Задачи: ${n}` : "Задачи: сейчас ничего не делается");
}

function renderTasksPanel() {
  const d = tasks.data;
  const body = document.getElementById("tasks-body");
  if (!d) { body.innerHTML = `<p class="form-hint">Загрузка...</p>`; return; }
  const bar = (done, total) => total ? `<progress max="${total}" value="${done}"></progress>` : "";
  const row = (title, text, progress, buttons) => `<li><div class="task-text"><strong>${title}</strong><span>${text}</span>${progress}</div><div class="task-buttons">${buttons}</div></li>`;
  const btn = (action, label) => `<button type="button" class="btn btn-secondary" data-task="${action}">${label}</button>`;
  const rows = [];
  const l = d.lyrics || {};
  if (l.active || l.paused) {
    const cur = l.current;
    const what = l.paused ? "На паузе" : cur ? `${escapeHtml([cur.artist, cur.title].filter(Boolean).join(" — ") || cur.trackId)}: ${escapeHtml((JOB_STAGES[cur.stage] || JOB_TITLES[cur.jobType] || "выполняется").toLowerCase())}` : l.waiting === l.active ? "Ждут восстановления лимита ИИ" : "Ждут очереди";
    rows.push(row("Тексты", `${what}. В работе: ${l.active}`, "", btn(l.paused ? "resume-lyrics" : "pause-lyrics", l.paused ? "Продолжить" : "Приостановить") + `<a class="btn btn-secondary" href="/lyrics/queue">Открыть</a>`));
  }
  if (d.fixes?.running) rows.push(row("Исправления", `${FIX_ACTIONS[d.fixes.action].running}: ${d.fixes.done} из ${d.fixes.total}`, bar(d.fixes.done, d.fixes.total), btn("stop-fixes", "Остановить") + `<a class="btn btn-secondary" href="/fixes">Открыть</a>`));
  if (d.audit?.running || d.audit?.deferred) rows.push(row("Проверка медиатеки", escapeHtml(auditStatusText(d.audit)), d.audit.running ? bar(d.audit.done, d.audit.total) : "", btn("stop-audit", d.audit.running ? "Остановить" : "Отменить отложенное") + `<a class="btn btn-secondary" href="/fixes">Открыть</a>`));
  if (d.loudness?.running) rows.push(row("Громкость", `Измерено ${d.loudness.done} из ${d.loudness.total}`, bar(d.loudness.done, d.loudness.total), ""));
  if (d.biographies?.active) rows.push(row("Биографии", d.biographies.current ? `Собирается: ${escapeHtml(d.biographies.current)}. В работе: ${d.biographies.active}` : `Ждут очереди: ${d.biographies.active}`, "", `<a class="btn btn-secondary" href="${d.biographies.current ? escapeHtml(artistURL(d.biographies.current, "bio")) : "/library?view=artists"}">Открыть</a>`));
  const html = rows.length ? `<ul class="task-list">${rows.join("")}</ul>` : `<p class="form-hint">Сейчас ничего не делается.</p>`;
  const tail = l.failed ? `<p class="form-hint task-tail"><a href="/lyrics/queue?view=problems">Не получилось: ${l.failed}</a></p>` : "";
  if (body.dataset.html !== html + tail) { body.innerHTML = html + tail; body.dataset.html = html + tail; }
}

function toggleTasksPanel(open) {
  const panel = document.getElementById("tasks-panel"), btn = document.getElementById("btn-tasks");
  const on = open ?? panel.classList.contains("hidden");
  panel.classList.toggle("hidden", !on);
  btn.setAttribute("aria-expanded", String(on));
  if (on) { renderTasksPanel(); pollTasks(); }
}

async function onTaskClick(e) {
  if (e.target.closest("a")) return toggleTasksPanel(false);
  const btn = e.target.closest("[data-task]");
  if (!btn) return;
  btn.disabled = true;
  try {
    const action = btn.dataset.task;
    if (action === "stop-fixes") await fetchApi("/staging/batch", "DELETE");
    else if (action === "stop-audit") await fetchApi("/scan/audit", "DELETE");
    else await fetchApi("/jobs", "POST", { paused: action === "pause-lyrics" });
    if (state.activeTab === "jobs") loadJobsData();
  } catch (err) {
    showToast(`Не удалось: ${err.message}`, "error");
  }
  await pollTasks();
}

function initTasks() {
  document.getElementById("btn-tasks").addEventListener("click", () => toggleTasksPanel());
  document.getElementById("tasks-body").addEventListener("click", onTaskClick);
  document.addEventListener("click", e => { if (!e.target.closest("#tasks-panel, #btn-tasks") && document.contains(e.target)) toggleTasksPanel(false); });
  document.addEventListener("keydown", e => {
    if (e.key !== "Escape" || document.getElementById("tasks-panel").classList.contains("hidden")) return;
    toggleTasksPanel(false);
    document.getElementById("btn-tasks").focus();
  });
  document.addEventListener("visibilitychange", () => { if (!document.hidden) pollTasks(); });
  document.getElementById("jobs-list").addEventListener("click", onJobClick);
  document.getElementById("jobs-tools").addEventListener("click", onJobsToolClick);
  document.getElementById("btn-toggle-worker-pause").addEventListener("click", toggleWorkerPause);
  pollTasks();
}

// ---------- Страница задач ----------

function openJobs() {
  const view = new URLSearchParams(location.search).get("view");
  const next = JOB_VIEWS.some(([k]) => k === view) ? view : "active";
  if (next !== tasks.view) { tasks.expanded.clear(); tasks.jobs = []; tasks.loaded = false; }
  tasks.view = next;
  return loadJobsData();
}

async function loadJobsData(append = false) {
  if (state.activeTab !== "jobs") return;
  clearTimeout(tasks.jobsTimer);
  const generation = ++tasks.generation;
  try {
    const p = new URLSearchParams({ view: tasks.view, offset: append ? tasks.jobs.length : 0 });
    if (tasks.expanded.size) p.set("logs", [...tasks.expanded].slice(0, 100).join(","));
    const res = await fetchApi(`/jobs?${p}`);
    if (generation !== tasks.generation) return;
    const known = new Set(append ? tasks.jobs.map(j => j.id) : []);
    // Автообновление перечитывает первую страницу, догруженный хвост остаётся.
    const fresh = res.jobs || [], ids = new Set(fresh.map(j => j.id));
    tasks.jobs = append ? tasks.jobs.concat(fresh.filter(j => !known.has(j.id))) : fresh.concat(tasks.jobs.slice(100).filter(j => !ids.has(j.id))).slice(0, res.counts?.[tasks.view] ?? undefined);
    Object.assign(tasks, { counts: res.counts || {}, statuses: res.statuses || {}, stages: { ...tasks.stages, ...res.stages }, logs: res.jobLogs || {}, loaded: true });
    state.workerPaused = Boolean(res.paused);
    renderJobs();
  } catch (err) {
    if (generation !== tasks.generation) return;
    if (!tasks.loaded) document.getElementById("jobs-list").innerHTML = `<div class="cell-empty text-red">Не удалось загрузить задачи: ${escapeHtml(err.message)}</div>`;
  }
  if (state.activeTab === "jobs") tasks.jobsTimer = setTimeout(loadJobsData, document.hidden ? 15000 : 2500);
}

function renderJobs() {
  document.getElementById("jobs-views").innerHTML = JOB_VIEWS.map(([k, l]) => `<a class="seg-btn ${k === tasks.view ? "active" : ""}" ${k === tasks.view ? `aria-current="true"` : ""} href="/lyrics/queue${k === "active" ? "" : `?view=${k}`}">${l} <span class="mono">${(tasks.counts[k] || 0).toLocaleString("ru-RU")}</span></a>`).join("");
  const pause = document.getElementById("btn-toggle-worker-pause");
  pause.textContent = state.workerPaused ? "Продолжить" : "Приостановить";
  pause.className = `btn ${state.workerPaused ? "btn-primary" : "btn-secondary"}`;
  document.getElementById("queue-state").textContent = state.workerPaused ? "Работа приостановлена, пока вы её не продолжите." : "Список обновляется сам, страницу можно закрыть.";
  const tool = (action, label) => `<button type="button" class="btn btn-secondary" data-jobs="${action}">${label}</button>`;
  const waiting = (tasks.statuses.pending || 0) + (tasks.statuses.waiting_quota || 0) + (tasks.statuses.paused || 0);
  const tools = tasks.view === "active" && waiting ? tool("cancel-pending", `Отменить ожидающие (${waiting})`)
    : tasks.view === "problems" && tasks.statuses.failed ? tool("retry-problems", `Повторить неудавшиеся (${tasks.statuses.failed})`)
    : tasks.view === "done" && tasks.counts.done ? tool("clear-done", "Очистить историю") : "";
  const toolsBox = document.getElementById("jobs-tools");
  if (toolsBox.dataset.html !== tools) { toolsBox.innerHTML = tools; toolsBox.dataset.html = tools; }

  const box = document.getElementById("jobs-list");
  const focus = document.activeElement?.closest("[data-job]") && { id: document.activeElement.closest("[data-job]").dataset.job, act: document.activeElement.dataset.act };
  const html = tasks.jobs.length ? tasks.jobs.map(jobHtml).join("") + (tasks.jobs.length < (tasks.counts[tasks.view] || 0) ? `<button type="button" class="btn btn-secondary load-more" data-act="more">Показать ещё</button>` : "")
    : `<div class="cell-empty">${{ active: "Сейчас ничего не делается. Задачи появляются, когда вы ищете тексты или создаёте тайминги.", problems: "Неудач нет.", done: "Завершённых задач пока нет." }[tasks.view]}</div>`;
  if (box.dataset.html === html) return;
  box.innerHTML = html;
  box.dataset.html = html;
  if (focus) box.querySelector(`[data-job="${focus.id}"] [data-act="${focus.act}"]`)?.focus({ preventScroll: true });
}

function jobWhen(unix) {
  return unix ? new Date(unix * 1000).toLocaleString("ru-RU", { day: "numeric", month: "short", hour: "2-digit", minute: "2-digit" }) : "—";
}

function jobHtml(j) {
  const name = [j.artist, j.title].filter(Boolean).join(" — ");
  const open = tasks.expanded.has(j.id);
  const btn = (act, label, title) => `<button type="button" class="btn btn-secondary" data-act="${act}" title="${title}">${label}</button>`;
  const buttons = {
    running: btn("pause", "Пауза", "Остановить и оставить в списке") + btn("delete", "Отменить", "Остановить и убрать из списка"),
    paused: btn("resume", "Продолжить", "Вернуть в очередь") + btn("delete", "Отменить", "Убрать из списка"),
    done: "", failed: btn("retry", "Повторить", "Поставить в очередь заново") + btn("delete", "Убрать", "Убрать из списка"),
    not_found: btn("retry", "Искать ещё раз", "Поставить в очередь заново") + btn("delete", "Убрать", "Убрать из списка")
  }[j.status] ?? (btn("pause", "Пауза", "Не начинать, пока не продолжите") + btn("delete", "Отменить", "Убрать из списка"));
  return `<article class="job-item ${j.status}" data-job="${j.id}">
    <div class="job-main">
      <div class="job-name">${name ? `<a href="${escapeHtml(lyricsURLFor(j.trackId))}">${escapeHtml(name)}</a>` : "Трек удалён из медиатеки"}</div>
      <div class="job-state">${j.status === "running" ? `<span class="spinner-small" aria-hidden="true"></span>` : ""}<span>${JOB_TITLES[j.jobType] || "Задача"} · ${escapeHtml(jobText(j, tasks.stages[j.id]))}</span></div>
    </div>
    <div class="job-when form-hint">${j.status === "done" || tasks.view === "problems" ? `${jobWhen(j.updatedAt)}` : `Создана ${jobWhen(j.createdAt)}`}</div>
    <div class="job-buttons">${buttons}<button type="button" class="btn btn-secondary" data-act="log" aria-expanded="${open}">${open ? "Скрыть журнал" : "Журнал"}</button></div>
    ${open ? `<div class="job-log mono">${(tasks.logs[j.id] || []).map(l => `<div>${escapeHtml(l)}</div>`).join("") || `<div>${escapeHtml(j.errorLog || "Журнал хранится до перезапуска poisq, записей для этой задачи нет.")}</div>`}<div>Файл: ${escapeHtml(j.filePath || "—")} · попыток: ${j.attemptCount}</div></div>` : ""}
  </article>`;
}

function lyricsURLFor(trackId) { return `/lyrics/${encodeURIComponent(trackId)}`; }

async function onJobClick(e) {
  const act = e.target.closest("[data-act]");
  if (!act) return;
  if (act.dataset.act === "more") { act.disabled = true; return loadJobsData(true); }
  const id = Number(act.closest("[data-job]").dataset.job);
  if (act.dataset.act === "log") {
    if (tasks.expanded.has(id)) tasks.expanded.delete(id); else tasks.expanded.add(id);
    return loadJobsData();
  }
  act.disabled = true;
  try {
    // Повтор продолжает с сохранённого распознавания, если оно есть: лимит Groq тратится только раз.
    await fetchApi("/jobs/action", "POST", { id, action: act.dataset.act, stage: "resume" });
  } catch (err) {
    showToast(`Не удалось: ${err.message}`, "error");
  }
  await Promise.all([loadJobsData(), pollTasks()]);
}

async function onJobsToolClick(e) {
  const action = e.target.closest("[data-jobs]")?.dataset.jobs;
  if (!action) return;
  const ask = {
    "cancel-pending": { title: "Отменить ожидающие задачи?", message: "Вместе с ними снимутся задачи на паузе. Задача, которая выполняется сейчас, продолжится. Найденные тексты останутся.", confirmLabel: "Отменить задачи", cancelLabel: "Оставить", tone: "danger" },
    "clear-done": { title: "Очистить историю?", message: "Уберутся только записи о завершённых задачах, тексты останутся.", confirmLabel: "Очистить" }
  }[action];
  if (ask && !await confirmDialog(ask)) return;
  try {
    const res = await fetchApi("/jobs/action", "POST", { action });
    showToast(`${{ "cancel-pending": "Отменено", "retry-problems": "Снова в очереди", "clear-done": "Убрано" }[action]}: ${res.count}`, "success");
    tasks.jobs = [];
  } catch (err) {
    showToast(`Не удалось: ${err.message}`, "error");
  }
  await Promise.all([loadJobsData(), pollTasks()]);
}

async function toggleWorkerPause() {
  try {
    const res = await fetchApi("/jobs", "POST", { paused: !state.workerPaused });
    state.workerPaused = Boolean(res.paused);
    renderJobs();
    pollTasks();
  } catch (err) {
    showToast(`Не удалось: ${err.message}`, "error");
  }
}
