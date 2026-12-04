/*
 * poisq Studio — «Исправления».
 *
 * Что делает этот код и для чего он нужен:
 * Показывает предложения, сгруппированные по альбомам: одинаковая правка у многих треков занимает одну строку.
 * Фильтры живут в адресе, действия над многими исправлениями выполняет сервер в фоне, здесь виден их ход.
 */

const FIX_VIEWS = ["pending", "applied", "ignored"];
const FIX_CATEGORIES = [["", "Все"], ["encoding", "Кодировка"], ["tags", "Теги"], ["covers", "Обложки"], ["manual", "Ваши правки"], ["files", "Громкость и NFO"], ["layout", "Расположение"]];
const FIX_SURE = [["", "Любые"], ["yes", "Надёжные"], ["check", "Требуют проверки"]];
const FIX_TITLES = {
  mojibake: "Исправить кодировку", musicbrainz: "Теги из MusicBrainz", artist_canonical: "Имя исполнителя", acoustid_match: "Распознано по звуку", unidentified: "Трек не распознан",
  manual: "Ваша правка", audio_gain: "Громкость (ReplayGain)", cover: "Обложка альбома", artwork: "Изображение", nfo_export: "Файл NFO", file_move: "Переместить в папку альбома"
};
const LOUDNESS_FIELDS = { "custom:REPLAYGAIN_TRACK_GAIN": "Усиление трека", "custom:REPLAYGAIN_TRACK_PEAK": "Пик трека", "custom:REPLAYGAIN_ALBUM_GAIN": "Усиление альбома", "custom:REPLAYGAIN_ALBUM_PEAK": "Пик альбома" };
const AUTO_FIXES = ["mojibake", "musicbrainz", "artist_canonical", "cover", "acoustid_match"];
const SURE_CONFIDENCE = 90;

const fixes = { view: "pending", category: "", sure: "", track: "", groups: [], next: "", counts: null, cursor: "", batches: {}, selected: new Set(), all: false, key: "", batch: null, pollTimer: null, seenGeneration: null, openRows: new Set() };

function readFixesURL() {
  const p = new URLSearchParams(location.search);
  const pick = (name, allowed) => allowed.includes(p.get(name)) ? p.get(name) : allowed[0];
  fixes.view = pick("view", FIX_VIEWS);
  fixes.category = pick("type", FIX_CATEGORIES.map(c => c[0]));
  fixes.sure = pick("sure", FIX_SURE.map(c => c[0]));
  fixes.track = p.get("track") || "";
}

function fixesURL(changes = {}) {
  const cur = { view: fixes.view, type: fixes.category, sure: fixes.sure, track: fixes.track, ...changes };
  const p = new URLSearchParams();
  for (const [k, v] of Object.entries(cur)) if (v && !(k === "view" && v === "pending")) p.set(k, v);
  const query = p.toString();
  return query ? `/fixes?${query}` : "/fixes";
}

function fixesGrouped() { return fixes.view !== "applied"; }

function fixesKey() { return JSON.stringify([fixes.view, fixes.category, fixes.sure, fixes.track]); }

// Список: ожидающие и отклонённые идут группами по альбомам, применённые пачками по времени.
async function loadStagingData(append = false) {
  const container = document.getElementById("staging-cards-container");
  const generation = ++state.stagingGeneration;
  const key = fixesKey();
  if (key !== fixes.key) { fixes.selected.clear(); fixes.all = false; fixes.openRows.clear(); container.innerHTML = `<div class="cell-empty">Загрузка...</div>`; }
  renderFixControls();
  try {
    if (fixesGrouped()) {
      const p = new URLSearchParams({ status: fixes.view, group: 1, category: fixes.category, sure: fixes.sure, trackId: fixes.track });
      if (append) p.set("after", fixes.next);
      const [res, acoustic] = await Promise.all([
        fetchApi(`/staging?${p}`, "GET", null, 60000),
        fetchApi("/acoustic").catch(() => null) // нужно, чтобы показать у нераспознанных треков верную кнопку
      ]);
      if (generation !== state.stagingGeneration) return; // открыли другой раздел
      fixes.acoustic = acoustic?.status || null;
      fixes.groups = (append ? fixes.groups : []).concat(res.groups || []);
      fixes.next = res.next || "";
      fixes.counts = res.counts;
      if (fixes.view === "pending" && !fixes.category && !fixes.sure && !fixes.track) setStagingCount(res.counts.total);
    } else {
      const res = await fetchApi(`/staging?status=applied&limit=100${append && fixes.cursor ? `&cursor=${encodeURIComponent(fixes.cursor)}` : ""}`, "GET", null, 60000);
      if (generation !== state.stagingGeneration) return;
      state.stagingItems = (append ? state.stagingItems : []).concat(res.items || []);
      fixes.cursor = res.nextCursor || "";
      fixes.batches = { ...(append ? fixes.batches : {}), ...(res.batches || {}) };
    }
  } catch (err) {
    if (generation !== state.stagingGeneration) return;
    // Ошибка — не «исправлений нет»: показанное остаётся.
    if (append || fixes.key === key) return showToast(`Не удалось загрузить исправления: ${err.message}`, "error");
    fixes.groups = [];
    state.stagingItems = [];
    fixes.counts = null;
    container.innerHTML = `<div class="cell-empty text-red">Не удалось загрузить исправления: ${escapeHtml(err.message)}</div>`;
    return renderFixControls();
  }
  fixes.key = key;
  if (fixesGrouped()) state.stagingItems = fixes.groups.flatMap(g => g.items);
  const shown = new Set(state.stagingItems.map(i => i.id));
  for (const id of fixes.selected) if (!shown.has(id)) fixes.selected.delete(id);
  renderFixes();
  renderFixControls();
}

