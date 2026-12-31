(() => {
  "use strict";

  const $ = (id) => document.getElementById(id);

  const state = {
    books: [],
    config: null,
    pronunciation: {},
    providers: [],
    providerVoices: {},
    minimaxModels: [],
    minimaxEmotions: [],
    secretStatus: {
      minimax: { has_key: false, masked: "" },
      siliconflow: { has_key: false, masked: "" },
      openai_compat: { has_key: false, masked: "" },
    },
    cacheStats: { count: 0, bytes: 0 },
    update: null,
    player: {
      playing: false,
      loading: false,
      book_id: "",
      chapter_index: 0,
      para_index: 0,
      sleep_mode: "off",
      sleep_remaining_sec: 0,
      error: "",
      seq: 0,
    },
    currentBookId: "",
    currentBookMeta: null,
    toc: [],
    notes: { bookmarks: [], highlights: [] },
    noteFilter: "all",
    currentChapterIndex: 0,
    chapter: null,
    activeParaIndex: 0,
    openSheet: null,
    editingProvider: "system",
    pendingClearKeys: { minimax: false, siliconflow: false, openai_compat: false },
    editingNote: null,
    focusMode: false,
    autoScrollActive: false,
    autoScrollPaused: false,
    autoScrollSpeed: 2,
    lastPlayerError: "",
  };

  const testAudioEl = new Audio();
  let testBlobUrl = "";
  let toastTimer = null;
  let pollTimer = null;
  let updatePollTimer = null;
  let autoScrollRaf = 0;
  let autoScrollLastTs = 0;
  let autoScrollCarry = 0;
  let longPressTimer = 0;
  let suppressClickUntil = 0;
  let lastNonZeroVolume = 1.0;
  let volThrottleTs = 0;

  function showToast(msg) {
    const el = $("toast");
    el.textContent = msg;
    el.classList.remove("hidden");
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => el.classList.add("hidden"), 2500);
  }

  function showAlert(msg) {
    $("alertText").textContent = msg;
    $("alertBanner").classList.remove("hidden");
  }

  function clearAlert() {
    $("alertBanner").classList.add("hidden");
  }

  function escapeHtml(s) {
    return String(s || "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function formatCharCount(n) {
    if (n >= 10000) return `${(n / 10000).toFixed(1)}万字`;
    return `${n}字`;
  }

  function getProviderLabel(id) {
    return { system: "手机离线", minimax: "MiniMax", siliconflow: "硅基流动", openai_compat: "自定义" }[id] || "手机离线";
  }

  function getActiveVoiceId(cfg = state.config) {
    if (!cfg) return "system_default";
    const p = cfg.provider || "system";
    if (p === "minimax") return (cfg.minimax_custom_voice || "").trim() || cfg.minimax_voice || "audiobook_male_1";
    if (p === "siliconflow") return (cfg.siliconflow_custom_voice || "").trim() || cfg.siliconflow_voice || "FunAudioLLM/CosyVoice2-0.5B:anna";
    if (p === "openai_compat") return (cfg.custom_voice || "").trim() || "alloy";
    return cfg.system_voice || "system_default";
  }

  async function api(url, options = {}) {
    const opts = { ...options };
    if (opts.body && typeof opts.body !== "string") {
      opts.headers = { "Content-Type": "application/json", ...(opts.headers || {}) };
      opts.body = JSON.stringify(opts.body);
    }
    const resp = await fetch(url, opts);
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok) throw new Error(data.error || `请求失败（HTTP ${resp.status}）`);
    return data;
  }

  async function saveConfigPatch(patch) {
    try {
      const res = await api("/api/config", { method: "POST", body: patch });
      state.config = res.config;
      if (res.secret_status) state.secretStatus = res.secret_status;
      return res;
    } catch (err) {
      showAlert(err.message);
      return null;
    }
  }

  // ============ 抽屉管理 & 安卓返回键支持 ============

  function openSheet(name) {
    closeSheets();
    const el = $(`sheet-${name}`);
    if (!el) return;
    state.openSheet = name;
    $("sheetBackdrop").classList.remove("hidden");
    el.classList.remove("hidden");
    if (name === "provider") populateProviderForm();
    if (name === "reader") applyReadingAppearance();
    if (name === "audio") syncAudioSheet();
    if (name === "search") setTimeout(() => $("bookSearchInput").focus(), 40);
  }

  function closeSheets() {
    state.openSheet = null;
    $("sheetBackdrop").classList.add("hidden");
    document.querySelectorAll(".bottom-sheet").forEach((s) => s.classList.add("hidden"));
  }

  window.__onAndroidBack = function () {
    if (state.openSheet) {
      closeSheets();
      return true;
    }
    if (state.focusMode) {
      setFocusMode(false);
      return true;
    }
    return false;
  };

  window.__onNativeBookImported = async function (res) {
    if (!res || !res.book) return;
    state.books = res.books || [];
    closeSheets();
    await openBook(res.book.id);
    showToast(`已导入《${res.book.title}》（共 ${res.book.chapter_count} 章）`);
  };

  // ============ 护眼主题与排版 ============

  function applyReadingAppearance() {
    const cfg = state.config || {};
    const theme = cfg.theme || "obsidian";
    const font = cfg.font_family || "sans";
    const fs = cfg.font_size || 19;
    const lh = cfg.line_height || 1.9;
    const gap = cfg.para_gap || 12;

    document.body.dataset.theme = theme;
    document.body.dataset.font = font;
    const root = document.documentElement;
    root.style.setProperty("--reader-fs", `${fs}px`);
    root.style.setProperty("--reader-lh", String(lh));
    root.style.setProperty("--reader-gap", `${gap}px`);

    $("fontSizeLabel").textContent = String(fs);
    $("cfgClickToSpeak").checked = cfg.click_to_speak !== false;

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
  }

  function renderProviderDockBadge() {
    const p = (state.config && state.config.provider) || "system";
    $("dockProviderLabel").textContent = getProviderLabel(p);
    $("btnProviderDock").classList.toggle("is-online", p !== "system");
  }

  // ============ 书架 / 目录 / 笔记渲染 ============

  function renderShelf() {
    $("badgeBooks").textContent = String(state.books.length);
    const wrap = $("bookList");
    wrap.innerHTML = "";
    if (!state.books.length) {
      wrap.innerHTML = '<div class="empty-state">书架为空，点上方按钮导入本地电子书。</div>';
      return;
    }
    for (const b of state.books) {
      const pct = b.chapter_count > 0 ? Math.min(100, Math.round((((b.last_chapter || 0) + 1) / b.chapter_count) * 100)) : 0;
      const card = document.createElement("div");
      card.className = `item-card ${b.id === state.currentBookId ? "active" : ""}`;
      card.innerHTML = `
        <div class="row-between">
          <strong style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${escapeHtml(b.title)}</strong>
          <button type="button" class="mini-pill" data-del-book="1">删除</button>
        </div>
        <div class="row-between muted-text">
          <span>第 ${(b.last_chapter || 0) + 1}/${b.chapter_count} 章 · ${pct}% · ${formatCharCount(b.char_count || 0)}</span>
          <span>${escapeHtml((b.format || "txt").toUpperCase())}</span>
        </div>
        <div class="book-prog-track"><div class="book-prog-fill" style="width:${pct}%"></div></div>
      `;
      card.addEventListener("click", () => {
        closeSheets();
        openBook(b.id);
      });
      card.querySelector("[data-del-book]").addEventListener("click", async (e) => {
        e.stopPropagation();
        if (!window.confirm(`确定删除《${b.title}》吗？`)) return;
        try {
          const res = await api(`/api/books/${b.id}/delete`, { method: "POST", body: {} });
          state.books = res.books || [];
          if (state.currentBookId === b.id) {
            await api("/api/player/pause", { method: "POST", body: {} }).catch(() => {});
            state.currentBookId = "";
            state.chapter = null;
            state.toc = [];
            state.notes = { bookmarks: [], highlights: [] };
            if (state.books.length) await openBook(state.books[0].id);
            else renderReader();
          }
          renderShelf();
          renderToc();
          renderNotesPane();
          showToast(`已删除《${b.title}》`);
        } catch (err) {
          showAlert(err.message);
        }
      });
      wrap.appendChild(card);
    }
  }

  function renderToc() {
    $("badgeChapters").textContent = String(state.toc.length);
    const wrap = $("tocList");
    const q = ($("tocSearch").value || "").trim().toLowerCase();
    wrap.innerHTML = "";
    let activeEl = null;
    for (const ch of state.toc) {
      if (q && !ch.title.toLowerCase().includes(q)) continue;
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = `toc-item ${ch.index === state.currentChapterIndex ? "active" : ""}`;
      btn.innerHTML = `<span class="muted-text">${String(ch.index + 1).padStart(3, "0")}</span><span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${escapeHtml(ch.title)}</span>`;
      btn.addEventListener("click", () => {
        const wasPlaying = state.player.playing;
        closeSheets();
        loadChapter(state.currentBookId, ch.index, 0, wasPlaying);
      });
      if (ch.index === state.currentChapterIndex) activeEl = btn;
      wrap.appendChild(btn);
    }
    if (activeEl) setTimeout(() => activeEl.scrollIntoView({ block: "center" }), 30);
  }

  function isParaBookmarked(chIdx, pIdx) {
    return (state.notes.bookmarks || []).some(
      (b) => Number(b.chapter_index) === Number(chIdx) && Number(b.para_index) === Number(pIdx)
    );
  }

  function updateBookmarkIcon() {
    const marked = state.chapter && isParaBookmarked(state.currentChapterIndex, state.activeParaIndex);
    $("btnBookmarkTop").textContent = marked ? "★" : "☆";
    $("btnBookmarkTop").classList.toggle("active", Boolean(marked));
  }

  function renderNotesPane() {
    const bms = state.notes.bookmarks || [];
    const hls = state.notes.highlights || [];
    $("badgeNotes").textContent = String(bms.length + hls.length);
    const wrap = $("notesList");
    wrap.innerHTML = "";

    const items = [];
    if (state.noteFilter !== "highlights") {
      bms.forEach((b) => items.push({ kind: "bm", data: b, ts: b.created_at || 0 }));
    }
    if (state.noteFilter !== "bookmarks") {
      hls.forEach((h) => items.push({ kind: "hl", data: h, ts: h.updated_at || h.created_at || 0 }));
    }
    items.sort((a, b) => b.ts - a.ts);

    if (!items.length) {
      wrap.innerHTML = '<div class="empty-state">暂无书签或划线笔记。<br>点顶栏「☆」或长按任意段落即可划线写想法。</div>';
      return;
    }

    for (const it of items) {
      const card = document.createElement("div");
      card.className = "item-card";
      if (it.kind === "bm") {
        const b = it.data;
        card.innerHTML = `
          <div class="row-between muted-text">
            <span>★ ${escapeHtml(b.chapter_title)}</span>
            <button type="button" class="mini-pill" data-del="1">删</button>
          </div>
          <div>${escapeHtml(b.excerpt || "")}</div>
        `;
        card.addEventListener("click", () => {
          closeSheets();
          jumpToLocation(b.chapter_index, b.para_index);
        });
        card.querySelector("[data-del]").addEventListener("click", async (e) => {
          e.stopPropagation();
          const res = await api(`/api/books/${state.currentBookId}/bookmarks/delete`, { method: "POST", body: { id: b.id } });
          state.notes = res.notes || state.notes;
          renderNotesPane();
          renderReader(false);
        });
      } else {
        const h = it.data;
        card.innerHTML = `
          <div class="row-between muted-text">
            <span>✎ ${escapeHtml(h.chapter_title)}</span>
            <button type="button" class="mini-pill" data-del="1">删</button>
          </div>
          <div>${escapeHtml(h.quote || "")}</div>
          ${h.note ? `<div class="note-thought">${escapeHtml(h.note)}</div>` : ""}
        `;
        card.addEventListener("click", () => {
          closeSheets();
          jumpToLocation(h.chapter_index, h.para_index);
        });
        card.querySelector("[data-del]").addEventListener("click", async (e) => {
          e.stopPropagation();
          const res = await api(`/api/books/${state.currentBookId}/highlights/delete`, { method: "POST", body: { id: h.id } });
          state.notes = res.notes || state.notes;
          renderNotesPane();
          renderReader(false);
        });
      }
      wrap.appendChild(card);
    }
  }

  // ============ 阅读正文渲染 + 长按批注 ============

  function renderParagraphContent(pEl, rawText, chIdx, pIdx) {
    pEl.innerHTML = "";
    const hls = (state.notes.highlights || [])
      .filter((h) => Number(h.chapter_index) === Number(chIdx) && Number(h.para_index) === Number(pIdx))
      .sort((a, b) => Number(a.start) - Number(b.start));

    if (!hls.length) {
      pEl.textContent = rawText;
      return;
    }
    let cursor = 0;
    for (const h of hls) {
      const s = Math.max(cursor, Math.min(Number(h.start) || 0, rawText.length));
      const e = Math.max(s, Math.min(Number(h.end) || 0, rawText.length));
      if (s > cursor) pEl.appendChild(document.createTextNode(rawText.slice(cursor, s)));
      if (e > s) {
        const mark = document.createElement("mark");
        mark.className = `hl-mark hl-${h.color || "gold"}${h.note ? " has-note" : ""}`;
        mark.textContent = rawText.slice(s, e);
        mark.addEventListener("click", (ev) => {
          ev.stopPropagation();
          openNoteSheetForHighlight(h);
        });
        pEl.appendChild(mark);
        cursor = e;
      }
    }
    if (cursor < rawText.length) pEl.appendChild(document.createTextNode(rawText.slice(cursor)));
  }

  function renderReader(scrollToActive = false) {
    const ch = state.chapter;
    if (!ch) {
      $("topBookTitle").textContent = "极简听书台";
      $("topChapterSub").textContent = "请导入 .txt 或 .epub 电子书";
      $("readerChapterTitle").textContent = "请选择书籍";
      $("readerChapterMeta").textContent = "";
      $("readerArticle").innerHTML = '<div class="empty-state">点底部「书架目录」导入本地电子书。</div>';
      $("readerProgressFooter").classList.add("hidden");
      $("chapterNavBar").classList.add("hidden");
      updateBookmarkIcon();
      return;
    }

    const title = (state.currentBookMeta && state.currentBookMeta.title) || "听书";
    $("topBookTitle").textContent = title;
    $("topChapterSub").textContent = ch.title;
    $("readerChapterTitle").textContent = ch.title;
    const estMins = Math.max(1, Math.round((ch.chapter_chars || 0) / 450));
    $("readerChapterMeta").textContent = `第 ${ch.index + 1}/${ch.total_chapters} 章 · ${ch.paragraphs.length} 段 · 约 ${estMins} 分钟 · 长按段落可划线写想法`;

    const art = $("readerArticle");
    art.innerHTML = "";
    let activeEl = null;

    ch.paragraphs.forEach((txt, idx) => {
      const p = document.createElement("p");
      p.className = "para-line";
      if (idx === state.activeParaIndex) {
        p.classList.add("is-active");
        activeEl = p;
      }
      if (isParaBookmarked(ch.index, idx)) p.classList.add("has-bookmark");
      renderParagraphContent(p, txt, ch.index, idx);

      // 移动端长按弹出多看批注抽屉
      p.addEventListener("touchstart", () => {
        clearTimeout(longPressTimer);
        longPressTimer = setTimeout(() => {
          suppressClickUntil = Date.now() + 500;
          openNoteSheetForParagraph(ch.index, idx, txt);
        }, 460);
      }, { passive: true });
      p.addEventListener("touchmove", () => clearTimeout(longPressTimer), { passive: true });
      p.addEventListener("touchend", () => clearTimeout(longPressTimer), { passive: true });
      p.addEventListener("contextmenu", (ev) => {
        ev.preventDefault();
        openNoteSheetForParagraph(ch.index, idx, txt);
      });

      p.addEventListener("click", () => {
        if (Date.now() < suppressClickUntil) return;
        const sel = window.getSelection();
        if (sel && sel.toString().trim().length > 0) return;
        state.activeParaIndex = idx;
        updateActiveHighlight(false);
        persistProgress(state.currentChapterIndex, idx);
        if (!state.config || state.config.click_to_speak !== false) {
          startPlayAt(idx);
        }
      });
      art.appendChild(p);
    });

    $("chapterNavBar").classList.remove("hidden");
    $("btnChPrev").disabled = ch.index <= 0;
    $("btnChNext").disabled = ch.index >= ch.total_chapters - 1;
    updateProgressFooter();
    updateBookmarkIcon();

    if (scrollToActive && activeEl) {
      activeEl.scrollIntoView({ behavior: "smooth", block: "center" });
    }
  }

  function updateActiveHighlight(scrollIntoView = true) {
    const nodes = $("readerArticle").querySelectorAll(".para-line");
    const pl = state.player || {};
    const sameCh = pl.book_id === state.currentBookId && Number(pl.chapter_index) === Number(state.currentChapterIndex) && (pl.playing || pl.loading);
    const bs = Number(pl.batch_start || 0);
    const be = Number(pl.batch_end || 0);
    nodes.forEach((node, idx) => {
      const inBatch = sameCh && be > bs && idx >= bs && idx <= be;
      node.classList.toggle("is-batch", inBatch && idx !== state.activeParaIndex);
      node.classList.toggle("is-active", idx === state.activeParaIndex);
      if (scrollIntoView && idx === state.activeParaIndex) {
        node.scrollIntoView({ behavior: "smooth", block: "center" });
      }
    });
    updateBookmarkIcon();
    updateProgressFooter();
  }

  function updateProgressFooter() {
    const ch = state.chapter;
    if (!ch) return;
    $("readerProgressFooter").classList.remove("hidden");
    const total = ch.book_total_chars || 0;
    const before = ch.chars_before || 0;
    const chChars = ch.chapter_chars || 0;
    const ratio = ch.paragraphs.length ? (state.activeParaIndex + 1) / ch.paragraphs.length : 1;
    const pct = total > 0 ? Math.min(100, ((before + chChars * ratio) / total) * 100) : 0;
    const mins = Math.max(1, Math.round(chChars / 450));
    $("bookPctText").textContent = `全书进度 ${pct.toFixed(1)}%`;
    $("chapterReadTimeText").textContent = `本章 ${chChars.toLocaleString()} 字 · 约 ${mins} 分钟`;
    const slider = $("bookProgressSlider");
    slider.max = String(Math.max(0, ch.total_chapters - 1));
    slider.value = String(ch.index);
    $("sliderPreviewHint").textContent = `第 ${ch.index + 1} / ${ch.total_chapters} 章`;
  }

  function flashParagraph(idx) {
    const nodes = $("readerArticle").querySelectorAll(".para-line");
    const el = nodes[idx];
    if (!el) return;
    el.scrollIntoView({ behavior: "smooth", block: "center" });
    el.classList.add("is-flash");
    setTimeout(() => el.classList.remove("is-flash"), 1400);
  }

  async function jumpToLocation(chIdx, pIdx) {
    if (!state.currentBookId) return;
    if (Number(chIdx) === Number(state.currentChapterIndex) && state.chapter) {
      state.activeParaIndex = Math.max(0, Math.min(Number(pIdx) || 0, Math.max(0, state.chapter.paragraphs.length - 1)));
      updateActiveHighlight(true);
      flashParagraph(state.activeParaIndex);
      persistProgress(state.currentChapterIndex, state.activeParaIndex);
      return;
    }
    await loadChapter(state.currentBookId, Number(chIdx) || 0, Number(pIdx) || 0, false);
    flashParagraph(state.activeParaIndex);
  }

  function persistProgress(chIdx, pIdx) {
    if (!state.currentBookId) return;
    const b = state.books.find((x) => x.id === state.currentBookId);
    if (b) {
      b.last_chapter = chIdx;
      b.last_para = pIdx;
    }
    api(`/api/books/${state.currentBookId}/progress`, {
      method: "POST",
      body: { chapter_index: chIdx, para_index: pIdx },
    }).catch(() => {});
  }

  // ============ 段落批注 / 划线编辑器 ============

  function setNoteColor(color) {
    document.querySelectorAll("[data-note-color]").forEach((d) => {
      d.classList.toggle("active", d.dataset.noteColor === color);
    });
  }

  function getNoteColor() {
    const el = document.querySelector("[data-note-color].active");
    return (el && el.dataset.noteColor) || "gold";
  }

  function openNoteSheetForParagraph(chIdx, pIdx, fullText) {
    state.editingNote = {
      mode: "create",
      chapter_index: chIdx,
      para_index: pIdx,
      start: 0,
      end: fullText.length,
      quote: fullText,
    };
    $("noteEditorTitle").textContent = "段落操作与划线笔记";
    $("noteEditorQuote").textContent = fullText;
    $("noteEditorText").value = "";
    setNoteColor("gold");
    $("paraQuickRow").classList.remove("hidden");
    $("btnDeleteHighlight").classList.add("hidden");
    openSheet("note");
  }

  function openNoteSheetForHighlight(h) {
    state.editingNote = { mode: "edit", ...h };
    $("noteEditorTitle").textContent = "查看 / 编辑划线笔记";
    $("noteEditorQuote").textContent = h.quote || "";
    $("noteEditorText").value = h.note || "";
    setNoteColor(h.color || "gold");
    $("paraQuickRow").classList.add("hidden");
    $("btnDeleteHighlight").classList.remove("hidden");
    openSheet("note");
  }

  // ============ 播放控制与后台服务同步 ============

  async function startPlayAt(pIdx) {
    if (!state.currentBookId || !state.chapter) return;
    clearAlert();
    state.lastPlayerError = "";
    state.activeParaIndex = Math.max(0, Math.min(pIdx, Math.max(0, state.chapter.paragraphs.length - 1)));
    updateActiveHighlight(true);
    await api("/api/player/play", {
      method: "POST",
      body: {
        book_id: state.currentBookId,
        chapter_index: state.currentChapterIndex,
        para_index: state.activeParaIndex,
      },
    }).catch((err) => showAlert(err.message));
  }

  function renderPlayerState() {
    const pl = state.player;
    const btn = $("btnPlayMain");
    btn.classList.toggle("is-playing", Boolean(pl.playing));
    btn.textContent = pl.loading ? "…" : pl.playing ? "❚❚" : "▶";

    const strip = $("nowPlayingStrip");
    const showStrip = Boolean(pl.playing || pl.loading || (pl.sleep_mode && pl.sleep_mode !== "off"));
    strip.classList.toggle("hidden", !showStrip);
    if (showStrip) {
      const pName = getProviderLabel(pl.provider || (state.config && state.config.provider));
      const chName = pl.chapter_title || (state.chapter && state.chapter.title) || "";
      const bs = Number(pl.batch_start || 0);
      const be = Number(pl.batch_end || 0);
      const rangeStr = be > bs ? `第 ${bs + 1}～${be + 1} 段合读` : `第 ${(pl.para_index || 0) + 1} 段`;
      const st = pl.loading ? "正在合成…" : pl.playing ? "后台朗读中（锁屏不中断）" : "已暂停";
      $("npStripText").textContent = `${pName} · ${chName} ${rangeStr} · ${st}`;
    }

    const badge = $("npSleepBadge");
    if (pl.sleep_mode === "chapter") {
      badge.textContent = "本章完停";
      badge.classList.remove("hidden");
    } else if (pl.sleep_remaining_sec > 0) {
      const m = Math.floor(pl.sleep_remaining_sec / 60);
      const s = pl.sleep_remaining_sec % 60;
      badge.textContent = `${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`;
      badge.classList.remove("hidden");
    } else {
      badge.classList.add("hidden");
    }

    if (pl.error && pl.error !== state.lastPlayerError) {
      state.lastPlayerError = pl.error;
      showAlert(pl.error);
    }
  }

  async function pollPlayerStatus() {
    if (document.hidden) return;
    try {
      const pl = await api("/api/player/status");
      const prevCh = state.player.chapter_index;
      const prevPa = state.player.para_index;
      state.player = pl;
      renderPlayerState();

      // 如果后台锁屏自动切了段落或下一章，同步更新当前阅读位置
      if (pl.book_id && pl.book_id === state.currentBookId && (pl.playing || pl.loading)) {
        if (pl.chapter_index !== state.currentChapterIndex) {
          await loadChapter(state.currentBookId, pl.chapter_index, pl.para_index, false);
        } else if (pl.para_index !== state.activeParaIndex && (pl.para_index !== prevPa || pl.chapter_index !== prevCh)) {
          state.activeParaIndex = pl.para_index;
          updateActiveHighlight(true);
        }
      }
    } catch {
      // ignore transient poll error
    }
  }

  // ============ 播控抽屉与音源表单 ============

  function fillSelect(sel, items) {
    sel.innerHTML = "";
    for (const it of items || []) {
      const opt = document.createElement("option");
      opt.value = it.id;
      opt.textContent = it.label;
      sel.appendChild(opt);
    }
  }

  function syncAudioSheet() {
    const cfg = state.config || {};
    const provider = cfg.provider || "system";
    const presets = state.providerVoices[provider] || [];
    const vs = $("voiceSelect");
    vs.innerHTML = "";

    if (provider === "openai_compat") {
      const cv = (cfg.custom_voice || "alloy").trim();
      const opt = document.createElement("option");
      opt.value = cv;
      opt.textContent = `自定义 · ${cv}`;
      vs.appendChild(opt);
      vs.value = cv;
    } else {
      const customVal =
        provider === "minimax"
          ? (cfg.minimax_custom_voice || "").trim()
          : provider === "siliconflow"
          ? (cfg.siliconflow_custom_voice || "").trim()
          : "";
      if (customVal) {
        const opt = document.createElement("option");
        opt.value = "__custom__";
        opt.textContent = `克隆音色 · ${customVal.slice(0, 18)}`;
        vs.appendChild(opt);
      }
      presets.forEach((v) => {
        const opt = document.createElement("option");
        opt.value = v.id;
        opt.textContent = v.label;
        vs.appendChild(opt);
      });
      vs.value = customVal ? "__custom__" : getActiveVoiceId(cfg);
      if (!vs.value && presets.length) vs.value = presets[0].id;
    }

    const spd = cfg.speed || 1.0;
    document.querySelectorAll("[data-spd-pick]").forEach((b) => {
      b.classList.toggle("active", Math.abs(parseFloat(b.dataset.spdPick) - spd) < 0.05);
    });
    const vol = typeof cfg.volume === "number" ? cfg.volume : 1.0;
    if (vol > 0) lastNonZeroVolume = vol;
    const volPct = Math.round(vol * 100);
    $("volumeSlider").value = String(volPct);
    $("volumeLabel").textContent = volPct === 0 ? "静音" : `${volPct}%`;
    $("btnVolMute").textContent = volPct === 0 ? "🔇" : volPct <= 40 ? "🔉" : "🔊";

    const bc = typeof cfg.tts_batch_chars === "number" ? cfg.tts_batch_chars : 300;
    document.querySelectorAll("[data-batch-pick]").forEach((b) => {
      b.classList.toggle("active", parseInt(b.dataset.batchPick, 10) === bc);
    });

    const sm = state.player.sleep_mode || "off";
    document.querySelectorAll("[data-batch-pick]").forEach((b) => {
      b.addEventListener("click", async () => {
        const bc = parseInt(b.dataset.batchPick, 10) || 0;
        await saveConfigPatch({ tts_batch_chars: bc });
        syncAudioSheet();
        showToast(bc === 0 ? "已切为逐段发送" : `已设：每批合并约 ${bc} 字发送`);
        if (state.player.playing) startPlayAt(state.activeParaIndex);
      });
    });
    document.querySelectorAll("[data-sleep-pick]").forEach((b) => {
      b.classList.toggle("active", b.dataset.sleepPick === sm);
    });

    const cs = state.cacheStats || { count: 0, bytes: 0 };
    const mb = cs.bytes > 0 ? (cs.bytes / (1024 * 1024)).toFixed(1) : "0";
    $("cacheStatsText").textContent = cs.count > 0 ? `语音缓存：${cs.count} 段（${mb} MB）` : "语音缓存：0 段";
  }

  function renderSecretBadges() {
    const map = [
      { k: "minimax", b: $("mmKeyStatus"), btn: $("btnClearMmKey") },
      { k: "siliconflow", b: $("sfKeyStatus"), btn: $("btnClearSfKey") },
      { k: "openai_compat", b: $("customKeyStatus"), btn: $("btnClearCustomKey") },
    ];
    for (const r of map) {
      const st = (state.secretStatus && state.secretStatus[r.k]) || { has_key: false, masked: "" };
      const cleared = Boolean(state.pendingClearKeys[r.k]);
      if (st.has_key && !cleared) {
        r.b.textContent = `已保存 (${st.masked})`;
        r.b.classList.add("is-saved");
        r.btn.classList.remove("hidden");
      } else {
        r.b.textContent = cleared ? "保存后清除" : "未填写";
        r.b.classList.remove("is-saved");
        r.btn.classList.add("hidden");
      }
    }
  }

  function switchProvTab(prov) {
    state.editingProvider = prov;
    document.querySelectorAll(".prov-tab").forEach((t) => t.classList.toggle("active", t.dataset.prov === prov));
    document.querySelectorAll(".prov-pane").forEach((p) => p.classList.toggle("active", p.dataset.provPane === prov));
    $("providerTestResult").classList.add("hidden");
  }

  function populateProviderForm() {
    const cfg = state.config || {};
    state.pendingClearKeys = { minimax: false, siliconflow: false, openai_compat: false };
    fillSelect($("sysVoiceSelect"), state.providerVoices.system || []);
    fillSelect($("mmVoiceSelect"), state.providerVoices.minimax || []);
    fillSelect($("mmModelSelect"), state.minimaxModels || []);
    fillSelect($("mmEmotionSelect"), state.minimaxEmotions || []);
    fillSelect($("sfVoiceSelect"), state.providerVoices.siliconflow || []);

    $("sysVoiceSelect").value = cfg.system_voice || "system_default";
    $("mmVoiceSelect").value = cfg.minimax_voice || "audiobook_male_1";
    $("mmModelSelect").value = cfg.minimax_model || "speech-2.8-hd";
    $("mmEmotionSelect").value = cfg.minimax_emotion || "";
    $("mmGroupId").value = cfg.minimax_group_id || "";
    $("mmCustomVoice").value = cfg.minimax_custom_voice || "";
    $("mmBaseUrl").value = cfg.minimax_base_url || "https://api.minimaxi.com/v1/t2a_v2";
    $("mmApiKey").value = "";

    $("sfVoiceSelect").value = cfg.siliconflow_voice || "FunAudioLLM/CosyVoice2-0.5B:anna";
    $("sfModel").value = cfg.siliconflow_model || "FunAudioLLM/CosyVoice2-0.5B";
    $("sfCustomVoice").value = cfg.siliconflow_custom_voice || "";
    $("sfBaseUrl").value = cfg.siliconflow_base_url || "https://api.siliconflow.cn/v1/audio/speech";
    $("sfApiKey").value = "";

    $("customBaseUrl").value = cfg.custom_base_url || "";
    $("customModel").value = cfg.custom_model || "tts-1";
    $("customVoice").value = cfg.custom_voice || "alloy";
    $("customApiKey").value = "";

    renderSecretBadges();
    renderPronunciation();
    renderUpdatePane();
    switchProvTab(cfg.provider || "system");
  }

  function renderUpdatePane() {
    const u = state.update || {};
    $("updCurrentVer").textContent = `v${u.current_version || "1.0.3"}`;
    if (!$("updRepoInput").value && u.github_repo) $("updRepoInput").value = u.github_repo;
    if (!$("updProxyInput").value && u.github_proxy) $("updProxyInput").value = u.github_proxy;

    const hasNew = Boolean(u.has_update);
    $("dockUpdateDot").classList.toggle("hidden", !hasNew);
    $("tabUpdateDot").classList.toggle("hidden", !hasNew);

    const badge = $("updBadge");
    if (u.status === "checking") {
      badge.textContent = "检查中…";
      badge.classList.remove("is-saved");
    } else if (u.status === "downloading") {
      badge.textContent = `下载中 ${u.pct || 0}%`;
      badge.classList.remove("is-saved");
    } else if (u.status === "ready") {
      badge.textContent = `v${u.latest_version} 已就绪`;
      badge.classList.add("is-saved");
    } else if (hasNew) {
      badge.textContent = `发现 v${u.latest_version}`;
      badge.classList.add("is-saved");
    } else if (u.status === "up_to_date") {
      badge.textContent = "已是最新";
      badge.classList.add("is-saved");
    } else if (u.status === "error") {
      badge.textContent = "检测异常";
      badge.classList.remove("is-saved");
    } else {
      badge.textContent = "未检测";
      badge.classList.remove("is-saved");
    }

    const relCard = $("updReleaseCard");
    if (hasNew && u.latest_version) {
      relCard.classList.remove("hidden");
      $("updRelTitle").textContent = `${u.release_name || "v" + u.latest_version}`;
      const mb = u.apk_size > 0 ? `${(u.apk_size / (1024 * 1024)).toFixed(2)} MB` : "";
      $("updRelMeta").textContent = [u.published_at || "", mb].filter(Boolean).join(" · ");
      $("updReleaseNotes").textContent = u.release_notes || "修复与功能优化（建议升级）。";
    } else {
      relCard.classList.add("hidden");
    }

    const isDl = u.status === "downloading";
    $("updProgressBox").classList.toggle("hidden", !isDl);
    if (isDl) {
      const doneMb = ((u.downloaded_bytes || 0) / (1024 * 1024)).toFixed(2);
      const totMb = u.total_bytes > 0 ? ` / ${(u.total_bytes / (1024 * 1024)).toFixed(2)} MB` : "";
      $("updProgLabel").textContent = `下载中：${doneMb} MB${totMb}`;
      $("updProgPct").textContent = `${u.pct || 0}%`;
      $("updProgFill").style.width = `${u.pct || 0}%`;
    }

    const msgBox = $("updStatusMsg");
    if (u.error) {
      msgBox.className = "test-msg is-err";
      msgBox.textContent = u.error;
      msgBox.classList.remove("hidden");
    } else if (u.status === "up_to_date" && u.latest_version) {
      msgBox.className = "test-msg is-ok";
      msgBox.textContent = `当前 v${u.current_version} 已是最新正式版本。`;
      msgBox.classList.remove("hidden");
    } else if (u.status === "ready") {
      msgBox.className = "test-msg is-ok";
      msgBox.textContent = `新版 v${u.latest_version} 已下载完成。如果系统未自动弹出安装界面，点下方按钮即可安装。`;
      msgBox.classList.remove("hidden");
    } else {
      msgBox.classList.add("hidden");
    }

    $("btnCheckUpdate").disabled = isDl || u.status === "checking";
    $("btnDownloadUpdate").classList.toggle("hidden", !(hasNew && u.download_url && !isDl && !u.apk_ready));
    $("btnInstallReadyApk").classList.toggle("hidden", !(hasNew && u.apk_ready && !isDl));
    $("btnCancelUpdate").classList.toggle("hidden", !isDl);
  }

  function startUpdateDownloadPoll() {
    clearInterval(updatePollTimer);
    updatePollTimer = setInterval(async () => {
      try {
        const st = await api("/api/update/status");
        state.update = st;
        renderUpdatePane();
        if (st.status !== "downloading") {
          clearInterval(updatePollTimer);
          updatePollTimer = null;
        }
      } catch {
        // ignore transient
      }
    }, 450);
  }

  async function runUpdateCheck(silent = false) {
    const repo = ($("updRepoInput").value || (state.config && state.config.github_repo) || "Goochuu/audiobook").trim();
    const proxy = ($("updProxyInput").value || (state.config && state.config.github_proxy) || "").trim();
    if (!silent) {
      state.update = { ...(state.update || {}), status: "checking", error: "" };
      renderUpdatePane();
    }
    try {
      const res = await api("/api/update/check", {
        method: "POST",
        body: { github_repo: repo, github_proxy: proxy },
      });
      state.update = res;
      renderUpdatePane();
      if (silent && res.has_update) {
        showToast(`发现新版本 v${res.latest_version}，点底部「音源 → 更新」升级`);
      } else if (!silent && res.has_update) {
        showToast(`发现新版本 v${res.latest_version}`);
      }
    } catch (err) {
      if (!silent) {
        state.update = { ...(state.update || {}), status: "error", error: err.message };
        renderUpdatePane();
      }
    }
  }

  function collectProviderDraft() {
    const draft = {
      provider: state.editingProvider || "system",
      system_voice: $("sysVoiceSelect").value || "system_default",
      minimax_voice: $("mmVoiceSelect").value,
      minimax_model: $("mmModelSelect").value,
      minimax_emotion: $("mmEmotionSelect").value,
      minimax_group_id: $("mmGroupId").value.trim(),
      minimax_custom_voice: $("mmCustomVoice").value.trim(),
      minimax_base_url: $("mmBaseUrl").value.trim() || "https://api.minimaxi.com/v1/t2a_v2",
      siliconflow_voice: $("sfVoiceSelect").value,
      siliconflow_model: $("sfModel").value.trim() || "FunAudioLLM/CosyVoice2-0.5B",
      siliconflow_custom_voice: $("sfCustomVoice").value.trim(),
      siliconflow_base_url: $("sfBaseUrl").value.trim() || "https://api.siliconflow.cn/v1/audio/speech",
      custom_base_url: $("customBaseUrl").value.trim(),
      custom_model: $("customModel").value.trim() || "tts-1",
      custom_voice: $("customVoice").value.trim() || "alloy",
      speed: (state.config && state.config.speed) || 1.0,
    };
    const mmk = $("mmApiKey").value.trim();
    const sfk = $("sfApiKey").value.trim();
    const cuk = $("customApiKey").value.trim();
    if (mmk) draft.minimax_api_key = mmk;
    if (sfk) draft.siliconflow_api_key = sfk;
    if (cuk) draft.custom_api_key = cuk;
    if (state.pendingClearKeys.minimax) draft.clear_minimax_key = true;
    if (state.pendingClearKeys.siliconflow) draft.clear_siliconflow_key = true;
    if (state.pendingClearKeys.openai_compat) draft.clear_custom_key = true;
    return draft;
  }

  function renderPronunciation() {
    const entries = Object.entries(state.pronunciation || {});
    $("badgePron").textContent = String(entries.length);
    const wrap = $("pronList");
    wrap.innerHTML = "";
    if (!entries.length) {
      wrap.innerHTML = '<div class="empty-state" style="padding:20px">暂无纠音规则</div>';
      return;
    }
    for (const [src, dst] of entries) {
      const card = document.createElement("div");
      card.className = "item-card row-between";
      card.style.flexDirection = "row";
      card.innerHTML = `<span>${escapeHtml(src)} → <strong style="color:var(--gold)">${escapeHtml(dst)}</strong></span><button type="button" class="mini-pill">删除</button>`;
      card.querySelector("button").addEventListener("click", async () => {
        delete state.pronunciation[src];
        const res = await api("/api/pronunciation", { method: "POST", body: { rules: state.pronunciation } });
        state.pronunciation = res.pronunciation || {};
        renderPronunciation();
      });
      wrap.appendChild(card);
    }
  }

  // ============ 专注模式 & 自动滚屏 ============

  function setFocusMode(on) {
    state.focusMode = Boolean(on);
    document.body.classList.toggle("focus-mode", state.focusMode);
    $("focusFloatBar").classList.toggle("hidden", !state.focusMode);
    $("btnFocusTop").classList.toggle("active", state.focusMode);
    if (state.focusMode) closeSheets();
  }

  function stopAutoScroll() {
    state.autoScrollActive = false;
    state.autoScrollPaused = false;
    cancelAnimationFrame(autoScrollRaf);
    $("autoScrollBar").classList.add("hidden");
  }

  function stepAutoScroll(ts) {
    if (!state.autoScrollActive) return;
    if (!autoScrollLastTs) autoScrollLastTs = ts;
    const dt = Math.min(0.1, (ts - autoScrollLastTs) / 1000);
    autoScrollLastTs = ts;
    if (!state.autoScrollPaused) {
      const scroller = $("readerScroll");
      const pxPerSec = [0, 24, 48, 88][state.autoScrollSpeed] || 48;
      autoScrollCarry += pxPerSec * dt;
      const move = Math.floor(autoScrollCarry);
      if (move >= 1) {
        autoScrollCarry -= move;
        scroller.scrollTop += move;
      }
      if (scroller.scrollTop + scroller.clientHeight >= scroller.scrollHeight - 2) {
        state.autoScrollPaused = true;
        $("btnAutoScrollPause").textContent = "继续";
        showToast("已滚到本章末尾");
      }
    }
    autoScrollRaf = requestAnimationFrame(stepAutoScroll);
  }

  function startAutoScroll() {
    closeSheets();
    state.autoScrollActive = true;
    state.autoScrollPaused = false;
    autoScrollLastTs = 0;
    autoScrollCarry = 0;
    $("autoScrollBar").classList.remove("hidden");
    $("btnAutoScrollPause").textContent = "暂停";
    document.querySelectorAll("[data-scroll-spd]").forEach((b) => {
      b.classList.toggle("active", parseInt(b.dataset.scrollSpd, 10) === state.autoScrollSpeed);
    });
    cancelAnimationFrame(autoScrollRaf);
    autoScrollRaf = requestAnimationFrame(stepAutoScroll);
  }

  // ============ 书本加载 ============

  async function openBook(bookId) {
    clearAlert();
    try {
      const data = await api(`/api/books/${bookId}`);
      state.currentBookId = bookId;
      state.currentBookMeta = data.meta;
      state.toc = data.chapters || [];
      state.notes = data.notes || { bookmarks: [], highlights: [] };
      const chIdx = Math.min(data.meta.last_chapter || 0, Math.max(0, state.toc.length - 1));
      const pIdx = data.meta.last_para || 0;
      renderShelf();
      renderNotesPane();
      await loadChapter(bookId, chIdx, pIdx, false);
    } catch (err) {
      showAlert(err.message);
    }
  }

  async function loadChapter(bookId, chIdx, pIdx = 0, autoPlay = false) {
    clearAlert();
    try {
      const ch = await api(`/api/books/${bookId}/chapter/${chIdx}`);
      state.currentChapterIndex = ch.index;
      state.chapter = ch;
      state.activeParaIndex = Math.max(0, Math.min(pIdx, Math.max(0, ch.paragraphs.length - 1)));
      renderToc();
      renderReader(true);
      persistProgress(ch.index, state.activeParaIndex);
      if (autoPlay) startPlayAt(state.activeParaIndex);
    } catch (err) {
      showAlert(err.message);
    }
  }

  // ============ 事件绑定 ============

  function bindEvents() {
    $("alertClose").addEventListener("click", clearAlert);
    $("sheetBackdrop").addEventListener("click", closeSheets);
    document.querySelectorAll("[data-close-sheet]").forEach((b) => b.addEventListener("click", closeSheets));

    $("btnOpenDrawerTop").addEventListener("click", () => openSheet("library"));
    document.querySelectorAll("[data-sheet]").forEach((b) => {
      b.addEventListener("click", () => openSheet(b.dataset.sheet));
    });

    $("btnSearchTop").addEventListener("click", () => openSheet("search"));
    $("btnFocusTop").addEventListener("click", () => setFocusMode(!state.focusMode));
    $("btnExitFocus").addEventListener("click", () => setFocusMode(false));

    // 顶栏一键书签
    const toggleCurBookmark = async () => {
      if (!state.currentBookId || !state.chapter) return;
      try {
        const res = await api(`/api/books/${state.currentBookId}/bookmarks/toggle`, {
          method: "POST",
          body: { chapter_index: state.currentChapterIndex, para_index: state.activeParaIndex },
        });
        state.notes = res.notes || state.notes;
        renderNotesPane();
        renderReader(false);
        showToast(res.added ? "已加入书签" : "已取消书签");
      } catch (err) {
        showAlert(err.message);
      }
    };
    $("btnBookmarkTop").addEventListener("click", toggleCurBookmark);

    // 底部大播放按钮 & 播控抽屉
    const doTogglePlay = async () => {
      if (!state.currentBookId || !state.chapter) {
        showToast("请先选择或导入书籍");
        return;
      }
      if (state.player.playing || state.player.loading) {
        await api("/api/player/pause", { method: "POST", body: {} }).catch(() => {});
      } else {
        await startPlayAt(state.activeParaIndex);
      }
    };
    $("btnPlayMain").addEventListener("click", doTogglePlay);
    $("btnAudioToggle").addEventListener("click", doTogglePlay);
    $("btnAudioPrevPara").addEventListener("click", () => startPlayAt(Math.max(0, state.activeParaIndex - 1)));
    $("btnAudioNextPara").addEventListener("click", () => startPlayAt(state.activeParaIndex + 1));
    const goPrevCh = () => {
      if (state.currentChapterIndex > 0) {
        loadChapter(state.currentBookId, state.currentChapterIndex - 1, 0, state.player.playing);
      }
    };
    const goNextCh = () => {
      if (state.chapter && state.currentChapterIndex + 1 < state.chapter.total_chapters) {
        loadChapter(state.currentBookId, state.currentChapterIndex + 1, 0, state.player.playing);
      }
    };
    $("btnChPrev").addEventListener("click", goPrevCh);
    $("btnChNext").addEventListener("click", goNextCh);
    $("btnAudioPrevCh").addEventListener("click", goPrevCh);
    $("btnAudioNextCh").addEventListener("click", goNextCh);

    // 书架/目录/笔记标签切换 + 原生导入
    document.querySelectorAll("[data-libtab]").forEach((t) => {
      t.addEventListener("click", () => {
        const k = t.dataset.libtab;
        document.querySelectorAll("[data-libtab]").forEach((x) => x.classList.toggle("active", x === t));
        ["shelf", "toc", "notes"].forEach((p) => $(`libpane-${p}`).classList.toggle("active", p === k));
        if (k === "toc") renderToc();
        if (k === "notes") renderNotesPane();
      });
    });
    $("tocSearch").addEventListener("input", renderToc);
    $("btnImportBook").addEventListener("click", () => {
      api("/api/native/pick-book", { method: "POST", body: {} }).catch((err) => showAlert(err.message));
    });
    document.querySelectorAll(".note-filter").forEach((b) => {
      b.addEventListener("click", () => {
        state.noteFilter = b.dataset.noteFilter || "all";
        document.querySelectorAll(".note-filter").forEach((x) => x.classList.toggle("active", x === b));
        renderNotesPane();
      });
    });
    $("btnExportNotes").addEventListener("click", () => {
      if (!state.currentBookId) return;
      api("/api/native/export-notes", { method: "POST", body: { book_id: state.currentBookId } }).catch((err) => showAlert(err.message));
    });

    // 章节滑块
    $("bookProgressSlider").addEventListener("input", (e) => {
      const idx = parseInt(e.target.value, 10) || 0;
      const ch = state.toc[idx];
      $("sliderPreviewHint").textContent = ch ? `${idx + 1}. ${ch.title}` : `第 ${idx + 1} 章`;
    });
    $("bookProgressSlider").addEventListener("change", (e) => {
      const idx = parseInt(e.target.value, 10) || 0;
      if (idx !== state.currentChapterIndex) loadChapter(state.currentBookId, idx, 0, state.player.playing);
    });

    // 播控抽屉音色、音量、倍速、定时、清缓存
    const applyVolume = (pct, persist = false) => {
      const clampedPct = Math.max(0, Math.min(100, Math.round(pct)));
      const vol = Math.round(clampedPct) / 100;
      if (vol > 0) lastNonZeroVolume = vol;
      state.config.volume = vol;
      $("volumeSlider").value = String(clampedPct);
      $("volumeLabel").textContent = clampedPct === 0 ? "静音" : `${clampedPct}%`;
      $("btnVolMute").textContent = clampedPct === 0 ? "🔇" : clampedPct <= 40 ? "🔉" : "🔊";
      testAudioEl.volume = Math.pow(vol, 1.5);
      const now = Date.now();
      if (persist || now - volThrottleTs >= 55) {
        volThrottleTs = now;
        api("/api/player/volume", { method: "POST", body: { volume: vol, persist } }).catch(() => {});
      }
    };
    $("volumeSlider").addEventListener("input", (e) => applyVolume(parseInt(e.target.value, 10) || 0, false));
    $("volumeSlider").addEventListener("change", (e) => applyVolume(parseInt(e.target.value, 10) || 0, true));
    $("btnVolDec").addEventListener("click", () => applyVolume(Math.round((state.config.volume ?? 1) * 100) - 10, true));
    $("btnVolInc").addEventListener("click", () => applyVolume(Math.round((state.config.volume ?? 1) * 100) + 10, true));
    $("btnVolMute").addEventListener("click", () => {
      const cur = state.config.volume ?? 1;
      applyVolume(cur > 0 ? 0 : Math.round((lastNonZeroVolume || 0.8) * 100), true);
    });
    $("nowPlayingStrip").addEventListener("click", () => openSheet("audio"));

    $("voiceSelect").addEventListener("change", async (e) => {
      const val = e.target.value;
      if (val === "__custom__") return;
      const p = state.config.provider || "system";
      const patch = { voice: val };
      if (p === "minimax") { patch.minimax_voice = val; patch.minimax_custom_voice = ""; }
      else if (p === "siliconflow") { patch.siliconflow_voice = val; patch.siliconflow_custom_voice = ""; }
      else if (p === "system") { patch.system_voice = val; }
      await saveConfigPatch(patch);
      if (state.player.playing) startPlayAt(state.activeParaIndex);
    });
    document.querySelectorAll("[data-spd-pick]").forEach((b) => {
      b.addEventListener("click", async () => {
        const s = parseFloat(b.dataset.spdPick) || 1.0;
        await saveConfigPatch({ speed: s });
        syncAudioSheet();
        if (state.player.playing) startPlayAt(state.activeParaIndex);
      });
    });
    document.querySelectorAll("[data-batch-pick]").forEach((b) => {
      b.addEventListener("click", async () => {
        const bc = parseInt(b.dataset.batchPick, 10) || 0;
        await saveConfigPatch({ tts_batch_chars: bc });
        syncAudioSheet();
        showToast(bc === 0 ? "已切为逐段发送" : `已设：每批合并约 ${bc} 字发送`);
        if (state.player.playing) startPlayAt(state.activeParaIndex);
      });
    });
    document.querySelectorAll("[data-sleep-pick]").forEach((b) => {
      b.addEventListener("click", async () => {
        const mode = b.dataset.sleepPick || "off";
        await api("/api/player/sleep", { method: "POST", body: { mode } }).catch(() => {});
        state.player.sleep_mode = mode;
        syncAudioSheet();
        showToast(mode === "off" ? "已关闭定时停止" : mode === "chapter" ? "已设：播完本章停止" : `已设：${mode} 分钟后停止`);
      });
    });
    $("btnClearCache").addEventListener("click", async () => {
      const res = await api("/api/cache/clear", { method: "POST", body: {} }).catch(() => null);
      if (res) {
        state.cacheStats = res.cache_stats || { count: 0, bytes: 0 };
        syncAudioSheet();
        showToast(`已清空 ${res.deleted || 0} 段语音缓存`);
      }
    });

    // 排版与主题
    document.querySelectorAll("[data-theme-pick]").forEach((b) => {
      b.addEventListener("click", async () => {
        state.config.theme = b.dataset.themePick;
        applyReadingAppearance();
        await saveConfigPatch({ theme: state.config.theme });
      });
    });
    document.querySelectorAll("[data-font-pick]").forEach((b) => {
      b.addEventListener("click", async () => {
        state.config.font_family = b.dataset.fontPick;
        applyReadingAppearance();
        await saveConfigPatch({ font_family: state.config.font_family });
      });
    });
    $("btnFontDec").addEventListener("click", async () => {
      state.config.font_size = Math.max(14, (state.config.font_size || 19) - 1);
      applyReadingAppearance();
      await saveConfigPatch({ font_size: state.config.font_size });
    });
    $("btnFontInc").addEventListener("click", async () => {
      state.config.font_size = Math.min(30, (state.config.font_size || 19) + 1);
      applyReadingAppearance();
      await saveConfigPatch({ font_size: state.config.font_size });
    });
    document.querySelectorAll("[data-lh-pick]").forEach((b) => {
      b.addEventListener("click", async () => {
        state.config.line_height = parseFloat(b.dataset.lhPick) || 1.9;
        applyReadingAppearance();
        await saveConfigPatch({ line_height: state.config.line_height });
      });
    });
    document.querySelectorAll("[data-gap-pick]").forEach((b) => {
      b.addEventListener("click", async () => {
        state.config.para_gap = parseInt(b.dataset.gapPick, 10) || 12;
        applyReadingAppearance();
        await saveConfigPatch({ para_gap: state.config.para_gap });
      });
    });
    $("cfgClickToSpeak").addEventListener("change", async (e) => {
      state.config.click_to_speak = e.target.checked;
      await saveConfigPatch({ click_to_speak: state.config.click_to_speak });
    });
    $("btnAutoScrollSheet").addEventListener("click", () => {
      if (state.autoScrollActive) stopAutoScroll();
      else startAutoScroll();
    });
    $("btnAutoScrollStop").addEventListener("click", stopAutoScroll);
    $("btnAutoScrollPause").addEventListener("click", () => {
      state.autoScrollPaused = !state.autoScrollPaused;
      $("btnAutoScrollPause").textContent = state.autoScrollPaused ? "继续" : "暂停";
    });
    document.querySelectorAll("[data-scroll-spd]").forEach((b) => {
      b.addEventListener("click", () => {
        state.autoScrollSpeed = parseInt(b.dataset.scrollSpd, 10) || 2;
        document.querySelectorAll("[data-scroll-spd]").forEach((x) => x.classList.toggle("active", x === b));
        saveConfigPatch({ auto_scroll_speed: state.autoScrollSpeed });
      });
    });

    // 音源、多音字与更新抽屉
    document.querySelectorAll("[data-ptop]").forEach((t) => {
      t.addEventListener("click", () => {
        const k = t.dataset.ptop;
        document.querySelectorAll("[data-ptop]").forEach((x) => x.classList.toggle("active", x === t));
        $("ppane-engines").classList.toggle("active", k === "engines");
        $("ppane-pron").classList.toggle("active", k === "pron");
        $("ppane-update").classList.toggle("active", k === "update");
        if (k === "update") renderUpdatePane();
      });
    });

    $("btnCheckUpdate").addEventListener("click", () => runUpdateCheck(false));
    $("btnDownloadUpdate").addEventListener("click", async () => {
      const proxy = $("updProxyInput").value.trim();
      try {
        const res = await api("/api/update/download", {
          method: "POST",
          body: { github_proxy: proxy },
        });
        state.update = res;
        renderUpdatePane();
        startUpdateDownloadPoll();
      } catch (err) {
        showAlert(err.message);
      }
    });
    $("btnInstallReadyApk").addEventListener("click", () => {
      api("/api/update/install", { method: "POST", body: {} }).catch((err) => showAlert(err.message));
    });
    $("btnCancelUpdate").addEventListener("click", async () => {
      const res = await api("/api/update/cancel", { method: "POST", body: {} }).catch(() => null);
      if (res) {
        state.update = res;
        renderUpdatePane();
      }
    });
    document.querySelectorAll(".prov-tab").forEach((t) => t.addEventListener("click", () => switchProvTab(t.dataset.prov)));
    $("btnMmCnUrl").addEventListener("click", () => { $("mmBaseUrl").value = "https://api.minimaxi.com/v1/t2a_v2"; });
    $("btnMmIntlUrl").addEventListener("click", () => { $("mmBaseUrl").value = "https://api.minimax.io/v1/t2a_v2"; });
    $("btnSfResetUrl").addEventListener("click", () => { $("sfBaseUrl").value = "https://api.siliconflow.cn/v1/audio/speech"; });
    $("btnClearMmKey").addEventListener("click", () => { state.pendingClearKeys.minimax = true; $("mmApiKey").value = ""; renderSecretBadges(); });
    $("btnClearSfKey").addEventListener("click", () => { state.pendingClearKeys.siliconflow = true; $("sfApiKey").value = ""; renderSecretBadges(); });
    $("btnClearCustomKey").addEventListener("click", () => { state.pendingClearKeys.openai_compat = true; $("customApiKey").value = ""; renderSecretBadges(); });

    $("btnTestProvider").addEventListener("click", async () => {
      const draft = collectProviderDraft();
      const box = $("providerTestResult");
      box.className = "test-msg";
      box.textContent = `正在测试「${getProviderLabel(draft.provider)}」…`;
      box.classList.remove("hidden");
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
        if (testBlobUrl) URL.revokeObjectURL(testBlobUrl);
        testBlobUrl = URL.createObjectURL(blob);
        testAudioEl.pause();
        testAudioEl.volume = Math.pow(state.config && typeof state.config.volume === "number" ? state.config.volume : 1, 1.5);
        testAudioEl.src = testBlobUrl;
        await testAudioEl.play().catch(() => {});
        box.className = "test-msg is-ok";
        box.textContent = `试听成功（${getProviderLabel(draft.provider)}）！点「保存并启用」即可切换。`;
      } catch (err) {
        box.className = "test-msg is-err";
        box.textContent = err.message || "试听失败";
      }
    });

    $("btnSaveProvider").addEventListener("click", async () => {
      const draft = collectProviderDraft();
      const res = await saveConfigPatch(draft);
      if (!res) return;
      renderProviderDockBadge();
      closeSheets();
      showToast(`已切换音源：${getProviderLabel(state.config.provider)}`);
      if (state.player.playing) startPlayAt(state.activeParaIndex);
    });

    $("pronForm").addEventListener("submit", async (e) => {
      e.preventDefault();
      const s = $("pronSrc").value.trim();
      const d = $("pronDst").value.trim();
      if (!s || !d) return;
      state.pronunciation[s] = d;
      $("pronSrc").value = "";
      $("pronDst").value = "";
      const res = await api("/api/pronunciation", { method: "POST", body: { rules: state.pronunciation } });
      state.pronunciation = res.pronunciation || {};
      renderPronunciation();
      showToast("多音字已添加");
    });

    // 全书搜索
    $("bookSearchForm").addEventListener("submit", async (e) => {
      e.preventDefault();
      if (!state.currentBookId) return;
      const q = $("bookSearchInput").value.trim();
      if (!q) return;
      $("bookSearchMeta").textContent = `正在全书搜索「${q}」…`;
      try {
        const res = await api(`/api/books/${state.currentBookId}/search?q=${encodeURIComponent(q)}&limit=80`);
        const wrap = $("bookSearchList");
        wrap.innerHTML = "";
        if (!res.total_matches) {
          $("bookSearchMeta").textContent = `未找到「${q}」。`;
          return;
        }
        $("bookSearchMeta").textContent = res.truncated
          ? `共找到 ${res.total_matches} 处（展示前 ${res.results.length} 处）：`
          : `共找到 ${res.total_matches} 处：`;
        for (const h of res.results) {
          const card = document.createElement("div");
          card.className = "item-card";
          const s = h.snippet || "";
          const pre = escapeHtml(s.slice(0, h.match_start));
          const mid = escapeHtml(s.slice(h.match_start, h.match_start + h.match_len));
          const suf = escapeHtml(s.slice(h.match_start + h.match_len));
          card.innerHTML = `<div class="muted-text">${escapeHtml(h.chapter_title)} · 第 ${h.para_index + 1} 段</div><div class="search-snip">${pre}<mark>${mid}</mark>${suf}</div>`;
          card.addEventListener("click", () => {
            closeSheets();
            jumpToLocation(h.chapter_index, h.para_index);
          });
          wrap.appendChild(card);
        }
      } catch (err) {
        $("bookSearchMeta").textContent = err.message;
      }
    });

    // 段落操作 & 划线笔记抽屉
    document.querySelectorAll("[data-note-color]").forEach((d) => {
      d.addEventListener("click", () => setNoteColor(d.dataset.noteColor));
    });
    $("btnNoteSpeak").addEventListener("click", () => {
      if (!state.editingNote) return;
      const pIdx = state.editingNote.para_index;
      closeSheets();
      startPlayAt(pIdx);
    });
    $("btnNoteBookmark").addEventListener("click", async () => {
      if (!state.editingNote) return;
      state.activeParaIndex = state.editingNote.para_index;
      closeSheets();
      await toggleCurBookmark();
    });
    $("btnNoteCopy").addEventListener("click", async () => {
      if (!state.editingNote) return;
      try {
        await navigator.clipboard.writeText(state.editingNote.quote || "");
        showToast("已复制文字");
      } catch {
        showToast("复制失败");
      }
      closeSheets();
    });
    $("btnSaveNote").addEventListener("click", async () => {
      const ed = state.editingNote;
      if (!ed || !state.currentBookId) return;
      const body = {
        chapter_index: ed.chapter_index,
        para_index: ed.para_index,
        start: ed.start,
        end: ed.end,
        color: getNoteColor(),
        note: $("noteEditorText").value.trim(),
      };
      if (ed.mode === "edit" && ed.id) body.id = ed.id;
      const res = await api(`/api/books/${state.currentBookId}/highlights/upsert`, { method: "POST", body });
      state.notes = res.notes || state.notes;
      closeSheets();
      renderNotesPane();
      renderReader(false);
      showToast("划线笔记已保存");
    });
    $("btnDeleteHighlight").addEventListener("click", async () => {
      const ed = state.editingNote;
      if (!ed || !ed.id || !state.currentBookId) return;
      const res = await api(`/api/books/${state.currentBookId}/highlights/delete`, { method: "POST", body: { id: ed.id } });
      state.notes = res.notes || state.notes;
      closeSheets();
      renderNotesPane();
      renderReader(false);
      showToast("已删除划线");
    });
  }

  async function init() {
    bindEvents();
    try {
      const data = await api("/api/state");
      state.books = data.books || [];
      state.config = data.config;
      state.pronunciation = data.pronunciation || {};
      state.providers = data.providers || [];
      state.providerVoices = data.provider_voices || {};
      state.minimaxModels = data.minimax_models || [];
      state.minimaxEmotions = data.minimax_emotions || [];
      state.secretStatus = data.secret_status || state.secretStatus;
      state.cacheStats = data.cache_stats || { count: 0, bytes: 0 };
      state.player = data.player || state.player;
      state.update = data.update || null;
      state.autoScrollSpeed = state.config.auto_scroll_speed || 2;

      applyReadingAppearance();
      renderProviderDockBadge();
      renderPlayerState();
      renderUpdatePane();
      renderShelf();
      if (state.books.length) {
        await openBook(state.books[0].id);
      } else {
        renderReader();
      }
      pollTimer = setInterval(pollPlayerStatus, 700);
      // 启动后 3 秒静默检查一次 GitHub 新版本（断网或尚未发版时完全不打扰）
      setTimeout(() => runUpdateCheck(true), 3000);
    } catch (err) {
      showAlert(`初始化失败：${err.message}`);
    }
  }

  init();
})();
