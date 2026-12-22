#!/usr/bin/env python3
"""
Generate the AgriTrack Employee Android CI verification report and artifact bundle
from actual GitHub Actions execution outputs (never fabricating missing results).
"""

from __future__ import annotations

import datetime as dt
import hashlib
import os
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Dict, List, Optional, Tuple


SCRIPT_DIR = Path(__file__).resolve().parent
ANDROID_DIR = SCRIPT_DIR.parent
CI_REPORTS_DIR = ANDROID_DIR / "ci-reports"
BUNDLE_DIR = CI_REPORTS_DIR / "android-ci-verification"
RAW_LOGS_DIR = CI_REPORTS_DIR / "raw-logs"
METRICS_FILE = CI_REPORTS_DIR / "step-metrics.env"
RETRY_LOG_FILE = CI_REPORTS_DIR / "retry-diagnostics.log"

JUNIT_SRC_DIR = ANDROID_DIR / "app" / "build" / "test-results" / "testDebugUnitTest"
LINT_HTML_SRC = ANDROID_DIR / "app" / "build" / "reports" / "lint-results-debug.html"
LINT_XML_SRC = ANDROID_DIR / "app" / "build" / "reports" / "lint-results-debug.xml"
APK_SRC = ANDROID_DIR / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"

TRANSIENT_DEP_PATTERNS = [
    re.compile(r"\b429\b"),
    re.compile(r"Too Many Requests", re.IGNORECASE),
    re.compile(r"status code\s+50[234]\b", re.IGNORECASE),
    re.compile(r"Connection reset", re.IGNORECASE),
    re.compile(r"Read timed out", re.IGNORECASE),
    re.compile(r"Connect timed out", re.IGNORECASE),
    re.compile(r"UnknownHostException", re.IGNORECASE),
    re.compile(r"Could not resolve", re.IGNORECASE),
    re.compile(r"Could not get resource", re.IGNORECASE),
    re.compile(r"Could not HEAD", re.IGNORECASE),
    re.compile(r"Could not GET", re.IGNORECASE),
]

HTTP_429_PATTERN = re.compile(r"(?:\b429\b|Too Many Requests)", re.IGNORECASE)
URL_PATTERN = re.compile(r"https?://[^\s'\"<>)\]]+")
COORD_PATTERN = re.compile(r"\b[a-zA-Z0-9._-]+:[a-zA-Z0-9._-]+:[0-9][a-zA-Z0-9._+-]*\b")
KOTLIN_ERR_PATTERN = re.compile(r"(?:^|\s)(?:e:\s+.+|.+:\d+:\d+:\s*error:.+)", re.MULTILINE)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def read_text_safe(path: Path) -> str:
    if not path.is_file():
        return ""
    try:
        return path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return ""


def load_metrics() -> Dict[str, str]:
    metrics: Dict[str, str] = {}
    if not METRICS_FILE.is_file():
        return metrics
    for line in read_text_safe(METRICS_FILE).splitlines():
        line = line.strip()
        if not line or "=" not in line or line.startswith("#"):
            continue
        k, v = line.split("=", 1)
        metrics[k.strip()] = v.strip()
    return metrics


