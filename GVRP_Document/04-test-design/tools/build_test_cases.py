"""Build Excel workbooks and validate GVRP test-case CSV catalogues.

Usage (from the repository root):

    # Validate both CSV catalogues against schema, enums, and use-case IDs (no external deps)
    py GVRP_Document/04-test-design/tools/build_test_cases.py --validate-only

    # Export human-readable 2-sheet Excel workbook (API Test + System Test) + CSV mirrors (no external deps)
    py GVRP_Document/04-test-design/tools/build_test_cases.py --human

    # Build legacy GVRP_Test_Cases.xlsx from test-cases.csv (requires openpyxl)
    py GVRP_Document/04-test-design/tools/build_test_cases.py

    # Build legacy GVRP_System_Test_Cases.xlsx from system-test-cases.csv (requires openpyxl)
    py GVRP_Document/04-test-design/tools/build_test_cases.py --system

Outputs are deterministic: rows keep CSV order and timestamps are fixed.
"""
from __future__ import annotations

import argparse
import csv
import datetime
import re
import sys
import zipfile
from collections import OrderedDict, defaultdict
from pathlib import Path
from xml.sax.saxutils import escape as xml_escape

HERE = Path(__file__).resolve().parent
CSV_PATH = HERE.parent / "test-cases.csv"
XLSX_PATH = HERE.parent / "GVRP_Test_Cases.xlsx"
SYSTEM_CSV_PATH = HERE.parent / "system-test-cases.csv"
SYSTEM_XLSX_PATH = HERE.parent / "GVRP_System_Test_Cases.xlsx"
HUMAN_XLSX_PATH = HERE.parent / "GVRP_Test_Cases_Human.xlsx"
EXPORTS_DIR = HERE.parent / "exports"
HUMAN_API_CSV_PATH = EXPORTS_DIR / "GVRP_API_Test_Cases_Human.csv"
HUMAN_SYSTEM_CSV_PATH = EXPORTS_DIR / "GVRP_System_Test_Cases_Human.csv"
CATALOGUE = HERE.parent.parent / "01-requirements" / "02-use-case-catalogue.md"

COLUMNS = [
    "tc_id", "domain", "use_case_id", "requirement_ref", "title", "classification",
    "level", "preconditions", "test_data", "steps", "expected_result", "priority",
    "automated_by", "status",
]
WIDTHS = {
    "tc_id": 12, "domain": 8, "use_case_id": 12, "requirement_ref": 16, "title": 40,
    "classification": 14, "level": 9, "preconditions": 30, "test_data": 30, "steps": 34,
    "expected_result": 46, "priority": 8, "automated_by": 48, "status": 10,
}
LEVELS = ["UNIT", "WEB", "CLIENT", "MANUAL"]
FIXED_TIME = datetime.datetime(2026, 10, 30, 0, 0, 0)

SYSTEM_COLUMNS = [
    "st_id", "pillar", "execution_mode", "domains", "use_case_ids", "requirement_ref",
    "title", "classification", "preconditions", "test_data", "steps", "expected_api_result",
    "expected_db_state", "expected_ui_state", "priority", "status",
]
SYSTEM_WIDTHS = {
    "st_id": 12, "pillar": 8, "execution_mode": 17, "domains": 18, "use_case_ids": 26,
    "requirement_ref": 18, "title": 40, "classification": 14, "preconditions": 32,
    "test_data": 32, "steps": 38, "expected_api_result": 42, "expected_db_state": 36,
    "expected_ui_state": 36, "priority": 8, "status": 10,
}
PILLARS = ["E2E", "SEC", "RES", "LIM"]
EXECUTION_MODES = ["API_AUTO_TARGET", "BROWSER_E2E"]
PRIORITIES = ["H", "M", "L"]
VALID_STATUSES = {"NOT_RUN", "PASS", "FAIL", "BLOCKED"}
VALID_CLASSIFICATIONS = {"Normal", "Abnormal"}
FIXED_TIME_SYSTEM = datetime.datetime(2026, 11, 23, 0, 0, 0)
FIXED_ZIP_TIME = (2026, 12, 3, 0, 0, 0)

HUMAN_API_HEADERS = [
    "ID", "level", "automated_by", "domain", "use_case_id", "requirement_ref",
    "Test Item", "Test classification", "Precondition", "Test data",
    "Test procedure", "Expected", "Test result",
]
HUMAN_SYSTEM_HEADERS = [
    "ID", "pillar", "execution_mode", "domains", "use_case_ids", "requirement_ref",
    "Test Item", "Test classification", "Precondition", "Test data",
    "Test procedure", "Expected", "Test result",
]
HUMAN_API_WIDTHS = [14, 10, 40, 10, 14, 18, 44, 18, 34, 34, 42, 48, 12]
HUMAN_SYSTEM_WIDTHS = [14, 10, 18, 14, 24, 18, 44, 18, 34, 34, 42, 52, 12]

