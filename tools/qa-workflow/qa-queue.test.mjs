import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { buildQaSummary, renderQaSummaryMarkdown } from './qa-queue.mjs';
import { qaGraphPath, createQaRun } from './qa-workflow.mjs';

const graph = JSON.parse(fs.readFileSync(qaGraphPath, 'utf8'));

function makeRepoFixture() {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'qa-queue-'));
  fs.mkdirSync(path.join(root, 'work-items/FEAT-1'), { recursive: true });
  fs.mkdirSync(path.join(root, 'GVRP_Document/_history/work-items'), { recursive: true });
  fs.mkdirSync(path.join(root, 'qa-runs/QA-2026-009'), { recursive: true });

  fs.writeFileSync(path.join(root, 'work-items/FEAT-1/work-item.json'), JSON.stringify({
    id: 'FEAT-1',
    title: 'Pending dispatch change',
    qa_tier: 'targeted',
    domains: ['D06'],
    affected_paths: ['src/Dispatch.java'],
    implementation: { status: 'completed' },
    qa: { status: 'pending' }
  }));

  fs.writeFileSync(path.join(root, 'GVRP_Document/_history/work-items/OLD-VERIFIED.json'), JSON.stringify({
    id: 'OLD-VERIFIED',
    title: 'Archived verified order import',
    qa_tier: 'targeted',
    domains: ['D03'],
    affected_paths: ['src/Import.java'],
    implementation: { status: 'completed' },
    qa: { status: 'verified', last_qa_commit: 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa' }
  }));

  const qaRun = createQaRun(root, 'QA-2026-009', 'TARGETED', 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb', graph);
  fs.writeFileSync(path.join(root, 'qa-runs/QA-2026-009/run.json'), JSON.stringify(qaRun));
  return root;
}

test('buildQaSummary detects pending items, stale verified items via diff, and open QA runs', () => {
  const root = makeRepoFixture();
  const summary = buildQaSummary(root, Date.now(), {
    diffPaths: (commit, paths) => commit.startsWith('aaaa') && paths.includes('src/Import.java') ? ['src/Import.java'] : []
  });

  assert.equal(summary.openQaRuns.length, 1);
  assert.equal(summary.openQaRuns[0].id, 'QA-2026-009');
  assert.equal(summary.pendingQaItems.length, 1);
  assert.equal(summary.pendingQaItems[0].id, 'FEAT-1');
  assert.equal(summary.staleVerifiedItems.length, 1);
  assert.equal(summary.staleVerifiedItems[0].id, 'OLD-VERIFIED');
  assert.equal(summary.recommendation.mode, 'TARGETED');

  const md = renderQaSummaryMarkdown(summary);
  assert.match(md, /QA-2026-009/);
  assert.match(md, /FEAT-1/);
  assert.match(md, /OLD-VERIFIED/);
});

test('recommends FULL when qa_tier=full or >=3 domains touched', () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'qa-queue-full-'));
  fs.mkdirSync(path.join(root, 'work-items/F-FULL'), { recursive: true });
  fs.writeFileSync(path.join(root, 'work-items/F-FULL/work-item.json'), JSON.stringify({
    id: 'F-FULL',
    title: 'Security change',
    qa_tier: 'full',
    domains: ['D01'],
    affected_paths: ['src/Sec.java'],
    implementation: { status: 'completed' },
    qa: { status: 'pending' }
  }));
  const summary = buildQaSummary(root);
  assert.equal(summary.recommendation.mode, 'FULL');
});
