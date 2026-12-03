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

test('discriminates strictThemes failure (including commented includes), C4 exemption, orphan SVGs, and unknown UCs', () => {
  const root = makeDocFixture();
  try {
    // Commented-out theme include must NOT satisfy strictThemes; other structural checks pass
    fs.writeFileSync(
      path.join(root, 'GVRP_Document/01-requirements/diagrams/seq-login.puml'),
      "@startuml\n' !include ../../_shared/puml-flow-theme.puml\nA -> B\n@enduml\n"
    );
    // C4 diagram should count as theme-compliant without _shared include
    fs.writeFileSync(
      path.join(root, 'GVRP_Document/01-requirements/diagrams/c4-context.puml'),
      '@startuml\n!include <C4/C4_Context>\n@enduml\n'
    );
    fs.writeFileSync(
      path.join(root, 'GVRP_Document/01-requirements/diagrams/c4-context.svg'),
      '<svg xmlns="http://www.w3.org/2000/svg"></svg>\n'
    );

    const nonStrict = checkDocIntegrity(root, { strictThemes: false });
    assert.equal(nonStrict.ok, true);
    assert.equal(nonStrict.counts.theme_compliant, 1);
    assert.equal(nonStrict.missing_theme.length, 1);

    const strict = checkDocIntegrity(root, { strictThemes: true });
    assert.equal(strict.ok, false);
    assert.equal(strict.missing_theme.length, 1);
    assert.equal(strict.missing_theme[0].puml, 'GVRP_Document/01-requirements/diagrams/seq-login.puml');

    // Orphan SVG & unknown UCs in both CSVs
    fs.writeFileSync(
      path.join(root, 'GVRP_Document/01-requirements/diagrams/orphan.svg'),
      '<svg xmlns="http://www.w3.org/2000/svg"></svg>\n'
    );
    fs.writeFileSync(
      path.join(root, 'GVRP_Document/04-test-design/test-cases.csv'),
      'tc_id,use_case_id\nTC-D01-001,UC-D99-99\n'
    );
    fs.writeFileSync(
      path.join(root, 'GVRP_Document/04-test-design/system-test-cases.csv'),
      'st_id,use_case_ids\nST-E2E-001,"UC-D01-01, UC-D99-99"\n'
    );

    const extra = checkDocIntegrity(root, { strictThemes: false });
    assert.equal(extra.ok, false);
    assert.deepEqual(extra.orphan_svgs, ['GVRP_Document/01-requirements/diagrams/orphan.svg']);
    assert.equal(extra.unknown_use_cases.length, 2);
    assert.deepEqual(
      extra.unknown_use_cases.map(u => `${u.source}:${u.id}:${u.use_case_id}`),
      ['test-cases.csv:TC-D01-001:UC-D99-99', 'system-test-cases.csv:ST-E2E-001:UC-D99-99']
    );
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});