_XML_CTRL_RE = re.compile(r"[\x00-\x08\x0B\x0C\x0E-\x1F]")
_STEP_NUM_RE = re.compile(r"^\s*\d+\s*[.)]\s*")


def read_csv_rows(path: Path, expected_columns: list[str]) -> list[dict[str, str]]:
    with path.open(encoding="utf-8", newline="") as handle:
        reader = csv.DictReader(handle)
        if reader.fieldnames != expected_columns:
            raise SystemExit(
                f"Unexpected CSV header in {path.name}: {reader.fieldnames} "
                f"(expected {expected_columns})"
            )
        return list(reader)


def catalogue_use_cases() -> list[str]:
    ids = []
    for line in CATALOGUE.read_text(encoding="utf-8").splitlines():
        if line.startswith("### UC-"):
            ids.append(line.split()[1])
    return ids


def split_use_case_ids(raw: str) -> list[str]:
    return [part.strip() for part in raw.split(",") if part.strip()]


def validate_all() -> tuple[list[dict[str, str]], list[dict[str, str]]]:
    valid_ucs = set(catalogue_use_cases())
    errors: list[str] = []

    tc_rows = read_csv_rows(CSV_PATH, COLUMNS)
    seen_tc: set[str] = set()
    for idx, row in enumerate(tc_rows, start=2):
        tc_id = row["tc_id"].strip()
        if not tc_id:
            errors.append(f"{CSV_PATH.name}:{idx}: empty tc_id")
        elif tc_id in seen_tc:
            errors.append(f"{CSV_PATH.name}:{idx}: duplicate tc_id '{tc_id}'")
        seen_tc.add(tc_id)

        if row["classification"] not in VALID_CLASSIFICATIONS:
            errors.append(f"{CSV_PATH.name}:{idx} ({tc_id}): invalid classification '{row['classification']}'")
        if row["level"] not in LEVELS:
            errors.append(f"{CSV_PATH.name}:{idx} ({tc_id}): invalid level '{row['level']}'")
        if row["priority"] not in PRIORITIES:
            errors.append(f"{CSV_PATH.name}:{idx} ({tc_id}): invalid priority '{row['priority']}'")
        if row["status"] not in VALID_STATUSES:
            errors.append(f"{CSV_PATH.name}:{idx} ({tc_id}): invalid status '{row['status']}'")
        if row["use_case_id"] not in valid_ucs:
            errors.append(
                f"{CSV_PATH.name}:{idx} ({tc_id}): unknown use_case_id '{row['use_case_id']}'"
            )

    st_rows = read_csv_rows(SYSTEM_CSV_PATH, SYSTEM_COLUMNS)
    seen_st: set[str] = set()
    for idx, row in enumerate(st_rows, start=2):
        st_id = row["st_id"].strip()
        if not st_id:
            errors.append(f"{SYSTEM_CSV_PATH.name}:{idx}: empty st_id")
        elif st_id in seen_st:
            errors.append(f"{SYSTEM_CSV_PATH.name}:{idx}: duplicate st_id '{st_id}'")
        seen_st.add(st_id)

        if row["classification"] not in VALID_CLASSIFICATIONS:
            errors.append(f"{SYSTEM_CSV_PATH.name}:{idx} ({st_id}): invalid classification '{row['classification']}'")
        if row["pillar"] not in PILLARS:
            errors.append(f"{SYSTEM_CSV_PATH.name}:{idx} ({st_id}): invalid pillar '{row['pillar']}'")
        if row["execution_mode"] not in EXECUTION_MODES:
            errors.append(
                f"{SYSTEM_CSV_PATH.name}:{idx} ({st_id}): invalid execution_mode '{row['execution_mode']}'"
            )
        if row["priority"] not in PRIORITIES:
            errors.append(f"{SYSTEM_CSV_PATH.name}:{idx} ({st_id}): invalid priority '{row['priority']}'")
        if row["status"] not in VALID_STATUSES:
            errors.append(f"{SYSTEM_CSV_PATH.name}:{idx} ({st_id}): invalid status '{row['status']}'")

        uc_list = split_use_case_ids(row["use_case_ids"])
        if not uc_list:
            errors.append(f"{SYSTEM_CSV_PATH.name}:{idx} ({st_id}): empty use_case_ids")
        for uc in uc_list:
            if uc not in valid_ucs:
                errors.append(f"{SYSTEM_CSV_PATH.name}:{idx} ({st_id}): unknown use_case_id '{uc}'")

    if errors:
        for err in errors:
            print(f"ERROR: {err}", file=sys.stderr)
        raise SystemExit(1)

    return tc_rows, st_rows


