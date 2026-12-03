/** Five-tier QA coverage analyzer across UC catalogue, test-cases.csv, system-test-cases.csv, and source/automation trees. */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseCsvObjects } from './csv-utils.mjs';

const readText = file => fs.readFileSync(file, 'utf8').replace(/^\uFEFF/, '');

function walkFiles(dir, predicate, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    if (entry.name === 'node_modules' || entry.name === 'target' || entry.name === '.git') continue;
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) walkFiles(full, predicate, out);
    else if (predicate(full, entry.name)) out.push(full);
  }
  return out;
}

function indexJavaTestClasses(root) {
  const classes = new Map();
  const testRoots = [
    path.join(root, 'GVRP_Entry_API/src/test/java'),
    path.join(root, 'GVRP_Engine_API/src/test/java')
  ];
  for (const testRoot of testRoots) {
    for (const file of walkFiles(testRoot, (_, name) => name.endsWith('.java'))) {
      const className = path.basename(file, '.java');
      const content = readText(file);
      const methods = classes.get(className) ?? new Set();
      for (const m of content.matchAll(/(?:^|\s)(?:public|protected|private)?\s*(?:static\s+)?void\s+([A-Za-z0-9_]+)\s*\(/gm)) {
        methods.add(m[1]);
      }
      classes.set(className, methods);
    }
  }
  return classes;
}

function collectSystemTestRefs(root) {
  const refs = new Set();
  const scanDirs = [
    path.join(root, 'tools/system-test/playwright/tests'),
    path.join(root, 'tools/system-test/postman'),
    path.join(root, 'tools/system-test/scripts')
  ];
  for (const dir of scanDirs) {
    for (const file of walkFiles(dir, (_, name) => /\.(ts|js|mjs|json)$/.test(name))) {
      const content = readText(file);
      for (const m of content.matchAll(/\bST-(?:E2E|SEC|RES|LIM)-[0-9]{3}\b/g)) {
        refs.add(m[0]);
      }
    }
  }
  return refs;
}

function parseNewmanReport(filePath) {
  const data = JSON.parse(readText(filePath));
  const stats = data?.run?.stats ?? {};
  return {
    file: filePath,
    requestsTotal: stats.requests?.total ?? 0,
    requestsFailed: stats.requests?.failed ?? 0,
    assertionsTotal: stats.assertions?.total ?? 0,
    assertionsFailed: stats.assertions?.failed ?? 0
  };
}

function parsePlaywrightReport(filePath) {
  const data = JSON.parse(readText(filePath));
  const stats = data?.stats ?? {};
  const expected = stats.expected ?? 0;
  const unexpected = stats.unexpected ?? 0;
  const flaky = stats.flaky ?? 0;
  const skipped = stats.skipped ?? 0;
  return {
    file: filePath,
    total: expected + unexpected + flaky + skipped,
    passed: expected,
    failed: unexpected,
    flaky,
    skipped
  };
}

export function auditCoverage(root, options = {}) {
  const absRoot = path.resolve(root);
  const cataloguePath = path.join(absRoot, 'GVRP_Document/01-requirements/02-use-case-catalogue.md');
  const tcCsvPath = path.join(absRoot, 'GVRP_Document/04-test-design/test-cases.csv');
  const stCsvPath = path.join(absRoot, 'GVRP_Document/04-test-design/system-test-cases.csv');

  const allUseCases = [];
  if (fs.existsSync(cataloguePath)) {
    for (const line of readText(cataloguePath).split(/\r?\n/)) {
      if (line.startsWith('### UC-')) {
        const id = line.split(/\s+/)[1]?.trim();
        if (id) allUseCases.push(id);
      }
    }
  }

  const tcRows = fs.existsSync(tcCsvPath) ? parseCsvObjects(readText(tcCsvPath)).rows : [];
  const stRows = fs.existsSync(stCsvPath) ? parseCsvObjects(readText(stCsvPath)).rows : [];

  const tcUseCases = new Set();
  const byDomain = {};
  const byLevel = {};
  const byPriority = {};
  const javaClasses = indexJavaTestClasses(absRoot);

  const brokenAutomatedLinks = [];
  let tcAutomatedDeclared = 0;
  let tcAutomatedResolved = 0;
  let tcExecuted = 0;
  let tcPassed = 0;

  for (const row of tcRows) {
    const uc = row.use_case_id?.trim();
    if (uc) tcUseCases.add(uc);
    const domain = row.domain?.trim() || 'UNKNOWN';
    const level = row.level?.trim() || 'UNKNOWN';
    const priority = row.priority?.trim() || 'UNKNOWN';
    byDomain[domain] = (byDomain[domain] ?? 0) + 1;
    byLevel[level] = (byLevel[level] ?? 0) + 1;
    byPriority[priority] = (byPriority[priority] ?? 0) + 1;

    const status = row.status?.trim() || 'NOT_RUN';
    if (status !== 'NOT_RUN') tcExecuted++;
    if (status === 'PASS') tcPassed++;

    const auto = row.automated_by?.trim() ?? '';
    if (auto) {
      tcAutomatedDeclared++;
      if (auto.includes('#') && !auto.includes('/')) {
        const [cls, method] = auto.split('#');
        const methods = javaClasses.get(cls);
        if (methods && methods.has(method)) {
          tcAutomatedResolved++;
        } else {
          brokenAutomatedLinks.push({
            tc_id: row.tc_id,
            automated_by: auto,
            reason: methods ? `Method ${method} not found in ${cls}.java` : `Java test class ${cls}.java not found`
          });
        }
      } else {
        const filePart = auto.split('#')[0];
        if (fs.existsSync(path.join(absRoot, filePart))) {
          tcAutomatedResolved++;
        } else {
          brokenAutomatedLinks.push({
            tc_id: row.tc_id,
            automated_by: auto,
            reason: `File not found: ${filePart}`
          });
        }
      }
    }
  }

  const stUseCases = new Set();
  const byPillar = {};
  const byExecutionMode = {};
  const stRefs = collectSystemTestRefs(absRoot);
  let stAutomatedLinked = 0;
  let stExecuted = 0;
  let stPassed = 0;

  for (const row of stRows) {
    for (const part of (row.use_case_ids ?? '').split(',')) {
      const uc = part.trim();
      if (uc) stUseCases.add(uc);
    }
    const pillar = row.pillar?.trim() || 'UNKNOWN';
    const mode = row.execution_mode?.trim() || 'UNKNOWN';
    byPillar[pillar] = (byPillar[pillar] ?? 0) + 1;
    byExecutionMode[mode] = (byExecutionMode[mode] ?? 0) + 1;

    if (stRefs.has(row.st_id?.trim())) stAutomatedLinked++;
    const status = row.status?.trim() || 'NOT_RUN';
    if (status !== 'NOT_RUN') stExecuted++;
    if (status === 'PASS') stPassed++;
  }

  const combinedLinkedUcs = new Set([...tcUseCases, ...stUseCases]);
  const unlinkedUseCases = allUseCases.filter(uc => !combinedLinkedUcs.has(uc));

  const externalReports = {};
  if (options.newman && fs.existsSync(options.newman)) {
    externalReports.newman = parseNewmanReport(options.newman);
  }
  if (options.playwright && fs.existsSync(options.playwright)) {
    externalReports.playwright = parsePlaywrightReport(options.playwright);
  }

  return {
    root: absRoot,
    tier1_spec_linked: {
      total_use_cases: allUseCases.length,
      linked_in_tc: tcUseCases.size,
      linked_in_st: stUseCases.size,
      linked_total: combinedLinkedUcs.size,
      unlinked_use_cases: unlinkedUseCases
    },
    tier2_condition_covered: {
      tc_total: tcRows.length,
      st_total: stRows.length,
      by_domain: byDomain,
      by_level: byLevel,
      by_priority: byPriority,
      st_by_pillar: byPillar,
      st_by_execution_mode: byExecutionMode
    },
    tier3_automated: {
      tc_declared: tcAutomatedDeclared,
      tc_resolved: tcAutomatedResolved,
      tc_manual: tcRows.length - tcAutomatedDeclared,
      st_referenced_in_system_test: stAutomatedLinked,
      broken_automated_links: brokenAutomatedLinks
    },
    tier4_executed: {
      tc_executed: tcExecuted,
      st_executed: stExecuted,
      external_reports: externalReports
    },
    tier5_passed: {
      tc_passed: tcPassed,
      st_passed: stPassed
    }
  };
}

export function renderCoverageMarkdown(report) {
  const t1 = report.tier1_spec_linked;
  const t2 = report.tier2_condition_covered;
  const t3 = report.tier3_automated;
  const t4 = report.tier4_executed;
  const t5 = report.tier5_passed;
  const lines = [
    '# GVRP 5-Tier QA Coverage Audit',
    '',
    `- **Tier 1 (Spec linked):** ${t1.linked_total}/${t1.total_use_cases} use cases linked (TC: ${t1.linked_in_tc}, ST: ${t1.linked_in_st}); unlinked: ${t1.unlinked_use_cases.length}`,
    `- **Tier 2 (Condition covered):** ${t2.tc_total} TC cases + ${t2.st_total} ST cases`,
    `  - TC levels: ${JSON.stringify(t2.by_level)}`,
    `  - ST pillars: ${JSON.stringify(t2.st_by_pillar)}; modes: ${JSON.stringify(t2.st_by_execution_mode)}`,
    `- **Tier 3 (Automated):** TC resolved ${t3.tc_resolved}/${t3.tc_declared} (manual: ${t3.tc_manual}, broken links: ${t3.broken_automated_links.length}); ST referenced in \`tools/system-test/\`: ${t3.st_referenced_in_system_test}/${t2.st_total}`,
    `- **Tier 4 (Executed in catalogue):** TC ${t4.tc_executed}/${t2.tc_total}, ST ${t4.st_executed}/${t2.st_total}`,
    `- **Tier 5 (Passed in catalogue):** TC ${t5.tc_passed}/${t2.tc_total}, ST ${t5.st_passed}/${t2.st_total}`
  ];
  if (t3.broken_automated_links.length) {
    lines.push('', '## Broken `automated_by` links', '');
    for (const b of t3.broken_automated_links) {
      lines.push(`- \`${b.tc_id}\` -> \`${b.automated_by}\` (${b.reason})`);
    }
  }
  if (t1.unlinked_use_cases.length) {
    lines.push('', '## Unlinked Use Cases', '', `- ${t1.unlinked_use_cases.join(', ')}`);
  }
  return lines.join('\n') + '\n';
}

function main(args) {
  const argVal = flag => {
    const idx = args.indexOf(flag);
    return idx !== -1 && args[idx + 1] ? args[idx + 1] : null;
  };
  const root = argVal('--root') ?? path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
  const report = auditCoverage(root, {
    newman: argVal('--newman'),
    playwright: argVal('--playwright')
  });
  console.log(args.includes('--json') ? JSON.stringify(report, null, 2) : renderCoverageMarkdown(report));
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    main(process.argv.slice(2));
  } catch (err) {
    console.error(err.message);
    process.exitCode = 1;
  }
}