def run_cmd_capture(args: List[str], cwd: Optional[Path] = None) -> str:
    try:
        res = subprocess.run(
            args,
            cwd=str(cwd) if cwd else None,
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        out = (res.stdout or "") + (("\n" + res.stderr) if res.stderr else "")
        return out.strip()
    except Exception:
        return ""


def discover_test_sources() -> Tuple[int, int, List[Tuple[str, int]]]:
    test_root = ANDROID_DIR / "app" / "src" / "test"
    if not test_root.is_dir():
        return 0, 0, []
    per_file: List[Tuple[str, int]] = []
    total_methods = 0
    annotation_re = re.compile(r"^\s*@Test(?:\b|\()")
    for file_path in sorted(test_root.rglob("*.kt")):
        count = sum(1 for line in read_text_safe(file_path).splitlines() if annotation_re.match(line))
        if count > 0:
            per_file.append((str(file_path.relative_to(ANDROID_DIR)), count))
            total_methods += count
    return len(per_file), total_methods, per_file


def parse_junit_xml(junit_files: List[Path]) -> Dict[str, object]:
    classes = 0
    tests = 0
    failures = 0
    errors = 0
    skipped = 0
    duration_sec = 0.0
    failed_cases: List[Dict[str, str]] = []

    for xml_path in sorted(junit_files):
        try:
            tree = ET.parse(xml_path)
            root = tree.getroot()
        except ET.ParseError:
            continue

        suites = [root] if root.tag == "testsuite" else list(root.findall(".//testsuite"))
        for suite in suites:
            classes += 1
            tests += int(suite.attrib.get("tests", "0") or 0)
            failures += int(suite.attrib.get("failures", "0") or 0)
            errors += int(suite.attrib.get("errors", "0") or 0)
            skipped += int(suite.attrib.get("skipped", "0") or 0)
            try:
                duration_sec += float(suite.attrib.get("time", "0") or 0.0)
            except ValueError:
                pass

            for tc in suite.findall("testcase"):
                fail_el = tc.find("failure")
                err_el = tc.find("error")
                problem = fail_el if fail_el is not None else err_el
                if problem is not None:
                    trace = (problem.text or "").strip()
                    excerpt = "\n".join(trace.splitlines()[:18]) if trace else "(no stack trace text)"
                    failed_cases.append(
                        {
                            "class": tc.attrib.get("classname", suite.attrib.get("name", "unknown")),
                            "method": tc.attrib.get("name", "unknown"),
                            "kind": "error" if err_el is not None and fail_el is None else "failure",
                            "type": problem.attrib.get("type", ""),
                            "message": (problem.attrib.get("message", "") or "").strip(),
                            "trace_excerpt": excerpt,
                            "xml_file": xml_path.name,
                        }
                    )

    passed = max(0, tests - failures - errors - skipped)
    return {
        "has_xml": len(junit_files) > 0,
        "xml_count": len(junit_files),
        "classes": classes,
        "tests": tests,
        "passed": passed,
        "failures": failures,
        "errors": errors,
        "skipped": skipped,
        "duration_sec": duration_sec,
        "failed_cases": failed_cases,
    }


def parse_lint_xml(lint_xml: Path) -> Dict[str, object]:
    if not lint_xml.is_file():
        return {"has_xml": False}
    try:
        tree = ET.parse(lint_xml)
        root = tree.getroot()
    except ET.ParseError:
        return {"has_xml": False, "parse_error": True}

    counts = {"Error": 0, "Fatal": 0, "Warning": 0, "Information": 0}
    findings: List[Dict[str, str]] = []

    for issue in root.findall("issue"):
        severity = issue.attrib.get("severity", "Warning")
        if severity in counts:
            counts[severity] += 1
        else:
            counts["Warning"] += 1
        loc = issue.find("location")
        file_str = loc.attrib.get("file", "") if loc is not None else ""
        line_str = loc.attrib.get("line", "") if loc is not None else ""
        col_str = loc.attrib.get("column", "") if loc is not None else ""
        if file_str.startswith(str(ANDROID_DIR)):
            file_str = str(Path(file_str).relative_to(ANDROID_DIR))
        findings.append(
            {
                "severity": severity,
                "id": issue.attrib.get("id", ""),
                "message": (issue.attrib.get("message", "") or "").strip().replace("\n", " "),
                "file": file_str,
                "line": line_str,
                "column": col_str,
            }
        )

    return {
        "has_xml": True,
        "errors": counts["Error"] + counts["Fatal"],
        "warnings": counts["Warning"],
        "info": counts["Information"],
        "findings": findings,
    }


def extract_compiler_diagnostics(log_text: str) -> List[str]:
    if not log_text:
        return []
    lines = []
    seen = set()
    for line in log_text.splitlines():
        s = line.strip()
        if (
            s.startswith("e: ")
            or re.search(r"\.kt:\d+:\d+:", s)
            or s.startswith("> Task :app:compile")
            or s.startswith("> Task :app:ksp")
            or "Execution failed for task" in s
            or s.startswith("Caused by:")
        ):
            if s not in seen:
                seen.add(s)
                lines.append(s)
        if len(lines) >= 80:
            break
    return lines


def analyze_dependency_diagnostics(logs: Dict[str, str], retry_log: str) -> Dict[str, object]:
    combined = "\n".join(logs.values())
    has_429 = bool(HTTP_429_PATTERN.search(combined))
    dep_lines: List[str] = []
    urls: List[str] = []
    coords: List[str] = []
    seen_lines = set()
    seen_urls = set()
    seen_coords = set()

    for line in combined.splitlines():
        if any(p.search(line) for p in TRANSIENT_DEP_PATTERNS):
            s = line.strip()
            if s and s not in seen_lines and len(dep_lines) < 100:
                seen_lines.add(s)
                dep_lines.append(s)
            for u in URL_PATTERN.findall(s):
                if u not in seen_urls and ("maven" in u or "google" in u or "repo" in u or "gradle" in u):
                    seen_urls.add(u)
                    urls.append(u)
            for c in COORD_PATTERN.findall(s):
                if not c.startswith(("http:", "https:")) and c not in seen_coords:
                    seen_coords.add(c)
                    coords.append(c)

    has_dep_failure = any(
        k in combined
        for k in (
            "Could not resolve all files",
            "Could not resolve all dependencies",
            "Could not get resource",
            "Could not HEAD",
            "Could not GET",
            "Could not find ",
            "Received status code 429",
            "Too Many Requests",
        )
    )
    return {
        "has_429": has_429,
        "has_dep_failure": has_dep_failure,
        "lines": dep_lines,
        "urls": urls[:50],
        "coords": coords[:50],
        "retry_log": retry_log.strip(),
    }


def run_contract_checks() -> List[Tuple[str, str, str]]:
    checks: List[Tuple[str, str, str]] = []

    db_file = ANDROID_DIR / "app/src/main/java/com/agritrack/field/data/local/AgriTrackDatabase.kt"
    db_text = read_text_safe(db_file)
    if not db_text:
        checks.append(("Room schema version 5", "NOT VERIFIED", "AgriTrackDatabase.kt not found"))
        checks.append(("Existing database migrations (1→2 through 4→5)", "NOT VERIFIED", "AgriTrackDatabase.kt not found"))
    else:
        v5 = bool(re.search(r"\bversion\s*=\s*5\b", db_text))
        checks.append(("Room schema version 5", "PASS" if v5 else "FAIL", "AgriTrackDatabase.kt `version = 5`"))
        migs_ok = all(
            f"MIGRATION_{a}_{b}" in db_text for a, b in ((1, 2), (2, 3), (3, 4), (4, 5))
        ) and ".addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)" in db_text
        checks.append(
            (
                "Existing database migrations (1→2 through 4→5)",
                "PASS" if migs_ok else "FAIL",
                "Checked MIGRATION_1_2..MIGRATION_4_5 registration",
            )
        )

    main_src_dir = ANDROID_DIR / "app/src/main"
    if not main_src_dir.is_dir():
        checks.append(("No destructive migration fallback", "NOT VERIFIED", "app/src/main missing"))
        checks.append(("No unintended DELETE FROM queries", "NOT VERIFIED", "app/src/main missing"))
    else:
        destructive_hits: List[str] = []
        delete_hits: List[str] = []
        process_hits: List[str] = []
        for p in main_src_dir.rglob("*"):
            if not p.is_file() or p.suffix not in (".kt", ".java", ".xml"):
                continue
            txt = read_text_safe(p)
            rel = str(p.relative_to(ANDROID_DIR))
            if "fallbackToDestructiveMigration" in txt:
                destructive_hits.append(rel)
            if re.search(r"\bDELETE\s+FROM\b", txt, re.IGNORECASE):
                delete_hits.append(rel)
            if p.suffix == ".xml" and "android:process" in txt:
                process_hits.append(rel)
        checks.append(
            (
                "No destructive migration fallback",
                "PASS" if not destructive_hits else "FAIL",
                "0 matches" if not destructive_hits else ", ".join(destructive_hits),
            )
        )
        checks.append(
            (
                "No unintended DELETE FROM queries",
                "PASS" if not delete_hits else "FAIL",
                "0 matches" if not delete_hits else ", ".join(delete_hits),
            )
        )

    worker_file = ANDROID_DIR / "app/src/main/java/com/agritrack/field/sync/SyncWorker.kt"
    worker_text = read_text_safe(worker_file)
    if not worker_text:
        checks.append(("GPS batch size = 100", "NOT VERIFIED", "SyncWorker.kt not found"))
        checks.append(("Retry/cooldown & refresh-429 protections", "NOT VERIFIED", "SyncWorker.kt not found"))
    else:
        batch_ok = bool(re.search(r"const\s+val\s+BATCH_SIZE\s*=\s*100\b", worker_text))
        checks.append(("GPS batch size = 100", "PASS" if batch_ok else "FAIL", "SyncWorker.kt `BATCH_SIZE = 100`"))
        retry_ok = (
            "recordRefreshRateLimitIfCurrent" in worker_text
            and "recoverConfigurationQueueAndResetCategory" in worker_text
            and "RetryFailureCategory" in worker_text
        )
        checks.append(
            (
                "Retry, cooldown, and refresh-429 protections",
                "PASS" if retry_ok else "FAIL",
                "Verified recordRefreshRateLimitIfCurrent, recoverConfigurationQueueAndResetCategory, RetryFailureCategory",
            )
        )

    gradle_file = ANDROID_DIR / "app/build.gradle.kts"
    gradle_text = read_text_safe(gradle_file)
    if not gradle_text:
        checks.append(("Partial ACK disabled by default", "NOT VERIFIED", "app/build.gradle.kts not found"))
    else:
        p1 = "AGRITRACK_ENABLE_PARTIAL_ACK_V1" in gradle_text
        p2 = "AGRITRACK_BACKEND_PARTIAL_ACK_VERIFIED" in gradle_text
        defaults_false = len(re.findall(r"\?:\s*false", gradle_text)) >= 2
        checks.append(
            (
                "Partial ACK remains disabled by default",
                "PASS" if (p1 and p2 and defaults_false) else "FAIL",
                "Checked ENABLE_PARTIAL_ACK_V1 and BACKEND_PARTIAL_ACK_VERIFIED default false",
            )
        )

    api_file = ANDROID_DIR / "app/src/main/java/com/agritrack/field/data/remote/SyncApiService.kt"
    api_text = read_text_safe(api_file)
    validator_text = read_text_safe(ANDROID_DIR / "app/src/main/java/com/agritrack/field/sync/BatchAckValidator.kt")
    if not api_text:
        checks.append(("Existing API endpoint paths", "NOT VERIFIED", "SyncApiService.kt not found"))
        checks.append(("GPS latitude and longitude fields", "NOT VERIFIED", "SyncApiService.kt not found"))
        checks.append(("acceptedIds and duplicateIds handling", "NOT VERIFIED", "SyncApiService.kt not found"))
    else:
        expected_endpoints = [
            "api/auth/session-token",
            "api/auth/refresh",
            "api/auth/logout",
            "api/sessions/start",
            "api/sessions/stop",
            "api/sync/batch",
        ]
        missing_ep = [ep for ep in expected_endpoints if f'"{ep}"' not in api_text]
        checks.append(
            (
                "Existing API endpoint paths",
                "PASS" if not missing_ep else "FAIL",
                "All 6 endpoints present" if not missing_ep else f"Missing: {', '.join(missing_ep)}",
            )
        )
        gps_ok = '@SerializedName("latitude")' in api_text and '@SerializedName("longitude")' in api_text
        checks.append(
            (
                "GPS latitude and longitude fields",
                "PASS" if gps_ok else "FAIL",
                "Checked @SerializedName(\"latitude\") and @SerializedName(\"longitude\")",
            )
        )
        ack_ok = (
            '@SerializedName("acceptedIds")' in api_text
            and '@SerializedName("duplicateIds")' in api_text
            and "ack.acceptedIds" in validator_text
            and "ack.duplicateIds" in validator_text
        )
        checks.append(
            (
                "acceptedIds and duplicateIds response handling",
                "PASS" if ack_ok else "FAIL",
                "Checked SyncApiService.kt DTO and BatchAckValidator.kt",
            )
        )

    coord_text = read_text_safe(ANDROID_DIR / "app/src/main/java/com/agritrack/field/sync/SyncCoordinator.kt")
    auth_text = read_text_safe(ANDROID_DIR / "app/src/main/java/com/agritrack/field/data/local/SecureAuthStore.kt")
    cooldown_text = read_text_safe(ANDROID_DIR / "app/src/main/java/com/agritrack/field/sync/SyncCooldownStore.kt")
    if not coord_text or not cooldown_text:
        checks.append(("Authentication and session protections", "NOT VERIFIED", "SyncCoordinator.kt or SyncCooldownStore.kt missing"))
    else:
        auth_ok = (
            "withAuthStateLock" in coord_text
            and "bumpSessionGeneration" in coord_text
            and "saturatingIncrement" in cooldown_text
            and bool(auth_text)
        )
        checks.append(
            (
                "Authentication, session generation, and saturating counters",
                "PASS" if auth_ok else "FAIL",
                "Checked withAuthStateLock, bumpSessionGeneration, saturatingIncrement, SecureAuthStore.kt",
            )
        )

    return checks


def determine_decision(
    metrics: Dict[str, str],
    outcomes: Dict[str, str],
    junit_info: Dict[str, object],
    dep_info: Dict[str, object],
    apk_exists: bool,
) -> Tuple[str, str]:
    setup_out = outcomes.get("setup", "")
    compile_out = outcomes.get("compile", "")
    test_out = outcomes.get("test", "")
    lint_out = outcomes.get("lint", "")
    apk_out = outcomes.get("apk", "")

    has_dep_fail = bool(dep_info.get("has_dep_failure")) or bool(dep_info.get("has_429"))
    junit_failed_total = int(junit_info.get("failures", 0)) + int(junit_info.get("errors", 0))
    junit_tests = int(junit_info.get("tests", 0))

    if setup_out == "failure":
        return (
            "BLOCKED — DEPENDENCY RESOLUTION OR CI INFRASTRUCTURE",
            "Environment setup (JDK 17, Android SDK 35, or Gradle wrapper bootstrap) failed before verification tasks completed.",
        )

    if compile_out == "failure":
        if has_dep_fail:
            return (
                "BLOCKED — DEPENDENCY RESOLUTION OR CI INFRASTRUCTURE",
                "`:app:compileDebugKotlin` failed due to dependency resolution / network error (see §7).",
            )
        return (
            "FAIL — SOURCE COMPILATION OR TEST FAILURE",
            "`:app:compileDebugKotlin` failed with a Kotlin/KSP compilation error (see §3).",
        )

    if test_out == "failure":
        if junit_failed_total > 0:
            return (
                "FAIL — SOURCE COMPILATION OR TEST FAILURE",
                f"`:app:testDebugUnitTest` executed {junit_tests} tests and reported {junit_failed_total} failure(s)/error(s) (see §4).",
            )
        if has_dep_fail:
            reason = (
                "`:app:testDebugUnitTest` was blocked by Maven Central HTTP 429 rate limiting / dependency resolution failure before tests executed (see §7)."
                if dep_info.get("has_429")
                else "`:app:testDebugUnitTest` was blocked by a dependency-resolution or network failure before tests executed (see §7)."
            )
            return ("BLOCKED — DEPENDENCY RESOLUTION OR CI INFRASTRUCTURE", reason)
        return (
            "FAIL — SOURCE COMPILATION OR TEST FAILURE",
            "`:app:testDebugUnitTest` failed with a non-dependency compilation, runtime, or test-execution error (see §4).",
        )

    if lint_out == "failure":
        if has_dep_fail:
            return (
                "BLOCKED — DEPENDENCY RESOLUTION OR CI INFRASTRUCTURE",
                "`:app:lintDebug` failed due to dependency resolution / network error (see §7).",
            )
        return (
            "FAIL — SOURCE COMPILATION OR TEST FAILURE",
            "`:app:lintDebug` reported blocking lint errors or failed execution (see §5).",
        )

    if apk_out == "failure":
        if has_dep_fail:
            return (
                "BLOCKED — DEPENDENCY RESOLUTION OR CI INFRASTRUCTURE",
                "`:app:assembleDebug` failed due to dependency resolution / network error (see §7).",
            )
        return (
            "FAIL — SOURCE COMPILATION OR TEST FAILURE",
            "`:app:assembleDebug` failed during build/packaging (see §6).",
        )

    if (
        compile_out == "success"
        and test_out == "success"
        and lint_out == "success"
        and apk_out == "success"
        and junit_tests > 0
        and junit_failed_total == 0
        and apk_exists
    ):
        return (
            "PASS — ALL REQUIRED ANDROID CI CHECKS PASSED",
            f"Kotlin compilation succeeded, {junit_tests} unit tests executed with 0 failures/errors ({junit_info.get('skipped', 0)} skipped), lint succeeded, and the Debug APK was built and checksummed.",
        )

    return (
        "INCOMPLETE — REQUIRED VERIFICATION STEPS NOT EXECUTED",
        f"Not all required steps completed cleanly (compile={compile_out or 'unknown'}, test={test_out or 'unknown'}, lint={lint_out or 'unknown'}, apk={apk_out or 'unknown'}, junit_tests={junit_tests}, apk_exists={apk_exists}).",
    )


def main() -> int:
    now_utc = dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    metrics = load_metrics()

    outcomes = {
        "setup": os.environ.get("STEP_SETUP_OUTCOME", "unknown"),
        "compile": os.environ.get("STEP_COMPILE_OUTCOME", "unknown"),
        "test": os.environ.get("STEP_TEST_OUTCOME", "unknown"),
        "lint": os.environ.get("STEP_LINT_OUTCOME", "unknown"),
        "apk": os.environ.get("STEP_APK_OUTCOME", "unknown"),
    }

    # Prepare clean bundle directory (only real files copied).
    if BUNDLE_DIR.exists():
        shutil.rmtree(BUNDLE_DIR)
    for sub in ("junit", "lint", "build", "diagnostics", "checksums"):
        (BUNDLE_DIR / sub).mkdir(parents=True, exist_ok=True)

    # Copy actual JUnit XML files (if any exist).
    junit_files: List[Path] = []
    if JUNIT_SRC_DIR.is_dir():
        for src in sorted(JUNIT_SRC_DIR.glob("TEST-*.xml")):
            dst = BUNDLE_DIR / "junit" / src.name
            shutil.copy2(src, dst)
            junit_files.append(dst)

    # Copy actual Lint reports (if any exist).
    copied_lint: List[str] = []
    for src in (LINT_HTML_SRC, LINT_XML_SRC):
        if src.is_file():
            dst = BUNDLE_DIR / "lint" / src.name
            shutil.copy2(src, dst)
            copied_lint.append(f"lint/{src.name}")

    # Load raw logs.
    logs = {
        "compile": read_text_safe(RAW_LOGS_DIR / "compileDebugKotlin.log"),
        "test": read_text_safe(RAW_LOGS_DIR / "testDebugUnitTest.log"),
        "lint": read_text_safe(RAW_LOGS_DIR / "lintDebug.log"),
        "apk": read_text_safe(RAW_LOGS_DIR / "assembleDebug.log"),
    }
    retry_log = read_text_safe(RETRY_LOG_FILE)

    # Parse actual outputs.
    disc_classes, disc_methods, disc_per_file = discover_test_sources()
    junit_info = parse_junit_xml(junit_files)
    lint_info = parse_lint_xml(LINT_XML_SRC)
    dep_info = analyze_dependency_diagnostics(logs, retry_log)
    contract_checks = run_contract_checks()

    # APK verification (only report verified metadata when file truly exists).
    apk_exists = APK_SRC.is_file()
    apk_size = APK_SRC.stat().st_size if apk_exists else 0
    apk_sha256 = sha256_file(APK_SRC) if apk_exists else ""
    apk_meta_path = BUNDLE_DIR / "build" / "apk-build-metadata.txt"
    if apk_exists:
        apk_meta_text = "\n".join(
            [
                "status=GENERATED",
                "relative_path=employee-android/app/build/outputs/apk/debug/app-debug.apk",
                f"size_bytes={apk_size}",
                f"sha256={apk_sha256}",
                f"exit_code={metrics.get('APK_EXIT_CODE', 'unknown')}",
                f"duration_seconds={metrics.get('APK_DURATION_SEC', 'unknown')}",
                f"verified_at_utc={now_utc}",
            ]
        ) + "\n"
    else:
        apk_meta_text = "\n".join(
            [
                "status=NOT_GENERATED",
                "expected_path=employee-android/app/build/outputs/apk/debug/app-debug.apk",
                f"step_outcome={outcomes['apk']}",
                f"exit_code={metrics.get('APK_EXIT_CODE', 'not_run')}",
                f"duration_seconds={metrics.get('APK_DURATION_SEC', 'not_run')}",
                f"verified_at_utc={now_utc}",
            ]
        ) + "\n"
    apk_meta_path.write_text(apk_meta_text, encoding="utf-8")

    # Environment info diagnostic file.
    env_info_src = RAW_LOGS_DIR / "environment-info.txt"
    env_info_dst = BUNDLE_DIR / "diagnostics" / "environment-info.txt"
    if env_info_src.is_file():
        shutil.copy2(env_info_src, env_info_dst)
    else:
        env_info_dst.write_text(
            f"Captured at: {now_utc}\n"
            f"Runner OS: {os.environ.get('RUNNER_OS', 'unknown')}\n"
            f"Runner Arch: {os.environ.get('RUNNER_ARCH', 'unknown')}\n"
            "Note: environment-info.txt was not pre-populated by the setup step.\n",
            encoding="utf-8",
        )

    # Dependency resolution diagnostics file.
    dep_diag_lines = [
        f"Generated at (UTC): {now_utc}",
        f"HTTP 429 detected: {'YES' if dep_info['has_429'] else 'NO'}",
        f"Dependency resolution failure detected: {'YES' if dep_info['has_dep_failure'] else 'NO'}",
        "",
        "=== Failed / Suspected Coordinates ===",
        *(dep_info["coords"] or ["(none detected)"]),
        "",
        "=== Referenced Repository URLs ===",
        *(dep_info["urls"] or ["(none detected)"]),
        "",
        "=== Retry Attempts Log ===",
        dep_info["retry_log"] if dep_info["retry_log"] else "(no retries attempted)",
        "",
        "=== Relevant Gradle Log Lines ===",
        *(dep_info["lines"] or ["(none detected)"]),
        "",
    ]
    (BUNDLE_DIR / "diagnostics" / "dependency-resolution-diagnostics.txt").write_text(
        "\n".join(dep_diag_lines), encoding="utf-8"
    )

    # Git metadata (best effort, read-only).
    repo_root = ANDROID_DIR.parent
    commit_sha = os.environ.get("GITHUB_SHA") or run_cmd_capture(["git", "rev-parse", "HEAD"], cwd=repo_root) or "unavailable"
    commit_ts = run_cmd_capture(["git", "show", "-s", "--format=%cI", "HEAD"], cwd=repo_root) or "unavailable"
    modified_files_raw = run_cmd_capture(["git", "diff-tree", "--no-commit-id", "--name-status", "-r", "HEAD"], cwd=repo_root)

    decision, decision_reason = determine_decision(metrics, outcomes, junit_info, dep_info, apk_exists)

    # Build Markdown report.
    run_id = os.environ.get("GITHUB_RUN_ID", "unavailable")
    run_attempt = os.environ.get("GITHUB_RUN_ATTEMPT", "unavailable")
    job_key = os.environ.get("GITHUB_JOB", "unavailable")
    workflow_name = os.environ.get("GITHUB_WORKFLOW", "Employee Android CI")
    branch_name = os.environ.get("GITHUB_REF_NAME", os.environ.get("GITHUB_REF", "unavailable"))
    server_url = os.environ.get("GITHUB_SERVER_URL", "https://github.com")
    repository = os.environ.get("GITHUB_REPOSITORY", "unavailable")
    run_url = f"{server_url}/{repository}/actions/runs/{run_id}" if repository != "unavailable" and run_id != "unavailable" else "unavailable"

    jdk_ver = metrics.get("JDK_VERSION", "unavailable")
    gradle_ver = metrics.get("GRADLE_VERSION", "unavailable")
    sdk_info = metrics.get("ANDROID_SDK_INFO", "platforms;android-35 / build-tools;35.0.0 (configured)")
    runner_os = os.environ.get("RUNNER_OS", "unavailable")
    runner_arch = os.environ.get("RUNNER_ARCH", "unavailable")

    compile_diags = extract_compiler_diagnostics(logs["compile"])
    test_diags = extract_compiler_diagnostics(logs["test"]) if outcomes["test"] == "failure" and not junit_info["failed_cases"] else []

    md: List[str] = [
        "# AgriTrack — Employee Android CI Verification Report",
        "",
        "## 1. Execution Identity",
        "",
        "| Field | Value |",
        "|---|---|",
        "| Project | AgriTrack Employee Android (`employee-android/`) |",
        f"| Workflow | `{workflow_name}` |",
        f"| Workflow Run ID | `{run_id}` (attempt `{run_attempt}`) |",
        f"| GitHub Job Key | `{job_key}` *(numeric job ID not exposed without `actions: read`)* |",
        f"| Run URL | {run_url} |",
        f"| Branch | `{branch_name}` |",
        f"| Commit SHA | `{commit_sha}` |",
        f"| Commit Timestamp | `{commit_ts}` |",
        f"| Runner OS / Arch | `{runner_os}` / `{runner_arch}` |",
        f"| JDK Version | `{jdk_ver}` |",
        f"| Android SDK | `{sdk_info}` |",
        f"| Gradle Version | `{gradle_ver}` |",
        f"| Report Generated (UTC) | `{now_utc}` |",
        "",
        "## 2. Overall Verification Decision",
        "",
        f"**`{decision}`**",
        "",
        decision_reason,
        "",
        "## 3. Kotlin Compilation Results",
        "",
        f"- **Command:** `{metrics.get('COMPILE_CMD', './gradlew :app:compileDebugKotlin --no-daemon --stacktrace')}`",
        f"- **Step Outcome:** `{outcomes['compile']}`",
        f"- **Exit Code:** `{metrics.get('COMPILE_EXIT_CODE', 'not_run')}`",
        f"- **Duration:** `{metrics.get('COMPILE_DURATION_SEC', 'not_run')}` s",
        f"- **Start / End (UTC):** `{metrics.get('COMPILE_START_UTC', 'n/a')}` → `{metrics.get('COMPILE_END_UTC', 'n/a')}`",
        "",
    ]
    if compile_diags:
        md.append("Relevant compiler / Gradle diagnostics:")
        md.append("```text")
        md.extend(compile_diags[:40])
        md.append("```")
    else:
        md.append("No compiler errors recorded in `:app:compileDebugKotlin` output.")

    md.extend(
        [
            "",
            "## 4. Unit Test Results",
            "",
            f"- **Command:** `{metrics.get('TEST_CMD', './gradlew :app:testDebugUnitTest --no-daemon --stacktrace')}`",
            f"- **Step Outcome:** `{outcomes['test']}`",
            f"- **Exit Code:** `{metrics.get('TEST_EXIT_CODE', 'not_run')}`",
            f"- **Attempts:** `{metrics.get('TEST_ATTEMPTS', '0')}`",
            f"- **Duration:** `{metrics.get('TEST_DURATION_SEC', 'not_run')}` s",
            f"- **Start / End (UTC):** `{metrics.get('TEST_START_UTC', 'n/a')}` → `{metrics.get('TEST_END_UTC', 'n/a')}`",
            f"- **Static `@Test` source inventory *(NOT execution proof)*:** `{disc_methods}` methods across `{disc_classes}` files",
            f"- **JUnit XML report files found:** `{junit_info['xml_count']}` (bundled under `junit/` when present)",
            "",
        ]
    )

    if junit_info["has_xml"]:
        md.extend(
            [
                "| Metric | Count |",
                "|---|---:|",
                f"| Test classes executed | {junit_info['classes']} |",
                f"| Test methods executed | {junit_info['tests']} |",
                f"| Passed | {junit_info['passed']} |",
                f"| Failed (assertions) | {junit_info['failures']} |",
                f"| Errors (unexpected exceptions) | {junit_info['errors']} |",
                f"| Skipped | {junit_info['skipped']} |",
                f"| JUnit reported duration (s) | {junit_info['duration_sec']:.3f} |",
                "",
            ]
        )
        failed_cases = junit_info["failed_cases"]
        if failed_cases:
            md.append("### Failed Tests")
            md.append("")
            for fc in failed_cases:
                md.extend(
                    [
                        f"- **`{fc['class']}` > `{fc['method']}`** ({fc['kind']}, `{fc['type']}` — `{fc['xml_file']}`)",
                        f"  - Message: `{fc['message'] or '(none)'}`",
                        "  ```text",
                        *[f"  {ln}" for ln in fc["trace_excerpt"].splitlines()],
                        "  ```",
                    ]
                )
        else:
            md.append("No failed test cases recorded in JUnit XML.")
    else:
        md.append("**No JUnit XML reports were produced.** Unit tests did **not** execute to completion.")
        if dep_info["has_429"]:
            md.append("Cause classification: **`BLOCKED — DEPENDENCY RESOLUTION`** (Maven Central HTTP 429; see §7).")
        elif test_diags:
            md.extend(["", "Relevant failure lines from `:app:testDebugUnitTest`:", "```text", *test_diags[:40], "```"])

    md.extend(["", "## 5. Lint Results", ""])
    md.extend(
        [
            f"- **Command:** `{metrics.get('LINT_CMD', './gradlew :app:lintDebug --no-daemon --stacktrace')}`",
            f"- **Step Outcome:** `{outcomes['lint']}`",
            f"- **Exit Code:** `{metrics.get('LINT_EXIT_CODE', 'not_run')}`",
            f"- **Duration:** `{metrics.get('LINT_DURATION_SEC', 'not_run')}` s",
            f"- **Bundled reports:** {', '.join(f'`{p}`' for p in copied_lint) if copied_lint else 'none generated'}",
            "",
        ]
    )
    if lint_info.get("has_xml"):
        md.extend(
            [
                f"- **Errors / Fatal:** `{lint_info['errors']}`",
                f"- **Warnings:** `{lint_info['warnings']}`",
                f"- **Informational:** `{lint_info['info']}`",
                "",
            ]
        )
        findings = lint_info["findings"]
        if findings:
            md.append("| Severity | Rule ID | Location | Message |")
            md.append("|---|---|---|---|")
            for f in findings[:50]:
                loc = f"{f['file']}:{f['line']}" if f["file"] and f["line"] else f["file"] or "-"
                msg = f["message"].replace("|", "\\|")[:180]
                md.append(f"| {f['severity']} | `{f['id']}` | `{loc}` | {msg} |")
            if len(findings) > 50:
                md.append(f"\n*(Showing first 50 of {len(findings)} findings; see bundled `lint/lint-results-debug.html` and `lint/lint-results-debug.xml` for full output.)*")
        else:
            md.append("No lint issues recorded.")
    else:
        md.append("Lint XML report was not generated (step skipped or did not complete).")

    md.extend(["", "## 6. APK Build Results", ""])
    md.extend(
        [
            f"- **Command:** `{metrics.get('APK_CMD', './gradlew :app:assembleDebug --no-daemon --stacktrace')}`",
            f"- **Step Outcome:** `{outcomes['apk']}`",
            f"- **Exit Code:** `{metrics.get('APK_EXIT_CODE', 'not_run')}`",
            f"- **Duration:** `{metrics.get('APK_DURATION_SEC', 'not_run')}` s",
        ]
    )
    if apk_exists:
        md.extend(
            [
                "- **APK Verified on Disk:** `YES`",
                "- **APK Path:** `employee-android/app/build/outputs/apk/debug/app-debug.apk`",
                f"- **APK Size:** `{apk_size}` bytes",
                f"- **APK SHA-256:** `{apk_sha256}`",
            ]
        )
    else:
        md.append("- **APK Verified on Disk:** `NO` (APK was not generated or step did not run)")

    md.extend(
        [
            "",
            "## 7. Dependency and Infrastructure Diagnostics",
            "",
            f"- **Maven Central HTTP 429 detected:** `{'YES' if dep_info['has_429'] else 'NO'}`",
            f"- **Dependency resolution failure detected:** `{'YES' if dep_info['has_dep_failure'] else 'NO'}`",
            f"- **Setup step outcome:** `{outcomes['setup']}`",
            f"- **Gradle cache configuration:** `gradle/actions/setup-gradle` (`cache-provider: basic`, `validate-wrappers: true`)",
            "- **Details file:** `diagnostics/dependency-resolution-diagnostics.txt`",
            "",
        ]
    )
    if dep_info["coords"]:
        md.append("Detected coordinates in failure output: " + ", ".join(f"`{c}`" for c in dep_info["coords"][:15]))
        md.append("")
    if dep_info["retry_log"]:
        md.extend(["### Retry Attempts", "```text", dep_info["retry_log"], "```", ""])

    md.extend(
        [
            "## 8. Existing AgriTrack Contract Safety Checks (Read-Only)",
            "",
            "| Check | Result | Evidence |",
            "|---|---|---|",
        ]
    )
    for name, status, evidence in contract_checks:
        md.append(f"| {name} | **{status}** | {evidence} |")

    md.extend(["", "## 9. Modified Files in Tested Commit", ""])
    if modified_files_raw:
        md.extend(["```text", modified_files_raw, "```"])
    else:
        md.append("Git commit diff-tree unavailable in this environment.")

    verified_items: List[str] = []
    unverified_items: List[str] = []
    if outcomes["compile"] == "success":
        verified_items.append("Debug Kotlin compilation (`:app:compileDebugKotlin`)")
    else:
        unverified_items.append(f"Debug Kotlin compilation (outcome: `{outcomes['compile']}`)")
    if outcomes["test"] == "success" and junit_info["has_xml"]:
        verified_items.append(f"Unit test execution ({junit_info['tests']} tests executed, {junit_info['passed']} passed, {junit_info['skipped']} skipped)")
    else:
        unverified_items.append(f"Unit test execution (outcome: `{outcomes['test']}`, JUnit XML count: `{junit_info['xml_count']}`)")
    if outcomes["lint"] == "success" and lint_info.get("has_xml"):
        verified_items.append(f"Android Lint ({lint_info['errors']} errors, {lint_info['warnings']} warnings)")
    else:
        unverified_items.append(f"Android Lint (outcome: `{outcomes['lint']}`)")
    if apk_exists and outcomes["apk"] == "success":
        verified_items.append(f"Debug APK assembly (`{apk_size}` bytes, SHA-256 `{apk_sha256[:16]}...`)")
    else:
        unverified_items.append(f"Debug APK assembly (outcome: `{outcomes['apk']}`)")

    if decision.startswith("PASS"):
        readiness = "Android CI checks passed; staging readiness still depends on independent Central Backend `/api/sessions/stop` `found:false` response-contract verification."
        next_action = "Proceed to staging integration prep after verifying the Central Backend `/api/sessions/stop` `found:false` contract."
    elif decision.startswith("BLOCKED"):
        readiness = "Not yet verified for the next integration stage due to dependency resolution or CI infrastructure blockage."
        next_action = "Review `diagnostics/dependency-resolution-diagnostics.txt`, allow rate-limit cooldown / clear stale partial cache if needed, and re-run `Employee Android CI`."
    else:
        readiness = "Not ready for integration until compilation/test/lint failures are diagnosed and resolved."
        next_action = "Inspect failed tests/diagnostics in §§3–6 and the bundled JUnit/Lint reports, then authorize a targeted fix."

    md.extend(
        [
            "",
            "## 10. Final Assessment",
            "",
            f"- **Verified:** {'; '.join(verified_items) if verified_items else 'None'}",
            f"- **Not verified:** {'; '.join(unverified_items) if unverified_items else 'None'}",
            f"- **Integration readiness:** {readiness}",
            f"- **Recommended next action:** {next_action}",
            "",
        ]
    )

    report_content = "\n".join(md)
    report_top_path = CI_REPORTS_DIR / "android-ci-verification-report.md"
    report_bundle_path = BUNDLE_DIR / "android-ci-verification-report.md"
    report_top_path.write_text(report_content, encoding="utf-8")
    report_bundle_path.write_text(report_content, encoding="utf-8")

    # Compute SHA256SUMS.txt for all actual files in bundle (excluding SHA256SUMS.txt itself).
    checksum_lines: List[str] = []
    for p in sorted(BUNDLE_DIR.rglob("*")):
        if p.is_file() and p != BUNDLE_DIR / "checksums" / "SHA256SUMS.txt":
            rel = str(p.relative_to(BUNDLE_DIR))
            checksum_lines.append(f"{sha256_file(p)}  {rel}")
    if apk_exists:
        checksum_lines.append(f"{apk_sha256}  ../../app/build/outputs/apk/debug/app-debug.apk")
    (BUNDLE_DIR / "checksums" / "SHA256SUMS.txt").write_text("\n".join(checksum_lines) + "\n", encoding="utf-8")

    # Publish concise GitHub Actions Job Summary when running in Actions.
    summary_path_str = os.environ.get("GITHUB_STEP_SUMMARY", "").strip()
    if summary_path_str:
        test_summary = (
            f"{junit_info['tests']} executed / {junit_info['passed']} passed / "
            f"{junit_info['failures']} failed / {junit_info['errors']} errors / {junit_info['skipped']} skipped"
            if junit_info["has_xml"]
            else f"No JUnit XML produced (outcome: {outcomes['test']})"
        )
        lint_summary = (
            f"{lint_info['errors']} errors / {lint_info['warnings']} warnings / {lint_info['info']} info"
            if lint_info.get("has_xml")
            else f"No Lint XML produced (outcome: {outcomes['lint']})"
        )
        apk_summary = f"Built (`{apk_size}` bytes, SHA-256 `{apk_sha256}`)" if apk_exists else f"Not generated (outcome: `{outcomes['apk']}`)"
        summary_md = "\n".join(
            [
                "## AgriTrack Employee Android CI Summary",
                "",
                f"- **Decision:** `{decision}`",
                f"- **Commit:** `{commit_sha}` (`{branch_name}`)",
                f"- **Compilation (`:app:compileDebugKotlin`):** `{outcomes['compile']}` (exit `{metrics.get('COMPILE_EXIT_CODE', 'not_run')}`)",
                f"- **Unit Tests (`:app:testDebugUnitTest`):** {test_summary}",
                f"- **Lint (`:app:lintDebug`):** {lint_summary}",
                f"- **Debug APK (`:app:assembleDebug`):** {apk_summary}",
                "- **Artifacts:** `agritrack-android-ci-report`" + (" and `agritrack-android-debug-apk`" if apk_exists else " *(APK artifact skipped — no APK built)*"),
                "",
            ]
        ) + "\n"
        with open(summary_path_str, "a", encoding="utf-8") as sf:
            sf.write(summary_md)

    print(f"Generated Android CI report: {report_bundle_path}")
    print(f"Decision: {decision}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
