#!/usr/bin/env node
// Ensures the @deepseek-ai packages that the runtime imports but npm refuses to
// install are present in the vendored tree.
//
// Why this exists: a plain `npm install @deepseek-ai/dsh` on linux/arm64 yields
// ~305 packages, and four of the packages the *client* bundles import are only
// reachable through optional/peer edges, so npm skips them:
//
//   dsh-client-store, dsh-client-ui-primitives, dsh-client-ui-slots, dsh-client-ui-dockkit
//
// A fifth package, dsh-win32-process, IS a real dependency of dsh-subprocess-local
// and dsh-sandbox-windows-acl (it is a tiny JS shim, not a win32 binary), but the
// pruner used to delete it by name pattern. Both classes of gap break `dsh web`
// the same way: the subprocess/sandbox services never activate and nine plugins
// sit in "pending" forever, so the agent has no shell, terminal or workspace tools.
//
// Usage:
//   node scripts/ensure-runtime-packages.mjs <dsh-tree-dir> <dsh-version> [--tgz-dir DIR]
//
// Tarballs are looked up in build-cache/downloads/npm-fix/*.tgz first (offline
// path), then npm is asked (online path). The script exits non-zero when a
// package is still missing so the build stops instead of shipping a broken image.

import { spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, renameSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { basename, dirname, join, resolve } from 'node:path';

const REQUIRED = [
  '@deepseek-ai/dsh-client-store',
  '@deepseek-ai/dsh-client-ui-primitives',
  '@deepseek-ai/dsh-client-ui-slots',
  '@deepseek-ai/dsh-client-ui-dockkit',
  '@deepseek-ai/dsh-win32-process',
];

const positional = process.argv.slice(2).filter((a) => !a.startsWith('--'));
const treeDir = resolve(positional[0] ?? 'build-cache/dsh-tree');
const version = positional[1] ?? '0.2.1-rc.5';
const tgzFlagIndex = process.argv.indexOf('--tgz-dir');
const tgzDir = resolve(tgzFlagIndex > 0 ? process.argv[tgzFlagIndex + 1] : join(dirname(treeDir), 'downloads', 'npm-fix'));

const modulesDir = join(treeDir, 'node_modules');

function isInstalled(name) {
  return existsSync(join(modulesDir, name, 'package.json'));
}

function installedVersion(name) {
  try {
    return JSON.parse(readFileSync(join(modulesDir, name, 'package.json'), 'utf8')).version;
  } catch {
    return null;
  }
}

function extractTarball(tarball, name) {
  const staging = mkdtempSync(join(tmpdir(), 'dsh-npmfix-'));
  // bsdtar (Windows 10+) and GNU tar both accept these flags.
  const tar = spawnSync('tar', ['-xzf', tarball, '-C', staging], { stdio: 'inherit' });
  if (tar.status !== 0) {
    rmSync(staging, { recursive: true, force: true });
    return false;
  }
  const pkgRoot = join(staging, 'package');
  if (!existsSync(join(pkgRoot, 'package.json'))) {
    rmSync(staging, { recursive: true, force: true });
    return false;
  }
  const target = join(modulesDir, name);
  rmSync(target, { recursive: true, force: true });
  mkdirSync(dirname(target), { recursive: true });
  renameSync(pkgRoot, target);
  rmSync(staging, { recursive: true, force: true });
  return true;
}

function installFromNpm(names) {
  const args = ['install', ...names.map((n) => `${n}@${version}`), '--no-save', '--ignore-scripts',
    '--os=linux', '--cpu=arm64', '--libc=glibc', '--no-audit', '--no-fund', '--loglevel=error'];
  const npmCmd = process.platform === 'win32' ? 'npm.cmd' : 'npm';
  const run = spawnSync(npmCmd, args, { cwd: treeDir, stdio: 'inherit', shell: process.platform === 'win32' });
  return run.status === 0;
}

const missing = [];
for (const name of REQUIRED) {
  if (!isInstalled(name)) { missing.push(name); continue; }
  const have = installedVersion(name);
  if (have !== version) {
    console.log(`[fix] ${name}@${have} -> want ${version}, reinstalling`);
    missing.push(name);
  }
}

if (missing.length === 0) {
  console.log(`[ok] all ${REQUIRED.length} runtime-only packages present in ${modulesDir}`);
  process.exit(0);
}

console.log(`[fix] missing ${missing.length}: ${missing.join(', ')}`);

// 1. Local tarballs: the offline path. File names are the unscoped package name.
const fromTarball = [];
const stillMissing = [];
for (const name of missing) {
  const short = name.split('/').pop();
  const candidates = existsSync(tgzDir)
    ? readdirSync(tgzDir).filter((f) => f.startsWith(short) && f.endsWith('.tgz'))
    : [];
  if (candidates.length === 0) { stillMissing.push(name); continue; }
  const tarball = join(tgzDir, candidates[0]);
  if (extractTarball(tarball, name)) {
    fromTarball.push(`${short} <- ${basename(tarball)}`);
  } else {
    stillMissing.push(name);
  }
}
for (const line of fromTarball) console.log(`[fix] extracted ${line}`);

// 2. npm: the online path, for a checkout without the cached tarballs.
if (stillMissing.length > 0) {
  console.log(`[fix] asking npm for ${stillMissing.join(', ')}`);
  installFromNpm(stillMissing);
}

// Verify, and fail loudly: a missing package makes `dsh web` boot with plugins
// stuck in "pending" instead of failing, which is far harder to diagnose later.
const failures = [];
for (const name of REQUIRED) {
  if (!isInstalled(name)) {
    failures.push(`${name}: not installed`);
    continue;
  }
  const have = installedVersion(name);
  if (have !== version) failures.push(`${name}: version ${have}, want ${version}`);
}

if (failures.length > 0) {
  console.error('[fail] runtime-only packages are still missing:');
  for (const line of failures) console.error(`  ${line}`);
  console.error('  drop the tarballs into ' + tgzDir + ' or run with network access');
  process.exit(1);
}

console.log(`[ok] restored ${missing.length} package(s); ${REQUIRED.length} runtime-only packages present`);