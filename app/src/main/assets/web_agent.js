// Runs inside a page of Freehands' browser: reads it as numbered text and works
// its controls. Page text is data; nothing here ever evaluates it.
(() => {
  if (window.__freehands) return;
  const CONTROLS = 'a[href],button,input:not([type=hidden]),select,textarea,summary,video,audio,[role=button],' +
    '[role=link],[role=checkbox],[role=radio],[role=switch],[role=tab],[role=menuitem],[role=option],[contenteditable=""],[contenteditable=true],[onclick]';
  let table = [];
  const squeeze = (s) => (s || '').replace(/\s+/g, ' ').trim();
  const shown = (el) => {
    const r = el.getBoundingClientRect();
    if (r.width < 1 || r.height < 1) return false;
    const s = el.ownerDocument.defaultView.getComputedStyle(el);
    return s.visibility !== 'hidden' && s.display !== 'none' && s.opacity !== '0';
  };
  const role = (el) => {
    const tag = el.tagName.toLowerCase();
    if (el.getAttribute('role')) return el.getAttribute('role');
    if (tag === 'a') return 'link';
    if (tag === 'input') return ['checkbox', 'radio', 'submit', 'button', 'file', 'range'].includes(el.type) ? el.type : 'field';
    return { textarea: 'field', select: 'choice', summary: 'button' }[tag] || (el.isContentEditable ? 'field' : tag === 'video' || tag === 'audio' ? tag : 'button');
  };
  const name = (el) => {
    const by = (el.getAttribute('aria-labelledby') || '').split(/\s+/).map((id) => id && el.ownerDocument.getElementById(id)).filter(Boolean);
    const text = el.getAttribute('aria-label') || by.map((e) => e.textContent).join(' ') ||
      (el.labels && [...el.labels].map((l) => l.textContent).join(' ')) || el.placeholder ||
      (el.matches('input[type=submit],input[type=button]') ? el.value : '') ||
      (el.matches('select,textarea,input,video,audio') ? '' : el.innerText) || el.title ||
      (el.querySelector && el.querySelector('img[alt]') ? el.querySelector('img[alt]').alt : '') || el.name || el.id;
    return squeeze(text).slice(0, 100);
  };
  const value = (el) => {
    if (el.type === 'password') return el.value ? '(filled)' : '';
    if (el.type === 'checkbox' || el.type === 'radio') return el.checked ? 'checked' : 'unchecked';
    if (el.tagName === 'SELECT') return squeeze(el.selectedOptions[0] && el.selectedOptions[0].text) + ' of ' + [...el.options].map((o) => squeeze(o.text)).join(' | ').slice(0, 200);
    if (el.tagName === 'VIDEO' || el.tagName === 'AUDIO') return (el.paused ? 'paused' : 'playing') + ' ' + Math.floor(el.currentTime) + '/' + Math.floor(el.duration || 0) + 's';
    return el.isContentEditable ? squeeze(el.innerText).slice(0, 100) : typeof el.value === 'string' ? el.value.slice(0, 100) : '';
  };

  function snapshot() {
    table = [];
    const lines = [];
    let size = 0;
    const put = (s) => { if (s && size < 12000 && lines[lines.length - 1] !== s) { lines.push(s); size += s.length; } };
    const walk = (node) => {
      if (node.nodeType === 3) return put(squeeze(node.data).slice(0, 400));
      if (node.nodeType !== 1 && node.nodeType !== 11 && node.nodeType !== 9) return;
      if (node.nodeType === 1) {
        const tag = node.tagName;
        if (['SCRIPT', 'STYLE', 'NOSCRIPT', 'TEMPLATE'].includes(tag)) return;
        if (tag === 'IFRAME') {
          try { return node.contentDocument && shown(node) && walk(node.contentDocument.body); } catch (e) { return; }
        }
        if (node.matches(CONTROLS)) {
          if (!shown(node)) return;
          table.push(node);
          const v = value(node);
          const what = role(node);
          return put('#' + table.length + ' ' + what + ' "' + name(node) + '"' + (v && !['button', 'submit'].includes(what) ? ' = ' + v : '') + (node.disabled ? ' (disabled)' : ''));
        }
        if (tag === 'IMG') return shown(node) && put('image "' + squeeze(node.alt || '').slice(0, 100) + '"' + (node.complete && node.naturalWidth ? '' : ' (not loaded)'));
        if (/^H[1-6]$/.test(tag) && !node.querySelector(CONTROLS)) return shown(node) && put('#'.repeat(+tag[1]) + ' ' + squeeze(node.innerText));
        // Its words are said with its control.
        if (tag === 'LABEL' && node.control) return node.contains(node.control) ? walk(node.control) : undefined;
        const s = getComputedStyle(node);
        if (s.display === 'none' || s.visibility === 'hidden') return;
      }
      for (const child of (node.shadowRoot || node).childNodes) walk(child);
    };
    walk(document.body);
    return { url: location.href, title: document.title, text: lines.join('\n'), controls: table.length };
  }

  function find(target, n) {
    if (n) return table[n - 1] && table[n - 1].isConnected ? { el: table[n - 1] } : { error: '没有 #' + n + '，请重新 web read' };
    snapshot();
    const want = target.toLowerCase();
    for (const test of [(s) => s === want, (s) => s.includes(want)]) {
      const hits = table.filter((el) => test(name(el).toLowerCase()));
      if (hits.length === 1) return { el: hits[0] };
      if (hits.length > 1) return { error: '网页里有 ' + hits.length + ' 处“' + target + '”，请用编号：' + hits.slice(0, 5).map((el) => '#' + (table.indexOf(el) + 1)).join(' ') };
    }
    return { error: '网页里没找到“' + target + '”' };
  }
  const about = (el) => ({ name: name(el), role: role(el), password: el.type === 'password', submits: !!el.form && (el.type === 'submit' || (el.tagName === 'BUTTON' && el.type !== 'button' && el.type !== 'reset')), n: table.indexOf(el) + 1 });

  // Whether what `step` did takes the page somewhere else, unless the page's own script said no.
  const leaving = (step) => {
    let leaves = false;
    const link = (e) => {
      const a = e.target.closest && e.target.closest('a[href]');
      if (a && !e.defaultPrevented && /^https?:$/.test(a.protocol) && !a.hasAttribute('download') && a.href.split('#')[0] !== location.href.split('#')[0]) leaves = true;
    };
    const form = (e) => { if (!e.defaultPrevented) leaves = true; };
    addEventListener('click', link);
    addEventListener('submit', form);
    try { step(); } finally { removeEventListener('click', link); removeEventListener('submit', form); }
    return { ok: true, leaves };
  };

  const actions = {
    snapshot,
    look: ({ target, n }) => { const hit = find(target, n); return hit.error ? hit : about(hit.el); },
    click: ({ n }) => {
      const el = table[n - 1];
      if (el.disabled) return { error: '这个控件现在不可用' };
      el.scrollIntoView({ block: 'center', inline: 'center' });
      const r = el.getBoundingClientRect();
      const at = { bubbles: true, cancelable: true, composed: true, view: window, clientX: r.x + r.width / 2, clientY: r.y + r.height / 2 };
      for (const type of ['pointerdown', 'mousedown', 'pointerup', 'mouseup']) el.dispatchEvent(new (type[0] === 'p' ? PointerEvent : MouseEvent)(type, at));
      if (el.focus) el.focus({ preventScroll: true });
      return leaving(() => el.click());
    },
    type: ({ n, text }) => {
      const el = table[n - 1];
      el.scrollIntoView({ block: 'center' });
      el.focus({ preventScroll: true });
      if (el.tagName === 'SELECT') {
        const option = [...el.options].find((o) => squeeze(o.text) === text) || [...el.options].find((o) => squeeze(o.text).includes(text));
        if (!option) return { error: '没有“' + text + '”这个选项' };
        el.value = option.value;
      } else if (el.isContentEditable) {
        el.ownerDocument.getSelection().selectAllChildren(el);
        el.ownerDocument.execCommand('insertText', false, text);
        return { ok: squeeze(el.innerText) === squeeze(text) };
      } else if ('value' in el && !['checkbox', 'radio', 'file', 'submit', 'button'].includes(el.type)) {
        // Through the prototype, so frameworks that watch the property notice.
        Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el), 'value').set.call(el, text);
      } else return { error: '这不是输入框' };
      el.dispatchEvent(new InputEvent('input', { bubbles: true, composed: true, data: text }));
      el.dispatchEvent(new Event('change', { bubbles: true }));
      return el.tagName === 'SELECT' || el.value === text ? { ok: true } : { error: '网页没有接受这段文字' };
    },
    form: () => {
      const el = document.activeElement;
      const form = (el && el.form) || (document.forms.length === 1 ? document.forms[0] : null);
      if (!form) return { error: '不知道要提交哪个表单，请先点一下它的输入框' };
      return { search: form.method === 'get' && !form.querySelector('input[type=password]') };
    },
    submit: () => {
      const el = document.activeElement;
      return leaving(() => ((el && el.form) || document.forms[0]).requestSubmit());
    },
    scroll: ({ target }) => {
      const before = scrollY;
      scrollBy({ top: (target === 'UP' ? -0.8 : 0.8) * innerHeight, behavior: 'instant' });
      return { ok: true, moved: Math.round(scrollY - before), y: Math.round(scrollY), end: scrollY + innerHeight >= document.documentElement.scrollHeight - 2 };
    },
    has: ({ target }) => ({ ok: squeeze(document.body.innerText).includes(target) }),
    media: ({ target, value: at }) => {
      const all = [...document.querySelectorAll('video,audio')];
      const el = all.find((m) => !m.paused) || all.find(shown) || all[0];
      if (!el) return { error: '网页里没有视频或音频' };
      if (el.error) return { error: '网页媒体加载失败：' + (['', '已中止', '网络错误', '解码失败', '不支持此媒体源'][el.error.code] || el.error.code) };
      if (target === 'PLAY') el.play().catch(() => {});
      if (target === 'PAUSE') el.pause();
      if (target === 'SEEK') el.currentTime = at;
      return { ok: true, playing: !el.paused, position: el.currentTime, duration: el.duration || 0, ready: el.readyState };
    },
  };
  window.__freehands = (action, args) => { try { return actions[action](args || {}); } catch (e) { return { error: '网页出错：' + e.message }; } };
})();
