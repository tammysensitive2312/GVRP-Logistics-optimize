import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { qaGraphPath, createQaRun, transitionQa, checkpointQa, recoverQa } from './qa-workflow.mjs';

const graph = JSON.parse(fs.readFileSync(qaGraphPath, 'utf8'));
const COMMIT_A = '1111111111111111111111111111111111111111';
const COMMIT_B = '2222222222222222222222222222222222222222';

function makeFixture(mode = 'TARGETED') {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'qa-run-'));
  fs.writeFileSync(path.join(root, 'note.md'), 'non-empty evidence\n');
  const writeJson = (rel, obj) => fs.writeFileSync(path.join(root, rel), JSON.stringify(obj, null, 2));
  writeJson('verdict-pass.json', { run_id: 'QA-TEST-001', target_commit: COMMIT_A, verdict: 'PASS', summary: 'ok' });
  writeJson('verdict-cond.json', { run_id: 'QA-TEST-001', target_commit: COMMIT_A, verdict: 'CONDITIONAL_PASS', summary: 'cond' });
  writeJson('verdict-fail.json', { run_id: 'QA-TEST-001', target_commit: COMMIT_A, verdict: 'FAIL', summary: 'fail' });
  writeJson('accepted-ok.json', {
    decision: 'conditional_pass',
    run_id: 'QA-TEST-001',
    target_commit: COMMIT_A,
    source: 'User accepted minor P2 risk in message #42',
    risks: [{ id: 'R1', severity: 'P2', summary: 'Minor spacing issue', mitigation: 'Issue #60' }]
  });
  writeJson('accepted-p0.json', {
    decision: 'conditional_pass',
    run_id: 'QA-TEST-001',
    target_commit: COMMIT_A,
    source: 'User message',
    risks: [{ id: 'R0', severity: 'P0', summary: 'Data leak', mitigation: 'none' }]
  });
  const run = createQaRun(root, 'QA-TEST-001', mode, COMMIT_A, graph);
  return { root, run };
}

test('full TARGETED path with approved_need_auto -> automate -> execute -> pass', () => {
  const { root, run: r0 } = makeFixture('TARGETED');
  const opts = { getHead: () => COMMIT_A };
  let r = transitionQa(r0, 'ready', { revision: 0, artifacts: { qa_scope: 'note.md' } }, graph, opts);
  r = transitionQa(r, 'ready', { revision: 1, artifacts: { system_snapshot: 'note.md' } }, graph, opts);
  r = transitionQa(r, 'ready', { revision: 2, artifacts: { test_strategy: 'note.md' } }, graph, opts);
  r = transitionQa(r, 'ready', { revision: 3, artifacts: { test_plan: 'note.md', traceability: 'note.md' } }, graph, opts);
  r = transitionQa(r, 'approved_need_auto', { revision: 4, artifacts: { design_review: 'note.md' } }, graph, opts);
  assert.equal(r.state, 'automate');
  r = transitionQa(r, 'ready', { revision: 5, artifacts: { automation_changes: 'note.md' } }, graph, opts);
  r = transitionQa(r, 'ready', { revision: 6, artifacts: { execution_report: 'note.md' } }, graph, opts);
  r = transitionQa(r, 'pass', { revision: 7, artifacts: { qa_verdict: 'verdict-pass.json', coverage_report: 'note.md' } }, graph, opts);
  assert.equal(r.state, 'closed');
  assert.equal(r.verdict, 'PASS');
  assert.equal(recoverQa(r, graph, opts).terminal, true);
  assert.ok(fs.existsSync(path.join(root, 'note.md')));
});