def print_validation_summary(tc_rows: list[dict[str, str]], st_rows: list[dict[str, str]]) -> None:
    by_domain: "OrderedDict[str, int]" = OrderedDict()
    for r in sorted(tc_rows, key=lambda x: x["domain"]):
        by_domain[r["domain"]] = by_domain.get(r["domain"], 0) + 1
    automated = sum(1 for r in tc_rows if r["automated_by"].strip())
    manual = len(tc_rows) - automated
    tc_cls = {c: sum(1 for r in tc_rows if r["classification"] == c) for c in ("Normal", "Abnormal")}
    print(
        f"test-cases.csv: OK ({len(tc_rows)} rows; automated={automated}, manual={manual}; "
        f"classification={tc_cls}; domains={dict(by_domain)})"
    )

    by_pillar = {p: sum(1 for r in st_rows if r["pillar"] == p) for p in PILLARS}
    by_mode = {m: sum(1 for r in st_rows if r["execution_mode"] == m) for m in EXECUTION_MODES}
    by_prio = {p: sum(1 for r in st_rows if r["priority"] == p) for p in PRIORITIES}
    st_cls = {c: sum(1 for r in st_rows if r["classification"] == c) for c in ("Normal", "Abnormal")}
    print(
        f"system-test-cases.csv: OK ({len(st_rows)} rows; pillars={by_pillar}; "
        f"modes={by_mode}; priorities={by_prio}; classification={st_cls})"
    )


def split_top_level(text: str, sep: str = ";") -> list[str]:
    """Split on `sep` only outside (), [], {}, and quotes."""
    parts: list[str] = []
    buf: list[str] = []
    depth_paren = 0
    depth_brack = 0
    depth_brace = 0
    quote: str | None = None

    for ch in text:
        if quote:
            buf.append(ch)
            if ch == quote:
                quote = None
            continue
        if ch in ("'", '"'):
            quote = ch
            buf.append(ch)
            continue
        if ch == "(":
            depth_paren += 1
        elif ch == ")" and depth_paren > 0:
            depth_paren -= 1
        elif ch == "[":
            depth_brack += 1
        elif ch == "]" and depth_brack > 0:
            depth_brack -= 1
        elif ch == "{":
            depth_brace += 1
        elif ch == "}" and depth_brace > 0:
            depth_brace -= 1

        if ch == sep and depth_paren == 0 and depth_brack == 0 and depth_brace == 0:
            item = "".join(buf).strip()
            if item:
                parts.append(item)
            buf = []
        else:
            buf.append(ch)

    tail = "".join(buf).strip()
    if tail:
        parts.append(tail)
    return parts


def format_test_item(title: str) -> str:
    clean = title.strip()
    if not clean:
        return "Verify test condition"
    if re.match(r"^Verify\b", clean, re.IGNORECASE):
        return "Verify" + clean[6:]
    first, sep, rest = clean.partition(" ")
    if first.isupper() or any(ch.isupper() for ch in first[1:]):
        return f"Verify {clean}"
    return f"Verify {first.lower()}{sep}{rest}"


def format_bullets(text: str, allow_comma_kv: bool = False) -> str:
    clean = text.strip()
    if not clean or clean in ("—", "-"):
        return clean or "—"
    items = split_top_level(clean, ";")
    if allow_comma_kv and len(items) == 1:
        comma_items = split_top_level(clean, ",")
        if len(comma_items) > 1 and all("=" in part for part in comma_items):
            items = comma_items
    if len(items) <= 1:
        return items[0] if items else clean
    return "\n".join(f"- {item}" for item in items)


def format_procedure(steps: str) -> str:
    clean = steps.strip()
    if not clean or clean in ("—", "-"):
        return clean or "—"
    items = split_top_level(clean, ";")
    if len(items) == 1 and re.search(r"(?:^|\s)2\)\s+", clean):
        items = [p.strip() for p in re.split(r"\s+(?=\d+\)\s+)", clean) if p.strip()]
    numbered = []
    for idx, item in enumerate(items, start=1):
        stripped = _STEP_NUM_RE.sub("", item).strip()
        numbered.append(f"{idx}. {stripped or item}")
    return "\n".join(numbered)


