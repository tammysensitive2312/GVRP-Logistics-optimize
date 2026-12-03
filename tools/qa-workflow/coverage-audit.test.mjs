import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { auditCoverage, renderCoverageMarkdown } from './coverage-audit.mjs';

test('auditCoverage computes 5 tiers and catches broken automated_by links', () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'cov-'));
  fs.mkdirSync(path.join(root, 'GVRP_Document/01-requirements'), { recursive: true });
  fs.mkdirSync(path.join(root, 'GVRP_Document/04-test-design'), { recursive: true });
  fs.mkdirSync(path.join(root, 'GVRP_Entry_API/src/test/java/org/example'), { recursive: true });
  fs.mkdirSync(path.join(root, 'tools/system-test/playwright/tests'), { recursive: true });

  fs.writeFileSync(
    path.join(root, 'GVRP_Document/01-requirements/02-use-case-catalogue.md'),
    '### UC-D01-01 Login\n### UC-D02-01 Depot\n'
  );
  fs.writeFileSync(
    path.join(root, 'GVRP_Entry_API/src/test/java/org/example/AuthTest.java'),
    'public class AuthTest { @Test void validLogin_returns200() {} }\n'
  );
  fs.writeFileSync(
    path.join(root, 'GVRP_Document/04-test-design/test-cases.csv'),
    [
      'tc_id,domain,use_case_id,requirement_ref,title,level,preconditions,test_data,steps,expected_result,priority,automated_by,status',
      'TC-D01-001,D01,UC-D01-01,BR-001,Login,UNIT,-,-,run,200,H,AuthTest#validLogin_returns200,PASS',
      'TC-D01-002,D01,UC-D01-01,BR-001,Broken,UNIT,-,-,run,200,M,AuthTest#missingMethod,NOT_RUN'
    ].join('\n')
  );
  fs.writeFileSync(
    path.join(root, 'GVRP_Document/04-test-design/system-test-cases.csv'),
    [
      'st_id,pillar,execution_mode,domains,use_case_ids,requirement_ref,title,preconditions,test_data,steps,expected_api_result,expected_db_state,expected_ui_state,priority,status',
      'ST-E2E-001,E2E,BROWSER_E2E,D01,UC-D01-01,BR-001,Login E2E,-,-,-,200,none,main,H,NOT_RUN'
    ].join('\n')
  );
  fs.writeFileSync(
    path.join(root, 'tools/system-test/playwright/tests/01.spec.ts'),
    '// Covers ST-E2E-001\n'
  );

  const report = auditCoverage(root);
  assert.equal(report.tier1_spec_linked.total_use_cases, 2);
  assert.equal(report.tier1_spec_linked.linked_total, 1);
  assert.deepEqual(report.tier1_spec_linked.unlinked_use_cases, ['UC-D02-01']);
  assert.equal(report.tier3_automated.tc_declared, 2);
  assert.equal(report.tier3_automated.tc_resolved, 1);
  assert.equal(report.tier3_automated.broken_automated_links.length, 1);
  assert.equal(report.tier3_automated.broken_automated_links[0].tc_id, 'TC-D01-002');
  assert.equal(report.tier3_automated.st_referenced_in_system_test, 1);
  assert.equal(report.tier4_executed.tc_executed, 1);
  assert.equal(report.tier5_passed.tc_passed, 1);

  const md = renderCoverageMarkdown(report);
  assert.match(md, /Broken `automated_by` links/);
  assert.match(md, /UC-D02-01/);
});
