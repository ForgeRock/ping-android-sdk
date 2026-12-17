#!/usr/bin/env python3
#
# Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
#
# This software may be modified and distributed under the terms
# of the MIT license. See the LICENSE file for details.
#

"""Render per-module JaCoCo unit-test line coverage as a GitHub job summary."""

import argparse
import json
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


REPORT_NAME = "testDebugUnitTest-test-coverage.xml"
COMBINED_REPORT_NAME = "combinedDebugTest-test-coverage.xml"
RECOGNIZE_PATH = Path("recognize/build/coverage-report") / REPORT_NAME


def percentage(covered, executable):
    return f"{100.0 * covered / executable:.1f}%"


def display_name(path):
    """Use the final Gradle module directory, matching the iOS summary style."""
    return "".join(part.capitalize() for part in path.name.split("-"))


def read_line_coverage(report_path):
    """Read the report-level LINE counter without double-counting source lines."""
    root = ET.parse(report_path).getroot()
    if root.tag != "report":
        raise ValueError(f"Not a JaCoCo report: {report_path}")

    counters = [
        element
        for element in root
        if element.tag == "counter" and element.attrib.get("type") == "LINE"
    ]
    if not counters:
        # Modules with no tests/classes can produce a valid empty JaCoCo document containing
        # only <sessioninfo>. Treat that as unmeasured, not malformed or 0% coverage.
        if not any(child.tag in {"package", "counter"} for child in root):
            return 0, 0
        raise ValueError(f"Missing aggregate LINE counter: {report_path}")
    if len(counters) != 1:
        raise ValueError(f"Multiple aggregate LINE counters: {report_path}")

    try:
        missed = int(counters[0].attrib["missed"])
        covered = int(counters[0].attrib["covered"])
    except (KeyError, ValueError) as error:
        raise ValueError(f"Invalid aggregate LINE counter: {report_path}") from error
    if missed < 0 or covered < 0:
        raise ValueError(f"Negative aggregate LINE counter: {report_path}")
    return covered, missed + covered


def module_coverage(root, report_path, report_name=REPORT_NAME):
    """Return the display name and line totals for a canonical module report."""
    relative_path = report_path.relative_to(root)
    parts = relative_path.parts
    if len(parts) < 4 or parts[-3:] != ("build", "coverage-report", report_name):
        raise ValueError(f"Unexpected coverage report path: {relative_path}")

    module_path = Path(*parts[:-3])
    return display_name(module_path), read_line_coverage(report_path)


def validate_combined_coverage(root):
    """Reject incomplete or mismatched combined reports before presenting their numbers."""
    unit_reports = sorted(root.rglob(REPORT_NAME))
    if not unit_reports:
        raise ValueError(f"No {REPORT_NAME} reports available for combined validation")
    for unit_report in unit_reports:
        combined_report = unit_report.with_name(COMBINED_REPORT_NAME)
        if not combined_report.is_file():
            raise ValueError(f"Missing combined coverage report: {combined_report}")
        module = display_name(unit_report.parent.parent.parent)
        unit_covered, unit_executable = read_line_coverage(unit_report)
        combined_covered, combined_executable = read_line_coverage(combined_report)
        if combined_covered < unit_covered:
            raise ValueError(
                f"{module}: combined covered lines {combined_covered} < unit {unit_covered}"
            )
        # An empty unit report has no measured binary to compare. Emulator tests may legitimately
        # introduce that module's executable lines for the first time. Measured modules must match.
        if unit_executable != 0 and combined_executable != unit_executable:
            raise ValueError(
                f"{module}: executable lines differ between unit and combined reports "
                f"({unit_executable} != {combined_executable})"
            )


