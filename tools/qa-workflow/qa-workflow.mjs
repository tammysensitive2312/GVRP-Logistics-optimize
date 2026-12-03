/** Zero-dependency local QA workflow ledger CLI (modeled on tools/feature-workflow/workflow.mjs). */
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const repository = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
export const qaGraphPath = path.join(repository, 'docs/workflows/quality-assurance/graph.json');
export const VALID_MODES = ['TARGETED', 'REGRESSION', 'FULL', 'AUDIT'];
const TERMINAL_STATES = new Set(['closed', 'cancelled']);

const hash = value => crypto.createHash('sha256').update(value).digest('hex');
const read = file => JSON.parse(fs.readFileSync(file, 'utf8').replace(/^\uFEFF/, ''));
function requireValue(condition, message) { if (!condition) throw new Error(message); }

function localFile(root, relative) {
  requireValue(typeof relative === 'string' && relative.length > 0 && !path.isAbsolute(relative), 'Use a relative path');
  const resolved = fs.realpathSync(path.resolve(root, relative));
  const rel = path.relative(fs.realpathSync(root), resolved);
  requireValue(rel !== '..' && !rel.startsWith(`..${path.sep}`) && !path.isAbsolute(rel), 'Path escapes run root');
  return resolved;
}

export function resolveGitCommit(root, ref = 'HEAD') {
  try {
    const out = execFileSync('git', ['rev-parse', ref], {
      cwd: root,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'ignore']
    }).trim();
    if (/^[a-f0-9]{7,40}$/i.test(out)) return out;
  } catch {
    // Allow explicit commit SHA in non-git test fixtures when ref is already a commit hash
  }
  if (/^[a-f0-9]{7,40}$/i.test(ref)) return ref;
  throw new Error(`Unable to resolve git commit for ref: ${ref}`);
}

export function createQaRun(root, id, mode, targetCommitRef, graph) {
  requireValue(typeof id === 'string' && id.trim(), 'QA Run ID is required');
  requireValue(VALID_MODES.includes(mode), `Mode must be one of ${VALID_MODES.join(', ')}`);
  root = fs.realpathSync(root);
  const target_commit = resolveGitCommit(root, targetCommitRef || 'HEAD');
  return {
    id: id.trim(),
    root,
    mode,
    target_commit,
    graphHash: hash(JSON.stringify(graph)),
    state: graph.initial,
    revision: 0,
    verdict: null,
    history: [],
    returnTo: null,
    checkpoint: null
  };
}

export function checkpointQa(run, input, graph) {
  requireValue(run.graphHash === hash(JSON.stringify(graph)), 'Graph changed');
  requireValue(input.revision === run.revision, 'Stale checkpoint revision');
  requireValue(!TERMINAL_STATES.has(run.state), 'QA run is terminal');
  for (const key of ['completed', 'remaining', 'read_next', 'blockers', 'decisions', 'processes']) {
    requireValue(Array.isArray(input[key]) && input[key].every(v => typeof v === 'string'), `Expected string array: ${key}`);
  }
  requireValue(typeof input.next_action === 'string' && input.next_action.trim(), 'next_action required');
  requireValue(Array.isArray(input.evidence) && input.evidence.every(v => typeof v === 'string'), 'evidence paths required');
  const evidence = input.evidence.map(relative => ({
    path: relative,
    sha256: hash(fs.readFileSync(localFile(run.root, relative)))
  }));
  for (const relative of input.read_next) localFile(run.root, relative);
  const next = structuredClone(run);
  next.revision++;
  next.checkpoint = {
    state: run.state,
    revision: next.revision,
    time: new Date().toISOString(),
    completed: input.completed,
    remaining: input.remaining,
    read_next: input.read_next,
    blockers: input.blockers,
    decisions: input.decisions,
    processes: input.processes,
    next_action: input.next_action,
    evidence
  };
  next.history.push({
    revision: next.revision,
    event: 'checkpoint',
    from: run.state,
    to: run.state,
    time: next.checkpoint.time,
    checkpoint: structuredClone(next.checkpoint)
  });
  return next;
}

export function transitionQa(run, event, proof, graph, options = {}) {
  requireValue(run.graphHash === hash(JSON.stringify(graph)), 'Graph changed; review and migrate explicitly');
  requireValue(proof.revision === run.revision, 'Stale proof revision');
  requireValue(graph.nodes[run.state], 'Unknown current state');
  requireValue(!TERMINAL_STATES.has(run.state), 'QA run is terminal');

  let edge = graph.nodes[run.state][event];
  if (event === 'ask' && run.state !== 'await_decision') edge = graph.controls.ask;
  if (event === 'resume' && run.state === 'await_decision') edge = { ...graph.controls.resume, to: run.returnTo };
  if (event === 'cancel') edge = graph.controls.cancel;
  requireValue(edge && graph.nodes[edge.to], `Illegal transition: ${run.state} / ${event}`);

  const evidence = {};
  for (const key of edge.requires) {
    const relative = proof.artifacts?.[key];
    const file = localFile(run.root, relative);
    requireValue(fs.statSync(file).isFile() && fs.statSync(file).size > 0, `Empty evidence: ${key}`);
    evidence[key] = { path: relative, sha256: hash(fs.readFileSync(file)) };
  }

  const headCommit = options.getHead
    ? options.getHead(run.root)
    : (() => {
        try { return resolveGitCommit(run.root, 'HEAD'); } catch { return run.target_commit; }
      })();

  if (edge.same_commit) {
    requireValue(
      headCommit === run.target_commit,
      `Commit drifted from target_commit (${run.target_commit.slice(0, 8)} vs HEAD ${headCommit.slice(0, 8)}); re-run or fail`
    );
  }

  let verdictValue = run.verdict;
  if (['pass', 'conditional_pass', 'fail'].includes(event)) {
    const verdictDoc = read(localFile(run.root, proof.artifacts.qa_verdict));
    const expectedVerdict = event.toUpperCase();
    requireValue(
      verdictDoc.run_id === run.id &&
      verdictDoc.target_commit === run.target_commit &&
      verdictDoc.verdict === expectedVerdict,
      `qa_verdict must match run_id (${run.id}), target_commit, and verdict ${expectedVerdict}`
    );
    verdictValue = verdictDoc.verdict;
  }

  if (event === 'conditional_pass') {
    const accepted = read(localFile(run.root, proof.artifacts.accepted_risks));
    requireValue(
      accepted.decision === 'conditional_pass' &&
      accepted.run_id === run.id &&
      accepted.target_commit === run.target_commit &&
      typeof accepted.source === 'string' && accepted.source.trim().length > 0 &&
      Array.isArray(accepted.risks) && accepted.risks.length > 0,
      'accepted_risks must reference this run, target_commit, non-empty risks, and an actual user message'
    );
    requireValue(
      !accepted.risks.some(r => String(r?.severity ?? '').toUpperCase() === 'P0'),
      'conditional_pass cannot accept P0 defects'
    );
  }

  const next = structuredClone(run);
  if (event === 'ask') next.returnTo = run.state;
  if (event === 'resume') next.returnTo = null;
  next.verdict = verdictValue;
  next.history.push({
    revision: run.revision + 1,
    from: run.state,
    event,
    to: edge.to,
    head_commit: headCommit,
    evidence,
    time: new Date().toISOString()
  });
  next.state = edge.to;
  next.revision++;
  return next;
}

