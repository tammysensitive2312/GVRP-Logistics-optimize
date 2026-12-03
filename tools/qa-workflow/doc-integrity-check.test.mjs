import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { checkDocIntegrity } from './doc-integrity-check.mjs';

function makeDocFixture() {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'doc-check-'));
  fs.mkdirSync(path.join(root, 'GVRP_Document/_shared'), { recursive: true });
  fs.mkdirSync(path.join(root, 'GVRP_Document/01-requirements/diagrams'), { recursive: true });
  fs.mkdirSync(path.join(root, 'GVRP_Document/04-test-design'), { recursive: true });

  fs.writeFileSync(path.join(root, 'GVRP_Document/_shared/puml-flow-theme.puml'), "' theme\n");
  fs.writeFileSync(path.join(root, 'GVRP_Document/_shared/puml-styling.puml'), "' styling\n");
  fs.writeFileSync(
    path.join(root, 'GVRP_Document/01-requirements/02-use-case-catalogue.md'),
    '### UC-D01-01 Login\nSee [diagram](diagrams/seq-login.svg) and `ignored/backtick.md`.\n'
  );
  fs.writeFileSync(
    path.join(root, 'GVRP_Document/01-requirements/diagrams/seq-login.puml'),
    '@startuml\n!include ../../_shared/puml-flow-theme.puml\nA -> B\n@enduml\n'
  );
  fs.writeFileSync(
    path.join(root, 'GVRP_Document/01-requirements/diagrams/seq-login.svg'),
    '<svg xmlns="http://www.w3.org/2000/svg"></svg>\n'
  );
  fs.writeFileSync(
    path.join(root, 'GVRP_Document/04-test-design/test-cases.csv'),
    'tc_id,use_case_id\nTC-D01-001,UC-D01-01\n'
  );
  return root;
}

test('passes on valid fixture with strictThemes', () => {
  const root = makeDocFixture();
  const res = checkDocIntegrity(root, { strictThemes: true });
  assert.equal(res.ok, true);
  assert.equal(res.counts.theme_compliant, 1);
  assert.equal(res.broken_links.length, 0);
});

test('flags missing SVG, error SVG, broken link, and missing theme under strictThemes', () => {
  const root = makeDocFixture();
  fs.writeFileSync(
    path.join(root, 'GVRP_Document/01-requirements/diagrams/seq-login.svg'),
    '<svg><text>Syntax Error?</text></svg>'
  );
  fs.writeFileSync(
    path.join(root, 'GVRP_Document/01-requirements/diagrams/class-auth.puml'),
    '@startuml\nclass A\n@enduml\n'
  );
  fs.writeFileSync(
    path.join(root, 'GVRP_Document/01-requirements/02-use-case-catalogue.md'),
    '### UC-D01-01 Login\n[broken](does-not-exist.md)\n'
  );

  const nonStrict = checkDocIntegrity(root, { strictThemes: false });
  assert.equal(nonStrict.ok, false);
  assert.deepEqual(nonStrict.missing_svgs, ['GVRP_Document/01-requirements/diagrams/class-auth.puml']);
  assert.equal(nonStrict.broken_svgs.length, 1);
  assert.equal(nonStrict.broken_links.length, 1);
  assert.equal(nonStrict.missing_theme.length, 1);
  assert.equal(nonStrict.missing_theme[0].expected, '_shared/puml-styling.puml');
});