function renderFixControls() {
  document.querySelectorAll("#staging-view-selector .seg-btn").forEach(b => b.classList.toggle("active", b.dataset.view === fixes.view));
  const filters = document.getElementById("fix-filters");
  const counts = fixes.counts;
  const pill = (href, label, n, on) => `<a class="filter-pill ${on ? "active" : ""}" ${on ? `aria-current="true"` : ""} href="${escapeHtml(href)}">${label}${n == null ? "" : ` <span class="mono">${n.toLocaleString("ru-RU")}</span>`}</a>`;
  if (fixesGrouped()) {
    const cats = FIX_CATEGORIES.filter(([k]) => !k || k === fixes.category || counts?.categories?.[k]);
    const sum = counts ? Object.values(counts.categories).reduce((a, b) => a + b, 0) : null;
    const html = `${fixes.track ? `<div class="filter-pills"><a class="filter-pill active" href="${escapeHtml(fixesURL({ track: null }))}">Один трек ✕</a></div>` : ""}
      <div class="filter-pills" aria-label="Что исправить">${cats.map(([k, l]) => pill(fixesURL({ type: k }), l, k ? counts?.categories?.[k] ?? 0 : sum, fixes.category === k)).join("")}</div>
      ${fixes.view === "pending" && (fixes.sure || counts?.check) ? `<div class="filter-pills" aria-label="Надёжность">${FIX_SURE.map(([k, l]) => pill(fixesURL({ sure: k }), l, k ? counts?.[k === "yes" ? "sure" : "check"] : null, fixes.sure === k)).join("")}</div>` : ""}`;
    if (filters.dataset.html !== html) { filters.innerHTML = html; filters.dataset.html = html; }
  } else { filters.replaceChildren(); filters.dataset.html = ""; }

  const running = Boolean(fixes.batch?.running);
  const total = counts?.total || 0;
  const applicable = fixApplicableCount();
  const apply = document.getElementById("btn-apply-all-staging"), discard = document.getElementById("btn-discard-all-staging");
  const narrowed = fixes.category || fixes.sure || fixes.track;
  for (const btn of [apply, discard]) {
    btn.classList.toggle("hidden", fixes.view !== "pending" || !total);
    btn.disabled = running;
  }
  apply.classList.toggle("hidden", fixes.view !== "pending" || !applicable);
  apply.textContent = narrowed ? `Применить показанное (${applicable})` : `Применить все (${applicable})`;
  discard.textContent = narrowed ? `Отклонить показанное (${total})` : "Отклонить все";
  renderFixBar();
}

// Пометки «Трек не распознан» нечего применять: пачка их пропускает, поэтому в счётчик кнопки они не входят.
function fixApplicableCount() {
  const c = fixes.counts || {};
  return Math.max(0, (c.total || 0) - (c.unidentified || 0) - (fixes.category === "layout" ? 0 : c.moves || 0));
}

// ---------- Карточки ----------

function fixName(item) {
  return [item.trackArtist, item.trackTitle].filter(Boolean).join(" — ") || item.folderPath || item.targetId;
}

function fixNeedsCheck(item) {
  return AUTO_FIXES.includes(item.changeType) && item.confidence < SURE_CONFIDENCE;
}

// Изменения показываются по смыслу: каждый вид участника отдельной строкой, MusicBrainz — ссылкой без кодов,
// а сверху короткая сводка, что именно меняется.
const MB_ID_PAGES = { musicbrainz_release: "release", musicbrainz_release_group: "release-group", musicbrainz_artist: "artist", musicbrainz_recording: "recording", musicbrainz_release_track: "track" };
const CREDIT_LABELS = { artist: "Исполнитель песни", album_artist: "Исполнитель альбома", composer: "Композитор", lyricist: "Автор текста", conductor: "Дирижёр", performer: "Исполнитель роли", producer: "Продюсер", remixer: "Ремиксер" };

function creditNames(list, role) {
  return (Array.isArray(list) ? list : []).filter(v => v.role === role).map(v => v.name).join("; ");
}