def _format_labeled_block(label: str, raw: str) -> str:
    clean = raw.strip()
    if not clean:
        return f"{label}: N/A"
    items = split_top_level(clean, ";")
    if len(items) <= 1:
        return f"{label}: {items[0] if items else clean}"
    bullets = "\n".join(f"- {item}" for item in items)
    return f"{label}:\n{bullets}"


def format_system_expected(api: str, db: str, ui: str) -> str:
    return "\n".join([
        _format_labeled_block("API", api),
        _format_labeled_block("DB", db),
        _format_labeled_block("UI", ui),
    ])


def format_api_expected(expected: str) -> str:
    clean = expected.strip()
    if not clean:
        return "—"
    items = split_top_level(clean, ";")
    if len(items) <= 1:
        return items[0]
    return "\n".join(f"- {item}" for item in items)


def map_result(status: str) -> str:
    s = status.strip().upper()
    if s == "PASS":
        return "OK"
    if s == "FAIL":
        return "NG"
    return "NA"


def build_human_sheet_models(
    tc_rows: list[dict[str, str]],
    st_rows: list[dict[str, str]],
) -> list[dict[str, object]]:
    api_body = []
    for r in tc_rows:
        api_body.append([
            r["tc_id"].strip(),
            r["level"].strip(),
            r["automated_by"].strip(),
            r["domain"].strip(),
            r["use_case_id"].strip(),
            r["requirement_ref"].strip(),
            format_test_item(r["title"]),
            r["classification"].strip(),
            format_bullets(r["preconditions"]),
            format_bullets(r["test_data"], allow_comma_kv=True),
            format_procedure(r["steps"]),
            format_api_expected(r["expected_result"]),
            map_result(r["status"]),
        ])

    st_body = []
    for r in st_rows:
        st_body.append([
            r["st_id"].strip(),
            r["pillar"].strip(),
            r["execution_mode"].strip(),
            r["domains"].strip(),
            r["use_case_ids"].strip(),
            r["requirement_ref"].strip(),
            format_test_item(r["title"]),
            r["classification"].strip(),
            format_bullets(r["preconditions"]),
            format_bullets(r["test_data"], allow_comma_kv=True),
            format_procedure(r["steps"]),
            format_system_expected(
                r["expected_api_result"],
                r["expected_db_state"],
                r["expected_ui_state"],
            ),
            map_result(r["status"]),
        ])

    return [
        {
            "name": "API Test",
            "headers": HUMAN_API_HEADERS,
            "widths": HUMAN_API_WIDTHS,
            "rows": api_body,
            "csv_path": HUMAN_API_CSV_PATH,
        },
        {
            "name": "System Test",
            "headers": HUMAN_SYSTEM_HEADERS,
            "widths": HUMAN_SYSTEM_WIDTHS,
            "rows": st_body,
            "csv_path": HUMAN_SYSTEM_CSV_PATH,
        },
    ]


def _summary_counts(rows: list[list[str]]) -> list[tuple[str, int, str]]:
    last_row = 10 + len(rows)
    total = len(rows)
    ok_count = sum(1 for r in rows if r[12] == "OK")
    ng_count = sum(1 for r in rows if r[12] == "NG")
    na_count = sum(1 for r in rows if r[12] == "NA")
    normal_count = sum(1 for r in rows if r[7] == "Normal")
    abnormal_count = sum(1 for r in rows if r[7] == "Abnormal")
    return [
        ("Total test cases", total, f"COUNTA(A11:A{last_row})"),
        ("OK", ok_count, f'COUNTIF(M11:M{last_row},"OK")'),
        ("NG", ng_count, f'COUNTIF(M11:M{last_row},"NG")'),
        ("NA", na_count, f'COUNTIF(M11:M{last_row},"NA")'),
        ("Normal", normal_count, f'COUNTIF(H11:H{last_row},"Normal")'),
        ("Abnormal", abnormal_count, f'COUNTIF(H11:H{last_row},"Abnormal")'),
    ]


def write_human_csv(output_path: Path, sheet: dict[str, object]) -> None:
    rows: list[list[str]] = sheet["rows"]  # type: ignore[assignment]
    headers: list[str] = sheet["headers"]  # type: ignore[assignment]
    summary = _summary_counts(rows)

    output_path.parent.mkdir(parents=True, exist_ok=True)
    with output_path.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(["", "", "", "", "", "", "TEST SUMMARY", "", "", "", "", "", ""])
        writer.writerow(["", "", "", "", "", "", "Metric", "Count", "", "", "", "", ""])
        for label, count, _ in summary:
            writer.writerow(["", "", "", "", "", "", label, count, "", "", "", "", ""])
        writer.writerow(["", "", "", "", "", "", "", "", "", "", "", "", ""])
        writer.writerow(headers)
        for row in rows:
            writer.writerow(row)


