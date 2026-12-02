// In-page extraction helpers (loaded into every Claude page by claude_exporter.py).
// Exposes window.__cx. It only READS the page: it never types, clicks or logs in.
(() => {
  if (window.top !== window) return;
  if (window.__cx) return;

  const SKIP_TAGS = new Set(['SCRIPT', 'STYLE', 'NOSCRIPT', 'TEMPLATE', 'SVG', 'CANVAS', 'BUTTON',
    'INPUT', 'TEXTAREA', 'SELECT', 'IFRAME']);
  const BLOCK = new Set(['P', 'DIV', 'SECTION', 'ARTICLE', 'UL', 'OL', 'LI', 'PRE', 'BLOCKQUOTE', 'TABLE',
    'H1', 'H2', 'H3', 'H4', 'H5', 'H6', 'HR', 'FIGURE', 'FIGCAPTION', 'DETAILS', 'SUMMARY', 'HEADER',
    'FOOTER', 'MAIN', 'ASIDE', 'NAV', 'DL', 'DT', 'DD']);
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
  const tag = (el) => (el.tagName || '').toUpperCase();
  const hash = (s) => { let h = 5381; for (let i = 0; i < s.length; i++) h = ((h << 5) + h + s.charCodeAt(i)) | 0; return (h >>> 0).toString(36); };
  const longestRun = (s) => (s.match(/`+/g) || []).reduce((m, x) => Math.max(m, x.length), 0);
  // Identity of a DOM element: stable for as long as the page keeps that element mounted. It is what
  // lets identical messages ("ok" / "Sure" repeated) be told apart while stitching scroll snapshots.
  const _ids = new WeakMap();
  let _nextId = 1;
  const eidOf = (el) => { let v = _ids.get(el); if (!v) { v = _nextId++; _ids.set(el, v); } return v; };

  // ---------------------------------------------------------------- message nodes
  function findNodes(cfg) {
    const parts = [cfg.userSel, cfg.assistSel].filter(Boolean);
    if (!parts.length) return [];
    const all = [...document.querySelectorAll(parts.join(', '))];
    const set = new Set(all);
    const keep = all.filter((el) => { let p = el.parentElement; while (p) { if (set.has(p)) return false; p = p.parentElement; } return true; });
    return keep.map((el) => ({ el, role: cfg.userSel && el.matches(cfg.userSel) ? 'user' : 'assistant' }));
  }

  function scrollerFor(el) {
    let p = el ? el.parentElement : null;
    while (p && p !== document.body && p !== document.documentElement) {
      const s = getComputedStyle(p);
      if (/(auto|scroll)/.test(s.overflowY) && p.scrollHeight > p.clientHeight + 20) return p;
      p = p.parentElement;
    }
    return document.scrollingElement || document.documentElement;
  }

  function setScroll(sc, v) {
    sc.scrollTop = v;
    if (sc === document.scrollingElement || sc === document.documentElement) window.scrollTo(0, v);
    sc.dispatchEvent(new Event('scroll'));
  }

  // ---------------------------------------------------------------- code blocks
  function textLen(el) {
    let n = 0;
    const w = document.createTreeWalker(el, NodeFilter.SHOW_TEXT, {
      acceptNode: (t) => (t.parentElement && t.parentElement.closest('button,svg,script,style'))
        ? NodeFilter.FILTER_REJECT : NodeFilter.FILTER_ACCEPT,
    });
    while (w.nextNode()) n += w.currentNode.nodeValue.trim().length;
    return n;
  }

  function labelOf(container, pre) {
    const parts = [];
    const w = document.createTreeWalker(container, NodeFilter.SHOW_TEXT, {
      acceptNode: (t) => {
        const p = t.parentElement;
        if (!p || pre.contains(p) || p.closest('button,svg,script,style')) return NodeFilter.FILTER_REJECT;
        return NodeFilter.FILTER_ACCEPT;
      },
    });
    while (w.nextNode()) { const v = w.currentNode.nodeValue.trim(); if (v) parts.push(v); }
    return parts.join(' ').trim();
  }

  function codeContainer(pre, root) {
    let c = pre;
    while (c.parentElement && c.parentElement !== root) {
      const p = c.parentElement;
      if (p.querySelectorAll('pre').length !== 1 || p.children.length > 3) break;
      const lab = labelOf(p, pre);
      if (!/^[\w#+.\-]{0,20}$/.test(lab)) break;      // only a single language-like label may sit beside the code
      c = p;
    }
    return c;
  }

  function codeLang(container, pre) {
    const code = pre.querySelector('code');
    const m = ((code && code.className) || '').match(/language-([\w#+.-]+)/) || (pre.className || '').match(/language-([\w#+.-]+)/);
    if (m) return m[1];
    const lab = labelOf(container, pre);
    if (/^[A-Za-z][\w#+.-]{0,19}$/.test(lab) && !/^(copy|copied)$/i.test(lab)) return lab.toLowerCase();
    return '';
  }

  const codeText = (pre) => ((pre.querySelector('code') || pre).textContent || '').replace(/\n$/, '');

  function isCodeBlockEl(el, root) {
    const t = tag(el);
    if (t === 'PRE') return true;
    if (t !== 'DIV' && t !== 'SECTION' && t !== 'FIGURE') return false;
    const pres = el.querySelectorAll('pre');
    return pres.length === 1 && codeContainer(pres[0], root) === el;
  }

  function codeFence(el, root) {
    const pre = tag(el) === 'PRE' ? el : el.querySelector('pre');
    const container = tag(el) === 'PRE' ? codeContainer(pre, root) : el;
    const lang = codeLang(container, pre);
    const code = codeText(pre);
    const fence = '`'.repeat(Math.max(3, longestRun(code) + 1));
    return fence + lang + '\n' + code + '\n' + fence + '\n\n';
  }

  // ---------------------------------------------------------------- DOM -> Markdown
  function mathTex(node) {
    const a = node.querySelector('annotation[encoding="application/x-tex"]');
    return a ? a.textContent.trim() : (node.textContent || '').trim();
  }

  function inline(node) {
    if (node.nodeType === 3) return node.nodeValue.replace(/\s+/g, ' ');
    if (node.nodeType !== 1) return '';
    const t = tag(node);
    if (SKIP_TAGS.has(t)) return '';
    if (node.classList && node.classList.contains('katex')) return '$' + mathTex(node) + '$';
    if (node.getAttribute('aria-hidden') === 'true') return '';
    const kids = () => { let s = ''; for (const c of node.childNodes) s += inline(c); return s; };
    switch (t) {
      case 'BR': return '  \n';
      case 'STRONG': case 'B': { const s = kids().trim(); return s ? `**${s}**` : ''; }
      case 'EM': case 'I': { const s = kids().trim(); return s ? `*${s}*` : ''; }
      case 'DEL': case 'S': { const s = kids().trim(); return s ? `~~${s}~~` : ''; }
      case 'SUP': return '<sup>' + kids() + '</sup>';
      case 'SUB': return '<sub>' + kids() + '</sub>';
      case 'CODE': {
        const s = node.textContent || '';
        const f = '`'.repeat(longestRun(s) + 1);
        return f + (s.startsWith('`') || s.endsWith('`') ? ' ' + s + ' ' : s) + f;
      }
      case 'A': {
        const h = node.href || '';
        const s = kids().trim() || h;
        return /^(https?:|mailto:)/i.test(h) ? `[${s}](${h})` : s;
      }
      case 'IMG': {
        if (isTinyImg(node)) return '';
        return `![${node.alt || ''}](@@img:${hash(node.currentSrc || node.src || '')}@@)`;
      }
      default:
        if (BLOCK.has(t)) return '\n' + blockChildren(node, node) + '\n';
        return kids();
    }
  }

  function blockChildren(parent, root) {
    let out = '', buf = '';
    const flush = () => { const s = buf.trim(); if (s) out += s + '\n\n'; buf = ''; };
    for (const ch of parent.childNodes) {
      if (ch.nodeType === 3) { buf += ch.nodeValue.replace(/\s+/g, ' '); continue; }
      if (ch.nodeType !== 1) continue;
      const t = tag(ch);
      if (SKIP_TAGS.has(t)) continue;
      if (ch.classList.contains('katex-display')) { flush(); out += '$$\n' + mathTex(ch) + '\n$$\n\n'; continue; }
      if (ch.classList.contains('katex')) { buf += '$' + mathTex(ch) + '$'; continue; }
      if (ch.getAttribute('aria-hidden') === 'true') continue;
      if (isCodeBlockEl(ch, root)) { flush(); out += codeFence(ch, root); continue; }
      if (BLOCK.has(t)) { flush(); out += blockEl(ch, t, root); }
      else buf += inline(ch);
    }
    flush();
    return out;
  }

  function blockEl(el, t, root) {
    if (t === 'P') return inline(el).trim() + '\n\n';
    if (/^H[1-6]$/.test(t)) return '#'.repeat(Number(t[1])) + ' ' + inline(el).trim() + '\n\n';
    if (t === 'UL' || t === 'OL') return listMd(el) + '\n\n';
    if (t === 'BLOCKQUOTE') {
      const inner = blockChildren(el, root).trim();
      return inner.split('\n').map((l) => '> ' + l).join('\n') + '\n\n';
    }
    if (t === 'TABLE') return tableMd(el);
    if (t === 'HR') return '---\n\n';
    if (t === 'SUMMARY') return '**' + inline(el).trim() + '**\n\n';
    if (t === 'LI') return '- ' + inline(el).trim() + '\n\n';
    return blockChildren(el, root);
  }

  function listMd(list) {
    const ordered = tag(list) === 'OL';
    let n = parseInt(list.getAttribute('start') || '1', 10) || 1;
    const lines = [];
    for (const li of list.children) {
      if (tag(li) !== 'LI') continue;
      const marker = ordered ? `${n++}. ` : '- ';
      const pad = ' '.repeat(marker.length);
      let head = '', buf = '';
      const rest = [];
      const flushBuf = () => { const s = buf.trim(); if (s) { if (!head) head = s; else rest.push(s); } buf = ''; };
      for (const ch of li.childNodes) {
        if (ch.nodeType === 3) { buf += ch.nodeValue.replace(/\s+/g, ' '); continue; }
        if (ch.nodeType !== 1) continue;
        const t = tag(ch);
        if (SKIP_TAGS.has(t)) continue;
        if (t === 'UL' || t === 'OL') { flushBuf(); rest.push(listMd(ch)); }
        else if (isCodeBlockEl(ch, li)) { flushBuf(); rest.push(codeFence(ch, li).trimEnd()); }
        else if (t === 'P' || t === 'DIV') { flushBuf(); buf += inline(ch); flushBuf(); }
        else buf += inline(ch);
      }
      flushBuf();
      let s = marker + head;
      for (const r of rest) s += '\n' + r.split('\n').map((l) => pad + l).join('\n');
      lines.push(s);
    }
    return lines.join('\n');
  }

  function tableMd(tbl) {
    const rows = [...tbl.querySelectorAll('tr')].map((tr) =>
      [...tr.children].filter((c) => ['TH', 'TD'].includes(tag(c)))
        .map((c) => inline(c).replace(/\|/g, '\\|').replace(/\s*\n\s*/g, ' ').trim()));
    if (!rows.length) return '';
    const w = Math.max(...rows.map((r) => r.length));
    const norm = rows.map((r) => r.concat(Array(w - r.length).fill('')));
    const line = (r) => '| ' + r.join(' | ') + ' |';
    return [line(norm[0]), '| ' + Array(w).fill('---').join(' | ') + ' |', ...norm.slice(1).map(line)].join('\n') + '\n\n';
  }

  const toMarkdown = (root) => blockChildren(root, root).replace(/\n{3,}/g, '\n\n').trim();

  // ---------------------------------------------------------------- clean HTML (for the .html export)
  function cleanHtml(el) {
    const clone = el.cloneNode(true);
    clone.querySelectorAll('pre').forEach((pre) => {
      if (!pre.isConnected) return;
      const container = codeContainer(pre, clone);
      const lang = codeLang(container, pre);
      const fig = document.createElement('figure');
      fig.className = 'code';
      if (lang) { const cap = document.createElement('figcaption'); cap.textContent = lang; fig.appendChild(cap); }
      const p = document.createElement('pre');
      const c = document.createElement('code');
      c.textContent = codeText(pre);
      if (lang) c.className = 'language-' + lang;
      p.appendChild(c); fig.appendChild(p);
      container.replaceWith(fig);
    });
    clone.querySelectorAll('.katex-display, .katex').forEach((k) => {
      if (!k.isConnected) return;
      const s = document.createElement('span');
      s.className = 'math'; s.textContent = (k.classList.contains('katex-display') ? '$$ ' : '$') + mathTex(k) + (k.classList.contains('katex-display') ? ' $$' : '$');
      k.replaceWith(s);
    });
    clone.querySelectorAll('script,style,svg,button,input,textarea,select,noscript,template,iframe').forEach((e) => e.remove());
    clone.querySelectorAll('img').forEach((img) => {
      if (isTinyImg(img)) img.remove(); else img.setAttribute('src', `@@img:${hash(img.currentSrc || img.src || '')}@@`);
    });
    clone.querySelectorAll('a[href]').forEach((a) => a.setAttribute('href', a.href));
    clone.querySelectorAll('*').forEach((e) => {
      for (const a of [...e.attributes]) {
        if (!['href', 'src', 'alt', 'colspan', 'rowspan', 'class'].includes(a.name)) e.removeAttribute(a.name);
      }
      if (e.hasAttribute('class') && !/^(code|math|language-[\w#+.-]+)$/.test(e.getAttribute('class'))) e.removeAttribute('class');
    });
    return clone.innerHTML;
  }

  // ---------------------------------------------------------------- media / links
  function isTinyImg(img) {
    const w = img.naturalWidth || img.width || 0, h = img.naturalHeight || img.height || 0;
    if ((w && w < 48) || (h && h < 48)) return true;
    if (img.classList.contains('emoji') || /avatar|emoji/i.test(img.src || '')) return true;
    return false;
  }

  function collectLinks(el) {
    const seen = new Set(), out = [];
    el.querySelectorAll('a[href]').forEach((a) => {
      const href = a.href || '';
      if (!/^(https?:|mailto:)/i.test(href)) return;
      const text = (a.textContent || '').trim().replace(/\s+/g, ' ').slice(0, 200);
      const k = href + '|' + text;
      if (!seen.has(k)) { seen.add(k); out.push({ text, href }); }
    });
    return out;
  }

  function collectMedia(el, allEls) {
    const scope = el.closest('[data-test-render-count]') || el;
    const inOther = (x) => allEls.some((n) => n !== el && n.contains(x));
    const images = [], files = [], artifacts = [];
    const seenImg = new Set();
    scope.querySelectorAll('img').forEach((img) => {
      if (inOther(img) || isTinyImg(img) || img.closest('button') || img.closest('[aria-hidden="true"]')) return;
      const src = img.currentSrc || img.src || '';
      if (!src || seenImg.has(src)) return;
      seenImg.add(src);
      images.push({ src, ref: hash(src), alt: img.alt || '', w: img.naturalWidth || 0, h: img.naturalHeight || 0 });
    });
    const seenFile = new Set();
    scope.querySelectorAll('[data-testid="file-thumbnail"], [data-testid*="attachment" i]').forEach((f) => {
      if (inOther(f)) return;
      const name = ((f.innerText || f.getAttribute('aria-label') || f.getAttribute('title') || '').trim().split('\n')[0] || '').slice(0, 200);
      const link = f.closest('a[href]') || f.querySelector('a[href]');
      const url = link ? link.href : (f.getAttribute('data-url') || '');
      if (name && !seenFile.has(name)) { seenFile.add(name); files.push({ name, url }); }
    });
    const cand = [...scope.querySelectorAll('[data-testid*="artifact" i], [class*="artifact" i]')].filter((x) => !inOther(x));
    const set = new Set(cand), seenArt = new Set();
    cand.filter((x) => { let p = x.parentElement; while (p) { if (set.has(p)) return false; p = p.parentElement; } return true; })
      .forEach((a) => {
        const title = ((a.innerText || '').trim().split('\n')[0] || '').slice(0, 200);
        const content = [...a.querySelectorAll('pre, code')].map(x => x.innerText || x.textContent || '').filter(Boolean).join('\n\n');
        const link = a.closest('a[href]') || a.querySelector('a[href]');
        const url = link ? link.href : '';
        if (title && !seenArt.has(title)) { seenArt.add(title); artifacts.push({ title, content, url }); }
      });
    return { images, files, artifacts };
  }

  function codeBlocksOf(el) {
    return [...el.querySelectorAll('pre')].map((pre) => {
      const c = codeContainer(pre, el);
      return { lang: codeLang(c, pre), code: codeText(pre) };
    });
  }

  // ---------------------------------------------------------------- snapshot
  // key  = role + text + attachments (used to stitch snapshots together)
  // tkey = role + text only (stable even when lazy images load later; used to compare scans)
  // light = keys only (no markdown/html) - used by the verification scans
  function snapshot(cfg, light) {
    const nodes = findNodes(cfg);
    const allEls = nodes.map((n) => n.el);
    const sc = scrollerFor(nodes[0] && nodes[0].el);
    const docSc = sc === document.scrollingElement || sc === document.documentElement;
    const top0 = docSc ? 0 : sc.getBoundingClientRect().top;
    return nodes.map(({ el, role }) => {
      const text = (el.innerText || el.textContent || '').trim();
      const media = collectMedia(el, allEls);
      const key = role + '|' + hash(text + '|' + media.files.map((f) => f.name).join(',') + '|' + media.images.map((i) => i.ref).join(','));
      const tkey = role + '|' + hash(text);
      const eid = eidOf(el);                                           // which DOM element showed it
      const y = Math.round(el.getBoundingClientRect().top - top0 + sc.scrollTop);   // where it sits in the scroller
      if (light) return { role, key, tkey, eid, y };
      return {
        role, text,
        md: toMarkdown(el),
        html: cleanHtml(el),
        links: collectLinks(el),
        code_blocks: codeBlocksOf(el),
        images: media.images, files: media.files, artifacts: media.artifacts,
        key, tkey, eid, y,
      };
    });
  }

  // ---- stitching scroll snapshots into one list --------------------------------------------------
  // 1) Identity: the very same DOM element still showing the same text is the very same message.
  //    This stays exact even when many messages have identical text.
  // 2) Otherwise: overlap by content. When several overlaps are possible (repeated text) the
  //    vertical position breaks the tie; if it cannot, the result is flagged `ambiguous`
  //    (never silently guessed), and the extraction is then NOT considered complete.
  const Y_TOL = 12;

  function contentStitch(master, snap, dir, kf) {
    const max = Math.min(master.length, snap.length);
    const cands = [];
    for (let c = max; c > 0; c--) {
      let ok = true;
      for (let i = 0; i < c; i++) {
        const a = dir === 'down' ? master[master.length - c + i] : master[i];
        const b = dir === 'down' ? snap[i] : snap[snap.length - c + i];
        if (a[kf] !== b[kf]) { ok = false; break; }
      }
      if (ok) cands.push(c);
    }
    const join = (c) => (dir === 'down' ? master.concat(snap.slice(c)) : snap.slice(0, snap.length - c).concat(master));
    if (!cands.length) {
      return { list: dir === 'down' ? master.concat(snap) : snap.concat(master), gap: snap.length > 0, ambiguous: false };
    }
    if (cands.length === 1) return { list: join(cands[0]), gap: false, ambiguous: false };
    const near = (c) => {
      for (let i = 0; i < c; i++) {
        const a = dir === 'down' ? master[master.length - c + i] : master[i];
        const b = dir === 'down' ? snap[i] : snap[snap.length - c + i];
        if (typeof a.y !== 'number' || typeof b.y !== 'number' || Math.abs(a.y - b.y) > Y_TOL) return false;
      }
      return true;
    };
    const strong = cands.filter(near);
    if (strong.length === 1) return { list: join(strong[0]), gap: false, ambiguous: false };
    return { list: join(strong.length ? strong[0] : cands[0]), gap: false, ambiguous: true };
  }

  function mergeSnap(master, snap, dir, kf) {
    kf = kf || 'key';
    if (!master.length) return { list: snap.slice(), gap: false, ambiguous: false };
    const pos = new Map();
    master.forEach((m, i) => pos.set(m.eid, i));
    const anchor = snap.map((s) => { const i = pos.get(s.eid); return (i !== undefined && master[i].tkey === s.tkey) ? i : -1; });
    const anchored = anchor.filter((i) => i >= 0);
    if (!anchored.length) return contentStitch(master, snap, dir, kf);
    for (let q = 1; q < anchored.length; q++) {
      if (anchored[q] <= anchored[q - 1]) { const r = contentStitch(master, snap, dir, kf); r.ambiguous = true; return r; }
    }
    const before = new Map();                      // master index -> new entries to place right before it
    const put = (k, e) => { if (!before.has(k)) before.set(k, []); before.get(k).push(e); };
    let prev = -1;
    const firstAnchor = anchored[0];
    snap.forEach((s, j) => {
      if (anchor[j] >= 0) { prev = anchor[j]; return; }
      put(prev === -1 ? firstAnchor : prev + 1, s);   // unseen entry: just after the previous known one
    });
    const out = [];
    for (let k = 0; k <= master.length; k++) {
      if (before.has(k)) out.push(...before.get(k));
      if (k < master.length) {
        const j = anchor.indexOf(k);
        out.push(j >= 0 && snap[j].key !== master[k].key ? snap[j] : master[k]);   // same message, newer state (e.g. image loaded)
      }
    }
    return { list: out, gap: false, ambiguous: false };
  }

  async function waitNotStreaming(ms) {
    const t0 = Date.now();
    while (Date.now() - t0 < ms && document.querySelector('[data-is-streaming="true"]')) await sleep(400);
    return !!document.querySelector('[data-is-streaming="true"]');      // true = still streaming after the wait
  }

  // ---------------------------------------------------------------- public: load the whole history
  async function loadAll(cfg) {
    const settle = cfg.settleMs || 800, need = cfg.stableRounds || 4, maxR = cfg.maxRounds || 120;
    let stable = 0, lastCount = -1, lastH = -1, rounds = 0;
    while (rounds < maxR) {
      const nodes = findNodes(cfg);
      const sc = scrollerFor(nodes[0] && nodes[0].el);
      setScroll(sc, 40); await sleep(60); setScroll(sc, 0);
      await sleep(settle);
      const n = findNodes(cfg).length, h = sc.scrollHeight;
      if (n === lastCount && h === lastH && sc.scrollTop <= 2) stable++; else stable = 0;
      lastCount = n; lastH = h; rounds++;
      if (stable >= need) break;
    }
    return { rounds, count: lastCount, reachedTop: stable >= need };
  }

  async function fetchBlob(src, capBytes) {
    const r = await fetch(src, { credentials: 'include' });
    if (!r.ok) throw new Error('HTTP ' + r.status);
    const b = await r.blob();
    if (b.size > capBytes) throw new Error('too large');
    const b64 = await new Promise((res, rej) => {
      const fr = new FileReader();
      fr.onload = () => res(String(fr.result).split(',')[1] || '');
      fr.onerror = () => rej(fr.error);
      fr.readAsDataURL(b);
    });
    return { mime: b.type || '', b64, size: b.size };
  }

  // ---------------------------------------------------------------- public: collect the full conversation
  const atBottom = (sc) => sc.scrollTop + sc.clientHeight >= sc.scrollHeight - 4;
  const stepOf = (sc) => Math.max(150, Math.floor(sc.clientHeight * 0.7));

  // Scan 1 (full data): top -> bottom.
  async function sweepDown(cfg, sc) {
    const step = stepOf(sc);
    let master = [], gap = false, ambiguous = false, reachedEnd = false;
    setScroll(sc, 0); await sleep(350);
    for (let guard = 0; guard < 800; guard++) {
      const r = mergeSnap(master, snapshot(cfg), 'down');
      master = r.list; gap = gap || r.gap; ambiguous = ambiguous || r.ambiguous;
      if (atBottom(sc)) { reachedEnd = true; break; }
      const before = sc.scrollTop;
      setScroll(sc, before + step); await sleep(300);
      if (sc.scrollTop <= before) {                       // cannot scroll further: one last look
        const r2 = mergeSnap(master, snapshot(cfg), 'down');
        master = r2.list; gap = gap || r2.gap; ambiguous = ambiguous || r2.ambiguous;
        reachedEnd = atBottom(sc);
        break;
      }
    }
    return { list: master, gap, ambiguous, reachedEnd };
  }

  // Scan 2 (keys only, independent): bottom -> top. A message that one direction misses is very
  // unlikely to be missed by the opposite direction, so agreement = strong evidence of completeness.
  async function sweepUp(cfg, sc) {
    const step = stepOf(sc);
    let master = [], gap = false, ambiguous = false, reachedStart = false;
    setScroll(sc, sc.scrollHeight); await sleep(450);
    for (let guard = 0; guard < 800; guard++) {
      const r = mergeSnap(master, snapshot(cfg, true), 'up', 'tkey');
      master = r.list; gap = gap || r.gap; ambiguous = ambiguous || r.ambiguous;
      if (sc.scrollTop <= 2) { reachedStart = true; break; }
      const before = sc.scrollTop;
      setScroll(sc, Math.max(0, before - step)); await sleep(300);
      if (sc.scrollTop >= before) {
        const r2 = mergeSnap(master, snapshot(cfg, true), 'up', 'tkey');
        master = r2.list; gap = gap || r2.gap; ambiguous = ambiguous || r2.ambiguous;
        reachedStart = sc.scrollTop <= 2;
        break;
      }
    }
    return { list: master, gap, ambiguous, reachedStart };
  }

  async function collectAll(cfg) {
    const streaming = await waitNotStreaming(15000);
    const first = findNodes(cfg)[0];
    const sc = scrollerFor(first && first.el);
    setScroll(sc, 0); await sleep(350);
    const top = snapshot(cfg);
    setScroll(sc, sc.scrollHeight); await sleep(500);
    const bottom = snapshot(cfg);

    let messages = top, gap = false, virtual = false, ambiguous = false;
    const verify = { streaming, passes: 1, consistent: true, countDown: 0, countUp: 0,
                     reachedEndDown: true, reachedStartUp: true, gapUp: false,
                     firstOk: false, lastOk: false, firstDiff: -1 };
    // identical text at the top and at the bottom proves nothing: only the SAME DOM elements prove that
    // the page keeps every message mounted (a virtualised list shows different elements at the bottom).
    const same = top.length === bottom.length && top.every((m, i) => m.key === bottom[i].key && m.eid === bottom[i].eid);
    if (!same) {
      virtual = true;                                     // the page only keeps visible messages in the DOM
      const down = await sweepDown(cfg, sc);
      messages = down.list; gap = down.gap; ambiguous = down.ambiguous;
      verify.countDown = down.list.length; verify.reachedEndDown = down.reachedEnd;
      if (cfg.verifyPasses !== false) {
        const up = await sweepUp(cfg, sc);
        const a = down.list.map((m) => m.tkey), b = up.list.map((m) => m.tkey);
        ambiguous = ambiguous || up.ambiguous;
        verify.passes = 2; verify.countUp = up.list.length;
        verify.reachedStartUp = up.reachedStart; verify.gapUp = up.gap;
        verify.consistent = a.length === b.length && a.every((k, i) => k === b[i]) && up.reachedStart && down.reachedEnd && !up.ambiguous && !down.ambiguous;
        if (!verify.consistent) {
          const n = Math.min(a.length, b.length);
          let i = 0; while (i < n && a[i] === b[i]) i++;
          verify.firstDiff = i;
        }
      }
    } else {
      verify.countDown = verify.countUp = top.length;
    }

    // End-point probes: re-read what the PAGE ITSELF shows at the very top and the very bottom and
    // require it to equal the first / last collected message.
    setScroll(sc, 0); await sleep(500);
    const topNow = snapshot(cfg, true);
    verify.firstOk = messages.length > 0 && topNow.length > 0 && topNow[0].tkey === messages[0].tkey && sc.scrollTop <= 2;
    setScroll(sc, sc.scrollHeight); await sleep(500);
    const botNow = snapshot(cfg, true);
    verify.lastOk = messages.length > 0 && botNow.length > 0 &&
      botNow[botNow.length - 1].tkey === messages[messages.length - 1].tkey && atBottom(sc);

    // images -> base64 (same session, so protected image URLs still work)
    const blobs = {};
    if (cfg.saveImages) {
      const cap = (cfg.maxImageMb || 12) * 1048576, totalCap = (cfg.maxTotalMb || 120) * 1048576;
      let total = 0;
      for (const m of messages) for (const im of m.images) {
        if (blobs[im.src] || total > totalCap) continue;
        try { const b = await fetchBlob(im.src, cap); total += b.size; blobs[im.src] = b; }
        catch (e) { blobs[im.src] = { error: String(e && e.message || e) }; }
      }
    }
    // Downloadable user attachments: only same-origin/HTTPS links are attempted; names alone are not treated as saved.
    {
      const cap = (cfg.maxFileMb || 25) * 1048576, totalCap = (cfg.maxTotalFileMb || 200) * 1048576;
      let total = 0;
      for (const m of messages) for (const f of m.files || []) {
        const url = f.url || '';
        if (!url || blobs[url] || total > totalCap) continue;
        try {
          const u = new URL(url, location.href);
          if (u.protocol !== 'https:' && u.origin !== location.origin) throw new Error('unsupported URL scheme');
          const b = await fetchBlob(u.href, cap); total += b.size; blobs[u.href] = b;
        } catch (e) { blobs[url] = { error: String(e && e.message || e) }; }
      }
    }
    setScroll(sc, sc.scrollHeight);
    verify.ambiguous = ambiguous;
    return { messages, blobs, title: document.title, url: location.href, gap, ambiguous, virtual, verify,
             captured_at: new Date().toISOString() };
  }

  // ---------------------------------------------------------------- public: daily-limit detection
  function limitScan(cfg) {
    const msgSel = [cfg.userSel, cfg.assistSel].filter(Boolean).join(', ');
    const skipSel = 'pre, code, nav, aside, [role="navigation"], a[href*="/chat/"], [contenteditable="true"], textarea, input, script, style, noscript';
    const lines = [];
    const w = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT, {
      acceptNode: (t) => {
        const p = t.parentElement;
        if (!p || !t.nodeValue.trim()) return NodeFilter.FILTER_REJECT;
        if (p.closest(skipSel)) return NodeFilter.FILTER_REJECT;
        if (msgSel && p.closest(msgSel)) return NodeFilter.FILTER_REJECT;   // never match words inside the chat itself
        return NodeFilter.FILTER_ACCEPT;
      },
    });
    while (w.nextNode()) lines.push(w.currentNode.nodeValue.trim());
    const joined = lines.join('\n');
    let matched = '';
    for (const src of cfg.limitPatterns || []) {
      try { const m = new RegExp(src, 'i').exec(joined); if (m) { matched = m[0]; break; } } catch (e) { /* bad regex */ }
    }
    const r = /resets?\s+(?:at|in|on)\s+([^\n.]{1,30})/i.exec(joined);
    return { found: !!matched, matched, resets: r ? r[1].trim() : '' };
  }

  // ---------------------------------------------------------------- public: diagnostics (structure only, no chat text)
  function skeleton(el, depth) {
    if (depth > 5 || el.nodeType !== 1) return '';
    const t = tag(el).toLowerCase();
    if (['script', 'style', 'svg', 'path'].includes(t)) return '';
    const cls = (el.getAttribute('class') || '').split(/\s+/).filter(Boolean).slice(0, 4).join('.');
    const tid = el.getAttribute('data-testid');
    const kids = [...el.children].slice(0, 6).map((c) => skeleton(c, depth + 1)).filter(Boolean).join('');
    return `<${t}${cls ? '.' + cls : ''}${tid ? ' testid=' + tid : ''}>${kids}`;
  }

  function diagnose(cfg) {
    const tid = {}, cls = {};
    document.querySelectorAll('[data-testid]').forEach((e) => { const k = e.getAttribute('data-testid'); tid[k] = (tid[k] || 0) + 1; });
    document.querySelectorAll('[class]').forEach((e) => e.classList.forEach((c) => {
      if (/claude|message|artifact|response|user|assistant|chat/i.test(c)) cls[c] = (cls[c] || 0) + 1;
    }));
    const nodes = findNodes(cfg);
    const sc = scrollerFor(nodes[0] && nodes[0].el);
    const count = (s) => { try { return s ? document.querySelectorAll(s).length : 0; } catch (e) { return -1; } };
    return {
      url: location.href, title: document.title,
      selectors: { user: cfg.userSel, assistant: cfg.assistSel, user_count: count(cfg.userSel), assistant_count: count(cfg.assistSel) },
      message_nodes: nodes.length,
      render_count_nodes: count('[data-test-render-count]'),
      scroller: { tag: tag(sc), cls: sc.className, scrollHeight: sc.scrollHeight, clientHeight: sc.clientHeight, scrollTop: sc.scrollTop },
      testids: tid, classes: Object.fromEntries(Object.entries(cls).sort((a, b) => b[1] - a[1]).slice(0, 60)),
      first_user_skeleton: (nodes.find((n) => n.role === 'user') || {}).el ? skeleton(nodes.find((n) => n.role === 'user').el.closest('[data-test-render-count]') || nodes.find((n) => n.role === 'user').el, 0) : '',
      first_assistant_skeleton: (nodes.find((n) => n.role === 'assistant') || {}).el ? skeleton(nodes.find((n) => n.role === 'assistant').el.closest('[data-test-render-count]') || nodes.find((n) => n.role === 'assistant').el, 0) : '',
      limit: limitScan(cfg),
    };
  }

  window.__cx = { version: 4, findNodes, loadAll, collectAll, limitScan, diagnose, mergeSnap };
})();