function fixDisplayRows(changes) {
  const rows = [];
  for (const c of changes) {
    if (c.field === "credits") {
      const roles = [...new Set([...(c.before || []), ...(c.after || [])].map(v => v.role))]
        .sort((a, b) => Object.keys(CREDIT_LABELS).indexOf(a) - Object.keys(CREDIT_LABELS).indexOf(b));
      for (const role of roles) {
        const before = creditNames(c.before, role), after = creditNames(c.after, role);
        if (before !== after) rows.push({ label: CREDIT_LABELS[role] || role, before: before || "—", after: after || "—" });
      }
    } else if (c.field === "external_ids") {
      const ids = [...(c.after || []), ...(c.before || [])];
      const page = ["musicbrainz_release", "musicbrainz_recording", "musicbrainz_artist", "musicbrainz_release_group", "musicbrainz_release_track"]
        .map(type => ids.find(v => v.type === type)).find(Boolean);
      rows.push(page ? { kind: "mb", label: "MusicBrainz", page, removed: !(c.after || []).length }
        : { label: stagingFieldLabel(c.field), before: stagingValue(c.field, c.before, c.after), after: stagingValue(c.field, c.after, c.before) });
    } else if (LOUDNESS_FIELDS[c.field]) {
      rows.push({ kind: "gain", label: LOUDNESS_FIELDS[c.field], after: stagingValue(c.field, c.after, c.before) });
    } else {
      rows.push({ label: stagingFieldLabel(c.field), before: stagingValue(c.field, c.before, c.after), after: stagingValue(c.field, c.after, c.before) });
    }
  }
  // Смена одних заглавных букв почти ничего не меняет: такие строки тише, а в сводке собраны в одну.
  for (const r of rows) r.caseOnly = !r.kind && r.before !== r.after && r.before.toLocaleLowerCase("ru") === r.after.toLocaleLowerCase("ru");
  return [...rows.filter(r => !r.caseOnly), ...rows.filter(r => r.caseOnly)];
}

function fixSummaryHtml(rows) {
  const lower = text => text.charAt(0).toLocaleLowerCase("ru") + text.slice(1);
  const caseRows = rows.filter(r => r.caseOnly);
  const chips = [];
  for (const r of rows) {
    if (r.caseOnly || (r.kind === "gain" && chips.includes("Громкость"))) continue;
    chips.push(r.kind === "gain" ? "Громкость" : r.kind === "mb" ? "Ссылка на MusicBrainz" : r.label);
  }
  if (caseRows.length) chips.push(`Регистр букв: ${caseRows.map(r => lower(r.label)).join(", ")}`);
  return `<ul class="fix-summary" aria-label="Что меняется">${chips.map(c => `<li>${escapeHtml(c)}</li>`).join("")}</ul>`;
}

function fixRowChangeHtml(r) {
  if (r.kind === "mb") {
    const href = `https://musicbrainz.org/${MB_ID_PAGES[r.page.type]}/${encodeURIComponent(r.page.value)}`;
    return `<div><dt>${r.label}</dt><dd>${r.removed ? "ссылка убирается" : `<a href="${escapeHtml(href)}" target="_blank" rel="noopener noreferrer">Открыть в каталоге</a>`}</dd></div>`;
  }
  if (r.kind === "gain") return `<div><dt>${escapeHtml(r.label)}</dt><dd><span class="diff-val-new">${escapeHtml(r.after)}</span></dd></div>`;
  return `<div${r.caseOnly ? ' class="is-minor"' : ""}><dt>${escapeHtml(r.label)}</dt><dd><span class="diff-val-old">${escapeHtml(r.before)}</span> <span aria-label="станет">→</span> <span class="diff-val-new">${escapeHtml(r.after)}</span></dd></div>`;
}

function fixChangesHtml(changes) {
  const rows = fixDisplayRows(changes);
  return `${fixSummaryHtml(rows)}<dl class="fix-changes">${rows.map(fixRowChangeHtml).join("")}</dl>`;
}

function fixProposal(item) {
  try { return JSON.parse(item.proposedJson || "{}"); } catch { return {}; }
}

function fixTitle(item) {
  if (item.changeType !== "file_move") return FIX_TITLES[item.changeType] || "Исправление тегов";
  const p = fixProposal(item);
  return p.from && p.from === p.to ? "Переименовать файлы" : FIX_TITLES.file_move;
}

// Путь внутри медиатеки: корень раскладки не показываем.
function layoutRel(path, root) {
  const value = String(path || "");
  return root && value.startsWith(`${root}/`) ? value.slice(root.length + 1) : value;
}

const MAX_MOVE_LINES = 8;