def _col_letter(index_1_based: int) -> str:
    result = ""
    n = index_1_based
    while n > 0:
        n, rem = divmod(n - 1, 26)
        result = chr(65 + rem) + result
    return result


def _clean_xml_text(value: str) -> str:
    return _XML_CTRL_RE.sub("", value)


def _inline_str_cell(ref: str, value: str, style_idx: int) -> str:
    text = xml_escape(_clean_xml_text(value))
    return f'<c r="{ref}" t="inlineStr" s="{style_idx}"><is><t xml:space="preserve">{text}</t></is></c>'


def _number_cell(ref: str, value: int, style_idx: int, formula: str | None = None) -> str:
    if formula:
        return f'<c r="{ref}" s="{style_idx}"><f>{xml_escape(formula)}</f><v>{value}</v></c>'
    return f'<c r="{ref}" s="{style_idx}"><v>{value}</v></c>'


def _build_sheet_xml(sheet: dict[str, object]) -> str:
    headers: list[str] = sheet["headers"]  # type: ignore[assignment]
    widths: list[int] = sheet["widths"]  # type: ignore[assignment]
    rows: list[list[str]] = sheet["rows"]  # type: ignore[assignment]
    last_row = max(10, 10 + len(rows))
    summary = _summary_counts(rows)

    # Styles:
    # 0 = default wrap top
    # 1 = header (navy fill, white bold)
    # 2 = summary title (navy fill, white bold, center)
    # 3 = summary label / subheader (light gray fill, bold, thin border)
    # 4 = summary value (bold number, thin border)
    # 5 = summary metric label (thin border)
    # 6 = Normal (soft blue)
    # 7 = Abnormal (soft amber)
    # 8 = OK (soft green, bold)
    # 9 = NG (soft red, bold)
    # 10 = NA (soft gray)
    # 11 = ID bold
    cols_xml = "".join(
        f'<col min="{i}" max="{i}" width="{w}" customWidth="1"/>'
        for i, w in enumerate(widths, start=1)
    )

    xml_rows: list[str] = []
    # Row 1: TEST SUMMARY in G1:H1
    xml_rows.append(
        f'<row r="1" ht="22" customHeight="1">'
        f'{_inline_str_cell("G1", "TEST SUMMARY", 2)}'
        f'<c r="H1" s="2"/>'
        f"</row>"
    )
    # Row 2: Metric | Count
    xml_rows.append(
        f'<row r="2" ht="20" customHeight="1">'
        f'{_inline_str_cell("G2", "Metric", 3)}'
        f'{_inline_str_cell("H2", "Count", 3)}'
        f"</row>"
    )
    # Rows 3..8: summary metrics with live Excel formulas
    for offset, (label, count, formula) in enumerate(summary, start=3):
        xml_rows.append(
            f'<row r="{offset}" ht="18" customHeight="1">'
            f'{_inline_str_cell(f"G{offset}", label, 5)}'
            f'{_number_cell(f"H{offset}", count, 4, formula=formula)}'
            f"</row>"
        )
    # Row 9: spacer
    xml_rows.append('<row r="9" ht="12" customHeight="1"/>')
    # Row 10: table header
    hdr_cells = "".join(
        _inline_str_cell(f"{_col_letter(c)}{10}", h, 1)
        for c, h in enumerate(headers, start=1)
    )
    xml_rows.append(f'<row r="10" ht="26" customHeight="1">{hdr_cells}</row>')

    # Rows 11+: data rows
    for r_idx, row in enumerate(rows, start=11):
        cells: list[str] = []
        for c_idx, val in enumerate(row, start=1):
            ref = f"{_col_letter(c_idx)}{r_idx}"
            style = 0
            if c_idx == 1:
                style = 11
            elif c_idx == 8:
                style = 6 if val == "Normal" else 7
            elif c_idx == 13:
                style = 8 if val == "OK" else (9 if val == "NG" else 10)
            cells.append(_inline_str_cell(ref, val, style))
        xml_rows.append(f'<row r="{r_idx}">{"".join(cells)}</row>')

    return (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" '
        'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">'
        '<sheetViews><sheetView workbookViewId="0">'
        '<pane ySplit="10" topLeftCell="A11" activePane="bottomLeft" state="frozen"/>'
        '</sheetView></sheetViews>'
        '<sheetFormatPr defaultRowHeight="18"/>'
        f"<cols>{cols_xml}</cols>"
        f'<sheetData>{"".join(xml_rows)}</sheetData>'
        '<mergeCells count="1"><mergeCell ref="G1:H1"/></mergeCells>'
        f'<autoFilter ref="A10:M{last_row}"/>'
        "</worksheet>"
    )