def build_summary(root, recognize_status="unknown", combined=False):
    """Return a Markdown summary for all module reports discovered under root."""
    root = Path(root)
    report_name = COMBINED_REPORT_NAME if combined else REPORT_NAME
    totals = {}
    for report_path in sorted(root.rglob(report_name)):
        module, coverage = module_coverage(root, report_path, report_name)
        if module in totals:
            raise ValueError(f"Multiple coverage reports found for module: {module}")
        totals[module] = coverage

    if not totals:
        raise ValueError(f"No {report_name} reports were generated")

    recognize_report = root / RECOGNIZE_PATH
    if recognize_status == "excluded" and not recognize_report.is_file():
        totals["Recognize"] = (0, 0)
    elif recognize_status == "included" and totals.get("Recognize", (0, 0))[1] == 0:
        totals["Recognize"] = (0, 0)

    covered = sum(module[0] for module in totals.values())
    executable = sum(module[1] for module in totals.values())
    if executable == 0:
        raise ValueError("No executable Kotlin/Java unit-test coverage was found")

    lines = [
        "## Code coverage (unit + emulator)" if combined else "## Code coverage",
        "",
        (
            f"Overall line coverage: **{percentage(covered, executable)}** "
            f"({covered:,} / {executable:,} executable lines)"
        ),
        "",
        "<details>",
        "<summary>Expand for details</summary>",
        "",
        "| Module | Coverage | Covered / executable lines |",
        "|---|---:|---:|",
    ]
    for module in sorted(totals, key=str.casefold):
        module_covered, module_executable = totals[module]
        if module_executable:
            module_percentage = percentage(module_covered, module_executable)
            counts = f"{module_covered:,} / {module_executable:,}"
        else:
            module_percentage = "N/A"
            counts = "—"
        lines.append(f"| {module} | {module_percentage} | {counts} |")

    lines.extend([
        "",
        "</details>",
        "",
        (
            "<sub>Line coverage from JVM unit, Robolectric, and emulator instrumented tests. "
            "BrowserStack tests are not included.</sub>"
            if combined
            else "<sub>Line coverage from JVM unit and Robolectric tests. Emulator "
            "instrumented tests and BrowserStack tests are not included.</sub>"
        ),
    ])
    if recognize_status == "excluded":
        lines.extend([
            "",
            (
                "_Recognize was excluded from this test build because its private "
                "registry credentials were unavailable; it is excluded from the totals._"
            ),
        ])
    elif recognize_status == "included" and totals.get("Recognize", (0, 0))[1] == 0:
        lines.extend([
            "",
            "_Recognize was included in this build but has no executable unit-test coverage report._",
        ])
    return "\n".join(lines) + "\n"


def read_recognize_status(metadata_file):
    """Read producer-supplied build metadata; older artifacts simply have no status."""
    if metadata_file is None or not metadata_file.is_file():
        return "unknown"
    with metadata_file.open(encoding="utf-8") as source:
        metadata = json.load(source)
    if not isinstance(metadata, dict):
        raise ValueError("Coverage metadata must be a JSON object")
    status = metadata.get("recognize_status")
    if status not in {"included", "excluded"}:
        raise ValueError("Coverage metadata has an invalid recognize_status")
    return status


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("coverage_root", nargs="?", type=Path, default=Path("."))
    parser.add_argument(
        "--recognize-status",
        choices=("included", "excluded", "unknown"),
        default="unknown",
        help="whether the optional Recognize module was part of the Gradle build",
    )
    parser.add_argument(
        "--metadata",
        type=Path,
        help="coverage-metadata.json from the coverage-report artifact",
    )
    parser.add_argument(
        "--combined",
        action="store_true",
        help="render and validate combined unit and emulator instrumented coverage",
    )
    args = parser.parse_args(argv)
    try:
        recognize_status = args.recognize_status
        if recognize_status == "unknown":
            recognize_status = read_recognize_status(args.metadata)
        if args.combined:
            validate_combined_coverage(args.coverage_root)
        sys.stdout.write(build_summary(args.coverage_root, recognize_status, args.combined))
    except (OSError, ValueError, ET.ParseError) as error:
        message = " ".join(str(error).splitlines())
        sys.stdout.write(f"## Code coverage\n\n_Coverage summary unavailable: {message}_\n")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
