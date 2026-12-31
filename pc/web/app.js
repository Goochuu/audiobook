(() => {
  "use strict";

  const $ = (id) => document.getElementById(id);

  const state = {
    books: [],
    config: null,
    pronunciation: {},
    voices: [],
    providers: [],
    providerVoices: {},
    minimaxModels: [],
    minimaxEmotions: [],
    secretStatus: {
      siliconflow: { has_key: false, masked: "" },
      minimax: { has_key: false, masked: "" },
      openai_compat: { has_key: false, masked: "" },
    },
    editingProvider: "edge",
    pendingClearKeys: { siliconflow: false, minimax: false, openai_compat: false },
    cacheStats: { count: 0, bytes: 0 },
    currentBookId: "",
    currentBookMeta: null,
    toc: [],
    notes: { bookmarks: [], highlights: [] },
    noteFilter: "all",
    pendingSelection: null,
    editingHighlight: null,
    focusMode: false,
    autoScrollActive: false,
    autoScrollPaused: false,
    autoScrollSpeed: 2,
    currentChapterIndex: 0,
    chapter: null,
    activeParaIndex: 0,
    activeBatch: null,
    playing: false,
    loadingPara: -1,
    activePopover: null,
    sleepMode: "off",
    sleepDeadline: 0,
    exportRunning: false,
    lastExportDir: "",
  };

  const audioEl = new Audio();
  const testAudioEl = new Audio();
  let testBlobUrl = "";
  // 内存预加载池：key -> Promise<blobUrl> | blobUrl
  const prefetchMap = new Map();
  const blobUrls = [];
  let playToken = 0;
  let toastTimer = null;
  let sleepInterval = null;
  let exportPollTimer = null;
  let lastSelectionTs = 0;
  let autoScrollRaf = 0;
  let autoScrollLastTs = 0;
  let autoScrollCarry = 0;
  let batchPauseTimer = null;
  let lastNonZeroVolume = 1.0;

  function showToast(msg) {
    const el = $("toast");
    el.textContent = msg;
    el.classList.remove("hidden");
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => el.classList.add("hidden"), 2600);
  }

  function showAlert(msg) {
    $("alertText").textContent = msg;
    $("alertBanner").classList.remove("hidden");
  }

  function clearAlert() {
    $("alertBanner").classList.add("hidden");
  }

  async function api(url, options = {}) {
    const opts = { ...options };
    if (opts.body && typeof opts.body !== "string") {
      opts.headers = { "Content-Type": "application/json", ...(opts.headers || {}) };
      opts.body = JSON.stringify(opts.body);
    }
    const resp = await fetch(url, opts);
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok) {
      throw new Error(data.error || `请求失败（状态码 ${resp.status}）`);
    }
    return data;
  }

  function clearPrefetchCache() {
    prefetchMap.clear();
    while (blobUrls.length) {
      const u = blobUrls.pop();
      try {
        URL.revokeObjectURL(u);
      } catch {
        // ignore
      }
    }
  }

  function getProviderLabel(providerId) {
    const map = {
      edge: "微软免费",
      siliconflow: "硅基流动",
      minimax: "MiniMax",
      openai_compat: "自定义",
    };
    return map[providerId] || "微软免费";
  }

  function isFreeProvider() {
    return !state.config || (state.config.provider || "edge") === "edge";
  }

  function getActiveVoiceId(cfg = state.config) {
    if (!cfg) return "zh-CN-YunxiNeural";
    const p = cfg.provider || "edge";
    if (p === "siliconflow") {
      return (cfg.siliconflow_custom_voice || "").trim() || cfg.siliconflow_voice || "FunAudioLLM/CosyVoice2-0.5B:anna";
    }
    if (p === "minimax") {
      return (cfg.minimax_custom_voice || "").trim() || cfg.minimax_voice || "audiobook_male_1";
    }
    if (p === "openai_compat") {
      return (cfg.custom_voice || "").trim() || "alloy";
    }
    return cfg.edge_voice || cfg.voice || "zh-CN-YunxiNeural";
  }

  function makeAudioKey(text) {
    const cfg = state.config || {};
    const provider = cfg.provider || "edge";
    const voice = getActiveVoiceId(cfg);
    const speed = cfg.speed || 1.0;
    const model =
      provider === "siliconflow"
        ? cfg.siliconflow_model || ""
        : provider === "minimax"
        ? cfg.minimax_model || ""
        : provider === "openai_compat"
        ? cfg.custom_model || ""
        : "";
    const emo = provider === "minimax" ? cfg.minimax_emotion || "" : "";
    return `${provider}|${model}|${voice}|${emo}|${speed}|${text}`;
  }

  async function fetchAudioBlobUrl(text) {
    const key = makeAudioKey(text);
    const existing = prefetchMap.get(key);
    if (existing) {
      return await existing;
    }
    const promise = (async () => {
      const resp = await fetch("/api/tts/speak", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          text,
          provider: state.config.provider || "edge",
          voice: getActiveVoiceId(state.config),
          speed: state.config.speed,
        }),
      });
      if (!resp.ok) {
        const err = await resp.json().catch(() => ({}));
        throw new Error(err.error || `语音合成失败（HTTP ${resp.status}）`);
      }
      const blob = await resp.blob();
      const url = URL.createObjectURL(blob);
      blobUrls.push(url);
      // 限制内存 Blob 数量，防长时间听书占用过多内存
      if (blobUrls.length > 36) {
        const oldest = blobUrls.shift();
        try {
          URL.revokeObjectURL(oldest);
        } catch {
          // ignore
        }
      }
      return url;
    })();
    prefetchMap.set(key, promise);
    try {
      const resolved = await promise;
      prefetchMap.set(key, resolved);
      return resolved;
    } catch (err) {
      prefetchMap.delete(key);
      throw err;
    }
  }

  function getTargetVolumeGain() {
    const v = state.config && typeof state.config.volume === "number" ? state.config.volume : 1.0;
    return Math.pow(Math.max(0, Math.min(1, v)), 1.5);
  }

  function renderVolumeUI() {
    const v = state.config && typeof state.config.volume === "number" ? state.config.volume : 1.0;
    if (v > 0) lastNonZeroVolume = v;
    const pct = Math.round(v * 100);
    $("volumeSlider").value = String(pct);
    $("volumeLabel").textContent = pct === 0 ? "静音" : `${pct}%`;
    $("btnVolMute").textContent = pct === 0 ? "🔇" : pct <= 40 ? "🔉" : "🔊";
    const gain = getTargetVolumeGain();
    audioEl.volume = gain;
    testAudioEl.volume = gain;
  }

  function buildNarrationBatch(paras, startIdx) {
    if (!paras || startIdx < 0 || startIdx >= paras.length) return null;
    const target = state.config && typeof state.config.tts_batch_chars === "number" ? state.config.tts_batch_chars : 300;
    if (target <= 0) {
      const t = paras[startIdx];
      return { startIdx, endIdx: startIdx, text: t, charLengths: [t.length], totalChars: Math.max(1, t.length) };
    }
    const items = [paras[startIdx]];
    const lens = [paras[startIdx].length];
    let total = paras[startIdx].length;
    let endIdx = startIdx;
    while (endIdx + 1 < paras.length) {
      const nextLen = paras[endIdx + 1].length;
      if (total + nextLen > target) break;
      endIdx += 1;
      items.push(paras[endIdx]);
      lens.push(nextLen);
      total += nextLen;
    }
    return {
      startIdx,
      endIdx,
      text: items.join("\n"),
      charLengths: lens,
      totalChars: Math.max(1, total),
    };
  }

  function prefetchUpcoming(startParaIdx, batchCount = 2) {
    if (!state.chapter || !state.chapter.paragraphs) return;
    const paras = state.chapter.paragraphs;
    let cursor = startParaIdx;
    for (let i = 0; i < batchCount; i++) {
      if (cursor < 0 || cursor >= paras.length) break;
      const batch = buildNarrationBatch(paras, cursor);
      if (!batch) break;
      if (!prefetchMap.has(makeAudioKey(batch.text))) {
        fetchAudioBlobUrl(batch.text).catch(() => {});
      }
      cursor = batch.endIdx + 1;
    }
  }

  function formatCharCount(n) {
    if (n >= 10000) return `${(n / 10000).toFixed(1)}万字`;
    return `${n}字`;
  }

  function escapeHtml(s) {
    return String(s || "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function renderShelf() {
    const wrap = $("bookList");
    $("badgeBooks").textContent = String(state.books.length);
    wrap.innerHTML = "";
    if (!state.books.length) {
      wrap.innerHTML = '<div class="empty-state" style="padding:32px 10px">书架为空，点右上角导入</div>';
      return;
    }
    for (const b of state.books) {
      const card = document.createElement("div");
      card.className = `book-card ${b.id === state.currentBookId ? "active" : ""}`;
      const chProg = `第 ${(b.last_chapter || 0) + 1}/${b.chapter_count} 章`;
      const pct = b.chapter_count > 0 ? Math.min(100, Math.round((((b.last_chapter || 0) + 1) / b.chapter_count) * 100)) : 0;
      card.innerHTML = `
        <div class="book-card-top">
          <span class="book-title" title="${escapeHtml(b.title)}">${escapeHtml(b.title)}</span>
          <button type="button" class="book-del-btn" title="移出书架">删</button>
        </div>
        <div class="book-sub">
          <span>${chProg} · ${pct}% · ${formatCharCount(b.char_count || 0)}</span>
          <span class="fmt-tag">${escapeHtml(b.format || "txt")}</span>
        </div>
        <div class="book-prog-track"><div class="book-prog-fill" style="width:${pct}%"></div></div>
      `;
      card.addEventListener("click", () => openBook(b.id));
      card.querySelector(".book-del-btn").addEventListener("click", async (e) => {
        e.stopPropagation();
        if (!window.confirm(`确定从书架移除《${b.title}》吗？`)) return;
        try {
          const res = await api(`/api/books/${b.id}/delete`, { method: "POST", body: {} });
          state.books = res.books || [];
          if (state.currentBookId === b.id) {
            stopPlayback();
            state.currentBookId = "";
            state.chapter = null;
            state.toc = [];
            state.notes = { bookmarks: [], highlights: [] };
            if (state.books.length) {
              await openBook(state.books[0].id);
            } else {
              renderEmptyReader();
              renderShelf();
              renderToc();
              renderNotesPane();
            }
          } else {
            renderShelf();
          }
          showToast(`已移除《${b.title}》`);
        } catch (err) {
          showAlert(err.message);
        }
      });
      wrap.appendChild(card);
    }
  }

  function renderToc(scrollActive = false) {
    const wrap = $("tocList");
    const q = ($("tocSearch").value || "").trim().toLowerCase();
    $("badgeChapters").textContent = String(state.toc.length);
    wrap.innerHTML = "";
    if (!state.toc.length) {
      wrap.innerHTML = '<div class="empty-state" style="padding:32px 10px">暂无目录</div>';
      return;
    }
    let activeEl = null;
    for (const ch of state.toc) {
      if (q && !ch.title.toLowerCase().includes(q)) continue;
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = `toc-item ${ch.index === state.currentChapterIndex ? "active" : ""}`;
      btn.innerHTML = `
        <span class="toc-num">${String(ch.index + 1).padStart(3, "0")}</span>
        <span class="toc-name" title="${escapeHtml(ch.title)}">${escapeHtml(ch.title)}</span>
      `;
      btn.addEventListener("click", () => {
        const wasPlaying = state.playing;
        loadChapter(state.currentBookId, ch.index, 0, wasPlaying);
      });
      if (ch.index === state.currentChapterIndex) activeEl = btn;
      wrap.appendChild(btn);
    }
    if (scrollActive && activeEl) {
      activeEl.scrollIntoView({ block: "nearest" });
    }
  }

  function renderExportChapterSelectors() {
    const sSel = $("expStartCh");
    const eSel = $("expEndCh");
    sSel.innerHTML = "";
    eSel.innerHTML = "";
    for (const ch of state.toc) {
      const label = `${ch.index + 1}. ${ch.title}`;
      const o1 = document.createElement("option");
      o1.value = String(ch.index);
      o1.textContent = label;
      sSel.appendChild(o1);
      const o2 = document.createElement("option");
      o2.value = String(ch.index);
      o2.textContent = label;
      eSel.appendChild(o2);
    }
    if (state.toc.length) {
      sSel.value = String(state.currentChapterIndex);
      eSel.value = String(state.currentChapterIndex);
    }
  }

  function applyReadingAppearance() {
    const cfg = state.config || {};
    const theme = cfg.theme || "obsidian";
    const font = cfg.font_family || "sans";
    const fs = cfg.font_size || 19;
    const lh = cfg.line_height || 1.9;
    const gap = cfg.para_gap || 12;
    const width = cfg.page_width || 740;
    const clickSpeak = cfg.click_to_speak !== false;

    document.body.dataset.theme = theme;
    document.body.dataset.font = font;
    document.body.classList.toggle("quiet-read", !clickSpeak);

    const root = document.documentElement;
    root.style.setProperty("--reader-fs", `${fs}px`);
    root.style.setProperty("--reader-lh", String(lh));
    root.style.setProperty("--reader-gap", `${gap}px`);
    root.style.setProperty("--reader-width", `${width}px`);

    $("fontSizeLabel").textContent = String(fs);
    $("cfgClickToSpeak").checked = clickSpeak;

    document.querySelectorAll("[data-theme-pick]").forEach((b) => {
      b.classList.toggle("active", b.dataset.themePick === theme);
    });
    document.querySelectorAll("[data-font-pick]").forEach((b) => {
      b.classList.toggle("active", b.dataset.fontPick === font);
    });
    document.querySelectorAll("[data-lh-pick]").forEach((b) => {
      b.classList.toggle("active", Math.abs(parseFloat(b.dataset.lhPick) - lh) < 0.05);
    });
    document.querySelectorAll("[data-gap-pick]").forEach((b) => {
      b.classList.toggle("active", parseInt(b.dataset.gapPick, 10) === gap);
    });
    document.querySelectorAll("[data-width-pick]").forEach((b) => {
      b.classList.toggle("active", parseInt(b.dataset.widthPick, 10) === width);
    });
  }

  function isParaBookmarked(chIdx, paraIdx) {
    return (state.notes.bookmarks || []).some(
      (b) => Number(b.chapter_index) === Number(chIdx) && Number(b.para_index) === Number(paraIdx)
    );
  }

  function updateBookmarkButton() {
    const btn = $("btnBookmarkToggle");
    if (!state.chapter) {
      btn.textContent = "☆ 书签";
      btn.classList.remove("active");
      return;
    }
    const marked = isParaBookmarked(state.currentChapterIndex, state.activeParaIndex);
    btn.textContent = marked ? "★ 已存书签" : "☆ 书签";
    btn.classList.toggle("active", marked);
  }

  function renderNotesPane() {
    const bms = state.notes.bookmarks || [];
    const hls = state.notes.highlights || [];
    $("badgeNotes").textContent = String(bms.length + hls.length);
    const wrap = $("notesList");
    wrap.innerHTML = "";

    const items = [];
    if (state.noteFilter !== "highlights") {
      for (const b of bms) {
        items.push({ kind: "bookmark", data: b, sortTs: b.created_at || 0 });
      }
    }
    if (state.noteFilter !== "bookmarks") {
      for (const h of hls) {
        items.push({ kind: "highlight", data: h, sortTs: h.updated_at || h.created_at || 0 });
      }
    }
    items.sort((a, b) => b.sortTs - a.sortTs);

    if (!items.length) {
      wrap.innerHTML =
        '<div class="empty-state" style="padding:32px 10px">暂无书签或划线笔记。<br>点「☆ 书签」或在正文拖选文字即可添加。</div>';
      return;
    }

    for (const entry of items) {
      const card = document.createElement("div");
      if (entry.kind === "bookmark") {
        const b = entry.data;
        card.className = "note-card";
        card.innerHTML = `
          <div class="note-card-head">
            <span class="note-card-ch" title="${escapeHtml(b.chapter_title)}">★ ${escapeHtml(b.chapter_title)}</span>
            <button type="button" class="book-del-btn" style="opacity:1" title="删除书签">删</button>
          </div>
          <div class="note-card-quote">${escapeHtml(b.excerpt || "")}</div>
        `;
        card.addEventListener("click", () => jumpToLocation(b.chapter_index, b.para_index));
        card.querySelector(".book-del-btn").addEventListener("click", async (e) => {
          e.stopPropagation();
          try {
            const res = await api(`/api/books/${state.currentBookId}/bookmarks/delete`, {
              method: "POST",
              body: { id: b.id },
            });
            state.notes = res.notes || state.notes;
            renderNotesPane();
            renderReader(false);
            showToast("已删除书签");
          } catch (err) {
            showAlert(err.message);
          }
        });
      } else {
        const h = entry.data;
        card.className = `note-card color-${escapeHtml(h.color || "gold")}`;
        card.innerHTML = `
          <div class="note-card-head">
            <span class="note-card-ch" title="${escapeHtml(h.chapter_title)}">✎ ${escapeHtml(h.chapter_title)}</span>
            <button type="button" class="book-del-btn" style="opacity:1" title="删除划线">删</button>
          </div>
          <div class="note-card-quote">${escapeHtml(h.quote || "")}</div>
          ${h.note ? `<div class="note-card-thought">${escapeHtml(h.note)}</div>` : ""}
        `;
        card.addEventListener("click", () => jumpToLocation(h.chapter_index, h.para_index));
        card.querySelector(".book-del-btn").addEventListener("click", async (e) => {
          e.stopPropagation();
          try {
            const res = await api(`/api/books/${state.currentBookId}/highlights/delete`, {
              method: "POST",
              body: { id: h.id },
            });
            state.notes = res.notes || state.notes;
            renderNotesPane();
            renderReader(false);
            showToast("已删除划线笔记");
          } catch (err) {
            showAlert(err.message);
          }
        });
      }
      wrap.appendChild(card);
    }
  }

  function renderParagraphWithHighlights(pEl, rawText, chIdx, paraIdx) {
    pEl.innerHTML = "";
    const hls = (state.notes.highlights || [])
      .filter((h) => Number(h.chapter_index) === Number(chIdx) && Number(h.para_index) === Number(paraIdx))
      .sort((a, b) => Number(a.start) - Number(b.start));

    if (!hls.length) {
      pEl.textContent = rawText;
      return;
    }

    let cursor = 0;
    for (const h of hls) {
      const s = Math.max(cursor, Math.min(Number(h.start) || 0, rawText.length));
      const e = Math.max(s, Math.min(Number(h.end) || 0, rawText.length));
      if (s > cursor) {
        pEl.appendChild(document.createTextNode(rawText.slice(cursor, s)));
      }
      if (e > s) {
        const mark = document.createElement("mark");
        mark.className = `hl-mark hl-${h.color || "gold"}${h.note ? " has-note" : ""}`;
        mark.textContent = rawText.slice(s, e);
        mark.title = h.note ? `想法：${h.note}（点击编辑或删除）` : "点击添加想法、改色或删除划线";
        mark.addEventListener("click", (ev) => {
          ev.stopPropagation();
          if (window.getSelection() && window.getSelection().toString().trim().length > 0) return;
          openNoteEditorForHighlight(h);
        });
        pEl.appendChild(mark);
        cursor = e;
      }
    }
    if (cursor < rawText.length) {
      pEl.appendChild(document.createTextNode(rawText.slice(cursor)));
    }
  }

  function hideSelectionBar() {
    $("selectionBar").classList.add("hidden");
    state.pendingSelection = null;
  }

  function getOffsetInParagraph(paraEl, container, offset) {
    const r = document.createRange();
    r.selectNodeContents(paraEl);
    r.setEnd(container, offset);
    return r.toString().length;
  }

  function handleReaderSelection() {
    const sel = window.getSelection();
    if (!sel || sel.isCollapsed || sel.rangeCount === 0) {
      hideSelectionBar();
      return;
    }
    const text = sel.toString().trim();
    if (!text) {
      hideSelectionBar();
      return;
    }
    const range = sel.getRangeAt(0);
    const startPara = (range.startContainer.nodeType === 1 ? range.startContainer : range.startContainer.parentElement)?.closest(".para-line");
    const endPara = (range.endContainer.nodeType === 1 ? range.endContainer : range.endContainer.parentElement)?.closest(".para-line");
    if (!startPara || startPara !== endPara) {
      hideSelectionBar();
      return;
    }
    const paraIdx = parseInt(startPara.dataset.paraIdx, 10);
    if (Number.isNaN(paraIdx)) {
      hideSelectionBar();
      return;
    }
    const start = getOffsetInParagraph(startPara, range.startContainer, range.startOffset);
    const end = getOffsetInParagraph(startPara, range.endContainer, range.endOffset);
    if (end <= start) {
      hideSelectionBar();
      return;
    }
    lastSelectionTs = Date.now();
    state.pendingSelection = {
      chapterIndex: state.currentChapterIndex,
      paraIndex: paraIdx,
      start,
      end,
      quote: text,
    };

    const rect = range.getBoundingClientRect();
    const bar = $("selectionBar");
    bar.classList.remove("hidden");
    const barW = bar.offsetWidth || 260;
    const left = Math.max(12, Math.min(rect.left + rect.width / 2 - barW / 2, window.innerWidth - barW - 12));
    const top = rect.top > 96 ? rect.top - 44 : rect.bottom + 10;
    bar.style.left = `${left}px`;
    bar.style.top = `${top}px`;
  }

  function setNoteEditorColor(color) {
    document.querySelectorAll("[data-note-color]").forEach((d) => {
      d.classList.toggle("active", d.dataset.noteColor === color);
    });
  }

  function getNoteEditorColor() {
    const active = document.querySelector("[data-note-color].active");
    return (active && active.dataset.noteColor) || "gold";
  }

  function openNoteEditorForSelection(sel, defaultColor = "gold") {
    state.editingHighlight = { mode: "create", ...sel };
    $("noteEditorTitle").textContent = "添加划线与想法";
    $("noteEditorQuote").textContent = sel.quote;
    $("noteEditorText").value = "";
    setNoteEditorColor(defaultColor);
    $("btnDeleteHighlight").classList.add("hidden");
    $("noteEditorPop").classList.remove("hidden");
    $("noteEditorText").focus();
  }

  function openNoteEditorForHighlight(h) {
    hideSelectionBar();
    state.editingHighlight = { mode: "edit", ...h };
    $("noteEditorTitle").textContent = "查看 / 编辑划线笔记";
    $("noteEditorQuote").textContent = h.quote || "";
    $("noteEditorText").value = h.note || "";
    setNoteEditorColor(h.color || "gold");
    $("btnDeleteHighlight").classList.remove("hidden");
    $("noteEditorPop").classList.remove("hidden");
    $("noteEditorText").focus();
  }

  function closeNoteEditor() {
    $("noteEditorPop").classList.add("hidden");
    state.editingHighlight = null;
  }

  async function saveQuickHighlight(sel, color, note = "") {
    if (!state.currentBookId || !sel) return;
    try {
      const res = await api(`/api/books/${state.currentBookId}/highlights/upsert`, {
        method: "POST",
        body: {
          chapter_index: sel.chapterIndex,
          para_index: sel.paraIndex,
          start: sel.start,
          end: sel.end,
          color,
          note,
        },
      });
      state.notes = res.notes || state.notes;
      window.getSelection()?.removeAllRanges();
      hideSelectionBar();
      renderNotesPane();
      renderReader(false);
      showToast(note ? "已保存划线与想法" : "已添加划线高亮");
    } catch (err) {
      showAlert(err.message);
    }
  }

  function flashParagraph(paraIdx) {
    const nodes = $("readerArticle").querySelectorAll(".para-line");
    const target = nodes[paraIdx];
    if (!target) return;
    target.scrollIntoView({ behavior: "smooth", block: "center" });
    target.classList.add("is-flash");
    setTimeout(() => target.classList.remove("is-flash"), 1400);
  }

  async function jumpToLocation(chIdx, paraIdx) {
    if (!state.currentBookId) return;
    if (Number(chIdx) === Number(state.currentChapterIndex) && state.chapter) {
      state.activeParaIndex = Math.max(0, Math.min(Number(paraIdx) || 0, Math.max(0, state.chapter.paragraphs.length - 1)));
      updateActiveHighlight(true);
      updateBookmarkButton();
      flashParagraph(state.activeParaIndex);
      persistProgress(state.currentChapterIndex, state.activeParaIndex);
      return;
    }
    await loadChapter(state.currentBookId, Number(chIdx) || 0, Number(paraIdx) || 0, false);
    flashParagraph(state.activeParaIndex);
  }

  function updateReadingProgressFooter() {
    const ch = state.chapter;
    const footer = $("readerProgressFooter");
    if (!ch) {
      footer.classList.add("hidden");
      return;
    }
    footer.classList.remove("hidden");
    const totalChars = ch.book_total_chars || 0;
    const chChars = ch.chapter_chars || 0;
    const before = ch.chars_before || 0;
    const paraRatio = ch.paragraphs.length ? (state.activeParaIndex + 1) / ch.paragraphs.length : 1;
    const curPosChars = before + Math.round(chChars * paraRatio);
    const pct = totalChars > 0 ? Math.min(100, (curPosChars / totalChars) * 100) : 0;
    const readMins = Math.max(1, Math.round(chChars / 450));

    $("bookPctText").textContent = `全书进度 ${pct.toFixed(1)}%`;
    $("chapterReadTimeText").textContent = `本章 ${chChars.toLocaleString()} 字 · 约 ${readMins} 分钟`;

    const slider = $("bookProgressSlider");
    slider.max = String(Math.max(0, ch.total_chapters - 1));
    slider.value = String(ch.index);
    $("sliderPreviewHint").textContent = `第 ${ch.index + 1}/${ch.total_chapters} 章`;
  }

  function setFocusMode(enabled) {
    state.focusMode = Boolean(enabled);
    document.body.classList.toggle("focus-mode", state.focusMode);
    $("focusFloatBar").classList.toggle("hidden", !state.focusMode);
    $("btnFocusToggle").classList.toggle("active", state.focusMode);
    if (state.focusMode) closePopovers();
  }

  function stopAutoScroll() {
    state.autoScrollActive = false;
    state.autoScrollPaused = false;
    cancelAnimationFrame(autoScrollRaf);
    autoScrollRaf = 0;
    $("autoScrollBar").classList.add("hidden");
    $("btnAutoScrollToggle").classList.remove("active");
  }

  function stepAutoScroll(ts) {
    if (!state.autoScrollActive) return;
    if (!autoScrollLastTs) autoScrollLastTs = ts;
    const dt = Math.min(0.1, (ts - autoScrollLastTs) / 1000);
    autoScrollLastTs = ts;
    if (!state.autoScrollPaused) {
      const scroller = $("readerScroll");
      const speedPx = [0, 26, 52, 92][state.autoScrollSpeed] || 52;
      autoScrollCarry += speedPx * dt;
      const move = Math.floor(autoScrollCarry);
      if (move >= 1) {
        autoScrollCarry -= move;
        scroller.scrollTop += move;
      }
      if (scroller.scrollTop + scroller.clientHeight >= scroller.scrollHeight - 2) {
        state.autoScrollPaused = true;
        $("btnAutoScrollPause").textContent = "继续";
        showToast("已滚到本章底部，点「下一章」继续");
      }
    }
    autoScrollRaf = requestAnimationFrame(stepAutoScroll);
  }

  function startAutoScroll() {
    if (!state.chapter) {
      showToast("请先打开一本书");
      return;
    }
    state.autoScrollActive = true;
    state.autoScrollPaused = false;
    autoScrollLastTs = 0;
    autoScrollCarry = 0;
    $("autoScrollBar").classList.remove("hidden");
    $("btnAutoScrollToggle").classList.add("active");
    $("btnAutoScrollPause").textContent = "暂停";
    document.querySelectorAll("[data-scroll-spd]").forEach((b) => {
      b.classList.toggle("active", parseInt(b.dataset.scrollSpd, 10) === state.autoScrollSpeed);
    });
    cancelAnimationFrame(autoScrollRaf);
    autoScrollRaf = requestAnimationFrame(stepAutoScroll);
  }

  function renderEmptyReader() {
    $("topBookTitle").textContent = "极简免费听书台";
    $("topChapterHint").textContent = "拖入 .txt 或 .epub 即可听书";
    $("readerChapterTitle").textContent = "请选择或导入一本书";
    $("readerChapterProgress").textContent = "";
    $("readerArticle").innerHTML = '<div class="empty-state">左侧选择书本，或直接把本地 .txt / .epub 拖进窗口即可听书。</div>';
    $("chapterNavBar").classList.add("hidden");
    $("readerProgressFooter").classList.add("hidden");
    updateBookmarkButton();
  }

  function renderReader(scrollToActive = false) {
    const ch = state.chapter;
    if (!ch) {
      renderEmptyReader();
      return;
    }
    hideSelectionBar();
    const bookTitle = (state.currentBookMeta && state.currentBookMeta.title) || "听书";
    $("topBookTitle").textContent = bookTitle;
    $("topChapterHint").textContent = ch.title;
    $("readerChapterTitle").textContent = ch.title;
    const estMins = Math.max(1, Math.round((ch.chapter_chars || 0) / 450));
    $("readerChapterProgress").textContent = `第 ${ch.index + 1} / ${ch.total_chapters} 章 · ${ch.paragraphs.length} 段 · 约 ${estMins} 分钟`;

    const art = $("readerArticle");
    art.innerHTML = "";

    let activeEl = null;
    ch.paragraphs.forEach((txt, idx) => {
      const p = document.createElement("p");
      p.className = "para-line";
      p.dataset.paraIdx = String(idx);
      if (idx === state.activeParaIndex) {
        p.classList.add("is-active");
        activeEl = p;
      }
      if (idx === state.loadingPara) {
        p.classList.add("is-loading");
      }
      if (isParaBookmarked(ch.index, idx)) {
        p.classList.add("has-bookmark");
      }
      renderParagraphWithHighlights(p, txt, ch.index, idx);
      p.addEventListener("click", () => {
        const sel = window.getSelection();
        if ((sel && sel.toString().trim().length > 0) || Date.now() - lastSelectionTs < 180) {
          return;
        }
        if (state.config && state.config.click_to_speak === false) {
          state.activeParaIndex = idx;
          updateActiveHighlight(false);
          updateBookmarkButton();
          updateReadingProgressFooter();
          persistProgress(state.currentChapterIndex, idx);
          return;
        }
        playAtParagraph(idx);
      });
      art.appendChild(p);
    });

    $("chapterNavBar").classList.remove("hidden");
    $("btnChPrevBottom").disabled = ch.index <= 0;
    $("btnChNextBottom").disabled = ch.index >= ch.total_chapters - 1;
    $("btnPrevCh").disabled = ch.index <= 0;
    $("btnNextCh").disabled = ch.index >= ch.total_chapters - 1;

    updateBookmarkButton();
    updateReadingProgressFooter();
    updatePlayerUI();
    if (scrollToActive && activeEl) {
      activeEl.scrollIntoView({ behavior: "smooth", block: "center" });
    }
  }

  function updateActiveHighlight(scrollIntoView = true) {
    const nodes = $("readerArticle").querySelectorAll(".para-line");
    const b = state.activeBatch;
    nodes.forEach((node, idx) => {
      const inBatch = Boolean(b && b.endIdx > b.startIdx && idx >= b.startIdx && idx <= b.endIdx);
      node.classList.toggle("is-batch", inBatch && idx !== state.activeParaIndex);
      node.classList.toggle("is-active", idx === state.activeParaIndex);
      node.classList.toggle("is-loading", idx === state.loadingPara);
      if (scrollIntoView && idx === state.activeParaIndex) {
        node.scrollIntoView({ behavior: "smooth", block: "center" });
      }
    });
    updateBookmarkButton();
    updateReadingProgressFooter();
    updatePlayerUI();
  }

  function updatePlayerUI() {
    const btn = $("btnPlayToggle");
    btn.classList.toggle("is-playing", state.playing);
    btn.textContent = state.loadingPara !== -1 ? "…" : state.playing ? "❚❚" : "▶";
    const pName = getProviderLabel(state.config && state.config.provider);
    const bc = state.config && typeof state.config.tts_batch_chars === "number" ? state.config.tts_batch_chars : 300;
    const modeHint = bc > 0 ? `合并约${bc}字连读` : isFreeProvider() ? "逐段缓冲" : "逐段省额度";

    if (!state.chapter) {
      $("nowPlayingLine").textContent = "准备就绪 · 导入书籍即可听书";
      $("nowPlayingSub").textContent = `${pName} · ${modeHint}`;
      return;
    }
    const ch = state.chapter;
    const totalP = ch.paragraphs.length;
    const curP = Math.min(totalP, state.activeParaIndex + 1);
    const b = state.activeBatch;
    const rangeTxt = b && b.endIdx > b.startIdx ? `第 ${b.startIdx + 1}～${b.endIdx + 1} 段合并` : `第 ${curP}/${totalP} 段`;
    $("nowPlayingLine").textContent = `${ch.title} · ${rangeTxt}`;
    if (state.loadingPara !== -1) {
      $("nowPlayingSub").textContent = `${pName} · 正在合成（${modeHint}）…`;
    } else if (state.playing) {
      $("nowPlayingSub").textContent = `${pName} · 正在朗读（${modeHint}）`;
    } else {
      $("nowPlayingSub").textContent = `${pName} · 已暂停，点任意段落或按空格继续`;
    }
  }

  function persistProgress(chIdx, paraIdx) {
    if (!state.currentBookId) return;
    const targetBook = state.books.find((b) => b.id === state.currentBookId);
    if (targetBook) {
      targetBook.last_chapter = chIdx;
      targetBook.last_para = paraIdx;
    }
    api(`/api/books/${state.currentBookId}/progress`, {
      method: "POST",
      body: { chapter_index: chIdx, para_index: paraIdx },
    }).catch(() => {});
  }

  function stopPlayback() {
    playToken += 1;
    clearTimeout(batchPauseTimer);
    audioEl.pause();
    state.playing = false;
    state.loadingPara = -1;
    state.activeBatch = null;
    updateActiveHighlight(false);
  }

  async function playAtParagraph(paraIdx) {
    if (!state.chapter || !state.chapter.paragraphs.length) return;
    const total = state.chapter.paragraphs.length;
    if (paraIdx < 0) paraIdx = 0;
    if (paraIdx >= total) {
      // 播完本章
      if (state.sleepMode === "chapter") {
        stopPlayback();
        resetSleepTimer();
        showToast("本章已播完，定时自动停止");
        return;
      }
      if (state.currentChapterIndex + 1 < state.chapter.total_chapters) {
        await loadChapter(state.currentBookId, state.currentChapterIndex + 1, 0, true);
      } else {
        stopPlayback();
        showToast("全书已播完");
      }
      return;
    }

    clearAlert();
    clearTimeout(batchPauseTimer);
    const myToken = ++playToken;
    audioEl.pause();
    const batch = buildNarrationBatch(state.chapter.paragraphs, paraIdx);
    if (!batch) return;
    state.activeParaIndex = paraIdx;
    state.activeBatch = batch;
    state.playing = true;
    state.loadingPara = paraIdx;
    updateActiveHighlight(true);
    persistProgress(state.currentChapterIndex, paraIdx);

    try {
      const url = await fetchAudioBlobUrl(batch.text);
      if (myToken !== playToken) return;
      state.loadingPara = -1;
      updateActiveHighlight(false);
      audioEl.volume = getTargetVolumeGain();
      audioEl.src = url;
      await audioEl.play();
      // 免费语音预缓冲 2 批；在线按量接口仅预缓冲下 1 批省额度
      prefetchUpcoming(batch.endIdx + 1, isFreeProvider() ? 2 : 1);
    } catch (err) {
      if (myToken !== playToken) return;
      state.playing = false;
      state.loadingPara = -1;
      state.activeBatch = null;
      updateActiveHighlight(false);
      showAlert(err.message || "播放失败，请检查网络连接");
    }
  }

  function togglePlayPause() {
    if (!state.chapter) {
      showToast("请先选择或导入一本书");
      return;
    }
    if (state.playing) {
      clearTimeout(batchPauseTimer);
      audioEl.pause();
      state.playing = false;
      state.loadingPara = -1;
      updatePlayerUI();
      return;
    }
    if (audioEl.src && !audioEl.ended && audioEl.currentTime > 0 && state.activeBatch) {
      state.playing = true;
      audioEl.volume = getTargetVolumeGain();
      audioEl.play().catch(() => playAtParagraph(state.activeParaIndex));
      updatePlayerUI();
      prefetchUpcoming(state.activeBatch.endIdx + 1, isFreeProvider() ? 2 : 1);
    } else {
      playAtParagraph(state.activeParaIndex);
    }
  }

  async function openBook(bookId, autoPlay = false) {
    clearAlert();
    stopPlayback();
    try {
      const data = await api(`/api/books/${bookId}`);
      state.currentBookId = bookId;
      state.currentBookMeta = data.meta;
      state.toc = data.chapters || [];
      state.notes = data.notes || { bookmarks: [], highlights: [] };
      const startCh = Math.min(data.meta.last_chapter || 0, Math.max(0, state.toc.length - 1));
      const startPara = data.meta.last_para || 0;
      renderShelf();
      renderNotesPane();
      renderExportChapterSelectors();
      await loadChapter(bookId, startCh, startPara, autoPlay);
    } catch (err) {
      showAlert(err.message);
    }
  }

  async function loadChapter(bookId, chIdx, paraIdx = 0, autoPlay = false) {
    clearAlert();
    stopPlayback();
    try {
      const ch = await api(`/api/books/${bookId}/chapter/${chIdx}`);
      state.currentChapterIndex = ch.index;
      state.chapter = ch;
      state.activeParaIndex = Math.max(0, Math.min(paraIdx, Math.max(0, ch.paragraphs.length - 1)));
      renderToc(true);
      renderReader(true);
      renderExportChapterSelectors();
      persistProgress(ch.index, state.activeParaIndex);
      if (autoPlay) {
        playAtParagraph(state.activeParaIndex);
      } else if (isFreeProvider()) {
        // 仅微软免费语音在翻章时静默预加载，在线按量音源翻书不偷跑额度
        prefetchUpcoming(state.activeParaIndex, 2);
      }
    } catch (err) {
      showAlert(err.message);
    }
  }

  async function handleBookFile(file) {
    if (!file) return;
    const low = file.name.toLowerCase();
    if (!low.endsWith(".txt") && !low.endsWith(".epub")) {
      showAlert("目前支持导入 .txt 或 .epub 格式的电子书。");
      return;
    }
    clearAlert();
    showToast(`正在解析《${file.name}》…`);
    try {
      const dataUrl = await new Promise((resolve, reject) => {
        const reader = new FileReader();
        reader.onload = () => resolve(String(reader.result || ""));
        reader.onerror = () => reject(new Error("读取本地文件失败"));
        reader.readAsDataURL(file);
      });
      const res = await api("/api/books/import", {
        method: "POST",
        body: { filename: file.name, data_base64: dataUrl },
      });
      state.books = res.books || [];
      await openBook(res.book.id, false);
      switchSideTab("toc");
      showToast(`已导入《${res.book.title}》（共 ${res.book.chapter_count} 章）`);
    } catch (err) {
      showAlert(err.message);
    }
  }

  function switchSideTab(tab) {
    document.querySelectorAll(".side-tab").forEach((t) => {
      const on = t.dataset.sidetab === tab;
      t.classList.toggle("active", on);
      t.setAttribute("aria-selected", String(on));
    });
    $("pane-shelf").classList.toggle("active", tab === "shelf");
    $("pane-toc").classList.toggle("active", tab === "toc");
    $("pane-notes").classList.toggle("active", tab === "notes");
    if (tab === "toc") renderToc(true);
    if (tab === "notes") renderNotesPane();
  }

  function renderProviderBadge() {
    const p = (state.config && state.config.provider) || "edge";
    $("badgeProvider").textContent = getProviderLabel(p);
    $("btnProviderTrigger").classList.toggle("is-online-provider", p !== "edge");
  }

  function fillSelectOptions(sel, items) {
    sel.innerHTML = "";
    for (const item of items || []) {
      const opt = document.createElement("option");
      opt.value = item.id;
      opt.textContent = item.label;
      sel.appendChild(opt);
    }
  }

  function renderBottomVoiceSelect() {
    const cfg = state.config || {};
    const provider = cfg.provider || "edge";
    const presets = state.providerVoices[provider] || state.voices || [];
    const vs = $("voiceSelect");
    vs.innerHTML = "";

    if (provider === "openai_compat") {
      const cv = (cfg.custom_voice || "alloy").trim();
      const opt = document.createElement("option");
      opt.value = cv;
      opt.textContent = `自定义 · ${cv}`;
      vs.appendChild(opt);
      vs.value = cv;
      return;
    }

    const customVal =
      provider === "siliconflow"
        ? (cfg.siliconflow_custom_voice || "").trim()
        : provider === "minimax"
        ? (cfg.minimax_custom_voice || "").trim()
        : "";
    if (customVal) {
      const cOpt = document.createElement("option");
      cOpt.value = "__custom__";
      const short = customVal.length > 18 ? `${customVal.slice(0, 18)}…` : customVal;
      cOpt.textContent = `克隆音色 · ${short}`;
      vs.appendChild(cOpt);
    }
    for (const v of presets) {
      const opt = document.createElement("option");
      opt.value = v.id;
      opt.textContent = v.label;
      vs.appendChild(opt);
    }
    if (customVal) {
      vs.value = "__custom__";
    } else {
      const activeId = getActiveVoiceId(cfg);
      vs.value = activeId;
      if (!vs.value && presets.length) {
        vs.value = presets[0].id;
      }
    }
  }

  function renderSecretBadges() {
    const rows = [
      { key: "siliconflow", badge: $("sfKeyStatus"), clearBtn: $("btnClearSfKey") },
      { key: "minimax", badge: $("mmKeyStatus"), clearBtn: $("btnClearMmKey") },
      { key: "openai_compat", badge: $("customKeyStatus"), clearBtn: $("btnClearCustomKey") },
    ];
    for (const r of rows) {
      const st = (state.secretStatus && state.secretStatus[r.key]) || { has_key: false, masked: "" };
      const cleared = Boolean(state.pendingClearKeys[r.key]);
      if (st.has_key && !cleared) {
        r.badge.textContent = `已保存 (${st.masked})`;
        r.badge.classList.add("is-saved");
        r.clearBtn.classList.remove("hidden");
      } else {
        r.badge.textContent = cleared ? "保存后清除" : "未填写";
        r.badge.classList.remove("is-saved");
        r.clearBtn.classList.add("hidden");
      }
    }
  }

  function switchProviderTab(prov) {
    state.editingProvider = prov;
    document.querySelectorAll(".prov-tab").forEach((t) => {
      const on = t.dataset.prov === prov;
      t.classList.toggle("active", on);
      t.setAttribute("aria-selected", String(on));
    });
    document.querySelectorAll(".prov-pane").forEach((pane) => {
      pane.classList.toggle("active", pane.dataset.provPane === prov);
    });
    $("providerTestResult").classList.add("hidden");
  }

  function populateProviderForm() {
    const cfg = state.config || {};
    state.pendingClearKeys = { siliconflow: false, minimax: false, openai_compat: false };

    fillSelectOptions($("edgeVoiceSelect"), state.providerVoices.edge || state.voices);
    fillSelectOptions($("sfVoiceSelect"), state.providerVoices.siliconflow || []);
    fillSelectOptions($("mmVoiceSelect"), state.providerVoices.minimax || []);
    fillSelectOptions($("mmModelSelect"), state.minimaxModels || []);
    fillSelectOptions($("mmEmotionSelect"), state.minimaxEmotions || []);

    $("edgeVoiceSelect").value = cfg.edge_voice || cfg.voice || "zh-CN-YunxiNeural";
    $("sfVoiceSelect").value = cfg.siliconflow_voice || "FunAudioLLM/CosyVoice2-0.5B:anna";
    $("sfModel").value = cfg.siliconflow_model || "FunAudioLLM/CosyVoice2-0.5B";
    $("sfCustomVoice").value = cfg.siliconflow_custom_voice || "";
    $("sfBaseUrl").value = cfg.siliconflow_base_url || "https://api.siliconflow.cn/v1/audio/speech";
    $("sfApiKey").value = "";

    $("mmVoiceSelect").value = cfg.minimax_voice || "audiobook_male_1";
    $("mmModelSelect").value = cfg.minimax_model || "speech-2.8-hd";
    $("mmEmotionSelect").value = cfg.minimax_emotion || "";
    $("mmGroupId").value = cfg.minimax_group_id || "";
    $("mmCustomVoice").value = cfg.minimax_custom_voice || "";
    $("mmBaseUrl").value = cfg.minimax_base_url || "https://api.minimaxi.com/v1/t2a_v2";
    $("mmApiKey").value = "";

    $("customBaseUrl").value = cfg.custom_base_url || "";
    $("customModel").value = cfg.custom_model || "tts-1";
    $("customVoice").value = cfg.custom_voice || "alloy";
    $("customApiKey").value = "";

    const bc = typeof cfg.tts_batch_chars === "number" ? cfg.tts_batch_chars : 300;
    document.querySelectorAll(".batch-pick").forEach((b) => {
      b.classList.toggle("active", parseInt(b.dataset.batchPick, 10) === bc);
    });
    $("batchCharsHint").textContent = bc === 0 ? "当前：逐段发送" : `当前：约 ${bc} 字合并`;

    renderSecretBadges();
    switchProviderTab(cfg.provider || "edge");
  }

  function collectProviderDraft() {
    const prov = state.editingProvider || "edge";
    const activeBatchBtn = document.querySelector(".batch-pick.active");
    const batchChars = activeBatchBtn ? parseInt(activeBatchBtn.dataset.batchPick, 10) : 300;
    const draft = {
      provider: prov,
      tts_batch_chars: Number.isNaN(batchChars) ? 300 : batchChars,
      edge_voice: $("edgeVoiceSelect").value,
      siliconflow_voice: $("sfVoiceSelect").value,
      siliconflow_model: $("sfModel").value.trim() || "FunAudioLLM/CosyVoice2-0.5B",
      siliconflow_custom_voice: $("sfCustomVoice").value.trim(),
      siliconflow_base_url: $("sfBaseUrl").value.trim() || "https://api.siliconflow.cn/v1/audio/speech",
      minimax_voice: $("mmVoiceSelect").value,
      minimax_model: $("mmModelSelect").value,
      minimax_emotion: $("mmEmotionSelect").value,
      minimax_group_id: $("mmGroupId").value.trim(),
      minimax_custom_voice: $("mmCustomVoice").value.trim(),
      minimax_base_url: $("mmBaseUrl").value.trim() || "https://api.minimaxi.com/v1/t2a_v2",
      custom_base_url: $("customBaseUrl").value.trim(),
      custom_model: $("customModel").value.trim() || "tts-1",
      custom_voice: $("customVoice").value.trim() || "alloy",
      speed: (state.config && state.config.speed) || 1.0,
    };
    const sfKey = $("sfApiKey").value.trim();
    const mmKey = $("mmApiKey").value.trim();
    const cuKey = $("customApiKey").value.trim();
    if (sfKey) draft.siliconflow_api_key = sfKey;
    if (mmKey) draft.minimax_api_key = mmKey;
    if (cuKey) draft.custom_api_key = cuKey;
    if (state.pendingClearKeys.siliconflow) draft.clear_siliconflow_key = true;
    if (state.pendingClearKeys.minimax) draft.clear_minimax_key = true;
    if (state.pendingClearKeys.openai_compat) draft.clear_custom_key = true;
    return draft;
  }

  function showProviderTestMsg(kind, text) {
    const el = $("providerTestResult");
    el.className = `prov-test-msg ${kind === "ok" ? "is-ok" : kind === "err" ? "is-err" : ""}`;
    el.textContent = text;
    el.classList.remove("hidden");
  }

  function openPopover(name, anchorBtn) {
    const map = {
      provider: $("popoverProvider"),
      pron: $("popoverPron"),
      export: $("popoverExport"),
      reader: $("popoverReader"),
      search: $("popoverSearch"),
    };
    const next = state.activePopover === name ? null : name;
    state.activePopover = next;
    Object.entries(map).forEach(([k, el]) => el.classList.toggle("hidden", k !== next));
    document.querySelectorAll(".tool-trigger").forEach((b) => {
      const open = b.dataset.tool === next;
      b.classList.toggle("active", open);
      b.setAttribute("aria-expanded", String(open));
    });
    if (next === "provider") {
      populateProviderForm();
    }
    if (next === "reader") {
      applyReadingAppearance();
    }
    if (next && anchorBtn) {
      const pop = map[next];
      const rect = anchorBtn.getBoundingClientRect();
      const w = pop.offsetWidth || 410;
      const left = Math.max(12, Math.min(rect.right - w, window.innerWidth - w - 12));
      const top = Math.max(54, Math.min(rect.bottom + 8, window.innerHeight - 260));
      pop.style.left = `${left}px`;
      pop.style.top = `${top}px`;
      pop.style.right = "auto";
    }
    if (next === "search") {
      setTimeout(() => $("bookSearchInput").focus(), 20);
    }
  }

  function closePopovers() {
    if (!state.activePopover) return;
    openPopover(state.activePopover, null);
  }

  function renderPronunciation() {
    const ul = $("pronList");
    const entries = Object.entries(state.pronunciation || {});
    $("badgePron").textContent = String(entries.length);
    ul.innerHTML = "";
    if (!entries.length) {
      ul.innerHTML = '<li class="pron-row"><span class="hint-text" style="margin:0">暂无纠音规则</span></li>';
      return;
    }
    for (const [src, dst] of entries) {
      const li = document.createElement("li");
      li.className = "pron-row";
      li.innerHTML = `<span>${escapeHtml(src)} → <span class="pron-dst">${escapeHtml(dst)}</span></span><button type="button" class="mini-pill">删除</button>`;
      li.querySelector("button").addEventListener("click", async () => {
        delete state.pronunciation[src];
        await persistPronunciation();
      });
      ul.appendChild(li);
    }
  }

  async function persistPronunciation() {
    try {
      const res = await api("/api/pronunciation", {
        method: "POST",
        body: { rules: state.pronunciation },
      });
      state.pronunciation = res.pronunciation || {};
      clearPrefetchCache();
      renderPronunciation();
      showToast("多音字已更新");
    } catch (err) {
      showAlert(err.message);
    }
  }

  function renderCacheStats() {
    const cs = state.cacheStats || { count: 0, bytes: 0 };
    const mb = cs.bytes > 0 ? (cs.bytes / (1024 * 1024)).toFixed(1) : "0";
    $("cacheStatsText").textContent = cs.count > 0 ? `语音缓存：${cs.count} 段（${mb} MB）` : "语音缓存：0 段";
  }

  function resetSleepTimer() {
    clearInterval(sleepInterval);
    sleepInterval = null;
    state.sleepMode = "off";
    state.sleepDeadline = 0;
    $("sleepSelect").value = "off";
    $("sleepCountdown").classList.add("hidden");
  }

  function applySleepMode(val) {
    clearInterval(sleepInterval);
    sleepInterval = null;
    state.sleepMode = val;
    const badge = $("sleepCountdown");
    if (val === "off") {
      badge.classList.add("hidden");
      return;
    }
    if (val === "chapter") {
      badge.textContent = "本章完停";
      badge.classList.remove("hidden");
      showToast("已设定时：播完本章自动停止");
      return;
    }
    const mins = parseInt(val, 10);
    state.sleepDeadline = Date.now() + mins * 60 * 1000;
    const tick = () => {
      const rem = Math.max(0, state.sleepDeadline - Date.now());
      if (rem <= 0) {
        stopPlayback();
        resetSleepTimer();
        showToast("定时时间到，已自动暂停");
        return;
      }
      const m = Math.floor(rem / 60000);
      const s = Math.floor((rem % 60000) / 1000);
      badge.textContent = `${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`;
      badge.classList.remove("hidden");
    };
    tick();
    sleepInterval = setInterval(tick, 1000);
    showToast(`已设定时：${mins} 分钟后停止`);
  }

  function renderExportStatus(st) {
    if (!st) return;
    state.exportRunning = Boolean(st.running);
    $("exportRunningDot").classList.toggle("hidden", !st.running);
    $("btnStartExport").disabled = st.running;
    $("btnCancelExport").classList.toggle("hidden", !st.running);
    if (st.out_dir) state.lastExportDir = st.out_dir;
    $("btnOpenBookOut").classList.toggle("hidden", !st.out_dir || st.running);

    if (st.running || st.label || st.error) {
      $("exportProgressBox").classList.remove("hidden");
      $("exportProgressLabel").textContent = st.error ? `失败：${st.error}` : st.label || "处理中…";
      $("exportProgressPct").textContent = `${st.pct || 0}%`;
      $("exportProgressFill").style.width = `${st.pct || 0}%`;
    }
  }

  function startExportPoll() {
    clearInterval(exportPollTimer);
    exportPollTimer = setInterval(async () => {
      try {
        const st = await api("/api/export/status");
        renderExportStatus(st);
        if (!st.running) {
          clearInterval(exportPollTimer);
          exportPollTimer = null;
          if (!st.error && !st.cancelled && st.files && st.files.length) {
            showToast(`导出完成：共 ${st.files.length} 章 MP3`);
          }
        }
      } catch {
        // ignore transient poll errors
      }
    }, 500);
  }

  async function saveConfigPatch(patch) {
    try {
      const res = await api("/api/config", { method: "POST", body: patch });
      state.config = res.config;
      if (res.secret_status) {
        state.secretStatus = res.secret_status;
      }
      return res;
    } catch (err) {
      showAlert(err.message);
      return null;
    }
  }

  function bindEvents() {
    $("alertClose").addEventListener("click", clearAlert);

    audioEl.addEventListener("timeupdate", () => {
      if (!state.playing || !audioEl.duration || !Number.isFinite(audioEl.duration)) return;
      // 1. 段尾 90ms 平滑淡出，防止电脑耳机切段咔哒/摩擦音
      const rem = audioEl.duration - audioEl.currentTime;
      const targetGain = getTargetVolumeGain();
      if (audioEl.duration > 0.35 && rem <= 0.09 && rem >= 0) {
        audioEl.volume = Math.max(0, targetGain * (rem / 0.09));
      } else {
        audioEl.volume = targetGain;
      }
      // 2. 合并连读时，按字数比例实时推进当前高亮段落
      const b = state.activeBatch;
      if (b && b.endIdx > b.startIdx) {
        const ratio = Math.max(0, Math.min(0.999, audioEl.currentTime / audioEl.duration));
        const targetChar = ratio * b.totalChars;
        let acc = 0;
        let estIdx = b.startIdx;
        for (let i = 0; i < b.charLengths.length; i++) {
          acc += b.charLengths[i];
          if (targetChar <= acc) {
            estIdx = b.startIdx + i;
            break;
          }
        }
        if (estIdx !== state.activeParaIndex) {
          state.activeParaIndex = estIdx;
          updateActiveHighlight(true);
          persistProgress(state.currentChapterIndex, estIdx);
        }
      }
    });

    audioEl.addEventListener("ended", () => {
      if (!state.playing) return;
      const nextIdx = (state.activeBatch ? state.activeBatch.endIdx : state.activeParaIndex) + 1;
      const tokenSnapshot = playToken;
      clearTimeout(batchPauseTimer);
      batchPauseTimer = setTimeout(() => {
        if (state.playing && tokenSnapshot === playToken) {
          playAtParagraph(nextIdx);
        }
      }, 260);
    });

    $("bookFileInput").addEventListener("change", (e) => {
      const f = e.target.files && e.target.files[0];
      e.target.value = "";
      handleBookFile(f);
    });

    // 全窗口拖拽导入
    let dragDepth = 0;
    window.addEventListener("dragenter", (e) => {
      e.preventDefault();
      dragDepth += 1;
      $("dropOverlay").classList.remove("hidden");
    });
    window.addEventListener("dragover", (e) => e.preventDefault());
    window.addEventListener("dragleave", () => {
      dragDepth = Math.max(0, dragDepth - 1);
      if (dragDepth === 0) $("dropOverlay").classList.add("hidden");
    });
    window.addEventListener("drop", (e) => {
      e.preventDefault();
      dragDepth = 0;
      $("dropOverlay").classList.add("hidden");
      const f = e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files[0];
      if (f) handleBookFile(f);
    });

    document.querySelectorAll(".side-tab").forEach((t) => {
      t.addEventListener("click", () => switchSideTab(t.dataset.sidetab));
    });
    $("tocSearch").addEventListener("input", () => renderToc(false));

    document.querySelectorAll(".tool-trigger").forEach((b) => {
      b.addEventListener("click", (e) => {
        e.stopPropagation();
        openPopover(b.dataset.tool, b);
      });
    });
    document.querySelectorAll("[data-close-popover]").forEach((b) => {
      b.addEventListener("click", closePopovers);
    });
    document.addEventListener("click", (e) => {
      if (!state.activePopover) return;
      if (e.target.closest(".popover") || e.target.closest(".tool-trigger")) return;
      closePopovers();
    });

    // 播放控制
    $("btnPlayToggle").addEventListener("click", togglePlayPause);
    $("btnPrevPara").addEventListener("click", () => playAtParagraph(state.activeParaIndex - 1));
    $("btnNextPara").addEventListener("click", () => playAtParagraph(state.activeParaIndex + 1));
    const goPrevCh = () => {
      if (state.currentChapterIndex > 0) {
        loadChapter(state.currentBookId, state.currentChapterIndex - 1, 0, state.playing);
      }
    };
    const goNextCh = () => {
      if (state.chapter && state.currentChapterIndex + 1 < state.chapter.total_chapters) {
        loadChapter(state.currentBookId, state.currentChapterIndex + 1, 0, state.playing);
      }
    };
    $("btnPrevCh").addEventListener("click", goPrevCh);
    $("btnNextCh").addEventListener("click", goNextCh);
    $("btnChPrevBottom").addEventListener("click", goPrevCh);
    $("btnChNextBottom").addEventListener("click", goNextCh);

    // 键盘快捷键：空格播停，左右键跳段，[ / ] 翻章，B 书签，F 专注，Ctrl+F 搜全书
    document.addEventListener("keydown", (e) => {
      if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "f") {
        if (state.currentBookId) {
          e.preventDefault();
          if (state.activePopover !== "search") {
            openPopover("search", $("btnSearchBook"));
          } else {
            $("bookSearchInput").focus();
          }
        }
        return;
      }
      if (e.key === "Escape") {
        if (!$("noteEditorPop").classList.contains("hidden")) {
          closeNoteEditor();
          return;
        }
        if (state.activePopover) {
          closePopovers();
          return;
        }
        if (state.focusMode) {
          setFocusMode(false);
        }
        return;
      }
      const tag = (e.target && e.target.tagName) || "";
      if (tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT") return;
      if (e.code === "Space") {
        e.preventDefault();
        togglePlayPause();
      } else if (e.key === "ArrowLeft") {
        e.preventDefault();
        playAtParagraph(state.activeParaIndex - 1);
      } else if (e.key === "ArrowRight") {
        e.preventDefault();
        playAtParagraph(state.activeParaIndex + 1);
      } else if (e.key === "[") {
        e.preventDefault();
        goPrevCh();
      } else if (e.key === "]") {
        e.preventDefault();
        goNextCh();
      } else if (e.key.toLowerCase() === "b") {
        e.preventDefault();
        $("btnBookmarkToggle").click();
      } else if (e.key.toLowerCase() === "f") {
        e.preventDefault();
        setFocusMode(!state.focusMode);
      }
    });

    // 多看式阅读功能：护眼主题、精细排版、书签、笔记、划词、全书搜索、进度滑块、专注与自动滚屏
    document.querySelectorAll("[data-theme-pick]").forEach((btn) => {
      btn.addEventListener("click", () => {
        state.config.theme = btn.dataset.themePick;
        applyReadingAppearance();
        saveConfigPatch({ theme: state.config.theme });
      });
    });
    document.querySelectorAll("[data-font-pick]").forEach((btn) => {
      btn.addEventListener("click", () => {
        state.config.font_family = btn.dataset.fontPick;
        applyReadingAppearance();
        saveConfigPatch({ font_family: state.config.font_family });
      });
    });
    document.querySelectorAll("[data-lh-pick]").forEach((btn) => {
      btn.addEventListener("click", () => {
        state.config.line_height = parseFloat(btn.dataset.lhPick) || 1.9;
        applyReadingAppearance();
        saveConfigPatch({ line_height: state.config.line_height });
      });
    });
    document.querySelectorAll("[data-gap-pick]").forEach((btn) => {
      btn.addEventListener("click", () => {
        state.config.para_gap = parseInt(btn.dataset.gapPick, 10) || 12;
        applyReadingAppearance();
        saveConfigPatch({ para_gap: state.config.para_gap });
      });
    });
    document.querySelectorAll("[data-width-pick]").forEach((btn) => {
      btn.addEventListener("click", () => {
        state.config.page_width = parseInt(btn.dataset.widthPick, 10) || 740;
        applyReadingAppearance();
        saveConfigPatch({ page_width: state.config.page_width });
      });
    });
    $("cfgClickToSpeak").addEventListener("change", (e) => {
      state.config.click_to_speak = e.target.checked;
      applyReadingAppearance();
      saveConfigPatch({ click_to_speak: state.config.click_to_speak });
      showToast(state.config.click_to_speak ? "已开启：点击段落直接朗读" : "已切至纯阅读：点击段落不自动发声");
    });

    // 书签切换 & 笔记面板筛选/导出
    $("btnBookmarkToggle").addEventListener("click", async () => {
      if (!state.currentBookId || !state.chapter) {
        showToast("请先打开一本书");
        return;
      }
      try {
        const res = await api(`/api/books/${state.currentBookId}/bookmarks/toggle`, {
          method: "POST",
          body: {
            chapter_index: state.currentChapterIndex,
            para_index: state.activeParaIndex,
          },
        });
        state.notes = res.notes || state.notes;
        renderNotesPane();
        renderReader(false);
        showToast(res.added ? "已加入书签" : "已取消该段书签");
      } catch (err) {
        showAlert(err.message);
      }
    });

    document.querySelectorAll(".note-filter").forEach((btn) => {
      btn.addEventListener("click", () => {
        state.noteFilter = btn.dataset.noteFilter || "all";
        document.querySelectorAll(".note-filter").forEach((b) => {
          b.classList.toggle("active", b === btn);
        });
        renderNotesPane();
      });
    });

    $("btnExportNotes").addEventListener("click", () => {
      if (!state.currentBookId) return;
      const total = (state.notes.bookmarks || []).length + (state.notes.highlights || []).length;
      if (!total) {
        showToast("当前书还没有书签或划线笔记");
        return;
      }
      window.location.href = `/api/books/${state.currentBookId}/notes/export`;
      showToast("正在下载 Markdown 读书笔记…");
    });

    // 划词气泡与笔记编辑浮层
    $("readerArticle").addEventListener("mouseup", () => setTimeout(handleReaderSelection, 10));
    $("readerScroll").addEventListener("scroll", hideSelectionBar);
    document.addEventListener("mousedown", (e) => {
      if (!e.target.closest("#selectionBar")) {
        if (!e.target.closest("#readerArticle")) hideSelectionBar();
      }
    });
    document.querySelectorAll("[data-sel-hl]").forEach((btn) => {
      btn.addEventListener("mousedown", (e) => e.preventDefault());
      btn.addEventListener("click", () => {
        if (state.pendingSelection) {
          saveQuickHighlight(state.pendingSelection, btn.dataset.selHl);
        }
      });
    });
    $("btnSelNote").addEventListener("mousedown", (e) => e.preventDefault());
    $("btnSelNote").addEventListener("click", () => {
      if (!state.pendingSelection) return;
      const sel = { ...state.pendingSelection };
      hideSelectionBar();
      openNoteEditorForSelection(sel, "gold");
    });
    $("btnSelCopy").addEventListener("mousedown", (e) => e.preventDefault());
    $("btnSelCopy").addEventListener("click", async () => {
      if (!state.pendingSelection) return;
      try {
        await navigator.clipboard.writeText(state.pendingSelection.quote);
        showToast("已复制选中句子");
      } catch {
        showToast("请使用 Ctrl+C 复制");
      }
      hideSelectionBar();
      window.getSelection()?.removeAllRanges();
    });
    $("btnSelSpeak").addEventListener("mousedown", (e) => e.preventDefault());
    $("btnSelSpeak").addEventListener("click", () => {
      if (!state.pendingSelection) return;
      const idx = state.pendingSelection.paraIndex;
      hideSelectionBar();
      window.getSelection()?.removeAllRanges();
      playAtParagraph(idx);
    });

    document.querySelectorAll("[data-note-color]").forEach((dot) => {
      dot.addEventListener("click", () => setNoteEditorColor(dot.dataset.noteColor));
    });
    $("btnCloseNoteEditor").addEventListener("click", closeNoteEditor);
    $("btnSaveNote").addEventListener("click", async () => {
      const ed = state.editingHighlight;
      if (!ed || !state.currentBookId) return;
      const color = getNoteEditorColor();
      const note = $("noteEditorText").value.trim();
      try {
        const body =
          ed.mode === "edit"
            ? {
                id: ed.id,
                chapter_index: ed.chapter_index,
                para_index: ed.para_index,
                start: ed.start,
                end: ed.end,
                color,
                note,
              }
            : {
                chapter_index: ed.chapterIndex,
                para_index: ed.paraIndex,
                start: ed.start,
                end: ed.end,
                color,
                note,
              };
        const res = await api(`/api/books/${state.currentBookId}/highlights/upsert`, {
          method: "POST",
          body,
        });
        state.notes = res.notes || state.notes;
        window.getSelection()?.removeAllRanges();
        closeNoteEditor();
        renderNotesPane();
        renderReader(false);
        showToast("划线笔记已保存");
      } catch (err) {
        showAlert(err.message);
      }
    });
    $("btnDeleteHighlight").addEventListener("click", async () => {
      const ed = state.editingHighlight;
      if (!ed || !ed.id || !state.currentBookId) return;
      try {
        const res = await api(`/api/books/${state.currentBookId}/highlights/delete`, {
          method: "POST",
          body: { id: ed.id },
        });
        state.notes = res.notes || state.notes;
        closeNoteEditor();
        renderNotesPane();
        renderReader(false);
        showToast("已删除该条划线");
      } catch (err) {
        showAlert(err.message);
      }
    });

    // 全书全文搜索
    $("bookSearchForm").addEventListener("submit", async (e) => {
      e.preventDefault();
      if (!state.currentBookId) {
        showToast("请先打开一本书");
        return;
      }
      const q = $("bookSearchInput").value.trim();
      if (!q) {
        $("bookSearchMeta").textContent = "请输入要搜索的关键词。";
        $("bookSearchList").innerHTML = "";
        return;
      }
      $("bookSearchMeta").textContent = `正在全书搜索「${q}」…`;
      try {
        const res = await api(`/api/books/${state.currentBookId}/search?q=${encodeURIComponent(q)}&limit=80`);
        const list = $("bookSearchList");
        list.innerHTML = "";
        if (!res.total_matches) {
          $("bookSearchMeta").textContent = `全书未找到包含「${q}」的段落。`;
          return;
        }
        $("bookSearchMeta").textContent = res.truncated
          ? `共找到 ${res.total_matches} 处（展示前 ${res.results.length} 处），点击即可跳转：`
          : `共找到 ${res.total_matches} 处，点击即可跳转：`;
        for (const hit of res.results) {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "search-hit";
          const s = hit.snippet || "";
          const ms = hit.match_start || 0;
          const ml = hit.match_len || 0;
          const before = escapeHtml(s.slice(0, ms));
          const mid = escapeHtml(s.slice(ms, ms + ml));
          const after = escapeHtml(s.slice(ms + ml));
          btn.innerHTML = `
            <span class="search-hit-ch">${escapeHtml(hit.chapter_title)} · 第 ${hit.para_index + 1} 段</span>
            <span class="search-hit-snip">${before}<mark>${mid}</mark>${after}</span>
          `;
          btn.addEventListener("click", () => {
            closePopovers();
            jumpToLocation(hit.chapter_index, hit.para_index);
          });
          list.appendChild(btn);
        }
      } catch (err) {
        $("bookSearchMeta").textContent = `搜索失败：${err.message}`;
      }
    });

    // 章节进度滑块快速跳章
    $("bookProgressSlider").addEventListener("input", (e) => {
      const idx = parseInt(e.target.value, 10) || 0;
      const ch = state.toc[idx];
      $("sliderPreviewHint").textContent = ch ? `${idx + 1}. ${ch.title}` : `第 ${idx + 1} 章`;
    });
    $("bookProgressSlider").addEventListener("change", (e) => {
      const idx = parseInt(e.target.value, 10) || 0;
      if (state.currentBookId && idx !== state.currentChapterIndex) {
        loadChapter(state.currentBookId, idx, 0, state.playing);
      }
    });

    // 专注阅读与自动滚屏
    $("btnFocusToggle").addEventListener("click", () => setFocusMode(!state.focusMode));
    $("btnExitFocus").addEventListener("click", () => setFocusMode(false));

    $("btnAutoScrollToggle").addEventListener("click", () => {
      if (state.autoScrollActive) stopAutoScroll();
      else startAutoScroll();
    });
    $("btnAutoScrollStop").addEventListener("click", stopAutoScroll);
    $("btnAutoScrollPause").addEventListener("click", () => {
      state.autoScrollPaused = !state.autoScrollPaused;
      $("btnAutoScrollPause").textContent = state.autoScrollPaused ? "继续" : "暂停";
    });
    document.querySelectorAll("[data-scroll-spd]").forEach((btn) => {
      btn.addEventListener("click", () => {
        state.autoScrollSpeed = parseInt(btn.dataset.scrollSpd, 10) || 2;
        document.querySelectorAll("[data-scroll-spd]").forEach((b) => {
          b.classList.toggle("active", b === btn);
        });
        saveConfigPatch({ auto_scroll_speed: state.autoScrollSpeed });
      });
    });

    // 音源弹窗交互
    document.querySelectorAll(".batch-pick").forEach((btn) => {
      btn.addEventListener("click", () => {
        const val = parseInt(btn.dataset.batchPick, 10) || 0;
        document.querySelectorAll(".batch-pick").forEach((b) => b.classList.toggle("active", b === btn));
        $("batchCharsHint").textContent = val === 0 ? "当前：逐段发送" : `当前：约 ${val} 字合并`;
      });
    });

    // 底栏应用内音量实时调节
    const applyVolume = (pct, persist = false) => {
      const clamped = Math.max(0, Math.min(100, Math.round(pct)));
      const vol = clamped / 100;
      state.config.volume = vol;
      renderVolumeUI();
      if (persist) saveConfigPatch({ volume: vol });
    };
    $("volumeSlider").addEventListener("input", (e) => applyVolume(parseInt(e.target.value, 10) || 0, false));
    $("volumeSlider").addEventListener("change", (e) => applyVolume(parseInt(e.target.value, 10) || 0, true));
    $("btnVolMute").addEventListener("click", () => {
      const cur = typeof state.config.volume === "number" ? state.config.volume : 1.0;
      applyVolume(cur > 0 ? 0 : Math.round((lastNonZeroVolume || 0.8) * 100), true);
    });

    document.querySelectorAll(".prov-tab").forEach((tab) => {
      tab.addEventListener("click", () => switchProviderTab(tab.dataset.prov));
    });
    $("btnSfResetUrl").addEventListener("click", () => {
      $("sfBaseUrl").value = "https://api.siliconflow.cn/v1/audio/speech";
    });
    $("btnMmCnUrl").addEventListener("click", () => {
      $("mmBaseUrl").value = "https://api.minimaxi.com/v1/t2a_v2";
    });
    $("btnMmIntlUrl").addEventListener("click", () => {
      $("mmBaseUrl").value = "https://api.minimax.io/v1/t2a_v2";
    });
    $("btnClearSfKey").addEventListener("click", () => {
      state.pendingClearKeys.siliconflow = true;
      $("sfApiKey").value = "";
      renderSecretBadges();
    });
    $("btnClearMmKey").addEventListener("click", () => {
      state.pendingClearKeys.minimax = true;
      $("mmApiKey").value = "";
      renderSecretBadges();
    });
    $("btnClearCustomKey").addEventListener("click", () => {
      state.pendingClearKeys.openai_compat = true;
      $("customApiKey").value = "";
      renderSecretBadges();
    });

    $("btnTestProvider").addEventListener("click", async () => {
      const draft = collectProviderDraft();
      const btn = $("btnTestProvider");
      btn.disabled = true;
      showProviderTestMsg("info", `正在连接「${getProviderLabel(draft.provider)}」生成试听音频…`);
      try {
        const resp = await fetch("/api/tts/test", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(draft),
        });
        if (!resp.ok) {
          const err = await resp.json().catch(() => ({}));
          throw new Error(err.error || `测试失败（HTTP ${resp.status}）`);
        }
        const blob = await resp.blob();
        if (testBlobUrl) {
          try {
            URL.revokeObjectURL(testBlobUrl);
          } catch {
            // ignore
          }
        }
        testBlobUrl = URL.createObjectURL(blob);
        testAudioEl.pause();
        testAudioEl.src = testBlobUrl;
        await testAudioEl.play().catch(() => {});
        showProviderTestMsg("ok", `试听成功（${getProviderLabel(draft.provider)}），正在播放测试语音。点「保存并启用」即可切到这个音源。`);
      } catch (err) {
        showProviderTestMsg("err", err.message || "试听测试失败");
      } finally {
        btn.disabled = false;
      }
    });

    $("btnSaveProvider").addEventListener("click", async () => {
      const draft = collectProviderDraft();
      if (draft.provider === "openai_compat" && !draft.custom_base_url) {
        showProviderTestMsg("err", "请先填写自定义语音接口地址（如 http://127.0.0.1:8000/v1/audio/speech）。");
        return;
      }
      const res = await saveConfigPatch(draft);
      if (!res) return;
      clearPrefetchCache();
      renderProviderBadge();
      renderBottomVoiceSelect();
      updatePlayerUI();
      closePopovers();
      showToast(`已切换音源：${getProviderLabel(state.config.provider)}`);
      if (state.playing) {
        playAtParagraph(state.activeParaIndex);
      }
    });

    // 音色、语速、字号、定时
    $("voiceSelect").addEventListener("change", (e) => {
      const val = e.target.value;
      if (val === "__custom__") return;
      const p = state.config.provider || "edge";
      const patch = { voice: val };
      if (p === "siliconflow") {
        state.config.siliconflow_voice = val;
        state.config.siliconflow_custom_voice = "";
        patch.siliconflow_voice = val;
        patch.siliconflow_custom_voice = "";
      } else if (p === "minimax") {
        state.config.minimax_voice = val;
        state.config.minimax_custom_voice = "";
        patch.minimax_voice = val;
        patch.minimax_custom_voice = "";
      } else if (p === "edge") {
        state.config.edge_voice = val;
        patch.edge_voice = val;
      }
      state.config.voice = val;
      clearPrefetchCache();
      renderBottomVoiceSelect();
      saveConfigPatch(patch);
      if (state.playing) playAtParagraph(state.activeParaIndex);
    });
    $("speedSelect").addEventListener("change", (e) => {
      state.config.speed = parseFloat(e.target.value) || 1.0;
      clearPrefetchCache();
      saveConfigPatch({ speed: state.config.speed });
      if (state.playing) playAtParagraph(state.activeParaIndex);
    });
    $("sleepSelect").addEventListener("change", (e) => applySleepMode(e.target.value));

    const changeFont = (delta) => {
      const next = Math.max(14, Math.min(30, (state.config.font_size || 19) + delta));
      state.config.font_size = next;
      applyReadingAppearance();
      saveConfigPatch({ font_size: next });
    };
    $("btnFontDec").addEventListener("click", () => changeFont(-1));
    $("btnFontInc").addEventListener("click", () => changeFont(1));

    // 多音字
    $("pronForm").addEventListener("submit", async (e) => {
      e.preventDefault();
      const src = $("pronSrc").value.trim();
      const dst = $("pronDst").value.trim();
      if (!src || !dst) return;
      state.pronunciation[src] = dst;
      $("pronSrc").value = "";
      $("pronDst").value = "";
      await persistPronunciation();
    });

    // 导出 MP3
    $("btnExpThisChapter").addEventListener("click", () => {
      $("expStartCh").value = String(state.currentChapterIndex);
      $("expEndCh").value = String(state.currentChapterIndex);
    });
    $("btnExpNext10").addEventListener("click", () => {
      const maxIdx = Math.max(0, state.toc.length - 1);
      $("expStartCh").value = String(state.currentChapterIndex);
      $("expEndCh").value = String(Math.min(maxIdx, state.currentChapterIndex + 9));
    });
    $("btnExpAll").addEventListener("click", () => {
      const maxIdx = Math.max(0, state.toc.length - 1);
      $("expStartCh").value = "0";
      $("expEndCh").value = String(maxIdx);
    });
    $("cfgExportLrc").addEventListener("change", (e) => {
      state.config.export_lrc = e.target.checked;
      saveConfigPatch({ export_lrc: state.config.export_lrc });
    });

    $("btnStartExport").addEventListener("click", async () => {
      if (!state.currentBookId) {
        showToast("请先选择一本书");
        return;
      }
      clearAlert();
      try {
        const res = await api("/api/export/start", {
          method: "POST",
          body: {
            book_id: state.currentBookId,
            start_chapter: parseInt($("expStartCh").value, 10) || 0,
            end_chapter: parseInt($("expEndCh").value, 10) || 0,
            include_lrc: $("cfgExportLrc").checked,
            voice: getActiveVoiceId(state.config),
            speed: state.config.speed,
          },
        });
        renderExportStatus(res.export_status);
        startExportPoll();
      } catch (err) {
        showAlert(err.message);
      }
    });

    $("btnCancelExport").addEventListener("click", async () => {
      await api("/api/export/cancel", { method: "POST", body: {} }).catch(() => {});
    });

    $("btnClearCache").addEventListener("click", async () => {
      try {
        const res = await api("/api/cache/clear", { method: "POST", body: {} });
        clearPrefetchCache();
        state.cacheStats = res.cache_stats || { count: 0, bytes: 0 };
        renderCacheStats();
        showToast(`已清空 ${res.deleted || 0} 段语音缓存`);
      } catch (err) {
        showAlert(err.message);
      }
    });

    const openOutDir = async (folder = "") => {
      try {
        const res = await api("/api/open-output", { method: "POST", body: { folder } });
        showToast(`已打开：${res.output_dir}`);
      } catch (err) {
        showAlert(err.message);
      }
    };
    $("btnOpenOutput").addEventListener("click", () => {
      const folder = (state.currentBookMeta && state.currentBookMeta.title) || "";
      openOutDir(folder);
    });
    $("btnOpenBookOut").addEventListener("click", () => {
      const folder = (state.currentBookMeta && state.currentBookMeta.title) || "";
      openOutDir(folder);
    });
  }

  async function init() {
    bindEvents();
    try {
      const data = await api("/api/state");
      state.books = data.books || [];
      state.config = data.config;
      state.pronunciation = data.pronunciation || {};
      state.voices = data.voices || [];
      state.providers = data.providers || [];
      state.providerVoices = data.provider_voices || { edge: state.voices };
      state.minimaxModels = data.minimax_models || [];
      state.minimaxEmotions = data.minimax_emotions || [];
      state.secretStatus = data.secret_status || state.secretStatus;
      state.cacheStats = data.cache_stats || { count: 0, bytes: 0 };

      state.autoScrollSpeed = state.config.auto_scroll_speed || 2;
      renderProviderBadge();
      renderBottomVoiceSelect();
      renderVolumeUI();
      applyReadingAppearance();
      $("speedSelect").value = String(state.config.speed || 1);
      $("cfgExportLrc").checked = state.config.export_lrc !== false;

      renderPronunciation();
      renderCacheStats();
      renderShelf();
      if (data.export_status && data.export_status.running) {
        renderExportStatus(data.export_status);
        startExportPoll();
      }
      if (state.books.length) {
        await openBook(state.books[0].id, false);
      } else {
        renderEmptyReader();
      }
    } catch (err) {
      showAlert(`初始化失败：${err.message}`);
    }
  }

  init();
})();