function fileMoveBodyHtml(item) {
  const p = fixProposal(item), moves = Array.isArray(p.moves) ? p.moves : [], skipped = Array.isArray(p.skipped) ? p.skipped : [];
  const base = v => String(v || "").split("/").pop();
  const rename = p.from === p.to;
  const lines = moves.slice(0, MAX_MOVE_LINES).map(m => {
    const to = rename ? base(m.to) : layoutRel(m.to, p.to);
    return `<li><span class="diff-val-old mono">${escapeHtml(layoutRel(m.from, p.from))}</span> <span aria-label="станет">→</span> <span class="diff-val-new mono">${escapeHtml(to)}</span></li>`;
  }).join("");
  const rest = moves.length > MAX_MOVE_LINES ? `<li class="form-hint">и ещё ${pluralRu(moves.length - MAX_MOVE_LINES, "файл", "файла", "файлов")}</li>` : "";
  const where = rename ? `<p class="form-hint">Папка <span class="mono">${escapeHtml(layoutRel(p.from, p.root))}</span>. Имена получат номер и название трека.</p>`
    : `<p class="form-hint">Из <span class="mono">${escapeHtml(layoutRel(p.from, p.root) || "корня медиатеки")}</span> в <span class="mono">${escapeHtml(layoutRel(p.to, p.root))}</span>${p.whole ? ". Папка переедет целиком, со всеми обложками и текстами" : ""}. Файлы сначала копируются и сверяются, исходники удаляются после проверки.</p>`;
  const skip = skipped.length ? `<p class="form-hint">Не переносятся: ${skipped.slice(0, 3).map(sk => `${escapeHtml(base(sk.from))} (${escapeHtml(sk.reason)})`).join("; ")}${skipped.length > 3 ? ` и ещё ${skipped.length - 3}` : ""}.</p>` : "";
  return `${where}<ul class="fix-moves">${lines}${rest}</ul>${skip}`;
}

function fixBodyHtml(item) {
  if (item.changeType === "file_move") return fileMoveBodyHtml(item);
  if (item.changeType === "unidentified") return `<p class="form-hint">У трека нет тегов, поэтому сверять с MusicBrainz нечего. Его можно распознать по звуку или ввести теги вручную.</p>`;
  if (item.changes?.length) return fixChangesHtml(item.changes);
  if (item.changesError) return `<p class="form-hint">${escapeHtml(item.changesError)}</p>`;
  let prop = {};
  try { prop = JSON.parse(item.proposedJson || "{}"); } catch { /* показываем без имени файла */ }
  if (["nfo_export", "artwork", "cover"].includes(item.changeType)) {
    const file = String(prop.path || prop.fileName || "cover.jpg").split("/").pop();
    return `<p class="form-hint">${item.status === "applied" ? "Записан файл" : "Будет записан файл"} <span class="mono">${escapeHtml(file)}</span></p>`;
  }
  return `<p class="form-hint">Значения уже совпадают с файлом.</p>`;
}

// Одинаковые изменения у нескольких треков показываются один раз.
function fixRows(items) {
  const rows = new Map();
  for (const item of items) {
    const same = item.scope === "track" && item.changes?.length && item.status === "pending";
    const key = same ? JSON.stringify([item.changeType, fixNeedsCheck(item), item.changes]) : `#${item.id}`;
    if (!rows.has(key)) rows.set(key, []);
    rows.get(key).push(item);
  }
  return [...rows.values()];
}

function fixTrackLink(item) {
  return item.scope === "track" ? `<a href="${escapeHtml(trackURL(item.targetId))}">${escapeHtml(item.trackTitle || item.targetId)}</a>` : "";
}

function fixRowHtml(items) {
  const first = items[0], ids = items.map(i => i.id);
  const checked = fixes.all || ids.every(id => fixes.selected.has(id));
  const label = `${fixTitle(first)}: ${items.length > 1 ? pluralRu(items.length, "трек", "трека", "треков") : fixName(first)}`;
  const many = items.length > 1;
  const open = fixes.openRows.has(first.id);
  const buttons = first.changeType === "unidentified" && fixes.view === "pending" ? unidentifiedButtons(first) : {
    pending: `<button type="button" class="btn btn-secondary" data-fix-do="ignore">Отклонить</button><button type="button" class="btn btn-secondary" data-fix-do="apply">${first.changeType === "file_move" ? (fixProposal(first).from === fixProposal(first).to ? "Переименовать" : "Переместить") : "Применить"}</button>`,
    ignored: `<button type="button" class="btn btn-secondary" data-fix-do="restore">Вернуть</button>`,
    applied: `<button type="button" class="btn btn-secondary" data-fix-do="undo">Отменить</button>`
  }[fixes.view];
  return `<div class="fix-row ${checked ? "selected" : ""}" data-ids="${ids.join(",")}">
    <label class="fix-check"><input type="checkbox" data-fix-check ${checked ? "checked" : ""} aria-label="Отметить: ${escapeHtml(label)}"></label>
    <div class="fix-main">
      <div class="fix-title"><strong>${escapeHtml(fixTitle(first))}</strong>
        ${fixNeedsCheck(first) && fixes.view === "pending" ? `<span class="fix-warn">Проверьте</span>` : ""}
        ${many ? `<button type="button" class="fix-more" data-fix-open aria-expanded="${open}">${pluralRu(items.length, "трек", "трека", "треков")} ${open ? "▾" : "▸"}</button>` : `<span class="fix-track">${fixTrackLink(first)}</span>`}</div>
      ${first.changeType === "cover" && fixes.view === "pending" ? renderCoverFix(first) : fixBodyHtml(first)}
      ${many ? `<ul class="fix-tracks ${open ? "" : "hidden"}">${items.map(i => `<li>${fixTrackLink(i)}</li>`).join("")}</ul>` : ""}
    </div>
    <div class="fix-buttons">${buttons}</div>
  </div>`;
}