def _build_styles_xml() -> str:
    return (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">'
        '<fonts count="5">'
        '<font><sz val="10"/><name val="Calibri"/></font>'
        '<font><b/><sz val="10"/><color rgb="FFFFFFFF"/><name val="Calibri"/></font>'
        '<font><b/><sz val="10"/><color rgb="FF1F2937"/><name val="Calibri"/></font>'
        '<font><b/><sz val="10"/><color rgb="FF166534"/><name val="Calibri"/></font>'
        '<font><b/><sz val="10"/><color rgb="FF991B1B"/><name val="Calibri"/></font>'
        "</fonts>"
        '<fills count="8">'
        '<fill><patternFill patternType="none"/></fill>'
        '<fill><patternFill patternType="gray125"/></fill>'
        '<fill><patternFill patternType="solid"><fgColor rgb="FF305496"/></patternFill></fill>'
        '<fill><patternFill patternType="solid"><fgColor rgb="FFE5E7EB"/></patternFill></fill>'
        '<fill><patternFill patternType="solid"><fgColor rgb="FFDBEAFE"/></patternFill></fill>'
        '<fill><patternFill patternType="solid"><fgColor rgb="FFFEF3C7"/></patternFill></fill>'
        '<fill><patternFill patternType="solid"><fgColor rgb="FFDCFCE7"/></patternFill></fill>'
        '<fill><patternFill patternType="solid"><fgColor rgb="FFFEE2E2"/></patternFill></fill>'
        "</fills>"
        '<borders count="2">'
        '<border><left/><right/><top/><bottom/><diagonal/></border>'
        '<border>'
        '<left style="thin"><color rgb="FFD1D5DB"/></left>'
        '<right style="thin"><color rgb="FFD1D5DB"/></right>'
        '<top style="thin"><color rgb="FFD1D5DB"/></top>'
        '<bottom style="thin"><color rgb="FFD1D5DB"/></bottom>'
        "<diagonal/></border>"
        "</borders>"
        '<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>'
        '<cellXfs count="12">'
        # 0: data cell
        '<xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0" applyBorder="1" applyAlignment="1"><alignment vertical="top" wrapText="1"/></xf>'
        # 1: table header
        '<xf numFmtId="0" fontId="1" fillId="2" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment vertical="center" wrapText="1"/></xf>'
        # 2: summary title
        '<xf numFmtId="0" fontId="1" fillId="2" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="center"/></xf>'
        # 3: summary subheader
        '<xf numFmtId="0" fontId="2" fillId="3" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment vertical="center"/></xf>'
        # 4: summary count
        '<xf numFmtId="0" fontId="2" fillId="0" borderId="1" xfId="0" applyFont="1" applyBorder="1" applyAlignment="1"><alignment horizontal="right" vertical="center"/></xf>'
        # 5: summary metric label
        '<xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0" applyBorder="1" applyAlignment="1"><alignment vertical="center"/></xf>'
        # 6: Normal
        '<xf numFmtId="0" fontId="2" fillId="4" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="top"/></xf>'
        # 7: Abnormal
        '<xf numFmtId="0" fontId="2" fillId="5" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="top"/></xf>'
        # 8: OK
        '<xf numFmtId="0" fontId="3" fillId="6" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="top"/></xf>'
        # 9: NG
        '<xf numFmtId="0" fontId="4" fillId="7" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="top"/></xf>'
        # 10: NA
        '<xf numFmtId="0" fontId="0" fillId="3" borderId="1" xfId="0" applyFill="1" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="top"/></xf>'
        # 11: ID bold
        '<xf numFmtId="0" fontId="2" fillId="0" borderId="1" xfId="0" applyFont="1" applyBorder="1" applyAlignment="1"><alignment vertical="top" wrapText="1"/></xf>'
        "</cellXfs>"
        "</styleSheet>"
    )


