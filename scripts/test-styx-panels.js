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
console.log('styx panel checks passed');