export function recoverQa(run, graph, options = {}) {
  const cp = run.checkpoint;
  const issues = [];
  if (run.graphHash !== hash(JSON.stringify(graph))) issues.push('Graph changed; review before continuing');
  if (!cp) issues.push('No checkpoint: reconstruct progress from transition evidence');
  if (cp && (cp.state !== run.state || cp.revision !== run.revision)) issues.push('Checkpoint predates current state/revision');

  let currentHead = null;
  try {
    currentHead = options.getHead ? options.getHead(run.root) : resolveGitCommit(run.root, 'HEAD');
    if (currentHead !== run.target_commit && !TERMINAL_STATES.has(run.state)) {
      issues.push(`Commit drifted: target_commit=${run.target_commit.slice(0, 8)}, HEAD=${currentHead.slice(0, 8)}`);
    }
  } catch {
    currentHead = null;
  }

  const references = [
    ...(cp?.evidence ?? []),
    ...run.history.flatMap(entry => Object.values(entry.evidence ?? {}))
  ];
  const staleEvidence = references.filter(ref => {
    try { return hash(fs.readFileSync(localFile(run.root, ref.path))) !== ref.sha256; }
    catch { return true; }
  });
  if (staleEvidence.length) issues.push('Some historical evidence is changed or unavailable');

  const waiting = run.state === 'await_decision';
  return {
    id: run.id,
    mode: run.mode,
    target_commit: run.target_commit,
    current_head: currentHead,
    state: run.state,
    verdict: run.verdict,
    revision: run.revision,
    returnTo: run.returnTo,
    waiting_for_user: waiting,
    terminal: TERMINAL_STATES.has(run.state),
    issues,
    stale_evidence: staleEvidence,
    checkpoint: cp ?? null,
    instruction: waiting
      ? 'Wait for actual user decision; recovery grants no approval.'
      : 'Read AGENTS.md, docs/workflows/quality-assurance/nodes.md, and docs/agent-roles/gvrp-qa-engineer.md before continuing.'
  };
}

function save(file, value) {
  const temp = `${file}.${process.pid}.tmp`;
  try {
    fs.writeFileSync(temp, JSON.stringify(value, null, 2) + '\n', { flag: 'wx' });
    fs.renameSync(temp, file);
  } finally {
    if (fs.existsSync(temp)) fs.unlinkSync(temp);
  }
}

function main(args) {
  const [command, file, ...rest] = args;
  const graph = read(qaGraphPath);
  if (command === 'diagram') {
    console.log('flowchart TD');
    for (const [from, edges] of Object.entries(graph.nodes)) {
      console.log(`  ${from}`);
      for (const [event, edge] of Object.entries(edges)) console.log(`  ${from} -->|${event}| ${edge.to}`);
    }
    console.log('  %% ask: active node -> await_decision; resume: return to saved node; cancel: active node -> cancelled');
    return;
  }
  requireValue(file, 'Specify a QA run file');
  if (command === 'status') { console.log(JSON.stringify(read(file), null, 2)); return; }
  if (command === 'recover') { console.log(JSON.stringify(recoverQa(read(file), graph), null, 2)); return; }
  requireValue(['init', 'step', 'checkpoint'].includes(command), 'Commands: init, status, step, diagram, checkpoint, recover');
  const lock = `${file}.lock`;
  const fd = fs.openSync(lock, 'wx');
  try {
    if (command === 'init') {
      requireValue(!fs.existsSync(file), 'QA run already exists');
      const [root, id, mode, commitRef = 'HEAD'] = rest;
      save(file, createQaRun(root, id, mode, commitRef, graph));
    } else if (command === 'checkpoint') {
      save(file, checkpointQa(read(file), read(rest[0]), graph));
    } else {
      const [event, proofFile] = rest;
      save(file, transitionQa(read(file), event, read(proofFile), graph));
    }
    const updated = read(file);
    console.log(JSON.stringify({ state: updated.state, revision: updated.revision, verdict: updated.verdict }));
  } finally {
    fs.closeSync(fd);
    fs.unlinkSync(lock);
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    main(process.argv.slice(2));
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
