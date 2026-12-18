#!/usr/bin/env python3
#
# Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
#
# This software may be modified and distributed under the terms
# of the MIT license. See the LICENSE file for details.
#

import importlib.util
import io
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path


SCRIPT = Path(__file__).resolve().parents[1] / "render_coverage_summary.py"
SPEC = importlib.util.spec_from_file_location("render_coverage_summary", SCRIPT)
renderer = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(renderer)


def jacoco_report(missed, covered):
    return (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<report name="module">'
        '<package name="com/pingidentity/example">'
        '<class name="com/pingidentity/example/Example" sourcefilename="Example.kt"/>'
        '<sourcefile name="Example.kt"/>'
        '<counter type="LINE" missed="1" covered="1"/>'
        '</package>'
        f'<counter type="INSTRUCTION" missed="{missed * 3}" covered="{covered * 3}"/>'
        f'<counter type="BRANCH" missed="{missed}" covered="{covered}"/>'
        f'<counter type="LINE" missed="{missed}" covered="{covered}"/>'
        '<counter type="COMPLEXITY" missed="0" covered="1"/>'
        '<counter type="METHOD" missed="0" covered="1"/>'
        '<counter type="CLASS" missed="0" covered="1"/>'
        '</report>'
    )


class CoverageSummaryTests(unittest.TestCase):
    def setUp(self):
        self.temporary_directory = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary_directory.name)

    def tearDown(self):
        self.temporary_directory.cleanup()

    def write_report(self, module, missed, covered, report_name=renderer.REPORT_NAME):
        report = (
            self.root
            / Path(*module.split("/"))
            / "build"
            / "coverage-report"
            / report_name
        )
        report.parent.mkdir(parents=True, exist_ok=True)
        report.write_text(jacoco_report(missed, covered), encoding="utf-8")
        return report

    def test_weighted_totals_module_names_and_expander(self):
        self.write_report("davinci", missed=25, covered=75)
        self.write_report("foundation/oidc", missed=0, covered=100)
        self.write_report("foundation/device/device-id", missed=50, covered=50)

        summary = renderer.build_summary(self.root)

        self.assertIn(
            "Overall line coverage: **75.0%** (225 / 300 executable lines)", summary
        )
        self.assertIn("| Davinci | 75.0% | 75 / 100 |", summary)
        self.assertIn("| DeviceId | 50.0% | 50 / 100 |", summary)
        self.assertIn("| Oidc | 100.0% | 100 / 100 |", summary)
        self.assertLess(summary.index("| Davinci"), summary.index("| DeviceId"))
        self.assertLess(summary.index("| DeviceId"), summary.index("| Oidc"))
        self.assertLess(summary.index("<details>"), summary.index("| Module |"))
        self.assertGreater(summary.index("</details>"), summary.index("| Oidc |"))
        self.assertIn("<summary>Expand for details</summary>", summary)
        self.assertIn("JVM unit and Robolectric tests", summary)
        self.assertIn("BrowserStack tests are not included", summary)

    def test_counts_use_commas(self):
        self.write_report("davinci", missed=596, covered=16126)

        summary = renderer.build_summary(self.root)

        self.assertIn("(16,126 / 16,722 executable lines)", summary)
        self.assertIn("| Davinci | 96.4% | 16,126 / 16,722 |", summary)

    def test_zero_line_module_is_not_counted_as_zero_coverage(self):
        self.write_report("davinci", missed=0, covered=1)
        self.write_report("foundation/logger", missed=0, covered=0)

        summary = renderer.build_summary(self.root)

        self.assertIn("| Logger | N/A | — |", summary)
        self.assertIn(
            "Overall line coverage: **100.0%** (1 / 1 executable lines)", summary
        )

    def test_empty_jacoco_document_is_na_not_a_rendering_failure(self):
        self.write_report("davinci", missed=0, covered=10)
        report = self.write_report("recognize", missed=0, covered=0)
        report.write_text(
            '<report name="recognize"><sessioninfo id="empty"/></report>',
            encoding="utf-8",
        )

        summary = renderer.build_summary(self.root, recognize_status="included")

        self.assertIn("| Recognize | N/A | — |", summary)
        self.assertIn("has no executable unit-test coverage report", summary)
        self.assertIn(
            "Overall line coverage: **100.0%** (10 / 10 executable lines)", summary
        )

    def test_excluded_recognize_is_na_and_explained(self):
        self.write_report("davinci", missed=0, covered=10)

        summary = renderer.build_summary(self.root, recognize_status="excluded")

        self.assertIn("| Recognize | N/A | — |", summary)
        self.assertIn("private registry credentials were unavailable", summary)
        self.assertIn(
            "Overall line coverage: **100.0%** (10 / 10 executable lines)", summary
        )

    def test_included_recognize_without_measurements_is_not_called_excluded(self):
        self.write_report("davinci", missed=0, covered=10)

        summary = renderer.build_summary(self.root, recognize_status="included")

        self.assertIn("| Recognize | N/A | — |", summary)
        self.assertIn("has no executable unit-test coverage report", summary)
        self.assertNotIn("credentials were unavailable", summary)

    def test_measured_recognize_contributes_to_totals(self):
        self.write_report("davinci", missed=0, covered=10)
        self.write_report("recognize", missed=10, covered=0)

        summary = renderer.build_summary(self.root, recognize_status="included")

        self.assertIn("| Recognize | 0.0% | 0 / 10 |", summary)
        self.assertIn(
            "Overall line coverage: **50.0%** (10 / 20 executable lines)", summary
        )
        self.assertNotIn("has no executable unit-test coverage report", summary)

    def test_combined_summary_and_validation(self):
        self.write_report("davinci", missed=25, covered=75)
        self.write_report("foundation/oidc", missed=0, covered=100)
        self.write_report(
            "davinci", missed=25, covered=75,
            report_name=renderer.COMBINED_REPORT_NAME,
        )
        self.write_report(
            "foundation/oidc", missed=0, covered=100,
            report_name=renderer.COMBINED_REPORT_NAME,
        )

        renderer.validate_combined_coverage(self.root)
        summary = renderer.build_summary(self.root, combined=True)

        self.assertIn("## Code coverage (unit + emulator)", summary)
        self.assertIn("87.5%", summary)
        self.assertIn("JVM unit, Robolectric, and emulator instrumented tests", summary)
        self.assertNotIn("Emulator instrumented tests and BrowserStack", summary)

    def test_combined_validation_rejects_lost_unit_coverage(self):
        self.write_report("davinci", missed=25, covered=75)
        self.write_report(
            "davinci", missed=50, covered=50,
            report_name=renderer.COMBINED_REPORT_NAME,
        )

        with self.assertRaisesRegex(ValueError, "combined covered lines 50 < unit 75"):
            renderer.validate_combined_coverage(self.root)

    def test_combined_validation_rejects_mismatched_executables(self):
        self.write_report("davinci", missed=0, covered=100)
        self.write_report(
            "davinci", missed=100, covered=100,
            report_name=renderer.COMBINED_REPORT_NAME,
        )

        with self.assertRaisesRegex(ValueError, "executable lines differ"):
            renderer.validate_combined_coverage(self.root)

    def test_combined_validation_accepts_new_measurement_for_empty_unit_report(self):
        self.write_report("recognize", missed=0, covered=0)
        self.write_report(
            "recognize", missed=5, covered=5,
            report_name=renderer.COMBINED_REPORT_NAME,
        )

        renderer.validate_combined_coverage(self.root)

    def test_combined_validation_rejects_missing_module_report(self):
        self.write_report("davinci", missed=0, covered=100)

        with self.assertRaisesRegex(ValueError, "Missing combined coverage report"):
            renderer.validate_combined_coverage(self.root)

    def test_metadata_controls_recognize_status(self):
        self.write_report("davinci", missed=0, covered=10)
        metadata = self.root / "coverage-metadata.json"
        metadata.write_text('{"recognize_status":"excluded"}', encoding="utf-8")
        output = io.StringIO()

        with redirect_stdout(output):
            result = renderer.main([str(self.root), "--metadata", str(metadata)])

        self.assertEqual(result, 0)
        self.assertIn("| Recognize | N/A | — |", output.getvalue())
        self.assertIn("credentials were unavailable", output.getvalue())

    def test_missing_metadata_keeps_older_artifacts_compatible(self):
        self.write_report("davinci", missed=0, covered=10)
        output = io.StringIO()

        with redirect_stdout(output):
            result = renderer.main([
                str(self.root),
                "--metadata",
                str(self.root / "missing-metadata.json"),
            ])

        self.assertEqual(result, 0)
        self.assertIn("100.0%", output.getvalue())
        self.assertNotIn("| Recognize |", output.getvalue())

    def test_invalid_metadata_renders_unavailable(self):
        self.write_report("davinci", missed=0, covered=10)
        metadata = self.root / "coverage-metadata.json"
        metadata.write_text('{"recognize_status":"perhaps"}', encoding="utf-8")
        output = io.StringIO()

        with redirect_stdout(output):
            result = renderer.main([str(self.root), "--metadata", str(metadata)])

        self.assertEqual(result, 1)
        self.assertIn("invalid recognize_status", output.getvalue())

    def test_non_xml_report_renders_unavailable_and_returns_failure(self):
        path = self.write_report("davinci", missed=0, covered=1)
        path.write_text("<report", encoding="utf-8")
        output = io.StringIO()

        with redirect_stdout(output):
            result = renderer.main([str(self.root)])

        self.assertEqual(result, 1)
        self.assertIn("Coverage summary unavailable", output.getvalue())

    def test_no_reports_renders_unavailable_and_returns_failure(self):
        output = io.StringIO()

        with redirect_stdout(output):
            result = renderer.main([str(self.root)])

        self.assertEqual(result, 1)
        self.assertIn("No testDebugUnitTest-test-coverage.xml", output.getvalue())

    def test_invalid_aggregate_counter_is_rejected(self):
        path = self.write_report("davinci", missed=0, covered=1)
        path.write_text('<report name="bad"><counter type="LINE"/></report>')

        with self.assertRaisesRegex(ValueError, "Invalid aggregate LINE counter"):
            renderer.build_summary(self.root)

    def test_all_zero_coverage_is_rejected(self):
        self.write_report("foundation/logger", missed=0, covered=0)

        with self.assertRaisesRegex(ValueError, "No executable Kotlin/Java"):
            renderer.build_summary(self.root)


if __name__ == "__main__":
    unittest.main()
