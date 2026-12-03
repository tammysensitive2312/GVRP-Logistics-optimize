import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { computeSpecHash, validateWorkItem, lockWorkItemSpec } from './validate-work-item.mjs';

function makeValidFullItem() {
  return {
    schema_version: 1,
    id: 'FEAT-TEST-001',
    title: 'Test feature contract',
    type: 'business_feature',
    profile: 'full',
    qa_tier: 'targeted',
    domains: ['D06'],
    affected_paths: ['GVRP_Entry_API/src/main/java/Foo.java'],
    doc_targets: ['GVRP_Document/03-basic-design/D06-dispatch/README.md'],
    tenant_isolation: { applicable: true, notes: 'Branch A cannot read Branch B route sends.' },
    intended: {
      background: 'Testing contract validation.',
      requirements: [{ id: 'REQ-001', summary: 'Enforce single CURRENT send.' }],
      business_rules: [{ id: 'BR-055', rule: 'Reject concurrent send with 409.' }],
      acceptance_criteria: [
        {
          id: 'AC-001',
          requirement_id: 'REQ-001',
          given: 'A route in Branch A',
          when: 'Two concurrent sends arrive',
          then: 'One succeeds and one gets 409'
        }
      ],
      out_of_scope: ['Mobile push']
    },
    spec_lock: { spec_sha256: null, locked_at_revision: null, change_approvals: [] },
    impact: {
      affected_apis: ['POST /api/v1/routes/{id}/send'],
      db_migration: 'none',
      dependencies: ['DRIVER-DELIVERY-001'],
      integration_group: 'dispatch'
    },
    implementation: {
      status: 'completed',
      commit: '86b4ced',
      basic_test_evidence: ['mvnw.cmd -B clean test PASS'],
      linked_test_cases: ['TC-D06-006', 'ST-E2E-002']
    },
    qa: { status: 'pending', last_qa_run_id: null, last_qa_commit: null, verdict: null, open_defects: [] }
  };
}

test('validates full profile and checks repo cross-references', () => {
  const repoRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'wi-repo-'));
  fs.mkdirSync(path.join(repoRoot, 'GVRP_Document/04-test-design'), { recursive: true });
  fs.mkdirSync(path.join(repoRoot, 'GVRP_Document/_history'), { recursive: true });
  fs.writeFileSync(path.join(repoRoot, 'GVRP_Document/04-test-design/test-cases.csv'), 'tc_id,domain\nTC-D06-006,D06\n');
  fs.writeFileSync(path.join(repoRoot, 'GVRP_Document/04-test-design/system-test-cases.csv'), 'st_id,pillar\nST-E2E-002,E2E\n');
  fs.writeFileSync(path.join(repoRoot, 'GVRP_Document/_history/work-item-index.md'), '| DRIVER-DELIVERY-001 | title | done |\n');

  const ok = validateWorkItem(makeValidFullItem(), { repoRoot });
  assert.equal(ok.valid, true, ok.errors.join('; '));

  const badRef = makeValidFullItem();
  badRef.implementation.linked_test_cases.push('TC-D99-999');
  badRef.impact.dependencies.push('MISSING-001');
  const bad = validateWorkItem(badRef, { repoRoot });
  assert.equal(bad.valid, false);
  assert.ok(bad.errors.some(e => e.includes('TC-D99-999')));
  assert.ok(bad.errors.some(e => e.includes('MISSING-001')));
});

test('enforces full profile requirements and AC->REQ linkage', () => {
  const item = makeValidFullItem();
  item.intended.business_rules = [];
  item.intended.acceptance_criteria[0].requirement_id = 'REQ-999';
  item.tenant_isolation.notes = '';
  const res = validateWorkItem(item);
  assert.equal(res.valid, false);
  assert.ok(res.errors.some(e => e.includes('business_rules')));
  assert.ok(res.errors.some(e => e.includes('REQ-999')));
  assert.ok(res.errors.some(e => e.includes('tenant_isolation.notes')));
});

test('spec_lock detects silent requirement drift unless user change_approval exists', () => {
  const locked = lockWorkItemSpec(makeValidFullItem(), 3);
  assert.equal(locked.spec_lock.locked_at_revision, 3);
  assert.equal(validateWorkItem(locked).valid, true);

  const mutated = structuredClone(locked);
  mutated.intended.requirements[0].summary = 'Changed silently to match buggy code';
  const failed = validateWorkItem(mutated);
  assert.equal(failed.valid, false);
  assert.ok(failed.errors.some(e => e.includes('mismatches locked spec_sha256')));

  mutated.spec_lock.change_approvals.push({
    previous_spec_sha256: locked.spec_lock.spec_sha256,
    new_spec_sha256: computeSpecHash(mutated.intended),
    user_source: 'User approved change in chat 2026-12-03',
    reason: 'Clarified requirement',
    time: '2026-12-03T10:00:00Z'
  });
  assert.equal(validateWorkItem(mutated).valid, true);
});

test('rejects inline non-placeholder secrets', () => {
  const item = makeValidFullItem();
  item.intended.background = 'Login with password=realSecretValue123';
  const res = validateWorkItem(item);
  assert.equal(res.valid, false);
  assert.ok(res.errors.some(e => e.includes('password')));
});
