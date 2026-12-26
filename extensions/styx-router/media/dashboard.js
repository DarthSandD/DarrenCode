'use strict';
/* Styx dashboard shell: native VS Code webview UI (13px editor font,
   theme colours, hairlines), one design language for every panel.
   Claude Code side: chat stream, tool entries, diff approvals, plan
   banner, slash palette, status line, session history.
   Hermes side: memory caps, inbox provenance, journey, curator chips,
   profiles, gateway and cron status.
   The extension host owns all data. This file only renders state it is
   given and posts actions back. It never invents a status. */
(function () {
  var vscode = (typeof acquireVsCodeApi === 'function') ? acquireVsCodeApi() : null;
  var boot = window.__STYX_BOOT__ || {};
  var state = boot.state || {};
  var app = boot.app || 'stack';
  var tab = (boot.tabs && boot.tabs[0] && boot.tabs[0].id) || 'main';
  var query = '';
  var stream = (state.stream || []).slice();
  /* Theme: colours are --vscode-* theme variables in dashboard.css,
     so the panel follows every editor theme and repaints live when it
     changes. No manual toggle, no stored theme choice. */

  function post(msg) { if (vscode) { vscode.postMessage(msg); } }
  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }
  function el(html) { var d = document.createElement('div'); d.innerHTML = html; return d.firstElementChild; }
  var ICONS = {
    harness: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round"><path d="M4 17l6-5-6-5M12 19h8"/></svg>',
    skills: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round"><path d="M12 3l2.2 5.3L20 9l-4.2 3.9L17 19l-5-2.8L7 19l1.2-6.1L4 9l5.8-.7z"/></svg>',
    router: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round"><circle cx="5" cy="12" r="2.4"/><circle cx="19" cy="6" r="2.4"/><circle cx="19" cy="18" r="2.4"/><path d="M7.2 11l9.4-3.8M7.2 13l9.4 3.8"/></svg>',
    room: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round"><circle cx="9" cy="8" r="3.2"/><path d="M3.5 19c.8-3 2.8-4.5 5.5-4.5S13.7 16 14.5 19M16 5.5a3.2 3.2 0 010 5.6M17.5 14.7c1.7.6 2.7 1.9 3.2 4.3"/></svg>',
    stack: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linejoin="round"><path d="M12 3l9 4.5-9 4.5-9-4.5z"/><path d="M3 12.5l9 4.5 9-4.5M3 17l9 4.5 9-4.5" stroke="currentColor"/></svg>',
    refresh: '<svg viewBox="0 0 24 24" fill="none" stroke-width="1.5" stroke-linecap="round"><path d="M20 12a8 8 0 11-2.3-5.6M20 3v4h-4"/></svg>',
    search: '<svg viewBox="0 0 24 24" fill="none" stroke-width="1.5" stroke-linecap="round"><circle cx="11" cy="11" r="7"/><path d="M20 20l-3.5-3.5"/></svg>',
    boat: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><path d="M3 15h18l-2.5 4h-13z"/><path d="M12 15V5"/><path d="M12 5l6 7h-6"/><path d="M2 21c2-1.4 4-1.4 6 0s4 1.4 6 0 4-1.4 6 0"/></svg>',
    check: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M4 12.5l5 5L20 6.5"/></svg>',
    send: '<svg viewBox="0 0 24 24" fill="none" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M12 19V5M5 12l7-7 7 7"/></svg>'
  };
  var TONES = { cyan: 'rust', violet: 'ochre', green: 'olive', red: 'brick',
                rust: 'rust', ochre: 'ochre', olive: 'olive', brick: 'brick', muted: '' };
  function chip(text, kind) {
    return '<span class="state ' + (TONES[kind] || '') + '"><i></i>' + esc(text) + '</span>';
  }
  function statusWord() {
    var s = state.status || {};
    var cls = s.tone === 'ok' ? 'olive' : (s.tone === 'down' ? 'brick' : 'ochre');
    return '<span class="state ' + cls + '"><i></i>' + esc(s.label || 'Checking') + '</span>';
  }
  function pad2(n) { return (n < 10 ? '0' : '') + n; }
  function meter(label, used, cap, second, desc) {
    var pct = cap > 0 ? Math.min(100, Math.round(used / cap * 100)) : 0;
    return '<div class="meter"><div class="lab"><span class="name">' + esc(label) + '</span><b>' +
      esc(used) + ' / ' + esc(cap) + ' chars</b></div>' +
      (desc ? '<p>' + esc(desc) + '</p>' : '') +
      '<div class="bar' + (second ? '' : ' rust') +
      '"><i style="width:' + pct + '%"></i></div></div>';
  }
  function kv(rows) {
    return rows.map(function (r) {
      var mono = /^(https?:|\d|127\.)/.test(String(r[1])) ? ' mono' : '';
      return '<div class="kv"><span class="k">' + esc(r[0]) + '</span><span class="v' + mono + '">' + esc(r[1]) + '</span></div>';
    }).join('');
  }
  function notice(text, info) {
    return text ? '<div class="notice' + (info ? ' info' : '') + '"><div>' + text + '</div></div>' : '';
  }
  function diffHtml(lines) {
    if (!lines || !lines.length) { return ''; }
    return '<div class="diff">' + lines.map(function (l) {
      var cls = l[0] === '+' ? 'add' : (l[0] === '-' ? 'del' : 'ctx');
      return '<div class="' + cls + '">' + esc(l) + '</div>';
    }).join('') + '</div>';
  }

  /* ---------- shared Hermes learning blocks ---------- */
  function learningHtml() {
    var L = state.learning || {};
    var out = '';
    out += '<div class="section"><h3>Memory held<span>caps are hard limits</span></h3>' +
      meter('Working memory, MEMORY.md', L.memoryUsed || 0, L.memoryCap || 2200, false,
        'Project facts and decisions Styx carries into every session.') +
      meter('Profile, USER.md', L.userUsed || 0, L.userCap || 1375, true,
        'How you like to work. Short by design, so it stays true.') +
      '<p class="foot-note">Bounded on purpose. When a cap fills, the agent consolidates instead of growing forever. Nothing writes itself: every change waits in the inbox for your approval.</p></div>';
    var inbox = L.inbox || [];
    out += '<div class="section"><h3>Inbox<span>' +
      (inbox.length ? inbox.length + ' waiting for you' : 'nothing waiting') + '</span></h3>';
    if (!inbox.length) {
      out += '<div class="empty"><div class="big">Inbox is clear</div>Proposed memories and skills land here with where they came from. You approve or reject, nothing applies itself.</div>';
    } else {
      out += inbox.map(function (item, i) {
        return '<div class="inboxitem"><div class="num">' + pad2(i + 1) + '</div><div>' +
          '<div class="head">' + esc(item.heading || item.title) + '</div>' +
          (item.body ? '<p class="note" style="margin-top:4px">' + esc(item.body) + '</p>' : '') +
          '<div class="prov">' + esc(item.kind || 'memory') + ', from ' + esc(item.source || 'session') + '</div>' +
          '<div class="btnrow"><button class="btn primary" data-act="inbox-approve" data-i="' + i + '">' + ICONS.check + 'Approve</button>' +
          '<button class="btn" data-act="inbox-reject" data-i="' + i + '">Reject</button></div></div></div>';
      }).join('');
    }
    out += '</div>';
    var journey = L.journey || [];
    out += '<div class="section"><h3>Journey<span>how it got here</span></h3>';
    if (!journey.length) {
      out += '<div class="empty"><div class="big">Nothing learned yet</div>Approved memories and skills appear here as a timeline you can audit and roll back.</div>';
    } else {
      out += journey.map(function (j, i) {
        return '<div class="step"><div class="num">' + pad2(i + 1) + '</div><div><b>' +
          esc(j.title || j.text) + '</b>' + (j.title && j.text ? '<p>' + esc(j.text) + '</p>' : '') +
          '</div><time>' + esc(j.when || '') + '</time></div>';
      }).join('');
    }
    out += '</div>';
    return out;
  }
  function profilesHtml() {
    var P = state.profiles || [];
    var G = state.gateway || {};
    var out = '<div class="section"><h3>Profiles</h3>';
    if (!P.length) {
      out += '<div class="empty"><div class="big">One profile</div>Profiles isolate memory, skills, and sessions. Create them from the terminal with <code>styx profile</code>.</div>';
    } else {
      out += P.map(function (p) {
        return '<div class="row">' +
          '<div class="grow"><div class="name">' + esc(p.name) + '</div><div class="desc">' + esc(p.desc || '') + '</div></div>' +
          (p.active ? chip('active', 'olive') : '<button class="btn ghost" data-act="profile-use" data-name="' + esc(p.name) + '">Use</button>') + '</div>';
      }).join('');
    }
    out += '</div>';
    out += '<div class="section"><h3>Gateway and cron</h3>' + kv([
      ['Telegram gateway', G.telegram || 'not configured'],
      ['WhatsApp gateway', G.whatsapp || 'seam only, not configured'],
      ['Durable cron jobs', String(G.cronJobs != null ? G.cronJobs : 0)],
      ['Unattended policy', 'dangerous actions denied and recorded']
    ]) + '</div>';
    return out;
  }

  /* ---------- Styx Harness: Claude Code panel ---------- */
  function runtimeHtml() {
    var r = state.runtime || (state.router && state.router.runtime) || {};
    if (!r.status) { return ''; }
    var label = r.updating ? 'Updating Styx...' :
      r.status === 'latest' ? 'Styx ' + (r.installed || '') + ' is latest' :
      r.status === 'stale' ? 'Styx ' + (r.installed || 'unknown') + ' is stale. Latest is ' + (r.latest || 'unknown') + '.' :
      r.status === 'missing' ? 'Styx runtime is not installed. Latest is ' + (r.latest || 'unknown') + '.' :
      'Styx version: installed ' + (r.installed || 'unknown') + ', latest ' + (r.latest || 'unknown') + '.';
    return notice('<b>' + esc(label) + '</b>' + (r.error ? ' ' + esc(r.error) : '') +
      '<div class="btnrow"><button class="btn" data-act="update-runtime">Install / update latest</button>' +
      '<button class="btn ghost" data-act="refresh">Recheck version</button></div>');
  }
  function harnessChat() {
    var out = '';
    out += runtimeHtml();
    if (!state.cliInstalled) {
      out += notice('<b>Styx harness CLI is not on PATH yet.</b> This panel is live, the agent behind it is not installed on this phone. Install the harness, then reopen this panel. Nothing here fakes a reply.');
    }
    out += '<div class="stream" id="stream">';
    if (!stream.length) {
      out += '<div class="empty"><div class="big">What should Styx build?</div>' +
        'Describe a task. Tool calls, diffs, and approvals are written here as entries, the same way Claude Code shows them. Type <code>/</code> for commands.</div>';
    }
    stream.forEach(function (m) {
      var when = m.when ? esc(m.when) : '';
      if (m.role === 'user') {
        out += '<div class="entry"><div class="margin"><b>You</b>' + when +
          '</div><p class="prose">' + esc(m.text) + '</p></div>';
      } else if (m.role === 'tool') {
        out += '<div class="entry"><div class="margin"><b>Styx</b>' + when +
          '</div><div><div class="inset"><div class="inset-head"><b>' + esc(m.tool || 'tool') +
          '</b><span>' + esc(m.summary || '') + '</span></div>' + diffHtml(m.diff) +
          (m.output ? '<pre>' + esc(m.output) + '</pre>' : '') + '</div></div></div>';
      } else if (m.role === 'approval') {
        out += '<div class="entry"><div class="margin"><b>Styx</b>' + when +
          '</div><div><div class="inset ochre"><div class="inset-head"><b>Approval needed</b>' +
          '<span>exact change</span></div><p>' + esc(m.text) + '</p>' + diffHtml(m.diff) +
          '<div class="btnrow"><button class="btn primary" data-act="approve" data-id="' + esc(m.id || '') + '">' + ICONS.check + 'Approve exactly this</button>' +
          '<button class="btn" data-act="deny" data-id="' + esc(m.id || '') + '">Decline</button></div></div></div></div>';
      } else {
        out += '<div class="entry"><div class="margin"><b>Styx</b>' + when +
          '</div><p class="prose">' + esc(m.text) + '</p></div>';
      }
    });
    out += '</div>';
    return out;
  }
  function harnessSessions() {
    var S = state.sessions || [];
    var out = '<div class="section"><h3>Session history</h3>';
    if (!S.length) {
      out += '<div class="empty"><div class="big">No sessions yet</div>Every run appends to a replayable event log with a hash chain. Finished sessions list here.</div>';
    } else {
      out += S.map(function (s) {
        return '<button class="row" data-act="session-open" data-id="' + esc(s.id) + '"><div class="grow">' +
          '<div class="name">' + esc(s.title || s.id) + '</div><div class="desc">' + esc(s.when || '') +
          (s.cost ? ', ' + esc(s.cost) : '') + '</div></div>' + chip(s.status || 'done', s.status === 'running' ? 'rust' : 'olive') + '</button>';
      }).join('');
    }
    out += '</div>';
    out += '<div class="section"><h3>Context</h3>' +
      meter('Context window', state.contextUsed || 0, state.contextCap || 200000, false) +
      kv([['Model', state.model || 'via Styx Router'], ['Provider', state.provider || 'Styx Router'],
          ['Session cost', state.cost || 'unknown until first run'],
          ['Checkpoints', String(state.checkpoints || 0)]]) +
      '<div class="btnrow"><button class="btn" data-act="terminal">Open terminal</button>' +
      '<button class="btn ghost" data-act="rewind">Rewind checkpoint</button></div></div>';
    return out;
  }

  /* ---------- Styx Skills ---------- */
  function skillsHtml() {
    var all = state.skills || [];
    var q = query.toLowerCase();
    var list = all.filter(function (s) {
      return !q || (s.name + ' ' + (s.description || '') + ' ' + (s.category || '')).toLowerCase().indexOf(q) >= 0;
    });
    var counts = { active: 0, stale: 0, archived: 0 };
    all.forEach(function (s) { if (counts[s.state] != null) { counts[s.state]++; } });
    var out = '<div class="section"><h3>Library</h3>' + kv([
      ['Installed', String(all.length)], ['Active', String(counts.active)],
      ['Stale', String(counts.stale)], ['Archived', String(counts.archived)]
    ]) + '</div>';
    (state.skillRoots || []).forEach(function (r) { out += notice('<b>' + esc(r.scope) + '</b> ' + esc(r.path) + ': ' + esc(r.count) + ' skill(s)' + (r.error ? ' (' + esc(r.error) + ')' : '')); });
    (state.loadErrors || []).forEach(function (e) { out += notice('<b>Load error:</b> ' + esc(e.path) + ' - ' + esc(e.error || 'invalid skill')); });
    out += '<div class="search">' + ICONS.search + '<input id="q" type="search" placeholder="Search skills" value="' + esc(query) + '"></div>';
    if (!list.length) {
      out += '<div class="empty"><div class="big">' + (all.length ? 'No match' : 'No skills found yet') + '</div>' +
        (all.length ? 'Try a different search.' : 'Add a folder with a SKILL.md under <code>~/.claude/skills</code>, then refresh. The body loads only when an agent invokes it, so a long library costs almost no context.') + '</div>';
    } else {
      out += '<div>' + list.map(function (s, i) {
        var tone = s.state === 'archived' ? 'muted' : (s.state === 'stale' ? 'ochre' : 'olive');
        return '<button class="row" data-act="skill-open" data-i="' + all.indexOf(s) + '">' +
          '<div class="grow"><div class="name">' + esc(s.name) + '</div><div class="desc">' + esc(s.description || s.scope || '') + '</div></div>' +
          chip(s.state || 'active', tone) + '</button>';
      }).join('') + '</div>';
    }
    out += '<div class="btnrow"><button class="btn" data-act="refresh">Recheck installed</button>' +
      '<button class="btn ghost" data-act="terminal">Open skills folder</button></div>';
    return out;
  }
  function skillDetail() {
    var s = (state.skills || [])[state.selectedSkill || 0];
    if (!s) { return skillsHtml(); }
    return '<button class="btn ghost" data-act="skill-back" style="margin-top:8px">Back to library</button>' +
      '<div class="hero"><h2>' + esc(s.name) + '</h2><p>' + esc(s.description || 'No description in frontmatter.') + '</p>' +
      '<div class="staterow">' + chip(s.state || 'active', s.state === 'stale' ? 'ochre' : s.state === 'archived' ? 'muted' : 'olive') +
      chip(s.scope || 'personal', 'rust') + (s.category ? chip(s.category, 'ochre') : '') + '</div></div>' +
      '<div class="section"><h3>Progressive disclosure</h3>' + kv([
        ['Metadata in prompt', 'name and description only'],
        ['Body loads', 'on invocation, never before'],
        ['Path', s.path || 'unknown'],
        ['Last used', s.lastUsed || 'not recorded']
      ]) + (s.preview ? '<pre>' + esc(s.preview) + '</pre>' : '') +
      '<div class="btnrow"><button class="btn primary" data-act="skill-open-file" data-i="' + (state.selectedSkill || 0) + '">Open SKILL.md</button></div></div>';
  }

  /* ---------- Styx Router ---------- */
  function settingRow(name, desc, descClass, action) {
    return '<div class="row"><div class="grow"><div class="name">' + esc(name) + '</div>' +
      '<div class="desc' + (descClass ? ' ' + descClass : '') + '">' + esc(desc) + '</div></div>' +
      (action || '') + '</div>';
  }
  function productRow(p) {
    var desc, kind, word;
    if (p.bundled) {
      desc = 'bundled with DarrenCode, updates with the app';
      kind = 'olive'; word = 'bundled';
    } else if (p.phase === 'installing' || p.phase === 'verifying' ||
               p.phase === 'rolling-back' || p.phase === 'waiting') {
      desc = p.detail || p.phase;
      kind = 'ochre'; word = p.phase === 'waiting' ? 'waiting' : 'updating';
    } else if (p.phase === 'done') {
      desc = p.detail || (p.installed + ' installed');
      kind = 'olive'; word = 'updated';
    } else if (p.phase === 'failed') {
      desc = p.detail || 'update failed';
      kind = 'brick'; word = 'failed';
    } else if (!p.latestLive) {
      desc = (p.installed || 'not installed') + ' installed · latest unknown (npm unreachable' +
        (p.latest ? ', last recorded ' + p.latest : '') + ')';
      kind = 'muted'; word = 'unknown';
    } else if (p.status === 'stale') {
      desc = p.installed + ' \u2192 ' + p.latest + ' available';
      kind = 'ochre'; word = 'update';
    } else if (p.status === 'missing') {
      desc = 'not installed · ' + p.latest + ' available';
      kind = 'ochre'; word = 'install';
    } else {
      desc = (p.installed || p.latest || '') + ' · latest';
      kind = 'olive'; word = 'latest';
    }
    var bar = (p.phase === 'installing' || p.phase === 'verifying' || p.phase === 'rolling-back')
      ? '<div class="bar rust"><i style="width:' + (p.phase === 'installing' ? 62 : 88) + '%"></i></div>' : '';
    return '<div class="row"><div class="grow"><div class="name">' + esc(p.name) + '</div>' +
      '<div class="desc mono">' + esc(desc) + '</div>' + bar + '</div>' + chip(word, kind) + '</div>';
  }
  function routerHtml() {
    var r = state.router || {};
    var c = state.claude || {};
    var u = state.update || {};
    var out = '';
    if (!r.running) {
      out += notice('<b>Router is not answering at ' + esc(r.url || '') + '.</b> It starts with the editor. If it stays down, this build may have no router bundle, or the server log names the failure.');
    }
    /* Claude Code: native Settings rows. Picking a model applies at
       once; only model + base URL are written, token untouched. */
    out += '<div class="section"><h3>Claude Code</h3>';
    var useRouter = c.useRouterModels !== false;
    out += settingRow('Use Styx Router models',
      useRouter ? 'On · Claude Code syncs to a router model automatically'
                : 'Off · previous model and base URL restored',
      '',
      '<button class="btn" data-act="toggle-router-models">' + (useRouter ? 'On' : 'Off') + '</button>');
    out += settingRow('Model',
      (c.model || (c.exists ? 'not set in settings.json' : 'no settings.json yet')) +
        (c.staleModel ? ' · stale, not in the router model list' : ''),
      'mono',
      '<button class="btn" data-act="change-model" ' + (c.canChange ? '' : 'disabled') + '>Change\u2026</button>');
    if (!c.canChange && c.changeReason) {
      out += '<p class="note">' + esc(c.changeReason) + '</p>';
    }
    var effortLabels = { auto: 'Auto', low: 'Low', medium: 'Medium', high: 'High', xhigh: 'XHigh' };
    out += settingRow('Effort',
      (effortLabels[c.effort] || 'Auto') +
        ((c.effort || 'auto') === 'auto' ? ' · non-Anthropic models get no thinking/effort fields' : ' · manual'),
      '',
      '<button class="btn" data-act="change-effort">Change\u2026</button>');
    var routed = c.baseUrl && c.routerBaseUrl && c.baseUrl.replace(/\/$/, '') === c.routerBaseUrl;
    out += settingRow('Base URL', c.baseUrl || c.routerBaseUrl || 'http://127.0.0.1:20128', 'mono',
      chip(routed ? 'routed' : 'not routed yet', routed ? 'olive' : 'ochre'));
    var testLabel = (c.savedModel && !r.testResult) ? 'Test now' : 'Test';
    out += settingRow('Connection',
      r.testResult || (c.savedModel ? 'Not tested yet for this model' : 'Not tested yet'),
      r.testOk === true ? 'pass' : (r.testOk === false ? 'fail' : ''),
      '<button class="btn' + (testLabel === 'Test now' ? ' primary' : '') +
        '" data-act="test-connection">' + testLabel + '</button>');
    if (r.testOk === false && r.testFix && r.testFix.length) {
      var fixLabels = { 'restart-router': 'Restart router', 'update-all': 'Update router',
                        'open-settings': 'Open settings', 'change-model': 'Change model' };
      out += '<div class="btnrow"><span class="note">Fix:</span>' + r.testFix.map(function (act) {
        return '<button class="btn" data-act="' + esc(act) + '">' + esc(fixLabels[act] || act) + '</button>';
      }).join('') + '</div>';
    }
    if (c.error) {
      out += notice('<b>' + esc(c.error) + '</b>' +
        '<div class="btnrow"><button class="btn" data-act="open-settings">Open settings.json</button></div>');
    }
    out += '<p class="note">Picking a model runs a real 1-token message through the router ' +
      'first; it is saved only if that answers. Only the model, base URL and effort keys in ' +
      '<code>~/.claude/settings.json</code> are written. Every other field, including your ' +
      'token, stays untouched. A backup copy is kept.</p>';
    if (c.note) { out += '<p class="note">' + esc(c.note) + '</p>'; }
    out += '</div>';
    /* Styx products: installed vs live npm latest, one Update all. */
    var products = state.products || [];
    out += '<div class="section"><h3>Styx products</h3><div>' +
      products.map(productRow).join('') + '</div>';
    if (u.summary) { out += '<p class="note">' + esc(u.summary) + '</p>'; }
    if (u.restartNote) { out += '<p class="note">' + esc(u.restartNote) + '</p>'; }
    if (u.restartOffered) {
      out += '<div class="btnrow"><button class="btn primary" data-act="restart-router">Restart router</button>' +
        '<button class="btn" data-act="dismiss-restart">Later</button></div>';
    } else {
      out += '<div class="btnrow"><button class="btn primary" data-act="update-all" ' +
        (u.canUpdate ? '' : 'disabled') + '>' + (u.running ? 'Updating\u2026' : 'Update all') + '</button>' +
        '<button class="btn" data-act="recheck-products" ' + (u.running ? 'disabled' : '') + '>Recheck</button></div>';
    }
    out += '</div>';
    out += '<div class="section"><h3>Endpoint</h3>' + kv([
      ['Gateway', r.running ? 'Live' : 'Down'],
      ['Base URL', r.url || 'http://127.0.0.1:20128/'],
      ['Local port', String(r.port || 20128)],
      ['Models', r.models != null ? String(r.models) : 'n/a'],
      ['Health', r.note || (r.running ? 'answering' : 'no answer')],
      ['Scope', 'loopback only, this phone'],
      ['Used by', 'Claude Code, Styx harness, your tools']
    ]) + '<div class="btnrow"><button class="btn primary" data-act="open" ' + (r.running ? '' : 'disabled') + '>Open dashboard</button>' +
      '<button class="btn" data-act="refresh">Recheck</button>' +
      '<button class="btn ghost" data-act="terminal">Terminal</button></div></div>';
    var models = r.modelList || [];
    out += '<div class="section"><h3>Models</h3><div>';
    if (!models.length) {
      out += '<div class="empty"><div class="big">No model list yet</div>' + (r.running ?
        'The gateway is up but did not return a model list to this panel. Open the dashboard to configure providers.' :
        'Start the router and configure a provider in the dashboard. Models appear here once the gateway answers.') + '</div>';
    } else {
      out += models.slice(0, 40).map(function (m) {
        var word = m.id === c.model ? 'current'
          : m.health === 'healthy' ? 'healthy'
          : m.health === 'broken' ? 'broken' : 'untested';
        var kind = m.health === 'broken' ? 'brick' : (m.health === 'healthy' || m.id === c.model ? 'olive' : 'muted');
        var desc = m.health === 'broken' && m.healthReason ? m.healthReason
          : (m.provider || '') + (m.health === 'healthy' && m.healthMs ? ' · real test ' + m.healthMs + ' ms' : '');
        return '<div class="row"><div class="grow"><div class="name">' + esc(m.id || m) + '</div>' +
          '<div class="desc">' + esc(desc) + '</div></div>' + chip(word, kind) + '</div>';
      }).join('');
      if (c.staleModel) {
        out += '<div class="row"><div class="grow"><div class="name">' + esc(c.model) + '</div>' +
          '<div class="desc">stale · not in the router model list any more</div></div>' +
          chip('stale', 'brick') + '</div>';
      }
    }
    out += '</div></div>';
    return out;
  }

  /* ---------- StyxRoom ---------- */
  function roomHtml() {
    var r = state.room || {};
    var out = '';
    if (!r.running) {
      out += notice('<b>StyxRoom server is not answering at ' + esc(r.url || '') + '.</b> It starts with the editor. Recheck in a moment, or open the terminal to see the server log.');
    }
    out += '<div class="section"><h3>Server</h3>' + kv([
      ['State', r.running ? 'Live' : 'Down'], ['Local port', String(r.port || 8787)],
      ['Agents', r.agents != null ? String(r.agents) : 'n/a'],
      ['Sessions', r.sessions != null ? String(r.sessions) : 'n/a']
    ]) + '</div>';
    out += '<div class="section"><h3>Room</h3>' + kv([
      ['Address', r.url || 'http://127.0.0.1:8787/'],
      ['Health', r.note || (r.running ? 'answering' : 'no answer')],
      ['Memory', 'graph in SQLite, shared by default, private scope per agent'],
      ['Drive backup', r.drive || 'not checked yet']
    ]) + '<div class="btnrow"><button class="btn primary" data-act="open" ' + (r.running ? '' : 'disabled') + '>Open room</button>' +
      '<button class="btn" data-act="refresh">Recheck</button></div>' +
      '<div class="btnrow"><button class="btn ghost" data-act="drive-backup">Back up to Drive</button>' +
      '<button class="btn ghost" data-act="drive-restore">Restore</button></div>' +
      (r.driveResult ? '<pre>' + esc(r.driveResult) + '</pre>' : '') + '</div>';
    var agents = r.agentList || [];
    out += '<div class="section"><h3>Agents in the room</h3><div>';
    if (!agents.length) {
      out += '<div class="empty"><div class="big">No agent list yet</div>Open the room to see who is inside. This panel shows the roster once the server reports it.</div>';
    } else {
      out += agents.map(function (a) {
        return '<div class="row">' +
          '<div class="grow"><div class="name">' + esc(a.name) + '</div><div class="desc">' + esc(a.role || '') + '</div></div>' +
          chip(a.state || 'idle', a.state === 'working' ? 'rust' : 'olive') + '</div>';
      }).join('');
    }
    out += '</div></div>';
    return out;
  }

  /* ---------- StyxStack hub ---------- */
  function stackHtml() {
    var parts = state.parts || [];
    var live = parts.filter(function (p) { return p.tone === 'ok'; }).length;
    var out = '<div class="section"><h3>Stack<span>' + live + ' of ' + parts.length + ' answering</span></h3><div>';
    out += parts.map(function (p) {
      return '<button class="stackcard" data-act="launch" data-target="' + esc(p.id) + '">' +
        '<div class="grow"><div class="name">' + esc(p.name) + '</div><div class="desc">' + esc(p.desc) + '</div></div>' +
        chip(p.label, p.tone === 'ok' ? 'olive' : p.tone === 'down' ? 'brick' : 'ochre') +
        '<span class="chev">Open<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><path d="M9 5l7 7-7 7"/></svg></span></button>';
    }).join('');
    out += '</div><div class="summary-row"><div><b>' + live + ' of ' + parts.length + ' live</b>' +
      '<p>Parts answering on this phone.</p></div></div></div>' +
      '<div class="section"><h3>On this phone</h3>' + kv([
      ['Router endpoint', '127.0.0.1:20128'],
      ['Room endpoint', '127.0.0.1:8787'],
      ['Scope', 'loopback only'],
      ['Learning', 'inbox approval, never self-applied']
    ]) + '</div><div class="section"><h3>Skill</h3>' +
      '<p class="note" style="margin-top:10px">One SKILL.md for the whole stack. Agents use it to check health, route a model, open the room, load a skill.</p>' +
      '<div class="btnrow"><button class="btn" data-act="open-skill">Open SKILL.md</button>' +
      '<button class="btn ghost" data-act="refresh">Recheck all</button></div></div>';
    return out;
  }

  function bodyHtml() {
    if (app === 'harness') {
      if (tab === 'learning') { return learningHtml(); }
      if (tab === 'sessions') { return harnessSessions(); }
      if (tab === 'profiles') { return profilesHtml(); }
      return harnessChat();
    }
    if (app === 'skills') {
      if (tab === 'learning') { return learningHtml(); }
      return state.selectedSkill != null ? skillDetail() : skillsHtml();
    }
    if (app === 'router') { return tab === 'learning' ? learningHtml() : routerHtml(); }
    if (app === 'room') { return tab === 'learning' ? learningHtml() : roomHtml(); }
    if (app === 'stack') {
      if (tab === 'learning') { return learningHtml(); }
      if (tab === 'profiles') { return profilesHtml(); }
      return stackHtml();
    }
    return stackHtml();
  }
  function composerHtml() {
    if (app !== 'harness' || tab !== 'chat') { return ''; }
    var s = state;
    return '<div class="statusline">' +
      '<div><label>Model</label><b>' + esc(s.model || 'router default') + '</b></div>' +
      '<div><label>Context used</label><b>' + esc(s.contextPct != null ? s.contextPct + ' percent' : 'n/a') + '</b></div>' +
      '<div><label>Cost so far</label><b>' + esc(s.cost || 'n/a') + '</b></div>' +
      '<div><label>Mode</label><b>' + (s.planMode ? 'plan' : 'build') + '</b></div></div>' +
      '<div class="composer"><div class="slash"><div id="slashmenu"></div><div class="inputrow">' +
      '<textarea id="prompt" rows="1" placeholder="Write the next instruction"></textarea>' +
      '<button class="sendbtn" id="send" aria-label="Send instruction">' + ICONS.send + '</button></div></div>' +
      '<small>Slash opens commands. ' + (s.planMode ? 'Plan mode holds changes for approval.' : 'Exact approvals on every change.') + '</small></div>';
  }
  var SLASH = [
    ['/plan', 'Plan mode: propose before editing'], ['/build', 'Build mode: edit with exact approvals'],
    ['/context', 'Context budget by category'], ['/memory', 'Bounded memory and caps'],
    ['/inbox', 'Learnings waiting on your approval'], ['/journey', 'What was learned, and when'],
    ['/skills', 'Skill library with curator state'], ['/rewind', 'Restore a checkpoint'],
    ['/model', 'Switch model through the router'], ['/clear', 'Start a fresh session']
  ];
  function screenTitle() {
    if (tab === 'learning') { return 'Learning'; }
    if (tab === 'sessions') { return 'Sessions'; }
    if (tab === 'profiles') { return 'Profiles'; }
    var names = { harness: 'Harness', skills: 'Skills', router: 'Router',
                  room: 'Room', stack: 'Stack' };
    return names[app] || boot.heading || 'Styx';
  }
  function render() {
    var tabs = boot.tabs || [];
    document.getElementById('root').innerHTML =
      '<div class="app"><header class="panel-header">' +
      '<div class="header-row"><div class="panel-title">Styx</div>' +
      '<span class="header-actions">' +
      '<button class="iconbtn" data-act="refresh" aria-label="Refresh">' + ICONS.refresh + '</button></span></div></header>' +
      (tabs.length > 1 ? '<nav class="tabs" aria-label="Styx panels">' + tabs.map(function (t) {
        return '<button class="tab' + (t.id === tab ? ' active' : '') + '" data-tab="' + esc(t.id) + '"' +
          (t.id === tab ? ' aria-current="page"' : '') + '>' + esc(t.label) + '</button>';
      }).join('') + '</nav>' : '') +
      (app === 'harness' && tab === 'chat' && state.planMode ?
        '<div class="planbanner"><span class="boat">' + ICONS.boat + '</span><div>' +
        '<b>Plan mode is on</b><span>Read only. Nothing changes until you approve the plan.</span></div></div>' : '') +
      '<main class="scroll" id="scroll">' +
      '<div class="title-row"><h1>' + esc(screenTitle()) + '</h1>' + statusWord() + '</div>' +
      bodyHtml() + '</main>' + composerHtml() + '</div>';
    bind();
    var sc = document.getElementById('scroll');
    if (sc && app === 'harness' && tab === 'chat') { sc.scrollTop = sc.scrollHeight; }
  }
  function bind() {
    document.querySelectorAll('[data-tab]').forEach(function (b) {
      b.addEventListener('click', function () { tab = b.getAttribute('data-tab'); render(); });
    });
    document.querySelectorAll('[data-act]').forEach(function (b) {
      b.addEventListener('click', function () {
        var act = b.getAttribute('data-act');
        if (act === 'skill-open') { state.selectedSkill = Number(b.getAttribute('data-i')); render(); return; }
        if (act === 'skill-back') { state.selectedSkill = null; render(); return; }
        post({ command: act, index: b.getAttribute('data-i'), id: b.getAttribute('data-id'),
               name: b.getAttribute('data-name'), target: b.getAttribute('data-target') });
      });
    });
    var q = document.getElementById('q');
    if (q) {
      q.addEventListener('input', function () {
        query = q.value;
        var pos = q.selectionStart;
        render();
        var nq = document.getElementById('q');
        if (nq) { nq.focus(); nq.setSelectionRange(pos, pos); }
      });
    }
    var prompt = document.getElementById('prompt');
    var send = document.getElementById('send');
    if (prompt && send) {
      var submit = function () {
        var text = prompt.value.trim();
        if (!text) { return; }
        stream.push({ role: 'user', text: text });
        prompt.value = '';
        render();
        post({ command: 'prompt', text: text });
      };
      send.addEventListener('click', submit);
      prompt.addEventListener('keydown', function (e) {
        if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); submit(); }
      });
      prompt.addEventListener('input', function () {
        prompt.style.height = 'auto';
        prompt.style.height = Math.min(120, prompt.scrollHeight) + 'px';
        var menu = document.getElementById('slashmenu');
        var v = prompt.value;
        if (v.charAt(0) === '/' && v.indexOf(' ') < 0) {
          var matches = SLASH.filter(function (s) { return s[0].indexOf(v) === 0; });
          menu.innerHTML = matches.length ? '<div class="slashmenu">' + matches.map(function (s) {
            return '<button data-slash="' + s[0] + '"><code>' + s[0] + '</code><span>' + s[1] + '</span></button>';
          }).join('') + '</div>' : '';
          menu.querySelectorAll('[data-slash]').forEach(function (b) {
            b.addEventListener('click', function () {
              prompt.value = b.getAttribute('data-slash') + ' ';
              menu.innerHTML = '';
              prompt.focus();
            });
          });
        } else { menu.innerHTML = ''; }
      });
    }
  }
  window.addEventListener('message', function (event) {
    var m = event.data || {};
    if (m.command === 'state') {
      state = m.state || {};
      if (state.stream) { stream = state.stream.slice(); }
      render();
    } else if (m.command === 'append') {
      stream.push(m.item);
      render();
    } else if (m.command === 'tab') {
      tab = m.tab; render();
    }
  });
  render();
  post({ command: 'ready' });
})();
