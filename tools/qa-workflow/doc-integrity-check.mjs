/** Automated integrity checker for GVRP_Document (PUML/SVG parity, themes, Markdown links, UC IDs). */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseCsvObjects } from './csv-utils.mjs';

const SKIP_DIRS = new Set(['.idea', 'exports', 'tools', 'node_modules', '.git']);
const SVG_ERROR_MARKERS = ['Syntax Error?', 'Cannot include', 'Error in line'];
const readText = file => fs.readFileSync(file, 'utf8').replace(/^\uFEFF/, '');

function walkDocFiles(dir, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    if (SKIP_DIRS.has(entry.name)) continue;
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) walkDocFiles(full, out);
    else out.push(full);
  }
  return out;
}

function stripCodeFromMarkdown(text) {
  const lines = text.split(/\r?\n/);
  const out = [];
  let inFence = false;
  for (const line of lines) {
    if (/^\s*```/.test(line)) {
      inFence = !inFence;
      out.push('');
      continue;
    }
    out.push(inFence ? '' : line.replace(/`[^`]*`/g, ''));
  }
  return out.join('\n');
}

function extractMarkdownLinks(text) {
  const stripped = stripCodeFromMarkdown(text);
  const links = [];
  for (const m of stripped.matchAll(/!?\[[^\]]*\]\(([^)]+)\)/g)) {
    const raw = m[1].trim();
    if (!raw) continue;
    // Strip optional markdown link title: path "title"
    const target = raw.replace(/\s+"[^"]*"\s*$/, '').replace(/^<|>$/g, '');
    if (
      !target ||
      target.startsWith('#') ||
      /^(https?:|mailto:|tel:|data:)/i.test(target)
    ) {
      continue;
    }
    links.push(target.split('#')[0]);
  }
  return links.filter(Boolean);
}