// У нераспознанного трека применять нечего: вместо «Применить» и «Отклонить» — распознавание по звуку.
function unidentifiedButtons(item) {
  const a = fixes.acoustic, tags = `<a class="btn btn-secondary" href="${escapeHtml(trackURL(item.targetId, "tags"))}">Ввести теги</a>`;
  if (!a?.available || !a.enabled || !a.hasAppKey) return `${tags}<a class="btn btn-secondary" href="/settings/keys" title="Распознавание по звуку выключено или нет ключа AcoustID">Настроить распознавание</a>`;
  return `${tags}<button type="button" class="btn btn-primary" data-fix-identify="${escapeHtml(item.targetId)}">Распознать по звуку</button>`;
}

async function identifyFix(btn) {
  btn.disabled = true;
  btn.textContent = "Слушаю...";
  try {
    const res = await fetchApi("/acoustic/identify", "POST", { trackId: btn.dataset.fixIdentify }, 150000);
    const messages = { matched: ["Трек распознан: найденные теги ждут решения", "success"], low_score: ["Совпадение неуверенное: варианты в карточке трека", "info"], not_found: ["AcoustID не знает этот трек. Теги можно ввести вручную", "info"] };
    const [text, tone] = messages[res.status] || ["Готово", "info"];
    showToast(text, tone);
    if (res.status === "low_score") return navigate(trackURL(btn.dataset.fixIdentify));
    await loadStagingData();
  } catch (err) {
    showToast(`Не удалось: ${err.message}`, "error");
    btn.disabled = false;
    btn.textContent = "Распознать по звуку";
  }
}

// Заглушки Navidrome вместо пустых тегов не показываются как имя альбома или исполнителя.
const PLACEHOLDER_TAG = /^(\[unknown( artist| album)?\]|unknown( artist| album)?|<unknown>)$/i;

function fixGroupHtml(sourceGroup) {
  const clean = v => PLACEHOLDER_TAG.test(String(v || "").trim()) ? "" : v;
  const g = { ...sourceGroup, album: clean(sourceGroup.album), artist: clean(sourceGroup.artist) };
  const ids = g.items.map(i => i.id);
  const n = ids.filter(id => fixes.all || fixes.selected.has(id)).length;
  const first = g.items.find(i => i.scope === "track");
  const onlyUnknown = g.items.every(i => i.changeType === "unidentified") && g.total === g.items.length;
  const name = g.album || g.folder.split("/").pop() || "Без папки";
  const track = { album: g.album, artist: g.artist, albumArtist: g.artist, folderPath: g.folder, id: first?.targetId };
  return `<section class="fix-group" data-folder="${escapeHtml(g.folder)}" aria-label="${escapeHtml(name)}">
    <header class="fix-group-head">
      <label class="fix-check"><input type="checkbox" data-fix-group ${n && n === ids.length ? "checked" : ""} data-some="${n > 0 && n < ids.length}" aria-label="Отметить все исправления альбома «${escapeHtml(name)}»"></label>
      ${entityCover(coverURL(track))}
      <div class="fix-group-name">${g.album ? `<a href="${escapeHtml(albumURL(track))}"><strong>${escapeHtml(name)}</strong></a>` : `<strong title="${escapeHtml(g.folder)}">${escapeHtml(name)}</strong>`}
        <span class="form-hint">${escapeHtml([g.artist, onlyUnknown ? pluralRu(g.total, "нераспознанный трек", "нераспознанных трека", "нераспознанных треков") : pluralRu(g.total, "исправление", "исправления", "исправлений")].filter(Boolean).join(" · "))}</span></div>
      <div class="fix-buttons">${fixes.view === "pending" ? (onlyUnknown ? "" : `<button type="button" class="btn btn-secondary" data-fix-group-do="ignore">Отклонить все</button><button type="button" class="btn btn-primary" data-fix-group-do="apply">Применить все</button>`) : `<button type="button" class="btn btn-secondary" data-fix-group-do="restore">Вернуть все</button>`}</div>
    </header>
    ${fixRows(g.items).map(fixRowHtml).join("")}
    ${g.total > g.items.length ? `<p class="form-hint fix-rest">И ещё ${pluralRu(g.total - g.items.length, "исправление", "исправления", "исправлений")}. «${fixes.view === "pending" ? "Применить все" : "Вернуть все"}» относится и к ним.</p>` : ""}
  </section>`;
}

// Применённое: каждая пачка одной записью, её можно отменить целиком.
function fixHistoryHtml(items) {
  const runs = [];
  for (const item of items) {
    const last = runs.at(-1);
    if (item.batchId && last?.batchId === item.batchId) last.items.push(item);
    else runs.push({ batchId: item.batchId, items: [item], at: item.appliedAt });
  }
  return runs.map(run => {
    const total = fixes.batches[run.batchId] || run.items.length;
    return `<section class="fix-group" data-batch="${escapeHtml(run.batchId || "")}">
      <header class="fix-group-head"><div class="fix-group-name"><strong>${run.at ? new Date(run.at * 1000).toLocaleString("ru-RU", { day: "numeric", month: "long", hour: "2-digit", minute: "2-digit" }) : "Ранее"}</strong>
        <span class="form-hint">${pluralRu(total, "исправление", "исправления", "исправлений")}</span></div>
        ${run.batchId && total > 1 ? `<div class="fix-buttons"><button type="button" class="btn btn-secondary" data-fix-batch="${escapeHtml(run.batchId)}" data-total="${total}">Отменить все ${total}</button></div>` : ""}</header>
      ${run.items.map(i => fixRowHtml([i])).join("")}
    </section>`;
  }).join("");
}

