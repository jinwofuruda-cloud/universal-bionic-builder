/* Gemini Agent (gemini.google.com/app) - WebView DOM Bridge (window.GMKB -> window.GMB) */
(function () {
  'use strict';
  if (window.__GMWB_LOADED) {
    try { window.GMB.onEvent(JSON.stringify({ type: 'boot', already: true, url: location.href })); } catch (e) {}
    return;
  }
  window.__GMWB_LOADED = true;

  var activeReq = null;
  var opts = { thinking: 'auto', search: 'auto' };

  function log(m) {
    try { console.log('[GMWB] ' + m); } catch (e) {}
  }

  function emit(obj) {
    obj.t = Date.now();
    try { window.GMB.onEvent(JSON.stringify(obj)); } catch (e) { log('emit fail: ' + e.message); }
  }

  function currentSessionId() {
    try {
      var m = location.pathname.match(/\/app\/([^\/?#]+)/);
      return m ? m[1] : '';
    } catch (e) { return ''; }
  }

  function isVisible(el) {
    if (!el) return false;
    var r = el.getBoundingClientRect();
    return r.width > 0 && r.height > 0;
  }

  function findEditor() {
    var selectors = [
      'rich-textarea div[contenteditable="true"]',
      'div.ql-editor[contenteditable="true"]',
      'div[contenteditable="true"][role="textbox"]',
      'textarea[placeholder]',
      'div[contenteditable="true"]'
    ];
    for (var i = 0; i < selectors.length; i++) {
      var els = document.querySelectorAll(selectors[i]);
      for (var j = 0; j < els.length; j++) {
        if (isVisible(els[j])) return els[j];
      }
    }
    return null;
  }

  function findSendButton(editor) {
    var scope = editor ? editor.parentElement : null;
    for (var depth = 0; depth < 6 && scope && scope !== document.body; depth++) {
      var candidates = scope.querySelectorAll('button, div[role="button"]');
      for (var i = candidates.length - 1; i >= 0; i--) {
        var btn = candidates[i];
        if (!isVisible(btn)) continue;
        if (btn.disabled || btn.getAttribute('aria-disabled') === 'true') continue;
        var label = (btn.getAttribute('aria-label') || btn.textContent || '').toLowerCase();
        if (label.indexOf('stop') !== -1 || label.indexOf('berhenti') !== -1
            || label.indexOf('mic') !== -1 || label.indexOf('voice') !== -1
            || label.indexOf('attach') !== -1 || label.indexOf('upload') !== -1) continue;
        if (btn.classList.contains('send-button') || label.indexOf('send') !== -1
            || label.indexOf('kirim') !== -1 || btn.getAttribute('type') === 'submit') {
          return btn;
        }
      }
      scope = scope.parentElement;
    }
    var fallback = document.querySelectorAll('button[aria-label*="Send" i], button[aria-label*="Kirim" i], button.send-button, button[data-test-id*="send" i]');
    for (var k = fallback.length - 1; k >= 0; k--) {
      if (isVisible(fallback[k]) && !fallback[k].disabled && fallback[k].getAttribute('aria-disabled') !== 'true') {
        return fallback[k];
      }
    }
    return null;
  }

  function isGenerating() {
    var selectors = [
      'button[aria-label*="Stop" i]',
      'button[aria-label*="Berhenti" i]',
      'button.stop-button',
      'mat-icon[fonticon="stop"]'
    ];
    for (var i = 0; i < selectors.length; i++) {
      var els = document.querySelectorAll(selectors[i]);
      for (var j = 0; j < els.length; j++) {
        if (isVisible(els[j])) return true;
      }
    }
    return false;
  }

  function isLoggedIn() {
    if (location.hostname.indexOf('accounts.google.com') !== -1) return false;
    var signInBtn = document.querySelector('a[href*="accounts.google.com/ServiceLogin"], button[aria-label*="Sign in"], a[aria-label*="Sign in"]');
    if (signInBtn && isVisible(signInBtn)) return false;
    return !!findEditor();
  }

  function isInsideUserOrComposer(el) {
    var cur = el;
    while (cur && cur !== document.body) {
      var tag = (cur.tagName || '').toLowerCase();
      if (tag === 'user-query' || tag === 'rich-textarea') return true;
      cur = cur.parentElement;
    }
    return false;
  }

  function getAssistantMessages() {
    var selectors = [
      'model-response',
      'message-content.model-response-text',
      '.model-response-text',
      '[data-test-id="model-response"]'
    ];
    var raw = [];
    for (var i = 0; i < selectors.length; i++) {
      var list = document.querySelectorAll(selectors[i]);
      if (list && list.length > 0) {
        raw = Array.prototype.slice.call(list);
        break;
      }
    }
    var filtered = [];
    for (var j = 0; j < raw.length; j++) {
      var el = raw[j];
      if (!isVisible(el) || isInsideUserOrComposer(el)) continue;
      var hasMatchedAncestor = false;
      for (var p = 0; p < raw.length; p++) {
        if (p !== j && raw[p].contains(el)) { hasMatchedAncestor = true; break; }
      }
      if (!hasMatchedAncestor) filtered.push(el);
    }
    filtered.sort(function (a, b) {
      var ra = a.getBoundingClientRect();
      var rb = b.getBoundingClientRect();
      return ra.top - rb.top;
    });
    return filtered;
  }

  function extractText(el) {
    if (!el) return '';
    var md = el.querySelector('.markdown, message-content, .response-container-content') || el;
    var clone;
    try {
      clone = md.cloneNode(true);
      var strip = clone.querySelectorAll(
        'svg, button, img, [aria-hidden="true"], .cdk-visually-hidden, [class*="visually-hidden" i], [class*="sr-only" i], [class*="screen-reader" i], [class*="favicon" i], [class*="link-icon" i], [class*="source-icon" i], details, [class*="thought" i], [class*="thinking" i], [class*="reasoning" i]'
      );
      for (var i = 0; i < strip.length; i++) {
        if (strip[i].parentNode) strip[i].parentNode.removeChild(strip[i]);
      }
      var links = clone.querySelectorAll('a[href]');
      for (var j = 0; j < links.length; j++) {
        var a = links[j];
        var txt = (a.textContent || '').replace(/[\u200B-\u200D\uFEFF\uFE0F]/g, '').trim();
        var href = a.getAttribute('href') || '';
        var clean = (href && /^https?:\/\//.test(href) && (!txt || txt.indexOf('http') === 0 || txt.length <= 2))
          ? href
          : txt;
        a.textContent = clean;
      }
    } catch (e) {
      clone = md;
    }
    var raw = (clone.textContent || clone.innerText || '');
    raw = raw.replace(/[\u200B-\u200D\uFEFF\uFE0F\uD83C\uDF10]/g, '');
    raw = raw.replace(/^\s*(?:Gemini\s+(?:berkata|said)\s*)/i, '');
    return raw.trim();
  }

  function setEditorText(el, text) {
    el.focus();
    if (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') {
      var proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
      var setter = Object.getOwnPropertyDescriptor(proto, 'value');
      if (setter && setter.set) setter.set.call(el, text);
      else el.value = text;
      el.dispatchEvent(new Event('input', { bubbles: true }));
      el.dispatchEvent(new Event('change', { bubbles: true }));
      return;
    }
    try {
      document.execCommand('selectAll', false, null);
      document.execCommand('insertText', false, text);
    } catch (e) {
      el.textContent = text;
    }
    if ((el.innerText || '').trim() !== text.trim()) {
      el.textContent = text;
    }
    el.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: text }));
  }

  function finishActive(ok, content, err) {
    if (!activeReq) return;
    var req = activeReq;
    activeReq = null;
    if (req.timer) clearInterval(req.timer);
    if (req.observer) { try { req.observer.disconnect(); } catch (e) {} }
    emit({
      type: 'reply',
      reqId: req.reqId,
      via: 'dom',
      ok: !!ok,
      content: content || '',
      thinking: '',
      recalled: false,
      error: err || ''
    });
  }

  function probe() {
    var ready = !!findEditor();
    var logged = isLoggedIn();
    var sid = currentSessionId();
    emit({ type: 'probe', ready: ready, loggedIn: logged, sessionId: sid, url: location.href });
    if (sid) emit({ type: 'session', sessionId: sid });
  }

  function send(arg) {
    arg = arg || {};
    var reqId = arg.reqId || '';
    var prompt = String(arg.prompt || '');
    if (!prompt) {
      emit({ type: 'reply', reqId: reqId, ok: false, error: 'EMPTY_PROMPT' });
      return;
    }
    var editor = findEditor();
    if (!editor) {
      emit({ type: 'reply', reqId: reqId, ok: false, error: 'NO_INPUT_BOX:Silakan masuk ke gemini.google.com/app terlebih dahulu' });
      return;
    }
    if (activeReq) {
      finishActive(false, activeReq.lastText, 'SUPERSEDED');
    }

    var beforeNodes = getAssistantMessages();
    var beforeTexts = [];
    for (var bi = 0; bi < beforeNodes.length; bi++) {
      beforeTexts.push(extractText(beforeNodes[bi]));
    }
    var beforeLastEl = beforeNodes.length > 0 ? beforeNodes[beforeNodes.length - 1] : null;
    var beforeLastTxt = beforeTexts.length > 0 ? beforeTexts[beforeTexts.length - 1] : '';

    setEditorText(editor, prompt);

    var sendAttempts = 0;
    function tryClickSend() {
      var btn = findSendButton(editor);
      if (btn) {
        btn.click();
        return true;
      }
      sendAttempts++;
      if (sendAttempts < 10) {
        setTimeout(tryClickSend, 150);
      } else {
        editor.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
      }
      return false;
    }
    setTimeout(tryClickSend, 120);

    var req = {
      reqId: reqId,
      startedAt: Date.now(),
      lastText: '',
      lastChangeAt: Date.now(),
      sawUpdate: false,
      timer: null,
      observer: null
    };
    activeReq = req;

    function tick() {
      if (activeReq !== req) return;
      var nodes = getAssistantMessages();
      var txt = '';
      for (var ni = nodes.length - 1; ni >= 0; ni--) {
        if (beforeNodes.indexOf(nodes[ni]) === -1) {
          txt = extractText(nodes[ni]);
          break;
        }
      }
      if (!txt && nodes.length > 0) {
        var lastEl = nodes[nodes.length - 1];
        var candidate = extractText(lastEl);
        if (candidate && candidate !== beforeLastTxt && (lastEl !== beforeLastEl || beforeTexts.indexOf(candidate) === -1)) {
          txt = candidate;
        }
      }
      var gen = isGenerating();
      if (txt && txt !== req.lastText) {
        req.lastText = txt;
        req.lastChangeAt = Date.now();
        req.sawUpdate = true;
        emit({ type: 'delta', reqId: reqId, thinking: '', content: txt, recalled: false });
      }
      var idleMs = Date.now() - req.lastChangeAt;
      var elapsedMs = Date.now() - req.startedAt;
      if (req.sawUpdate && !gen && idleMs >= 1200) {
        var sid = currentSessionId();
        if (sid) emit({ type: 'session', sessionId: sid });
        finishActive(true, req.lastText, '');
      } else if (req.sawUpdate && idleMs > 15000 && elapsedMs > 120000) {
        finishActive(true, req.lastText, '');
      } else if (!req.sawUpdate && !gen && elapsedMs > 45000) {
        finishActive(false, '', 'NO_RESPONSE_TIMEOUT');
      }
    }

    req.timer = setInterval(tick, 350);
    try {
      req.observer = new MutationObserver(tick);
      req.observer.observe(document.body, { childList: true, subtree: true, characterData: true });
    } catch (e) {}
  }

  function cancel(reqId) {
    if (activeReq && (!reqId || activeReq.reqId === reqId)) {
      finishActive(false, activeReq.lastText, 'CANCELLED');
    }
  }

  function newChat(arg) {
    arg = arg || {};
    var reqId = arg.reqId || '';
    var btn = document.querySelector(
      'a[href="/app"], button[aria-label*="New chat" i], button[aria-label*="Obrolan baru" i], [data-test-id="new-chat-button"]'
    );
    if (btn && isVisible(btn)) {
      btn.click();
      emit({ type: 'newChat', reqId: reqId, ok: true });
      emit({ type: 'session', sessionId: '' });
      return;
    }
    location.href = 'https://gemini.google.com/app';
    emit({ type: 'newChat', reqId: reqId, ok: true });
    emit({ type: 'session', sessionId: '' });
  }

  function attachFile(arg) {
    arg = arg || {};
    var reqId = arg.reqId || '';
    try {
      var input = document.querySelector('input[type="file"]');
      if (!input) {
        emit({ type: 'attach', reqId: reqId, ok: false, name: arg.name || '', error: 'NO_FILE_INPUT' });
        return;
      }
      var bin = atob(arg.b64 || '');
      var arr = new Uint8Array(bin.length);
      for (var i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
      var file = new File([arr], arg.name || 'file', { type: arg.mime || 'application/octet-stream' });
      var dt = new DataTransfer();
      dt.items.add(file);
      input.files = dt.files;
      input.dispatchEvent(new Event('change', { bubbles: true }));
      emit({ type: 'attach', reqId: reqId, ok: true, name: arg.name || '' });
    } catch (e) {
      emit({ type: 'attach', reqId: reqId, ok: false, name: arg.name || '', error: String(e.message || e) });
    }
  }

  function configure(o) {
    if (o && typeof o === 'object') {
      if (o.thinking) opts.thinking = o.thinking;
      if (o.search) opts.search = o.search;
    }
  }

  function setTheme(dark) {
    try {
      document.documentElement.style.colorScheme = dark ? 'dark' : 'light';
      document.documentElement.classList.toggle('dark', !!dark);
      document.documentElement.classList.toggle('light', !dark);
    } catch (e) {}
  }

  window.GMKB = {
    probe: probe,
    send: send,
    cancel: cancel,
    newChat: newChat,
    attachFile: attachFile,
    configure: configure,
    setTheme: setTheme
  };

  log('Gemini Agent bridge loaded');
  emit({ type: 'boot', ok: true, url: location.href });
  setTimeout(probe, 600);
})();