test('AUDIT shortcut path rejects pass on commit drift and accepts fail even on drift', () => {
  const { run: r0 } = makeFixture('AUDIT');
  const sameHead = { getHead: () => COMMIT_A };
  let r = transitionQa(r0, 'ready', { revision: 0, artifacts: { qa_scope: 'note.md' } }, graph, sameHead);
  r = transitionQa(r, 'ready', { revision: 1, artifacts: { system_snapshot: 'note.md' } }, graph, sameHead);
  r = transitionQa(r, 'audit_only', { revision: 2, artifacts: { audit_report: 'note.md' } }, graph, sameHead);
  assert.equal(r.state, 'assess');

  const driftedHead = { getHead: () => COMMIT_B };
  assert.throws(
    () => transitionQa(r, 'pass', { revision: 3, artifacts: { qa_verdict: 'verdict-pass.json', coverage_report: 'note.md' } }, graph, driftedHead),
    /Commit drifted/
  );

  const rec = recoverQa(r, graph, driftedHead);
  assert.ok(rec.issues.some(i => i.includes('Commit drifted')));

  const failed = transitionQa(r, 'fail', { revision: 3, artifacts: { qa_verdict: 'verdict-fail.json', coverage_report: 'note.md', defect_list: 'note.md' } }, graph, driftedHead);
  assert.equal(failed.state, 'closed');
  assert.equal(failed.verdict, 'FAIL');
});

test('conditional_pass rejects P0 risks and missing source, accepts valid accepted_risks', () => {
  const { run: r0 } = makeFixture('AUDIT');
  const opts = { getHead: () => COMMIT_A };
  let r = transitionQa(r0, 'ready', { revision: 0, artifacts: { qa_scope: 'note.md' } }, graph, opts);
  r = transitionQa(r, 'ready', { revision: 1, artifacts: { system_snapshot: 'note.md' } }, graph, opts);
  r = transitionQa(r, 'audit_only', { revision: 2, artifacts: { audit_report: 'note.md' } }, graph, opts);

  assert.throws(
    () => transitionQa(r, 'conditional_pass', {
      revision: 3,
      artifacts: { qa_verdict: 'verdict-cond.json', coverage_report: 'note.md', accepted_risks: 'accepted-p0.json' }
    }, graph, opts),
    /P0/
  );

  const closed = transitionQa(r, 'conditional_pass', {
    revision: 3,
    artifacts: { qa_verdict: 'verdict-cond.json', coverage_report: 'note.md', accepted_risks: 'accepted-ok.json' }
  }, graph, opts);
  assert.equal(closed.state, 'closed');
  assert.equal(closed.verdict, 'CONDITIONAL_PASS');
});

test('ask/resume preserves returnTo and checkpoint CLI persists cleanly', () => {
  const { root, run: r0 } = makeFixture('REGRESSION');
  const opts = { getHead: () => COMMIT_A };
  let r = transitionQa(r0, 'ask', { revision: 0, artifacts: { question: 'note.md' } }, graph, opts);
  assert.equal(r.state, 'await_decision');
  assert.equal(recoverQa(r, graph, opts).waiting_for_user, true);
  r = transitionQa(r, 'resume', { revision: 1, artifacts: { user_decision: 'note.md' } }, graph, opts);
  assert.equal(r.state, 'intake');

  const runFile = path.join(root, 'run.json');
  const cpFile = path.join(root, 'cp.json');
  fs.writeFileSync(runFile, JSON.stringify(r));
  fs.writeFileSync(cpFile, JSON.stringify({
    revision: r.revision,
    completed: ['Resumed'],
    remaining: ['Scope'],
    read_next: ['note.md'],
    blockers: [],
    decisions: [],
    processes: [],
    next_action: 'Write qa_scope',
    evidence: ['note.md']
  }));
  const cli = fileURLToPath(new URL('./qa-workflow.mjs', import.meta.url));
  execFileSync(process.execPath, [cli, 'checkpoint', runFile, cpFile]);
  const rec = JSON.parse(execFileSync(process.execPath, [cli, 'recover', runFile], { encoding: 'utf8' }));
  assert.equal(rec.revision, 3);
  assert.equal(rec.checkpoint.next_action, 'Write qa_scope');
});
