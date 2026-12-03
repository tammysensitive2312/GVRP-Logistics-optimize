/** Zero-dependency validator and spec-lock tool for GVRP work-item.json contracts. */
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { parseCsvObjects } from './csv-utils.mjs';

const VALID_TYPES = new Set(['business_feature', 'behavior_change', 'security_change', 'architecture_change']);
const VALID_PROFILES = new Set(['standard', 'full']);
const VALID_QA_TIERS = new Set(['lightweight', 'targeted', 'full']);
const VALID_DOMAINS = new Set(['D01', 'D02', 'D03', 'D04', 'D05', 'D06', 'D07', 'D08', 'D09']);
const VALID_DB_MIGRATIONS = new Set(['none', 'manual-sql-required', 'applied']);
const VALID_IMPL_STATUS = new Set(['not_started', 'in_progress', 'completed']);
const VALID_QA_STATUS = new Set(['not_required', 'pending', 'verified', 'failed']);
const VALID_VERDICTS = new Set([null, 'PASS', 'CONDITIONAL_PASS', 'FAIL']);

const isNonEmptyString = v => typeof v === 'string' && v.trim().length > 0;
const isStringArray = v => Array.isArray(v) && v.every(isNonEmptyString);

export function canonicalJson(value) {
  if (Array.isArray(value)) {
    return `[${value.map(canonicalJson).join(',')}]`;
  }
  if (value && typeof value === 'object') {
    const keys = Object.keys(value).sort();
    return `{${keys.map(k => `${JSON.stringify(k)}:${canonicalJson(value[k])}`).join(',')}}`;
  }
  return JSON.stringify(value);
}

export function computeSpecHash(intended) {
  return crypto.createHash('sha256').update(canonicalJson(intended)).digest('hex');
}

export function loadCatalogueIds(repoRoot) {
  const tcIds = new Set();
  const stIds = new Set();

  const tcPath = path.join(repoRoot, 'GVRP_Document/04-test-design/test-cases.csv');
  if (fs.existsSync(tcPath)) {
    const { rows } = parseCsvObjects(fs.readFileSync(tcPath, 'utf8'));
    for (const row of rows) {
      if (row.tc_id?.trim()) tcIds.add(row.tc_id.trim());
    }
  }

  const stPath = path.join(repoRoot, 'GVRP_Document/04-test-design/system-test-cases.csv');
  if (fs.existsSync(stPath)) {
    const { rows } = parseCsvObjects(fs.readFileSync(stPath, 'utf8'));
    for (const row of rows) {
      if (row.st_id?.trim()) stIds.add(row.st_id.trim());
    }
  }

  return { tcIds, stIds };
}

export function loadKnownWorkItemIds(repoRoot) {
  const ids = new Set();

  const activeDir = path.join(repoRoot, 'work-items');
  if (fs.existsSync(activeDir)) {
    for (const entry of fs.readdirSync(activeDir)) {
      if (fs.statSync(path.join(activeDir, entry)).isDirectory()) ids.add(entry);
    }
  }

  const archivedDir = path.join(repoRoot, 'GVRP_Document/_history/work-items');
  if (fs.existsSync(archivedDir)) {
    for (const entry of fs.readdirSync(archivedDir)) {
      if (entry.endsWith('.json')) ids.add(entry.slice(0, -5));
    }
  }

  const indexPath = path.join(repoRoot, 'GVRP_Document/_history/work-item-index.md');
  if (fs.existsSync(indexPath)) {
    for (const line of fs.readFileSync(indexPath, 'utf8').split(/\r?\n/)) {
      const m = line.match(/^\|\s*([A-Z][A-Z0-9-]+)\s*\|/);
      if (m) ids.add(m[1]);
    }
  }

  return ids;
}

