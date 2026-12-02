(() => {
  if (window.__androidCxInstalled || !window.AndroidRecorder) return;
  window.__androidCxInstalled = true;
  const cfg = {
    userSel: '[data-testid="user-message"]',
    assistSel: '.font-claude-response, .font-claude-message, [data-testid="assistant-message"]',
    settleMs: 850, stableRounds: 4, maxRounds: 120, verifyPasses: true,
    saveImages: true, maxImageMb: 6, maxTotalMb: 30,
    maxFileMb: 10, maxTotalFileMb: 50,
    limitPatterns: [
      '\\blimit reached\\b',
      "you(?:'|\\u2019)?ve\\s+(?:reached|hit)\\s+(?:your|the)\\s+[^.\\n]{0,40}\\blimit",
      '\\busage limit reached\\b', '\\bout of (?:free )?messages\\b',
      'وصلت إلى (?:ال)?حد', 'تم الوصول إلى الحد'
    ]
  };
  let timer = 0, lastSignature = '', saving = false, limitSent = false;
  const hash = async (value) => {
    const bytes = new TextEncoder().encode(value);
    const digest = await crypto.subtle.digest('SHA-256', bytes);
    return [...new Uint8Array(digest)].map(x => x.toString(16).padStart(2,'0')).join('');
  };
  function pageSignature() {
    const sels=[cfg.userSel,cfg.assistSel].filter(Boolean);
    return [...document.querySelectorAll(sels.join(','))].map(el => ({
      role: el.matches(cfg.userSel) ? 'user' : 'assistant',
      text: (el.innerText || el.textContent || '').trim(),
      links: [...el.querySelectorAll('a[href]')].map(a=>a.href).sort(),
      files: [...el.querySelectorAll('[data-testid="file-thumbnail"],[data-testid*="attachment" i]')].map(x=>[
        x.innerText || x.getAttribute('aria-label') || '',
        (x.closest('a[href]') || x.querySelector('a[href]') || {}).href || x.getAttribute('data-url') || ''
      ]),
      artifacts: [...el.querySelectorAll('[data-testid*="artifact" i],[class*="artifact" i]')].map(x=>(x.innerText||'').trim())
    }));
  }
  async function save(reason) {
    if (saving) { if (reason === 'manual') setTimeout(() => save('manual'), 1600); return; }
    if (!window.__cx || !location.hostname.endsWith('claude.ai') || !/\/chat\//.test(location.pathname)) return;
    saving = true;
    try {
      const signature = await hash(JSON.stringify(pageSignature()));
      if (reason !== 'manual' && signature === lastSignature) return;
      let data = null, bestScore = -1;
      for (let attempt = 0; attempt < 3; attempt++) {
        const candidate = await window.__cx.collectAll(cfg);
        const v = candidate.verify || {};
        const score = (v.consistent === true ? 8 : 0) + (v.firstOk ? 2 : 0) + (v.lastOk ? 2 : 0)
          + (!v.streaming ? 2 : 0) + (!candidate.gap ? 1 : 0) + (!candidate.ambiguous ? 1 : 0)
          + ((candidate.messages || []).length / 100000);
        if (score > bestScore) { bestScore = score; data = candidate; }
        if (v.consistent === true && v.firstOk && v.lastOk && !v.streaming && !candidate.gap && !candidate.ambiguous) break;
        if (attempt < 2) await new Promise(resolve => setTimeout(resolve, 900));
      }
      data.signature = signature;
      data.capture_reason = reason;
      if (!data.messages || !data.messages.length) {
        window.AndroidRecorder.onEmptyConversation(location.href);
        return;
      }
      if (data.messages && data.messages.length) {
        window.AndroidRecorder.onConversation(JSON.stringify(data));
        const v = data.verify || {};
        const complete = v.consistent === true && v.firstOk && v.lastOk && !v.streaming && !data.gap && !data.ambiguous;
        if (complete) lastSignature = signature;
      }
    } catch (e) {
      window.AndroidRecorder.onStatus('تعذّر استخراج المحادثة: ' + String(e).slice(0,120));
    } finally { saving = false; }
  }
  window.__androidCxSave = save;
  window.__androidCxBulkLinks = async () => {
    const found = new Set();
    const grab = () => document.querySelectorAll('a[href*="/chat/"]').forEach(a => {
      try { const u = new URL(a.href, location.href); if (u.hostname === location.hostname && /\/chat\//.test(u.pathname)) found.add(u.href); } catch(e) {}
    });
    grab();
    const candidates=[...document.querySelectorAll('nav,aside,[role="navigation"],div')].filter(el=>{
      const st=getComputedStyle(el);
      return el.querySelector('a[href*="/chat/"]') && /(auto|scroll)/.test(st.overflowY) && el.scrollHeight>el.clientHeight+80;
    }).sort((a,b)=>(b.scrollHeight-b.clientHeight)-(a.scrollHeight-a.clientHeight));
    const sc=candidates[0];
    if(sc) {
      const old=sc.scrollTop;
      for(let i=0;i<80;i++){const before=sc.scrollTop;sc.scrollTop=sc.scrollHeight;grab();if(sc.scrollTop===before)break;}
      sc.scrollTop=old;
    }
    return [...found].slice(0,500);
  };
  window.__androidCxRequestBulkLinks = async () => {
    try { window.AndroidRecorder.onBulkLinks(JSON.stringify(await window.__androidCxBulkLinks())); }
    catch (e) { window.AndroidRecorder.onStatus('تعذّر جمع روابط المحادثات: ' + String(e).slice(0,100)); }
  };
  window.__androidCxLimitScan = () => window.__cx ? window.__cx.limitScan(cfg) : null;
  const observer = new MutationObserver(() => {
    clearTimeout(timer);
    timer = setTimeout(() => save('mutation'), 2200);
  });
  observer.observe(document.documentElement,{childList:true,subtree:true,characterData:true});
  setInterval(() => {
    const limit = window.__androidCxLimitScan();
    if (limit && limit.found && !limitSent) {
      limitSent = true;
      window.AndroidRecorder.onLimitDetected(JSON.stringify(limit));
    } else if (!limit || !limit.found) limitSent = false;
  }, 3000);
  setInterval(() => save('periodic'), 45000);
  setTimeout(() => save('initial'), 4000);
})();