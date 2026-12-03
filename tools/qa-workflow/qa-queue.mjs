/** Read-only QA queue, staleness detector (via git diff), and advisory QA mode recommender. */
import fs from 'node:fs';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { qaGraphPath, recoverQa } from './qa-workflow.mjs';

const DAY_MS = 24 * 60 * 60 * 1000;
export const STALE_QA_RUN_DAYS = 7;
const TERMINAL_QA = new Set(['closed', 'cancelled']);
const readJson = file => JSON.parse(fs.readFileSync(file, 'utf8').replace(/^\uFEFF/, ''));

function git(root, args) {
  try {
    return execFileSync('git', args, {
      cwd: root,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'ignore']
    }).trim();
  } catch {
    return null;
  }
}

function lastActivity(run) {
  const times = (run.history ?? []).map(e => Date.parse(e.time)).filter(Number.isFinite);
  if (run.checkpoint?.time) times.push(Date.parse(run.checkpoint.time));
  return times.length ? Math.max(...times) : null;
}

export function openQaRuns(root, now = Date.now()) {
  const dir = path.join(root, 'qa-runs');
  if (!fs.existsSync(dir)) return [];
  let graph = null;
  try { graph = readJson(qaGraphPath); } catch { graph = null; }

  const runs = [];
  for (const id of fs.readdirSync(dir).sort()) {
    const file = path.join(dir, id, 'run.json');
    if (!fs.existsSync(file)) continue;
    let run;
    try { run = readJson(file); } catch (err) {
      runs.push({ id, state: 'UNREADABLE', issues: [`run.json unreadable: ${err.message}`] });
      continue;
    }
    if (TERMINAL_QA.has(run.state)) continue;
    const last = lastActivity(run);
    const ageDays = last === null ? null : Math.floor((now - last) / DAY_MS);
    const report = graph ? recoverQa(run, graph) : { issues: ['qa graph.json unavailable'] };
    runs.push({
      id,
      mode: run.mode,
      target_commit: run.target_commit,
      state: run.state,
      revision: run.revision,
      lastActivity: last === null ? null : new Date(last).toISOString(),
      ageDays,
      stale: ageDays !== null && ageDays >= STALE_QA_RUN_DAYS,
      waitingForUser: run.state === 'await_decision',
      nextAction: run.checkpoint?.next_action ?? null,
      issues: report.issues ?? []
    });
  }
  return runs.sort((a, b) => (b.ageDays ?? -1) - (a.ageDays ?? -1));
}

export function loadWorkItemContracts(root) {
  const byId = new Map();
  const activeDir = path.join(root, 'work-items');
  if (fs.existsSync(activeDir)) {
    for (const id of fs.readdirSync(activeDir).sort()) {
      const file = path.join(activeDir, id, 'work-item.json');
      if (!fs.existsSync(file)) continue;
      try {
        byId.set(id, { source: `work-items/${id}/work-item.json`, data: readJson(file) });
      } catch (err) {
        byId.set(id, { source: `work-items/${id}/work-item.json`, error: err.message });
      }
    }
  }

  const archivedDir = path.join(root, 'GVRP_Document/_history/work-items');
  if (fs.existsSync(archivedDir)) {
    for (const fileName of fs.readdirSync(archivedDir).sort()) {
      if (!fileName.endsWith('.json')) continue;
      const id = fileName.slice(0, -5);
      if (byId.has(id)) continue;
      const file = path.join(archivedDir, fileName);
      try {
        byId.set(id, { source: `GVRP_Document/_history/work-items/${fileName}`, data: readJson(file) });
      } catch (err) {
        byId.set(id, { source: `GVRP_Document/_history/work-items/${fileName}`, error: err.message });
      }
    }
  }

  return [...byId.entries()].map(([id, entry]) => ({ id, ...entry }));
}

