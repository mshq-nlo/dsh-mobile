// Finds @deepseek-ai/* packages that are imported by the vendored dsh tree but
// missing from it - i.e. packages my pruning deleted that are still required.
//
// Usage:
//   node scripts/find-missing-deps.mjs <dsh-tree-dir> [--json]
//
// Exit codes:
//   0  nothing is missing
//   1  at least one imported package is gone (the build must stop)
//   2  the audit could not run (usage error, no tree, unreadable scope dir)
//
// With --json the report is a single JSON object on stdout and nothing else, so
// the caller can parse it instead of scraping the text:
//   { "root": "...", "present": 305, "missing": [ { "name": "dsh-x", "importers": [ ... ] } ] }
import { readdirSync, readFileSync, existsSync } from 'node:fs';
import { join, resolve } from 'node:path';

const json = process.argv.includes('--json');
const positional = process.argv.slice(2).filter((a) => !a.startsWith('--'));
const root = resolve(positional[0] ?? 'build-cache/dsh-tree');

function fail(message) {
  if (json) process.stdout.write(JSON.stringify({ root, error: message }) + '\n');
  else console.error('find-missing-deps: ' + message);
  process.exit(2);
}

if (positional.length === 0) fail('usage: find-missing-deps.mjs <dsh-tree-dir> [--json]');

const nm = join(root, 'node_modules');
const scopeDir = join(nm, '@deepseek-ai');
if (!existsSync(nm)) fail('no node_modules under ' + root);
if (!existsSync(scopeDir)) fail('no @deepseek-ai directory under ' + nm);

let present;
try {
  present = new Set(readdirSync(scopeDir));
} catch (error) {
  fail('cannot read ' + scopeDir + ': ' + (error && error.message ? error.message : error));
}

const missing = new Map();

function add(name, importer) {
  if (present.has(name)) return;
  if (!missing.has(name)) missing.set(name, new Set());
  missing.get(name).add(importer);
}

function walk(dir, cb, depth = 0) {
  if (depth > 6) return;
  let entries;
  try { entries = readdirSync(dir, { withFileTypes: true }); } catch { return; }
  for (const e of entries) {
    if (e.name === 'node_modules' || e.name === '.git') continue;
    const p = join(dir, e.name);
    if (e.isDirectory()) walk(p, cb, depth + 1);
    else if (e.isFile() && /\.(js|mjs|cjs)$/.test(e.name)) cb(p);
  }
}

const re = /(?:from\s*|import\s*\(\s*|require\s*\(\s*)['"]@deepseek-ai\/([a-z0-9._-]+)/g;
for (const pkg of present) {
  const dir = join(scopeDir, pkg);
  walk(dir, (file) => {
    let text;
    try { text = readFileSync(file, 'utf8'); } catch { return; }
    if (!text.includes('@deepseek-ai/')) return;
    let m;
    while ((m = re.exec(text)) !== null) {
      const dep = m[1];
      if (dep.startsWith('dsh-') || dep.includes('-')) add(dep, pkg + ' (import)');
    }
  });
}

// Also check package.json dependencies/optionalDependencies of every package.
for (const pkg of present) {
  const pj = join(scopeDir, pkg, 'package.json');
  if (!existsSync(pj)) continue;
  let j;
  try { j = JSON.parse(readFileSync(pj, 'utf8')); } catch { continue; }
  for (const field of ['dependencies', 'optionalDependencies', 'peerDependencies']) {
    for (const dep of Object.keys(j[field] ?? {})) {
      if (!dep.startsWith('@deepseek-ai/')) continue;
      add(dep.slice('@deepseek-ai/'.length), pkg + ' (' + field + ')');
    }
  }
}

const report = {
  root,
  present: present.size,
  missing: [...missing.entries()]
    .sort((a, b) => (a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0))
    .map(([name, who]) => ({
      name,
      importers: [...who].sort((a, b) => (a < b ? -1 : a > b ? 1 : 0)),
    })),
};

if (json) {
  process.stdout.write(JSON.stringify(report) + '\n');
} else {
  console.log(`packages present: ${report.present}`);
  console.log(`missing: ${report.missing.length}`);
  for (const entry of report.missing) {
    // Full importer list on purpose: the old output cut it at four entries.
    console.log(`  ${entry.name}  <- ${entry.importers.join(', ')}`);
  }
  if (report.missing.length > 0) {
    console.log('pruning removed runtime dependencies; fix the pruner or extend ensure-runtime-packages.mjs');
  }
}

process.exit(report.missing.length > 0 ? 1 : 0);
