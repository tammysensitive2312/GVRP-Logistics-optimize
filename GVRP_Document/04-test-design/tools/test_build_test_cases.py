"""Unit tests for build_test_cases.py and the 2-sheet human-readable deliverable exporter."""
from __future__ import annotations

import csv
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import build_test_cases as btc  # noqa: E402

NS_MAIN = {"s": "http://schemas.openxmlformats.org/spreadsheetml/2006/main"}


class BuildTestCasesTest(unittest.TestCase):
    def test_validate_all_and_system_classifications(self) -> None:
        tc_rows, st_rows = btc.validate_all()
        self.assertEqual(len(tc_rows), 164)
        self.assertEqual(len(st_rows), 54)

        st_normal = sum(1 for r in st_rows if r["classification"] == "Normal")
        st_abnormal = sum(1 for r in st_rows if r["classification"] == "Abnormal")
        self.assertEqual(st_normal, 14)
        self.assertEqual(st_abnormal, 40)
        for row in st_rows:
            self.assertTrue(
                row["title"].startswith("Verify "),
                f"{row['st_id']} title should start with 'Verify ': {row['title']}",
            )

    def test_split_top_level_preserves_parentheses_and_braces(self) -> None:
        raw = "order=ST-ORD-001 (21.0330, 105.8400), payload={ids:[null], status:CANCELLED}"
        parts = btc.split_top_level(raw, ",")
        self.assertEqual(len(parts), 2)
        self.assertIn("(21.0330, 105.8400)", parts[0])
        self.assertIn("{ids:[null], status:CANCELLED}", parts[1])

    def test_human_xlsx_and_csv_export_structure(self) -> None:
        tc_rows, st_rows = btc.validate_all()
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            xlsx_out = tmp_dir / "human.xlsx"
            exports_dir = tmp_dir / "exports"
            written = btc.export_human_deliverables(
                tc_rows, st_rows, xlsx_path=xlsx_out, exports_dir=exports_dir
            )
            self.assertEqual(len(written), 3)
            self.assertTrue(xlsx_out.exists())

            with zipfile.ZipFile(xlsx_out, "r") as zf:
                names = set(zf.namelist())
                self.assertIn("xl/workbook.xml", names)
                self.assertIn("xl/worksheets/sheet1.xml", names)
                self.assertIn("xl/worksheets/sheet2.xml", names)

                for name in names:
                    if name.endswith(".xml") or name.endswith(".rels"):
                        ET.fromstring(zf.read(name))

                wb = ET.fromstring(zf.read("xl/workbook.xml"))
                sheet_names = [el.attrib["name"] for el in wb.findall(".//s:sheet", NS_MAIN)]
                self.assertEqual(sheet_names, ["API Test", "System Test"])

                for sheet_file, expected_count, expected_headers in (
                    ("xl/worksheets/sheet1.xml", 164, btc.HUMAN_API_HEADERS),
                    ("xl/worksheets/sheet2.xml", 54, btc.HUMAN_SYSTEM_HEADERS),
                ):
                    ws = ET.fromstring(zf.read(sheet_file))
                    cells = {
                        c.attrib["r"]: c for c in ws.findall(".//s:sheetData/s:row/s:c", NS_MAIN)
                    }
                    g1_text = cells["G1"].find("s:is/s:t", NS_MAIN).text
                    self.assertEqual(g1_text, "TEST SUMMARY")
                    self.assertEqual(cells["H3"].find("s:f", NS_MAIN).text, f"COUNTA(A11:A{10 + expected_count})")
                    self.assertEqual(cells["H3"].find("s:v", NS_MAIN).text, str(expected_count))
                    self.assertEqual(cells["H4"].find("s:f", NS_MAIN).text, f'COUNTIF(M11:M{10 + expected_count},"OK")')
                    self.assertEqual(cells["H7"].find("s:f", NS_MAIN).text, f'COUNTIF(H11:H{10 + expected_count},"Normal")')

                    row10 = [
                        cells[f"{btc._col_letter(i)}10"].find("s:is/s:t", NS_MAIN).text
                        for i in range(1, 14)
                    ]
                    self.assertEqual(row10, expected_headers)

                    for row_num in range(11, 11 + expected_count):
                        result_val = cells[f"M{row_num}"].find("s:is/s:t", NS_MAIN).text
                        self.assertIn(result_val, {"OK", "NG", "NA"})

            with (exports_dir / "GVRP_System_Test_Cases_Human.csv").open(
                encoding="utf-8", newline=""
            ) as handle:
                csv_rows = list(csv.reader(handle))
            self.assertEqual(csv_rows[0][6], "TEST SUMMARY")
            self.assertEqual(csv_rows[2][6:8], ["Total test cases", "54"])
            self.assertEqual(csv_rows[6][6:8], ["Normal", "14"])
            self.assertEqual(csv_rows[7][6:8], ["Abnormal", "40"])
            self.assertEqual(csv_rows[9], btc.HUMAN_SYSTEM_HEADERS)
            self.assertEqual(len(csv_rows), 10 + 54)
            self.assertEqual(csv_rows[10][0], "ST-E2E-001")


if __name__ == "__main__":
    unittest.main()
