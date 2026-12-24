'use strict';
const assert = require('assert');
const Module = require('module');
const fs = require('fs');
const os = require('os');
const path = require('path');
const originalLoad = Module._load;
Module._load = function (request, parent, isMain) {
  if (request === 'vscode') {
    return {
      Uri: { joinPath: (...parts) => parts.join('/') },
      workspace: { workspaceFolders: [], getConfiguration: () => ({ get: (k, d) => d }) },
      window: {}, commands: {}, env: {}, l10n: { t: (s) => s }
    };
  }
  return originalLoad.apply(this, arguments);
};
for (const name of ['styx-harness', 'styx-router']) {
  const ext = require(path.join(__dirname, '..', 'extensions', name, 'extension.js'));
  assert.strictEqual(ext._test.compareVersions('0.14.0', '0.22.0'), -1);
  assert.strictEqual(ext._test.compareVersions('0.1.2', '0.1.2'), 0);
  assert.strictEqual(ext._test.runtimeStatus(null, '0.14.0'), 'missing');
  assert.strictEqual(ext._test.runtimeStatus('0.14.0', null), 'unknown-latest');
  assert.ok(ext._test.updateCommand('styx-harness').includes('styx-harness@latest'));
}
const skills = require(path.join(__dirname, '..', 'extensions', 'styx-skills', 'extension.js'));
const seedRoot = path.join(__dirname, '..', 'android/app/src/main/assets/seed/home/dot-claude/skills');
for (const name of ['styx', 'ponytail', 'karpathy-guidelines']) {
  const skill = skills._test.parseSkill(seedRoot, name, 'seed');
  assert.ok(skill && skill.name, name + ' parses');
  assert.ok(skill.description, name + ' has description');
  console.log(name + ': ' + skill.name + ' parsed from ' + skill.path);
}
/* Theme following: every Styx panel colour is a --vscode-* theme
   variable, so panels follow every DarrenCode theme and repaint live.
   Hex may survive only as the fallback inside a var(--vscode-...) call,
   for a page VS Code never themed. No manual theme toggle remains. */
const root = path.join(__dirname, '..');
const cssCopies = [];
for (const name of ['styx-harness', 'styx-router', 'styx-skills', 'styx-stack', 'superhive']) {
  cssCopies.push(path.join(root, 'extensions', name, 'media', 'dashboard.css'));
}
const assets = path.join(root, 'android/app/src/main/assets/extensions');
for (const dir of fs.readdirSync(assets)) {
  const css = path.join(assets, dir, 'media', 'dashboard.css');
  if (dir.startsWith('darrencode.') && fs.existsSync(css)) cssCopies.push(css);
}
const requiredVars = [
  '--vscode-sideBar-background', '--vscode-editor-background',
  '--vscode-foreground', '--vscode-descriptionForeground',
  '--vscode-textLink-foreground', '--vscode-button-background',
  '--vscode-button-foreground', '--vscode-charts-green',
  '--vscode-editorWarning-foreground', '--vscode-errorForeground',
  '--vscode-sideBar-border', '--vscode-focusBorder',
  '--vscode-diffEditor-insertedTextBackground',
  '--vscode-diffEditor-removedTextBackground',
  '--vscode-contrastBorder', '--vscode-font-family',
  '--vscode-editor-font-family'
];
let firstCss = null;
for (const file of cssCopies) {
  const css = fs.readFileSync(file, 'utf8');
  if (firstCss === null) firstCss = css;
  assert.strictEqual(css, firstCss, file + ' matches the shared dashboard.css');
  for (const v of requiredVars) assert.ok(css.includes('var(' + v), file + ' uses ' + v);
  for (const line of css.split('\n')) {
    if (/#[0-9a-fA-F]{3,8}\b/.test(line)) {
      assert.ok(line.includes('var(--vscode-'),
        file + ' hex outside a theme-variable fallback: ' + line.trim());
    }
  }
  assert.ok(!css.includes('data-theme'), file + ' has no manual theme override');
  // Native match: Styx reads as DarrenCode (Dark Modern default), not a
  // separate editorial product. No serif display face may return.
  assert.ok(!/Newsreader|Barlow|Georgia|serif/.test(css.replace(/sans-serif/g, '')),
    file + ' uses the editor UI font, no serif or bundled display face');
  assert.ok(!css.includes('@font-face') && !css.includes('woff2'),
    file + ' bundles no webfont');
  assert.ok(!/font-family:(?!var\(--)/.test(css),
    file + ' every font-family goes through a --vscode-* token');
  assert.ok(css.includes('--sans:var(--vscode-font-family') &&
    css.includes('--mono:var(--vscode-editor-font-family'),
    file + ' UI and code type follow the editor fonts');
  assert.ok(css.includes('font-size:13px') && !/font-size:(1[7-9]|2\d)(\.\d+)?px/.test(css),
    file + ' stays on the 13px native UI scale');
  for (const v of ['--vscode-input-background', '--vscode-input-border',
      '--vscode-input-placeholderForeground', '--vscode-tab-activeForeground',
      '--vscode-list-hoverBackground', '--vscode-button-secondaryBackground']) {
    assert.ok(css.includes('var(' + v), file + ' uses ' + v);
  }
  assert.ok(!/masthead|wordmark|tally|double-rule/.test(css),
    file + ' has no editorial masthead or ledger residuals');
  assert.ok(!fs.existsSync(path.join(path.dirname(file), 'fonts')),
    file + ' ships no bundled font directory');
  const js = fs.readFileSync(file.replace(/dashboard\.css$/, 'dashboard.js'), 'utf8');
  assert.ok(!js.includes('themebtn') && !js.includes('data-theme'),
    file + ' dashboard.js has no theme toggle');
  assert.ok(!/masthead|wordmark|tally|ledger|Newsreader|Barlow/.test(js),
    file + ' dashboard.js has no editorial residuals');
}
const stackIcon = fs.readFileSync(
  path.join(root, 'extensions/styx-stack/media/styx-stack.svg'), 'utf8');
assert.ok(stackIcon.includes('currentColor') && !/#[0-9a-fA-F]{3,8}\b/.test(stackIcon),
  'styx-stack icon follows the activity bar theme colour');
console.log('styx theme checks passed (' + cssCopies.length + ' dashboard copies)');
console.log('styx panel checks passed');