function renderFixes() {
  const container = document.getElementById("staging-cards-container");
  const empty = !state.stagingItems.length;
  if (empty) {
    const narrowed = fixes.category || fixes.sure || fixes.track;
    container.innerHTML = `<div class="cell-empty">${narrowed ? `По этим условиям ничего нет. <a href="${escapeHtml(fixesURL({ type: null, sure: null, track: null }))}">Показать все</a>` : {
      pending: "Исправлений нет. Чтобы поискать новые, нажмите «Проверить медиатеку».",
      applied: "Применённых исправлений нет.", ignored: "Отклонённых исправлений нет."
    }[fixes.view]}</div>${fixesGrouped() && fixes.next ? fixMoreHtml() : ""}`;
    return;
  }
  container.innerHTML = (fixesGrouped() ? fixes.groups.map(fixGroupHtml).join("") : fixHistoryHtml(state.stagingItems)) + ((fixesGrouped() ? fixes.next : fixes.cursor) ? fixMoreHtml() : "");
  container.querySelectorAll("[data-some='true']").forEach(el => { el.indeterminate = true; });
}

function fixMoreHtml() {
  return `<div class="staging-load-more"><button type="button" class="btn btn-secondary" data-fix-more>Показать ещё</button></div>`;
}

// ---------- Отметки ----------

function syncFixSelection() {
  document.querySelectorAll(".fix-row").forEach(row => {
    const on = fixes.all || row.dataset.ids.split(",").every(id => fixes.selected.has(Number(id)));
    row.classList.toggle("selected", on);
    row.querySelector("[data-fix-check]").checked = on;
  });
  document.querySelectorAll(".fix-group[data-folder]").forEach(el => {
    const boxes = [...el.querySelectorAll("[data-fix-check]")], on = boxes.filter(b => b.checked).length;
    const box = el.querySelector("[data-fix-group]");
    box.checked = on > 0 && on === boxes.length;
    box.indeterminate = on > 0 && on < boxes.length;
  });
  renderFixBar();
}

function onFixCheck(e) {
  const row = e.target.closest(".fix-row"), group = e.target.closest(".fix-group");
  let ids;
  if (e.target.matches("[data-fix-group]")) ids = [...group.querySelectorAll(".fix-row")].flatMap(r => r.dataset.ids.split(",").map(Number));
  else if (e.target.matches("[data-fix-check]")) ids = row.dataset.ids.split(",").map(Number);
  else return;
  if (fixes.all) { // снятая отметка превращает «все» в явный список показанных
    fixes.all = false;
    state.stagingItems.forEach(i => fixes.selected.add(i.id));
  }
  ids.forEach(id => e.target.checked ? fixes.selected.add(id) : fixes.selected.delete(id));
  syncFixSelection();
}

function renderFixBar() {
  const bar = document.getElementById("fix-bulk-bar");
  const total = fixesGrouped() ? (fixes.counts?.total || 0) : 0;
  const n = fixes.all ? total : fixes.selected.size;
  bar.classList.toggle("hidden", !n || Boolean(fixes.batch?.running));
  if (!n) return;
  bar.querySelector("#fix-bulk-count").textContent = `Отмечено: ${n.toLocaleString("ru-RU")}`;
  const all = bar.querySelector("[data-fix-bulk='all']");
  all.classList.toggle("hidden", fixes.all || !fixesGrouped() || fixes.selected.size < state.stagingItems.length || n >= total);
  all.textContent = `Отметить все ${total.toLocaleString("ru-RU")}`;
  const allowed = { pending: ["apply", "ignore"], ignored: ["restore"], applied: ["undo"] }[fixes.view];
  bar.querySelectorAll("[data-fix-bulk]").forEach(b => {
    if (["all", "clear"].includes(b.dataset.fixBulk)) return;
    b.classList.toggle("hidden", !allowed.includes(b.dataset.fixBulk));
  });
}

// ---------- Действия ----------

const FIX_ACTIONS = {
  apply: { ask: n => `Применить исправления: ${n}?`, text: "Изменения будут записаны в файлы. Отменить их можно в разделе «Применённые».", label: "Применить", done: "Применено", running: "Применяется" },
  ignore: { ask: n => `Отклонить исправления: ${n}?`, text: "Файлы не изменятся. Вернуть можно в разделе «Отклонённые».", label: "Отклонить", done: "Отклонено", running: "Отклоняется" },
  restore: { ask: n => `Вернуть исправления: ${n}?`, text: "Они снова будут ждать решения.", label: "Вернуть", done: "Возвращено", running: "Возвращается" },
  undo: { ask: n => `Отменить исправления: ${n}?`, text: "Файлы вернутся к состоянию до применения.", label: "Отменить исправления", done: "Отменено", running: "Отменяется" }
};