def write_human_xlsx(output_path: Path, sheets: list[dict[str, object]]) -> None:
    """Write a deterministic, zero-dependency 2-sheet OOXML .xlsx workbook."""
    output_path.parent.mkdir(parents=True, exist_ok=True)

    content_types_sheets = "".join(
        f'<Override PartName="/xl/worksheets/sheet{i}.xml" '
        'ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>'
        for i in range(1, len(sheets) + 1)
    )
    content_types = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
        '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
        '<Default Extension="xml" ContentType="application/xml"/>'
        '<Override PartName="/xl/workbook.xml" '
        'ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>'
        '<Override PartName="/xl/styles.xml" '
        'ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>'
        f"{content_types_sheets}"
        "</Types>"
    )
    root_rels = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" '
        'Target="xl/workbook.xml"/>'
        "</Relationships>"
    )
    wb_sheets = "".join(
        f'<sheet name="{xml_escape(str(s["name"]))}" sheetId="{i}" r:id="rId{i}"/>'
        for i, s in enumerate(sheets, start=1)
    )
    workbook = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" '
        'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">'
        "<calcPr fullCalcOnLoad=\"1\"/>"
        f"<sheets>{wb_sheets}</sheets>"
        "</workbook>"
    )
    wb_rels_items = "".join(
        f'<Relationship Id="rId{i}" '
        'Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" '
        f'Target="worksheets/sheet{i}.xml"/>'
        for i in range(1, len(sheets) + 1)
    ) + (
        f'<Relationship Id="rId{len(sheets) + 1}" '
        'Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" '
        'Target="styles.xml"/>'
    )
    wb_rels = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        f"{wb_rels_items}"
        "</Relationships>"
    )

    def put(zf: zipfile.ZipFile, arcname: str, data: str) -> None:
        info = zipfile.ZipInfo(arcname, date_time=FIXED_ZIP_TIME)
        info.compress_type = zipfile.ZIP_DEFLATED
        zf.writestr(info, data.encode("utf-8"))

    with zipfile.ZipFile(output_path, "w") as zf:
        put(zf, "[Content_Types].xml", content_types)
        put(zf, "_rels/.rels", root_rels)
        put(zf, "xl/workbook.xml", workbook)
        put(zf, "xl/_rels/workbook.xml.rels", wb_rels)
        put(zf, "xl/styles.xml", _build_styles_xml())
        for idx, sheet in enumerate(sheets, start=1):
            put(zf, f"xl/worksheets/sheet{idx}.xml", _build_sheet_xml(sheet))


def export_human_deliverables(
    tc_rows: list[dict[str, str]],
    st_rows: list[dict[str, str]],
    xlsx_path: Path = HUMAN_XLSX_PATH,
    exports_dir: Path = EXPORTS_DIR,
) -> list[Path]:
    sheets = build_human_sheet_models(tc_rows, st_rows)
    sheets[0]["csv_path"] = exports_dir / HUMAN_API_CSV_PATH.name
    sheets[1]["csv_path"] = exports_dir / HUMAN_SYSTEM_CSV_PATH.name
    write_human_xlsx(xlsx_path, sheets)
    written = [xlsx_path]
    for sheet in sheets:
        csv_out = sheet["csv_path"]
        assert isinstance(csv_out, Path)
        write_human_csv(csv_out, sheet)
        written.append(csv_out)
    return written


def create_styled_workbook():
    from openpyxl import Workbook
    from openpyxl.styles import Alignment, Font, PatternFill
    from openpyxl.utils import get_column_letter

    book = Workbook()
    book.remove(book.active)
    header_font = Font(bold=True, color="FFFFFF")
    header_fill = PatternFill("solid", fgColor="305496")
    wrap = Alignment(wrap_text=True, vertical="top")

    def add_sheet(title: str, header: list[str], body: list[list[object]], widths: list[int]) -> None:
        sheet = book.create_sheet(title)
        sheet.append(header)
        for cell in sheet[1]:
            cell.font = header_font
            cell.fill = header_fill
            cell.alignment = wrap
        for values in body:
            sheet.append(values)
        for row_cells in sheet.iter_rows(min_row=2):
            for cell in row_cells:
                cell.alignment = wrap
        for index, width in enumerate(widths, start=1):
            sheet.column_dimensions[get_column_letter(index)].width = width
        sheet.freeze_panes = "A2"

    return book, add_sheet