function findSecretPatterns(data) {
  const serialized = JSON.stringify(data);
  const hits = [];
  if (/eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}/.test(serialized)) {
    hits.push('Potential JWT token detected');
  }
  if (/-----BEGIN [A-Z ]*PRIVATE KEY-----/.test(serialized)) {
    hits.push('Private key block detected');
  }
  const pwdMatches = serialized.matchAll(/password\s*[:=]\s*([^\s"',;}{]+)/gi);
  for (const m of pwdMatches) {
    const val = m[1].trim();
    if (!/^<[^>]+>$/.test(val)) {
      hits.push('Inline non-placeholder password value detected');
      break;
    }
  }
  return hits;
}

export function validateWorkItem(data, options = {}) {
  const errors = [];
  if (!data || typeof data !== 'object' || Array.isArray(data)) {
    return { valid: false, errors: ['Root must be a JSON object'] };
  }

  if (data.schema_version !== 1) errors.push('schema_version must be 1');
  if (!isNonEmptyString(data.id) || !/^[A-Z][A-Z0-9-]{2,40}$/.test(data.id)) {
    errors.push('id must match ^[A-Z][A-Z0-9-]{2,40}$');
  }
  if (!isNonEmptyString(data.title) || data.title.trim().length < 3) errors.push('title must be >= 3 chars');
  if (!VALID_TYPES.has(data.type)) errors.push(`type must be one of ${[...VALID_TYPES].join(', ')}`);
  if (!VALID_PROFILES.has(data.profile)) errors.push(`profile must be one of ${[...VALID_PROFILES].join(', ')}`);
  if (!VALID_QA_TIERS.has(data.qa_tier)) errors.push(`qa_tier must be one of ${[...VALID_QA_TIERS].join(', ')}`);

  if (!Array.isArray(data.domains) || data.domains.length === 0 || !data.domains.every(d => VALID_DOMAINS.has(d))) {
    errors.push('domains must be a non-empty array of D01..D09');
  } else if (new Set(data.domains).size !== data.domains.length) {
    errors.push('domains must not contain duplicates');
  }

  if (!isStringArray(data.affected_paths) || data.affected_paths.length === 0) {
    errors.push('affected_paths must be a non-empty string array');
  } else if (data.affected_paths.some(p => path.isAbsolute(p))) {
    errors.push('affected_paths must be repository-relative paths');
  }

  if (!isStringArray(data.doc_targets)) errors.push('doc_targets must be an array of non-empty strings');
  if (data.profile === 'full' && (!Array.isArray(data.doc_targets) || data.doc_targets.length === 0)) {
    errors.push('full profile requires at least one entry in doc_targets');
  }

  if (!data.tenant_isolation || typeof data.tenant_isolation !== 'object') {
    errors.push('tenant_isolation object is required');
  } else {
    if (typeof data.tenant_isolation.applicable !== 'boolean') {
      errors.push('tenant_isolation.applicable must be a boolean');
    }
    if (typeof data.tenant_isolation.notes !== 'string') {
      errors.push('tenant_isolation.notes must be a string');
    } else if ((data.tenant_isolation.applicable || data.profile === 'full') && !data.tenant_isolation.notes.trim()) {
      errors.push('tenant_isolation.notes is required when applicable=true or profile=full');
    }
  }

  // intended
  const reqIds = new Set();
  const acIds = new Set();
  if (!data.intended || typeof data.intended !== 'object') {
    errors.push('intended object is required');
  } else {
    if (!isNonEmptyString(data.intended.background)) errors.push('intended.background is required');

    if (!Array.isArray(data.intended.requirements) || data.intended.requirements.length === 0) {
      errors.push('intended.requirements must be a non-empty array');
    } else {
      for (const req of data.intended.requirements) {
        if (!req || !isNonEmptyString(req.id) || !/^REQ-[0-9]{3,}$/.test(req.id)) {
          errors.push(`Invalid requirement id: ${req?.id}`);
        } else if (reqIds.has(req.id)) {
          errors.push(`Duplicate requirement id: ${req.id}`);
        } else {
          reqIds.add(req.id);
        }
        if (!isNonEmptyString(req?.summary)) errors.push(`Requirement ${req?.id ?? '?'} missing summary`);
      }
    }

    if (!Array.isArray(data.intended.business_rules)) {
      errors.push('intended.business_rules must be an array');
    } else {
      if (data.profile === 'full' && data.intended.business_rules.length === 0) {
        errors.push('full profile requires at least one entry in intended.business_rules');
      }
      for (const br of data.intended.business_rules) {
        if (!isNonEmptyString(br?.id) || !isNonEmptyString(br?.rule)) {
          errors.push('Each business_rules entry requires non-empty id and rule');
        }
      }
    }

    if (!Array.isArray(data.intended.acceptance_criteria) || data.intended.acceptance_criteria.length === 0) {
      errors.push('intended.acceptance_criteria must be a non-empty array');
    } else {
      for (const ac of data.intended.acceptance_criteria) {
        if (!ac || !isNonEmptyString(ac.id) || !/^AC-[0-9]{3,}$/.test(ac.id)) {
          errors.push(`Invalid acceptance criterion id: ${ac?.id}`);
        } else if (acIds.has(ac.id)) {
          errors.push(`Duplicate acceptance criterion id: ${ac.id}`);
        } else {
          acIds.add(ac.id);
        }
        if (!isNonEmptyString(ac?.requirement_id) || !reqIds.has(ac.requirement_id)) {
          errors.push(`Acceptance criterion ${ac?.id ?? '?'} references unknown requirement_id: ${ac?.requirement_id}`);
        }
        if (!isNonEmptyString(ac?.given) || !isNonEmptyString(ac?.when) || !isNonEmptyString(ac?.then)) {
          errors.push(`Acceptance criterion ${ac?.id ?? '?'} must have non-empty given, when, and then`);
        }
      }
    }

    if (!isStringArray(data.intended.out_of_scope) || data.intended.out_of_scope.length === 0) {
      errors.push('intended.out_of_scope must be a non-empty string array');
    }
  }

  // spec_lock
  if (!data.spec_lock || typeof data.spec_lock !== 'object') {
    errors.push('spec_lock object is required');
  } else {
    const lock = data.spec_lock;
    if (lock.spec_sha256 !== null && (typeof lock.spec_sha256 !== 'string' || !/^[a-f0-9]{64}$/.test(lock.spec_sha256))) {
      errors.push('spec_lock.spec_sha256 must be null or 64-char sha256 hex');
    }
    if (lock.locked_at_revision !== null && (!Number.isInteger(lock.locked_at_revision) || lock.locked_at_revision < 0)) {
      errors.push('spec_lock.locked_at_revision must be null or non-negative integer');
    }
    if (!Array.isArray(lock.change_approvals)) {
      errors.push('spec_lock.change_approvals must be an array');
    } else if (lock.spec_sha256 && data.intended && typeof data.intended === 'object') {
      const actualHash = computeSpecHash(data.intended);
      if (actualHash !== lock.spec_sha256) {
        const approved = lock.change_approvals.some(
          a => a && a.new_spec_sha256 === actualHash && isNonEmptyString(a.user_source) && isNonEmptyString(a.reason)
        );
        if (!approved) {
          errors.push(
            `intended spec hash (${actualHash.slice(0, 12)}) mismatches locked spec_sha256 (${lock.spec_sha256.slice(0, 12)}) without user change_approval`
          );
        }
      }
    }
  }

  // impact
  if (!data.impact || typeof data.impact !== 'object') {
    errors.push('impact object is required');
  } else {
    if (!isStringArray(data.impact.affected_apis)) errors.push('impact.affected_apis must be a string array');
    if (!VALID_DB_MIGRATIONS.has(data.impact.db_migration)) {
      errors.push(`impact.db_migration must be one of ${[...VALID_DB_MIGRATIONS].join(', ')}`);
    }
    if (!isStringArray(data.impact.dependencies)) errors.push('impact.dependencies must be a string array');
    if (data.impact.integration_group !== null && typeof data.impact.integration_group !== 'string') {
      errors.push('impact.integration_group must be string or null');
    }
  }

  // implementation
  if (!data.implementation || typeof data.implementation !== 'object') {
    errors.push('implementation object is required');
  } else {
    if (!VALID_IMPL_STATUS.has(data.implementation.status)) {
      errors.push(`implementation.status must be one of ${[...VALID_IMPL_STATUS].join(', ')}`);
    }
    if (data.implementation.commit !== null && typeof data.implementation.commit !== 'string') {
      errors.push('implementation.commit must be string or null');
    }
    if (!isStringArray(data.implementation.basic_test_evidence)) {
      errors.push('implementation.basic_test_evidence must be a string array');
    }
    if (!isStringArray(data.implementation.linked_test_cases)) {
      errors.push('implementation.linked_test_cases must be a string array');
    }
  }

  // qa
  if (!data.qa || typeof data.qa !== 'object') {
    errors.push('qa object is required');
  } else {
    if (!VALID_QA_STATUS.has(data.qa.status)) errors.push(`qa.status must be one of ${[...VALID_QA_STATUS].join(', ')}`);
    if (!VALID_VERDICTS.has(data.qa.verdict)) errors.push('qa.verdict must be null, PASS, CONDITIONAL_PASS, or FAIL');
    if (!isStringArray(data.qa.open_defects)) errors.push('qa.open_defects must be a string array');
  }

  // Cross-references against repository catalogues
  if (options.repoRoot) {
    const { tcIds, stIds } = loadCatalogueIds(options.repoRoot);
    const knownItems = loadKnownWorkItemIds(options.repoRoot);

    for (const tc of data.implementation?.linked_test_cases ?? []) {
      if (tc.startsWith('TC-') && tcIds.size > 0 && !tcIds.has(tc)) {
        errors.push(`linked_test_cases references unknown TC id: ${tc}`);
      } else if (tc.startsWith('ST-') && stIds.size > 0 && !stIds.has(tc)) {
        errors.push(`linked_test_cases references unknown ST id: ${tc}`);
      } else if (!tc.startsWith('TC-') && !tc.startsWith('ST-')) {
        errors.push(`linked_test_cases entry must start with TC- or ST-: ${tc}`);
      }
    }

    for (const dep of data.impact?.dependencies ?? []) {
      if (dep === data.id) {
        errors.push(`impact.dependencies cannot self-reference ${dep}`);
      } else if (knownItems.size > 0 && !knownItems.has(dep)) {
        errors.push(`impact.dependencies references unknown work item: ${dep}`);
      }
    }
  }

  for (const hit of findSecretPatterns(data)) errors.push(hit);

  return { valid: errors.length === 0, errors };
}

export function lockWorkItemSpec(data, revision = null) {
  const check = validateWorkItem(data);
  if (!check.valid) {
    throw new Error(`Cannot lock invalid work-item: ${check.errors.join('; ')}`);
  }
  const next = structuredClone(data);
  next.spec_lock.spec_sha256 = computeSpecHash(next.intended);
  if (revision !== null) {
    if (!Number.isInteger(revision) || revision < 0) throw new Error('Revision must be a non-negative integer');
    next.spec_lock.locked_at_revision = revision;
  }
  return next;
}

function main(args) {
  const [command, file, ...rest] = args;
  if (!['validate', 'lock-spec'].includes(command) || !file) {
    throw new Error('Usage: validate-work-item.mjs <validate|lock-spec> <file> [--root <dir>] [--revision <N>] [--json]');
  }

  const absFile = path.resolve(file);
  const data = JSON.parse(fs.readFileSync(absFile, 'utf8').replace(/^\uFEFF/, ''));

  const rootIdx = rest.indexOf('--root');
  const repoRoot = rootIdx !== -1 && rest[rootIdx + 1]
    ? path.resolve(rest[rootIdx + 1])
    : path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');

  if (command === 'validate') {
    const result = validateWorkItem(data, { repoRoot });
    if (rest.includes('--json')) {
      console.log(JSON.stringify(result, null, 2));
    } else if (result.valid) {
      console.log(`OK: ${data.id} (${data.profile}, ${data.qa_tier})`);
    } else {
      console.error(`INVALID ${data.id ?? file}:\n- ${result.errors.join('\n- ')}`);
    }
    if (!result.valid) process.exitCode = 1;
    return;
  }

  const revIdx = rest.indexOf('--revision');
  const revision = revIdx !== -1 && rest[revIdx + 1] !== undefined ? Number(rest[revIdx + 1]) : null;
  const locked = lockWorkItemSpec(data, revision);
  fs.writeFileSync(absFile, JSON.stringify(locked, null, 2) + '\n', 'utf8');
  console.log(JSON.stringify({ id: locked.id, spec_sha256: locked.spec_lock.spec_sha256, locked_at_revision: locked.spec_lock.locked_at_revision }));
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    main(process.argv.slice(2));
  } catch (err) {
    console.error(err.message);
    process.exitCode = 1;
  }
}