async function runFixBatch(action, scope, count, confirm = true) {
  if (fixes.batch?.running || state.stagingBusy) return;
  const text = FIX_ACTIONS[action];
  if (confirm && !await confirmDialog({ title: text.ask(count), message: text.text, confirmLabel: text.label, cancelLabel: "Оставить как есть", tone: action === "ignore" && count > 1 ? "danger" : "default" })) return;
  const body = { action, ...scope };
  if (action === "apply") {
    const ids = new Set(scope.ids || state.stagingItems.map(i => i.id));
    const covers = Object.entries(window.selectedCovers).filter(([id]) => ids.has(Number(id))).slice(0, 500);
    if (covers.length) body.covers = Object.fromEntries(covers);
  }
  state.stagingBusy = true;
  try {
    await fetchApi("/staging/batch", "POST", body, 60000);
    fixes.selected.clear();
    fixes.all = false;
    await pollFixBatch(true);
  } catch (err) {
    showToast(`Не удалось: ${err.message}`, "error");
    await loadStagingData();
  } finally {
    state.stagingBusy = false;
  }
}

function fixScope() {
  return { all: true, category: fixes.category, sure: fixes.sure, trackId: fixes.track };
}

// Ход действия. Сервер помнит его, поэтому после возврата на страницу он виден снова.
async function pollFixBatch(started = false) {
  clearTimeout(fixes.pollTimer);
  let batch;
  try { batch = await fetchApi("/staging/batch"); } catch { if (fixes.batch?.running) fixes.pollTimer = setTimeout(pollFixBatch, 3000); return; }
  const wasRunning = Boolean(fixes.batch?.running) || started;
  fixes.batch = batch;
  renderFixProgress();
  if (batch.running) {
    document.getElementById("staging-cards-container").inert = true;
    renderFixControls();
    fixes.pollTimer = setTimeout(pollFixBatch, batch.total > 20 ? 1000 : 300);
    return;
  }
  document.getElementById("staging-cards-container").inert = false;
  if (!wasRunning || fixes.seenGeneration === batch.generation) return;
  fixes.seenGeneration = batch.generation;
  if (batch.action === "apply") for (const id of Object.keys(window.selectedCovers)) if (!batch.failures.some(f => f.id === Number(id))) delete window.selectedCovers[id];
  if (state.activeTab === "staging") await loadStagingData();
  refreshStagingCount();
  if (state.activeTab === "track") reloadTrackPage();
  await reportFixBatch(batch);
}

async function reportFixBatch(batch) {
  const text = FIX_ACTIONS[batch.action];
  const parts = [`${text.done}: ${batch.succeeded}`, batch.unneeded && `уже не требовалось: ${batch.unneeded}`, batch.stopped && `остановлено, не тронуто: ${batch.total - batch.done}`].filter(Boolean).join(", ");
  if (!batch.failed) return showToast(parts, "success");
  const names = batch.failures.slice(0, 20).map(f => `${f.name || `№${f.id}`}: ${f.error}`);
  await confirmDialog({
    title: `${parts}, не удалось: ${batch.failed}`, message: "Неудавшиеся остались в списке.",
    details: names.concat(batch.failed > 20 ? [`и ещё ${batch.failed - 20}`] : []), confirmLabel: "Понятно", cancelLabel: "Закрыть"
  });
}

function renderFixProgress() {
  const box = document.getElementById("fix-progress"), b = fixes.batch;
  box.classList.toggle("hidden", !b?.running);
  if (!b?.running) return;
  box.querySelector("#fix-progress-text").textContent = `${FIX_ACTIONS[b.action].running}: ${b.done} из ${b.total}${b.failed ? `, не удалось ${b.failed}` : ""}. Страницу можно закрыть.`;
  const bar = box.querySelector("progress");
  bar.max = b.total;
  bar.value = b.done;
}

async function onFixClick(e) {
  if (e.target.closest("[data-fix-more]")) {
    e.target.closest("[data-fix-more]").disabled = true;
    return loadStagingData(true);
  }
  const row = e.target.closest(".fix-row"), group = e.target.closest(".fix-group");
  const open = e.target.closest("[data-fix-open]");
  if (open) {
    const id = Number(row.dataset.ids.split(",")[0]);
    const on = !fixes.openRows.has(id);
    if (on) fixes.openRows.add(id); else fixes.openRows.delete(id);
    row.querySelector(".fix-tracks").classList.toggle("hidden", !on);
    open.setAttribute("aria-expanded", String(on));
    open.textContent = open.textContent.replace(/[▸▾]/, on ? "▾" : "▸");
    return;
  }
  const identify = e.target.closest("[data-fix-identify]");
  if (identify) return identifyFix(identify);
  const one = e.target.closest("[data-fix-do]")?.dataset.fixDo;
  if (one) {
    const ids = row.dataset.ids.split(",").map(Number);
    return runFixBatch(one, { ids }, ids.length, ids.length > 1);
  }
  const whole = e.target.closest("[data-fix-group-do]")?.dataset.fixGroupDo;
  if (whole) {
    const g = fixes.groups.find(x => x.folder === group.dataset.folder);
    return runFixBatch(whole, { ...fixScope(), folder: g.folder }, g.total, g.total > 1);
  }
  const batch = e.target.closest("[data-fix-batch]");
  if (batch) return runFixBatch("undo", { batchId: batch.dataset.fixBatch }, Number(batch.dataset.total));
}