def build_unit_workbook(rows: list[dict[str, str]]) -> int:
    book, add_sheet = create_styled_workbook()
    by_domain: "OrderedDict[str, list[dict[str, str]]]" = OrderedDict()
    for row in sorted(rows, key=lambda r: r["domain"]):
        by_domain.setdefault(row["domain"], []).append(row)

    for domain, domain_rows in by_domain.items():
        add_sheet(
            domain,
            COLUMNS,
            [[r[c] for c in COLUMNS] for r in domain_rows],
            [WIDTHS[c] for c in COLUMNS],
        )

    tests_by_uc: dict[str, list[str]] = defaultdict(list)
    for row in rows:
        tests_by_uc[row["use_case_id"]].append(row["tc_id"])
    trace = []
    for uc in catalogue_use_cases():
        ids = tests_by_uc.get(uc, [])
        trace.append([uc, len(ids), ", ".join(ids)])
    add_sheet("Traceability", ["use_case_id", "test_count", "test_cases"], trace, [14, 12, 90])

    summary = []
    for domain, domain_rows in by_domain.items():
        counts = [sum(1 for r in domain_rows if r["level"] == level) for level in LEVELS]
        automated = sum(1 for r in domain_rows if r["automated_by"].strip())
        summary.append([domain, len(domain_rows), *counts, automated, len(domain_rows) - automated])
    totals = ["Total", len(rows)] + [sum(r[i] for r in summary) for i in range(2, 2 + len(LEVELS) + 2)]
    summary.append(totals)
    add_sheet(
        "Summary",
        ["domain", "total", *LEVELS, "automated", "not_automated"],
        summary,
        [10, 8, 8, 8, 8, 8, 11, 14],
    )

    book.properties.created = FIXED_TIME
    book.properties.modified = FIXED_TIME
    book.properties.creator = "build_test_cases.py"
    book.save(XLSX_PATH)
    print(f"Wrote {XLSX_PATH} with {len(rows)} test cases")
    return 0


def build_system_workbook(rows: list[dict[str, str]]) -> int:
    book, add_sheet = create_styled_workbook()
    by_pillar: "OrderedDict[str, list[dict[str, str]]]" = OrderedDict(
        (pillar, []) for pillar in PILLARS
    )
    for row in rows:
        by_pillar[row["pillar"]].append(row)

    for pillar, pillar_rows in by_pillar.items():
        add_sheet(
            pillar,
            SYSTEM_COLUMNS,
            [[r[c] for c in SYSTEM_COLUMNS] for r in pillar_rows],
            [SYSTEM_WIDTHS[c] for c in SYSTEM_COLUMNS],
        )

    tests_by_uc: dict[str, list[str]] = defaultdict(list)
    for row in rows:
        for uc in split_use_case_ids(row["use_case_ids"]):
            tests_by_uc[uc].append(row["st_id"])
    trace = []
    for uc in catalogue_use_cases():
        ids = tests_by_uc.get(uc, [])
        trace.append([uc, len(ids), ", ".join(ids)])
    add_sheet("Traceability", ["use_case_id", "test_count", "system_test_cases"], trace, [14, 12, 90])

    summary = []
    for pillar, pillar_rows in by_pillar.items():
        mode_counts = [
            sum(1 for r in pillar_rows if r["execution_mode"] == mode) for mode in EXECUTION_MODES
        ]
        prio_counts = [
            sum(1 for r in pillar_rows if r["priority"] == prio) for prio in PRIORITIES
        ]
        summary.append([pillar, len(pillar_rows), *mode_counts, *prio_counts])
    totals = ["Total", len(rows)] + [
        sum(r[i] for r in summary) for i in range(2, 2 + len(EXECUTION_MODES) + len(PRIORITIES))
    ]
    summary.append(totals)
    add_sheet(
        "Summary",
        ["pillar", "total", *EXECUTION_MODES, *PRIORITIES],
        summary,
        [10, 8, 17, 14, 6, 6, 6],
    )

    book.properties.created = FIXED_TIME_SYSTEM
    book.properties.modified = FIXED_TIME_SYSTEM
    book.properties.creator = "build_test_cases.py"
    book.save(SYSTEM_XLSX_PATH)
    print(f"Wrote {SYSTEM_XLSX_PATH} with {len(rows)} system test cases")
    return 0


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--human",
        action="store_true",
        help="Generate the 2-sheet human-readable GVRP_Test_Cases_Human.xlsx (API Test + System Test) and CSV exports (no openpyxl needed).",
    )
    parser.add_argument(
        "--system",
        action="store_true",
        help="Generate legacy GVRP_System_Test_Cases.xlsx from system-test-cases.csv (requires openpyxl).",
    )
    parser.add_argument(
        "--validate-only",
        action="store_true",
        help="Validate both test-cases.csv and system-test-cases.csv without requiring openpyxl.",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    tc_rows, st_rows = validate_all()

    if args.validate_only:
        print_validation_summary(tc_rows, st_rows)
        return 0

    if args.human:
        written = export_human_deliverables(tc_rows, st_rows)
        for path in written:
            print(f"Wrote {path}")
        return 0

    try:
        import openpyxl  # noqa: F401
    except ImportError:
        print(
            "openpyxl is not installed; use --human for the zero-dependency 2-sheet XLSX export "
            "or install openpyxl for legacy per-domain/pillar workbooks.",
            file=sys.stderr,
        )
        return 2

    if args.system:
        return build_system_workbook(st_rows)
    return build_unit_workbook(tc_rows)


if __name__ == "__main__":
    sys.exit(main())