export function checkDocIntegrity(root, options = {}) {
  const absRoot = path.resolve(root);
  const docRoot = path.join(absRoot, 'GVRP_Document');
  const allFiles = walkDocFiles(docRoot);
  const rel = p => path.relative(absRoot, p).split(path.sep).join('/');

  const pumlFiles = allFiles.filter(f => f.endsWith('.puml'));
  const svgFiles = allFiles.filter(f => f.endsWith('.svg'));
  const mdFiles = allFiles.filter(f => f.endsWith('.md'));

  const sharedDir = path.join(docRoot, '_shared');
  const isShared = f => f.startsWith(sharedDir + path.sep);

  const missingSvgs = [];
  const brokenSvgs = [];
  const missingTheme = [];
  let themeCompliantCount = 0;
  let diagramCount = 0;

  const expectedSvgSet = new Set();

  for (const puml of pumlFiles) {
    if (isShared(puml)) continue;
    diagramCount++;
    const siblingSvg = puml.slice(0, -5) + '.svg';
    expectedSvgSet.add(path.resolve(siblingSvg));

    if (!fs.existsSync(siblingSvg)) {
      missingSvgs.push(rel(puml));
    } else {
      const svgText = readText(siblingSvg);
      const marker = SVG_ERROR_MARKERS.find(m => svgText.includes(m));
      if (!svgText.trim() || !svgText.includes('<svg') || marker) {
        brokenSvgs.push({
          svg: rel(siblingSvg),
          reason: marker ? `Contains PlantUML error marker: ${marker}` : 'Empty or missing <svg> element'
        });
      }
    }

    const activeIncludeLines = readText(puml)
      .split(/\r?\n/)
      .map(line => line.trim())
      .filter(line => line.length > 0 && !line.startsWith("'"));
    const baseName = path.basename(puml);
    if (activeIncludeLines.some(line => /^!include\s+<C4\//i.test(line))) {
      themeCompliantCount++;
    } else if (/^(class|er)-/i.test(baseName)) {
      if (activeIncludeLines.some(line => /^!include\b.*puml-styling\.puml\b/i.test(line))) {
        themeCompliantCount++;
      } else {
        missingTheme.push({ puml: rel(puml), expected: '_shared/puml-styling.puml' });
      }
    } else {
      if (activeIncludeLines.some(line => /^!include\b.*puml-flow-theme\.puml\b/i.test(line))) {
        themeCompliantCount++;
      } else {
        missingTheme.push({ puml: rel(puml), expected: '_shared/puml-flow-theme.puml' });
      }
    }
  }

  const orphanSvgs = svgFiles
    .filter(s => !isShared(s) && !expectedSvgSet.has(path.resolve(s)))
    .map(rel);

  const brokenLinks = [];
  for (const md of mdFiles) {
    const text = readText(md);
    const dir = path.dirname(md);
    for (const linkPath of extractMarkdownLinks(text)) {
      const resolved = path.resolve(dir, decodeURIComponent(linkPath));
      if (!fs.existsSync(resolved)) {
        brokenLinks.push({ file: rel(md), target: linkPath });
      }
    }
  }

  const cataloguePath = path.join(docRoot, '01-requirements/02-use-case-catalogue.md');
  const validUcs = new Set();
  if (fs.existsSync(cataloguePath)) {
    for (const line of readText(cataloguePath).split(/\r?\n/)) {
      if (line.startsWith('### UC-')) {
        const id = line.split(/\s+/)[1]?.trim();
        if (id) validUcs.add(id);
      }
    }
  }

  const unknownUseCases = [];
  if (validUcs.size > 0) {
    const tcCsv = path.join(docRoot, '04-test-design/test-cases.csv');
    if (fs.existsSync(tcCsv)) {
      for (const row of parseCsvObjects(readText(tcCsv)).rows) {
        const uc = row.use_case_id?.trim();
        if (uc && !validUcs.has(uc)) {
          unknownUseCases.push({ source: 'test-cases.csv', id: row.tc_id, use_case_id: uc });
        }
      }
    }
    const stCsv = path.join(docRoot, '04-test-design/system-test-cases.csv');
    if (fs.existsSync(stCsv)) {
      for (const row of parseCsvObjects(readText(stCsv)).rows) {
        for (const part of (row.use_case_ids ?? '').split(',')) {
          const uc = part.trim();
          if (uc && !validUcs.has(uc)) {
            unknownUseCases.push({ source: 'system-test-cases.csv', id: row.st_id, use_case_id: uc });
          }
        }
      }
    }
  }

  const strictThemes = Boolean(options.strictThemes);
  const ok =
    missingSvgs.length === 0 &&
    brokenSvgs.length === 0 &&
    orphanSvgs.length === 0 &&
    brokenLinks.length === 0 &&
    unknownUseCases.length === 0 &&
    (!strictThemes || missingTheme.length === 0);

  return {
    ok,
    strictThemes,
    counts: {
      markdown_files: mdFiles.length,
      diagrams: diagramCount,
      svgs: svgFiles.length,
      theme_compliant: themeCompliantCount,
      theme_total: diagramCount,
      use_cases_in_catalogue: validUcs.size
    },
    missing_svgs: missingSvgs,
    broken_svgs: brokenSvgs,
    orphan_svgs: orphanSvgs,
    missing_theme: missingTheme,
    broken_links: brokenLinks,
    unknown_use_cases: unknownUseCases
  };
}

export function renderDocIntegrityMarkdown(report) {
  const c = report.counts;
  const lines = [
    '# GVRP Document Integrity Check',
    '',
    `- **Status:** ${report.ok ? 'PASS' : 'FAIL'} (strictThemes=${report.strictThemes})`,
    `- **Markdown files:** ${c.markdown_files}`,
    `- **Diagrams:** ${c.diagrams} PUML / ${c.svgs} SVG (missing: ${report.missing_svgs.length}, broken: ${report.broken_svgs.length}, orphan: ${report.orphan_svgs.length})`,
    `- **Theme compliance:** ${c.theme_compliant}/${c.theme_total} compliant (missing theme: ${report.missing_theme.length})`,
    `- **Broken markdown links:** ${report.broken_links.length}`,
    `- **Unknown UC references in CSVs:** ${report.unknown_use_cases.length}`
  ];
  if (report.missing_svgs.length) {
    lines.push('', '## Missing SVGs', '', ...report.missing_svgs.map(f => `- ${f}`));
  }
  if (report.broken_svgs.length) {
    lines.push('', '## Broken SVGs', '', ...report.broken_svgs.map(b => `- ${b.svg}: ${b.reason}`));
  }
  if (report.orphan_svgs.length) {
    lines.push('', '## Orphan SVGs', '', ...report.orphan_svgs.map(f => `- ${f}`));
  }
  if (report.broken_links.length) {
    lines.push('', '## Broken Markdown Links', '', ...report.broken_links.map(l => `- ${l.file} -> \`${l.target}\``));
  }
  if (report.missing_theme.length) {
    lines.push('', '## Diagrams Missing Standard Theme', '', ...report.missing_theme.map(t => `- ${t.puml} (expected \`${t.expected}\`)`));
  }
  if (report.unknown_use_cases.length) {
    lines.push('', '## Unknown Use-Case IDs', '', ...report.unknown_use_cases.map(u => `- ${u.source} ${u.id}: ${u.use_case_id}`));
  }
  return lines.join('\n') + '\n';
}

function main(args) {
  const rootIdx = args.indexOf('--root');
  const root = rootIdx !== -1 && args[rootIdx + 1]
    ? path.resolve(args[rootIdx + 1])
    : path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
  const strictThemes = args.includes('--strict-themes');
  const report = checkDocIntegrity(root, { strictThemes });
  console.log(args.includes('--json') ? JSON.stringify(report, null, 2) : renderDocIntegrityMarkdown(report));
  if (!report.ok) process.exitCode = 1;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    main(process.argv.slice(2));
  } catch (err) {
    console.error(err.message);
    process.exitCode = 1;
  }
}