function onFixBarClick(e) {
  const action = e.target.closest("[data-fix-bulk]")?.dataset.fixBulk;
  if (!action) return;
  if (action === "all") { fixes.all = true; return syncFixSelection(); }
  if (action === "clear") { fixes.all = false; fixes.selected.clear(); return syncFixSelection(); }
  const ids = [...fixes.selected];
  runFixBatch(action, fixes.all ? fixScope() : { ids }, fixes.all ? fixes.counts.total : ids.length);
}

function openFixes() {
  watchAudit();
  return Promise.all([loadStagingData(), pollFixBatch()]);
}

function initFixes() {
  const box = document.getElementById("staging-cards-container");
  box.addEventListener("click", onFixClick);
  box.addEventListener("change", onFixCheck);
  document.getElementById("fix-bulk-bar").addEventListener("click", onFixBarClick);
  document.querySelectorAll("#staging-view-selector .seg-btn").forEach(btn => btn.addEventListener("click", () => navigate(fixesURL({ view: btn.dataset.view, type: null, sure: null }))));
  document.getElementById("btn-apply-all-staging").addEventListener("click", () => runFixBatch("apply", fixScope(), fixApplicableCount()));
  document.getElementById("btn-discard-all-staging").addEventListener("click", () => runFixBatch("ignore", fixScope(), fixes.counts?.total || 0));
  document.getElementById("btn-stop-fixes").addEventListener("click", async () => {
    try { await fetchApi("/staging/batch", "DELETE"); showToast("Остановится после текущего файла", "info"); }
    catch (err) { showToast(`Не удалось остановить: ${err.message}`, "error"); }
  });
}

// ---------- Обложка ----------

function coverSourceName(source) {
  return source === "itunes" ? "Apple Music" : source === "manual" ? "ваша ссылка" : "Cover Art Archive";
}

function renderCoverFix(item) {
  let cur = {}, prop = {};
  try { cur = JSON.parse(item.currentJson || "{}"); } catch { /* карточка покажет только новое */ }
  try { prop = JSON.parse(item.proposedJson || "{}"); } catch { /* карточка покажет только текущее */ }
  const path = item.folderPath || item.targetId || "";
  const artist = prop.artist || cur.artist || "", album = prop.album || cur.album || "";
  const chosen = window.selectedCovers[item.id] || prop.coverUrl;
  const now = `/api/v1/covers/local?${new URLSearchParams({ path: cur.existingFile || path, album, artist })}`;
  const size = o => o.width && o.height ? `${o.width}×${o.height}` : "";
  return `
    <div class="cover-compare-grid">
      <div class="cover-side-card"><div class="cover-side-title">Сейчас</div>
        <button type="button" class="cover-open" onclick="openCoverLightbox(${item.id}, 0)" aria-label="Увеличить текущую обложку"><img src="${escapeHtml(now)}" id="cur-cover-img-${item.id}" class="cover-side-img" alt="" onerror="this.style.display='none'; document.getElementById('cur-meta-${item.id}').textContent='Обложки нет';"></button>
        <div class="cover-side-meta" id="cur-meta-${item.id}">${cur.hasCover ? size(cur) || "Есть" : "Обложки нет"}</div></div>
      <div class="cover-side-card"><div class="cover-side-title">Станет</div>
        <button type="button" class="cover-open" onclick="openCoverLightbox(${item.id}, 1)" aria-label="Увеличить новую обложку"><img src="${escapeHtml(chosen || "")}" id="prop-cover-img-${item.id}" class="cover-side-img" alt="" loading="lazy"></button>
        <div class="cover-side-meta" id="prop-cover-meta-${item.id}">${[size(prop), coverSourceName(prop.source)].filter(Boolean).join(" · ")}</div></div>
    </div>
    <p class="cover-ai-badge ${prop.aiExplanation ? "" : "hidden"}" id="ai-badge-${item.id}">Подобрано ИИ: «${escapeHtml(prop.canonicalAlbum || album)}». ${escapeHtml(prop.aiExplanation || "")}</p>
    <div class="fix-cover-tools">
      <button type="button" class="btn btn-secondary" onclick="toggleCoverCandidates(${item.id}, '${escapeJsArg(artist)}', '${escapeJsArg(album)}', '${escapeJsArg(path)}')">Другие варианты <span id="cand-count-${item.id}"></span></button>
      <button type="button" class="btn btn-secondary" id="btn-ai-resolve-${item.id}" onclick="resolveCoverViaAI(${item.id}, '${escapeJsArg(path)}')">Подобрать с ИИ</button>
      <span class="form-hint">Сохранится cover.jpg, аудиофайлы не меняются.</span></div>
    <div id="candidates-container-${item.id}" class="cover-candidates-grid hidden"></div>`;
}
