'use strict';
/* Styx dashboard shell: one design language for every Styx panel.
   Claude Code side: chat stream, tool cards, diff approval cards, plan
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

  function post(msg) { if (vscode) { vscode.postMessage(msg); } }
  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }
  function el(html) { var d = document.createElement('div'); d.innerHTML = html; return d.firstElementChild; }
  var ICONS = {
    harness: '<svg viewBox="0 0 24 24" fill="none" stroke="#5EE7FF" stroke-width="2" stroke-linecap="round"><path d="M4 17l6-5-6-5M12 19h8"/></svg>',
    skills: '<svg viewBox="0 0 24 24" fill="none" stroke="#A78BFA" stroke-width="2" stroke-linecap="round"><path d="M12 3l2.2 5.3L20 9l-4.2 3.9L17 19l-5-2.8L7 19l1.2-6.1L4 9l5.8-.7z"/></svg>',
    router: '<svg viewBox="0 0 24 24" fill="none" stroke="#5EE7FF" stroke-width="2" stroke-linecap="round"><circle cx="5" cy="12" r="2.4"/><circle cx="19" cy="6" r="2.4"/><circle cx="19" cy="18" r="2.4"/><path d="M7.2 11l9.4-3.8M7.2 13l9.4 3.8"/></svg>',
    room: '<svg viewBox="0 0 24 24" fill="none" stroke="#A78BFA" stroke-width="2" stroke-linecap="round"><circle cx="9" cy="8" r="3.2"/><path d="M3.5 19c.8-3 2.8-4.5 5.5-4.5S13.7 16 14.5 19M16 5.5a3.2 3.2 0 010 5.6M17.5 14.7c1.7.6 2.7 1.9 3.2 4.3"/></svg>',
    stack: '<svg viewBox="0 0 24 24" fill="none" stroke="#5EE7FF" stroke-width="2" stroke-linejoin="round"><path d="M12 3l9 4.5-9 4.5-9-4.5z"/><path d="M3 12.5l9 4.5 9-4.5M3 17l9 4.5 9-4.5" stroke="#A78BFA"/></svg>',
    refresh: '<svg viewBox="0 0 24 24" fill="none" stroke-width="2" stroke-linecap="round"><path d="M20 12a8 8 0 11-2.3-5.6M20 3v4h-4"/></svg>',
    search: '<svg viewBox="0 0 24 24" fill="none" stroke-width="2" stroke-linecap="round"><circle cx="11" cy="11" r="7"/><path d="M20 20l-3.5-3.5"/></svg>',
    send: '<svg viewBox="0 0 24 24" fill="none" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"><path d="M12 19V5M5 12l7-7 7 7"/></svg>'
  };
  function chip(text, kind) { return '<span class="chip ' + (kind || '') + '">' + esc(text) + '</span>'; }
  function statusPill() {
    var s = state.status || {};
    var cls = s.tone === 'ok' ? 'ok' : (s.tone === 'down' ? 'down' : 'busy');
    return '<span class="pill"><span class="dot ' + cls + '"></span>' + esc(s.label || 'Checking') + '</span>';
  }
  function meter(label, used, cap, violet) {
    var pct = cap > 0 ? Math.min(100, Math.round(used / cap * 100)) : 0;
    return '<div class="meter"><div class="lab"><span>' + esc(label) + '</span><b>' +
      esc(used) + ' / ' + esc(cap) + ' chars</b></div><div class="bar' + (violet ? ' violet' : '') +
      '"><i style="width:' + pct + '%"></i></div></div>';
  }
  function kv(rows) {
    return rows.map(function (r) {
      return '<div class="kv"><span class="k">' + esc(r[0]) + '</span><span class="v">' + esc(r[1]) + '</span></div>';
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
    out += '<div class="section"><h3>Memory</h3><div class="card">' +
      meter('MEMORY.md', L.memoryUsed || 0, L.memoryCap || 2200, false) +
      meter('USER.md', L.userUsed || 0, L.userCap || 1375, true) +
      '<p style="color:var(--muted);margin:8px 0 0;font-size:13px">Bounded on purpose. When a cap fills, the agent consolidates instead of growing forever. Nothing writes itself: every change waits in the inbox for your approval.</p></div></div>';
    var inbox = L.inbox || [];
    out += '<div class="section"><h3>Inbox, waiting on you (' + inbox.length + ')</h3>';
    if (!inbox.length) {
      out += '<div class="card empty"><div class="big">Inbox is clear</div>Proposed memories and skills land here with where they came from. You approve or reject, nothing applies itself.</div>';
    } else {
      out += inbox.map(function (item, i) {
        return '<div class="card"><div style="display:flex;gap:8px;flex-wrap:wrap;margin-bottom:6px">' +
          chip(item.kind || 'memory', 'violet') + chip(item.source || 'session', 'cyan') + '</div>' +
          '<div style="font-weight:650">' + esc(item.heading || item.title) + '</div>' +
          '<p style="color:var(--muted);margin:4px 0 0;font-size:13px">' + esc(item.body || '') + '</p>' +
          '<div class="btnrow"><button class="btn primary" data-act="inbox-approve" data-i="' + i + '">Approve</button>' +
          '<button class="btn danger" data-act="inbox-reject" data-i="' + i + '">Reject</button></div></div>';
      }).join('');
    }
    out += '</div>';
    var journey = L.journey || [];
    out += '<div class="section"><h3>Journey</h3><div class="card">';
    if (!journey.length) {
      out += '<div class="empty"><div class="big">Nothing learned yet</div>Approved memories and skills appear here as a timeline you can audit and roll back.</div>';
    } else {
      out += '<div class="timeline">' + journey.map(function (j) {
        return '<div class="tl"><div class="when">' + esc(j.when || '') + '</div><div>' + esc(j.text) + '</div></div>';
      }).join('') + '</div>';
    }
    out += '</div></div>';
    return out;
  }
  function profilesHtml() {
    var P = state.profiles || [];
    var G = state.gateway || {};
    var out = '<div class="section"><h3>Profiles</h3><div class="card">';
    if (!P.length) {
      out += '<div class="empty"><div class="big">One profile</div>Profiles isolate memory, skills, and sessions. Create them from the terminal with <code>styx profile</code>.</div>';
    } else {
      out += P.map(function (p) {
        return '<div class="row"><div class="avatar violet">' + esc((p.name || '?')[0].toUpperCase()) + '</div>' +
          '<div class="grow"><div class="name">' + esc(p.name) + '</div><div class="desc">' + esc(p.desc || '') + '</div></div>' +
          (p.active ? chip('active', 'green') : '<button class="btn ghost" data-act="profile-use" data-name="' + esc(p.name) + '">Use</button>') + '</div>';
      }).join('');
    }
    out += '</div></div>';
    out += '<div class="section"><h3>Gateway and cron</h3><div class="card">' + kv([
      ['Telegram gateway', G.telegram || 'not configured'],
      ['WhatsApp gateway', G.whatsapp || 'seam only, not configured'],
      ['Durable cron jobs', String(G.cronJobs != null ? G.cronJobs : 0)],
      ['Unattended policy', 'dangerous actions denied and recorded']
    ]) + '</div></div>';
    return out;
  }

  /* ---------- Styx Harness: Claude Code panel ---------- */
  function harnessChat() {
    var out = '';
    if (!state.cliInstalled) {
      out += notice('<b>Styx harness CLI is not on PATH yet.</b> This panel is live, the agent behind it is not installed on this phone. Install the harness, then reopen this panel. Nothing here fakes a reply.');
    }
    out += '<div class="stream" id="stream">';
    if (!stream.length) {
      out += '<div class="empty" style="padding-top:36px"><div class="big">What should Styx build?</div>' +
        'Describe a task. Tool calls, diffs, and approvals show here as cards, the same way Claude Code shows them. Type <code>/</code> for commands.</div>';
    }
    stream.forEach(function (m) {
      if (m.role === 'user') {
        out += '<div class="msg user">' + esc(m.text) + '</div>';
      } else if (m.role === 'tool') {
        out += '<div class="msg agent"><div class="toolcard"><div class="thead">' + chip(m.tool || 'tool', 'cyan') +
          '<code>' + esc(m.summary || '') + '</code></div>' + diffHtml(m.diff) +
          (m.output ? '<pre>' + esc(m.output) + '</pre>' : '') + '</div></div>';
      } else if (m.role === 'approval') {
        out += '<div class="msg agent"><div class="approval"><h4>Approval needed</h4><p>' + esc(m.text) +
          '</p>' + diffHtml(m.diff) +
          '<div class="btnrow"><button class="btn primary" data-act="approve" data-id="' + esc(m.id || '') + '">Approve exactly this</button>' +
          '<button class="btn danger" data-act="deny" data-id="' + esc(m.id || '') + '">Deny</button></div></div></div>';
      } else {
        out += '<div class="msg agent"><div class="who">Styx</div><div>' + esc(m.text) + '</div></div>';
      }
    });
    out += '</div>';
    return out;
  }
  function harnessSessions() {
    var S = state.sessions || [];
    var out = '<div class="section"><h3>Session history</h3><div class="card">';
    if (!S.length) {
      out += '<div class="empty"><div class="big">No sessions yet</div>Every run appends to a replayable event log with a hash chain. Finished sessions list here.</div>';
    } else {
      out += S.map(function (s) {
        return '<button class="row" data-act="session-open" data-id="' + esc(s.id) + '"><div class="grow">' +
          '<div class="name">' + esc(s.title || s.id) + '</div><div class="desc">' + esc(s.when || '') +
          (s.cost ? ' · ' + esc(s.cost) : '') + '</div></div>' + chip(s.status || 'done', s.status === 'running' ? 'cyan' : 'green') + '</button>';
      }).join('');
    }
    out += '</div></div>';
    out += '<div class="section"><h3>Context</h3><div class="card">' +
      meter('Context window', state.contextUsed || 0, state.contextCap || 200000, false) +
      kv([['Model', state.model || 'via Styx Router'], ['Provider', state.provider || 'Styx Router'],
          ['Session cost', state.cost || 'unknown until first run'],
          ['Checkpoints', String(state.checkpoints || 0)]]) +
      '<div class="btnrow"><button class="btn" data-act="terminal">Open terminal</button>' +
      '<button class="btn ghost" data-act="rewind">Rewind checkpoint</button></div></div></div>';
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
    var out = '<div class="grid" style="margin-bottom:12px">' +
      '<div class="stat"><div class="v">' + all.length + '</div><div class="k">skills installed</div></div>' +
      '<div class="stat"><div class="v">' + counts.active + '</div><div class="k">active</div></div>' +
      '<div class="stat"><div class="v">' + counts.stale + '</div><div class="k">stale</div></div>' +
      '<div class="stat"><div class="v">' + counts.archived + '</div><div class="k">archived</div></div></div>';
    out += '<div class="search">' + ICONS.search + '<input id="q" type="search" placeholder="Search skills" value="' + esc(query) + '"></div>';
    if (!list.length) {
      out += '<div class="card empty"><div class="big">' + (all.length ? 'No match' : 'No skills found yet') + '</div>' +
        (all.length ? 'Try a different search.' : 'Add a folder with a SKILL.md under <code>~/.claude/skills</code>, then refresh. The body loads only when an agent invokes it, so a long library costs almost no context.') + '</div>';
    } else {
      out += '<div class="card" style="padding:4px 14px">' + list.map(function (s, i) {
        var tone = s.state === 'archived' ? 'red' : (s.state === 'stale' ? 'violet' : 'green');
        return '<button class="row" data-act="skill-open" data-i="' + all.indexOf(s) + '">' +
          '<div class="avatar">' + esc((s.name || '?')[0].toUpperCase()) + '</div>' +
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
    return '<button class="btn ghost" data-act="skill-back" style="margin-bottom:12px">Back to library</button>' +
      '<div class="card hero"><h2>' + esc(s.name) + '</h2><p>' + esc(s.description || 'No description in frontmatter.') + '</p>' +
      '<div style="display:flex;gap:8px;flex-wrap:wrap;margin-top:12px">' + chip(s.state || 'active', 'green') +
      chip(s.scope || 'personal', 'cyan') + (s.category ? chip(s.category, 'violet') : '') + '</div></div>' +
      '<div class="section" style="margin-top:14px"><h3>Progressive disclosure</h3><div class="card">' + kv([
        ['Metadata in prompt', 'name and description only'],
        ['Body loads', 'on invocation, never before'],
        ['Path', s.path || 'unknown'],
        ['Last used', s.lastUsed || 'not recorded']
      ]) + (s.preview ? '<pre>' + esc(s.preview) + '</pre>' : '') +
      '<div class="btnrow"><button class="btn primary" data-act="skill-open-file" data-i="' + (state.selectedSkill || 0) + '">Open SKILL.md</button></div></div></div>';
  }

  /* ---------- Styx Router ---------- */
  function routerHtml() {
    var r = state.router || {};
    var out = '';
    if (!r.running) {
      out += notice('<b>Router is not answering at ' + esc(r.url || '') + '.</b> It starts with the editor. If it stays down, this build may have no router bundle, or the server log names the failure.');
    }
    out += '<div class="grid" style="margin-bottom:12px">' +
      '<div class="stat"><div class="v">' + (r.running ? 'Live' : 'Down') + '</div><div class="k">gateway</div></div>' +
      '<div class="stat"><div class="v">' + esc(r.port || 20128) + '</div><div class="k">local port</div></div>' +
      '<div class="stat"><div class="v">' + esc(r.models != null ? r.models : '—') + '</div><div class="k">models routed</div></div>' +
      '<div class="stat"><div class="v">' + esc(r.providers != null ? r.providers : '—') + '</div><div class="k">providers</div></div></div>';
    out += '<div class="section"><h3>Endpoint</h3><div class="card">' + kv([
      ['Base URL', r.url || 'http://127.0.0.1:20128/'],
      ['Health', r.note || (r.running ? 'answering' : 'no answer')],
      ['Scope', 'loopback only, this phone'],
      ['Used by', 'Claude Code, Styx harness, your tools']
    ]) + '<div class="btnrow"><button class="btn primary" data-act="open" ' + (r.running ? '' : 'disabled') + '>Open dashboard</button>' +
      '<button class="btn" data-act="refresh">Recheck</button></div></div></div>';
    var models = r.modelList || [];
    out += '<div class="section"><h3>Models</h3><div class="card" style="padding:4px 14px">';
    if (!models.length) {
      out += '<div class="empty"><div class="big">No model list yet</div>' + (r.running ?
        'The gateway is up but did not return a model list to this panel. Open the dashboard to configure providers.' :
        'Start the router and configure a provider in the dashboard. Models appear here once the gateway answers.') + '</div>';
    } else {
      out += models.slice(0, 40).map(function (m) {
        return '<div class="row"><div class="grow"><div class="name">' + esc(m.id || m) + '</div>' +
          '<div class="desc">' + esc(m.provider || '') + '</div></div>' + chip('routed', 'cyan') + '</div>';
      }).join('');
    }
    out += '</div></div>';
    out += '<div class="section"><h3>Route test</h3><div class="card">' +
      '<p style="color:var(--muted);margin:0">Send one small request through the gateway and see which provider answers, with latency. Uses your configured keys, nothing leaves the phone except the provider call itself.</p>' +
      (r.testResult ? '<pre>' + esc(r.testResult) + '</pre>' : '') +
      '<div class="btnrow"><button class="btn violet" data-act="route-test" ' + (r.running ? '' : 'disabled') + '>Test a route</button>' +
      '<button class="btn ghost" data-act="terminal">Terminal</button></div></div></div>';
    return out;
  }

  /* ---------- StyxRoom ---------- */
  function roomHtml() {
    var r = state.room || {};
    var out = '';
    if (!r.running) {
      out += notice('<b>StyxRoom server is not answering at ' + esc(r.url || '') + '.</b> It starts with the editor. Recheck in a moment, or open the terminal to see the server log.');
    }
    out += '<div class="grid" style="margin-bottom:12px">' +
      '<div class="stat"><div class="v">' + (r.running ? 'Live' : 'Down') + '</div><div class="k">room server</div></div>' +
      '<div class="stat"><div class="v">' + esc(r.port || 8787) + '</div><div class="k">local port</div></div>' +
      '<div class="stat"><div class="v">' + esc(r.agents != null ? r.agents : '—') + '</div><div class="k">agents</div></div>' +
      '<div class="stat"><div class="v">' + esc(r.sessions != null ? r.sessions : '—') + '</div><div class="k">sessions</div></div></div>';
    out += '<div class="section"><h3>Room</h3><div class="card">' + kv([
      ['Address', r.url || 'http://127.0.0.1:8787/'],
      ['Health', r.note || (r.running ? 'answering' : 'no answer')],
      ['Memory', 'graph in SQLite, shared by default, private scope per agent'],
      ['Drive backup', r.drive || 'not checked yet']
    ]) + '<div class="btnrow"><button class="btn primary" data-act="open" ' + (r.running ? '' : 'disabled') + '>Open room</button>' +
      '<button class="btn" data-act="refresh">Recheck</button></div>' +
      '<div class="btnrow"><button class="btn ghost" data-act="drive-backup">Back up to Drive</button>' +
      '<button class="btn ghost" data-act="drive-restore">Restore</button></div>' +
      (r.driveResult ? '<pre>' + esc(r.driveResult) + '</pre>' : '') + '</div></div>';
    var agents = r.agentList || [];
    out += '<div class="section"><h3>Agents in the room</h3><div class="card" style="padding:4px 14px">';
    if (!agents.length) {
      out += '<div class="empty"><div class="big">No agent list yet</div>Open the room to see who is inside. This panel shows the roster once the server reports it.</div>';
    } else {
      out += agents.map(function (a) {
        return '<div class="row"><div class="avatar violet">' + esc((a.name || '?')[0].toUpperCase()) + '</div>' +
          '<div class="grow"><div class="name">' + esc(a.name) + '</div><div class="desc">' + esc(a.role || '') + '</div></div>' +
          chip(a.state || 'idle', a.state === 'working' ? 'cyan' : 'green') + '</div>';
      }).join('');
    }
    out += '</div></div>';
    return out;
  }

  /* ---------- StyxStack hub ---------- */
  function stackHtml() {
    var parts = state.parts || [];
    var live = parts.filter(function (p) { return p.tone === 'ok'; }).length;
    var out = '<div class="card hero"><h2>One stack. Every agent surface.</h2>' +
      '<p>Router routes the models, Room holds the agents, Harness does the coding, Skills teach them. ' +
      live + ' of ' + parts.length + ' parts answering right now.</p></div>';
    out += '<div style="height:12px"></div>';
    out += parts.map(function (p) {
      return '<button class="stackcard" data-act="launch" data-target="' + esc(p.id) + '">' +
        '<div class="mark">' + (ICONS[p.id] || ICONS.stack) + '</div>' +
        '<div class="grow"><div class="name">' + esc(p.name) + '</div><div class="desc">' + esc(p.desc) + '</div></div>' +
        '<span class="pill"><span class="dot ' + (p.tone === 'ok' ? 'ok' : p.tone === 'down' ? 'down' : 'busy') + '"></span>' + esc(p.label) + '</span>' +
        '<span class="chev">›</span></button>';
    }).join('');
    out += '<div class="section" style="margin-top:16px"><h3>For agents</h3><div class="card">' +
      '<p style="color:var(--muted);margin:0">StyxStack ships a SKILL.md, so Claude Code and the harness can invoke the whole stack as one skill: check health, route a model, open the room, load a skill.</p>' +
      '<div class="btnrow"><button class="btn primary" data-act="open-skill">Open the StyxStack skill</button>' +
      '<button class="btn ghost" data-act="refresh">Recheck all</button></div></div></div>';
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
    return '<div class="composer"><div class="statusline">' +
      '<span>model <b>' + esc(s.model || 'router default') + '</b></span>' +
      '<span>context <b>' + esc(s.contextPct != null ? s.contextPct + '%' : '—') + '</b></span>' +
      '<span>cost <b>' + esc(s.cost || '—') + '</b></span>' +
      '<span>mode <b>' + (s.planMode ? 'plan' : 'build') + '</b></span></div>' +
      '<div class="slash"><div id="slashmenu"></div><div class="inputrow">' +
      '<textarea id="prompt" rows="1" placeholder="Ask Styx to build or fix. / for commands"></textarea>' +
      '<button class="sendbtn" id="send" aria-label="Send">' + ICONS.send + '</button></div></div></div>';
  }
  var SLASH = [
    ['/plan', 'Plan mode: propose before editing'], ['/build', 'Build mode: edit with exact approvals'],
    ['/context', 'Context budget by category'], ['/memory', 'Bounded memory and caps'],
    ['/inbox', 'Learnings waiting on your approval'], ['/journey', 'What was learned, and when'],
    ['/skills', 'Skill library with curator state'], ['/rewind', 'Restore a checkpoint'],
    ['/model', 'Switch model through the router'], ['/clear', 'Start a fresh session']
  ];
  function render() {
    var tabs = boot.tabs || [];
    document.getElementById('root').innerHTML =
      '<div class="app"><header class="topbar"><div class="mark">' + (ICONS[app] || ICONS.stack) + '</div>' +
      '<div class="titlewrap"><div class="title">' + esc(boot.heading || 'Styx') + '</div>' +
      '<div class="subtitle">' + esc(boot.subtitle || '') + '</div></div>' + statusPill() +
      '<button class="iconbtn" data-act="refresh" aria-label="Refresh">' + ICONS.refresh + '</button></header>' +
      (tabs.length > 1 ? '<nav class="tabs">' + tabs.map(function (t) {
        return '<button class="tab' + (t.id === tab ? ' active' : '') + '" data-tab="' + esc(t.id) + '">' + esc(t.label) + '</button>';
      }).join('') + '</nav>' : '') +
      (app === 'harness' && tab === 'chat' && state.planMode ? '<div style="padding:10px 14px 0"><div class="planbanner" style="margin:0"><b>Plan mode</b><span style="color:var(--muted)">Reads and proposes. No edits until you approve.</span></div></div>' : '') +
      '<main class="scroll" id="scroll">' + bodyHtml() + '</main>' + composerHtml() + '</div>';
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