export function buildQaSummary(root, now = Date.now(), options = {}) {
  const absRoot = path.resolve(root);
  const diffFn = options.diffPaths ?? ((fromCommit, paths) => {
    const out = git(absRoot, ['diff', '--name-only', `${fromCommit}..HEAD`, '--', ...paths]);
    if (out === null) return null;
    return out.split(/\r?\n/).filter(Boolean);
  });

  const contracts = loadWorkItemContracts(absRoot);
  const invalidContracts = [];
  const pendingQaItems = [];
  const staleVerifiedItems = [];

  for (const item of contracts) {
    if (item.error) {
      invalidContracts.push({ id: item.id, source: item.source, error: item.error });
      continue;
    }
    const d = item.data;
    if (d.implementation?.status === 'completed' && d.qa_tier !== 'lightweight' && ['pending', 'failed'].includes(d.qa?.status)) {
      pendingQaItems.push({
        id: d.id,
        title: d.title,
        qa_tier: d.qa_tier,
        qa_status: d.qa.status,
        domains: d.domains ?? [],
        source: item.source
      });
    } else if (d.qa?.status === 'verified' && d.qa?.last_qa_commit && Array.isArray(d.affected_paths) && d.affected_paths.length) {
      const changed = diffFn(d.qa.last_qa_commit, d.affected_paths);
      if (Array.isArray(changed) && changed.length > 0) {
        staleVerifiedItems.push({
          id: d.id,
          last_qa_commit: d.qa.last_qa_commit,
          changed_files: changed,
          domains: d.domains ?? [],
          source: item.source
        });
      }
    }
  }

  const touchedDomains = new Set([
    ...pendingQaItems.flatMap(i => i.domains),
    ...staleVerifiedItems.flatMap(i => i.domains)
  ]);

  let recommendation;
  if (pendingQaItems.some(i => i.qa_tier === 'full') || pendingQaItems.length >= 5 || touchedDomains.size >= 3) {
    recommendation = {
      mode: 'FULL',
      reason: `${pendingQaItems.length} pending item(s), ${staleVerifiedItems.length} stale item(s), ${touchedDomains.size} domain(s) touched`
    };
  } else if (staleVerifiedItems.length > 0 && pendingQaItems.length === 0) {
    recommendation = {
      mode: 'REGRESSION',
      reason: `${staleVerifiedItems.length} previously verified item(s) changed since last QA commit`
    };
  } else if (pendingQaItems.length > 0) {
    recommendation = {
      mode: 'TARGETED',
      reason: `${pendingQaItems.length} completed feature(s) pending QA`
    };
  } else {
    recommendation = { mode: 'NONE', reason: 'No pending or stale QA work items' };
  }

  return {
    openQaRuns: openQaRuns(absRoot, now),
    pendingQaItems,
    staleVerifiedItems,
    invalidContracts,
    recommendation
  };
}

export function renderQaSummaryMarkdown(summary) {
  const out = ['## QA status', ''];
  out.push(`Advisory QA trigger: **${summary.recommendation.mode}** (${summary.recommendation.reason}).`, '');

  out.push('### Open QA runs', '');
  if (!summary.openQaRuns.length) out.push('None.');
  for (const run of summary.openQaRuns) {
    const flags = [run.waitingForUser ? 'waiting for user' : null, run.stale ? `STALE ${run.ageDays} d` : null]
      .filter(Boolean).join(', ');
    out.push(`- **${run.id}** (${run.mode ?? '?'} @ ${run.target_commit?.slice(0, 8) ?? '?'}): \`${run.state}\` rev ${run.revision ?? '?'}${flags ? ` (${flags})` : ''}`);
    if (run.nextAction) out.push(`  - next action: ${run.nextAction}`);
    for (const issue of run.issues ?? []) out.push(`  - issue: ${issue}`);
  }
  out.push('');

  out.push('### Pending QA features', '');
  if (!summary.pendingQaItems.length) out.push('None.');
  for (const item of summary.pendingQaItems) {
    out.push(`- **${item.id}** [${item.qa_tier}, ${item.qa_status}] (${item.domains.join(', ')}): ${item.title}`);
  }
  out.push('');

  out.push('### Stale verified features', '');
  if (!summary.staleVerifiedItems.length) out.push('None.');
  for (const item of summary.staleVerifiedItems) {
    out.push(`- **${item.id}** (last QA @ ${item.last_qa_commit.slice(0, 8)}): ${item.changed_files.length} affected file(s) modified`);
  }
  if (summary.invalidContracts.length) {
    out.push('', '### Unreadable work-item contracts', '');
    for (const bad of summary.invalidContracts) out.push(`- **${bad.id}** (${bad.source}): ${bad.error}`);
  }
  out.push('');
  return out.join('\n');
}

function main(args) {
  const rootIdx = args.indexOf('--root');
  const root = rootIdx !== -1 && args[rootIdx + 1]
    ? path.resolve(args[rootIdx + 1])
    : path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
  const summary = buildQaSummary(root);
  console.log(args.includes('--json') ? JSON.stringify(summary, null, 2) : renderQaSummaryMarkdown(summary));
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    main(process.argv.slice(2));
  } catch (err) {
    console.error(err.message);
    process.exitCode = 1;
  }
}
