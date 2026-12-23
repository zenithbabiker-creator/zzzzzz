# AgriTrack — Phase 5.5-O3: Complete Android Lint Warning Audit

## 1. Final Decision

**`PASS — ALL 51 WARNINGS INDIVIDUALLY ANALYZED`**

---

## 2. XML Source & Baseline Verification

| Field | Verified Value |
|---|---|
| Baseline Commit SHA | `e038714904b8368c462c312f43c05ec200147309` (`123/123` `employee-android/` blobs matched; `missing_local: 0`, `mismatches: 0`) |
| GitHub Actions Run / Job | Run `50973570443` (job `157364566433`, conclusion `success`, artifact `agritrack-android-ci-report` ID `17512431115`) |
| XML Path Read | `public/assets/aistudio/lint-results-debug_1daf3118.xml` *(Note: `employee-android/ci-reports/lint-results-debug.xml` was not present; the platform placed the uploaded attachment at `/public/assets/aistudio/lint-results-debug_1daf3118.xml`.)* |
| XML File Size | `47,927` bytes (`47927` bytes) |
| XML SHA-256 | `1daf311892ddebd6f9255cd2362b14b261b824b2e8e2302e8233cb81af8c78a2` |
| Root Header | `<issues format="6" by="lint 8.7.2">` |
| Total `<issue>` Entries | **`51`** |
| Severity Breakdown | **Warning: `51`**, **Error: `0`**, **Fatal: `0`**, **Information: `0`** |
| Distinct `(id, location, message)` Groups | **`21`** (across `51` XML entries) |
| Unique Engineering Decision Items | **`17`** (`3` `ApplySharedPref` + `1` `OldTargetApi` + `1` `DataExtractionRules` + `1` `MissingApplicationIcon` + `1` `AGP` + `10` unique `[versions]` library entries) |

---

## 3. Summary by Issue ID, Severity & Category

| Issue ID | XML Entries | Unique Groups | Unique Decisions | Severity | Lint Category | Priority | Overall Risk Classification | Disposition |
|---|---:|---:|---:|---|---|---:|---|---|
| `DataExtractionRules` | 1 | 1 | 1 | `Warning` | `Security` | 3 | **MEDIUM** | Fix in dedicated security/privacy phase |
| `MissingApplicationIcon` | 1 | 1 | 1 | `Warning` | `Usability:Icons` | 5 | **LOW** | Add adaptive launcher icon assets in UI/release phase |
| `OldTargetApi` | 1 | 1 | 1 | `Warning` | `Correctness` | 6 | **LOW** | Defer to dedicated next-SDK upgrade phase |
| `ApplySharedPref` | 3 | 3 | 3 | `Warning` | `Correctness` | 6 | **INFORMATIONAL / MAINTENANCE** | **Keep `.commit()`** (do NOT replace with `apply()`) |
| `AndroidGradlePluginVersion` | 3 | 1 | 1 | `Warning` | `Correctness` | 4 | **INFORMATIONAL / MAINTENANCE** | Defer (`8.7.2` → `9.5.3` major; patch `8.7.3`) |
| `GradleDependency` | 42 | 14 | 10 | `Warning` | `Correctness` | 4 | **INFORMATIONAL / MAINTENANCE** *(1 item `LOW`: `security-crypto` alpha→stable)* | Defer / evaluate separately (no CVE evidence) |
| **Total** | **51** | **21** | **17** | **51 Warnings / 0 Errors** | | | | |

> **Duplicate Breakdown Note:** Every single version-catalog entry (`1` AGP + `14` library aliases = `15` distinct `(artifact, location, message)` findings) appears **exactly 3 times** in the XML (`15 × 3 = 45`), leaving `6` non-repeated findings (`ApplySharedPref` ×3, `OldTargetApi` ×1, `DataExtractionRules` ×1, `MissingApplicationIcon` ×1). `45 + 6 = 51`.

---

## 4. Complete Individual Inventory — All 51 Original XML Entries

*(Paths shown relative to `employee-android/`; original XML prefix is `/home/runner/work/zzzzzz/zzzzzz/employee-android/`.)*

| # | Issue ID | Severity | Category (Priority) | File:Line:Col | Current | Suggested | Duplicate Status | Risk Classification | Verbatim Lint Message | Recommended Action |
|---:|---|---|---|---|---|---|---|---|---|---|
| 1 | `ApplySharedPref` | `Warning` | `Correctness` (p6) | `app/src/main/java/com/agritrack/field/data/local/SecureAuthStore.kt:74:14` | `—` | `—` | Unique (`G01`) | **INFORMATIONAL / MAINTENANCE** | Consider using `apply()` instead; `commit` writes its data to persistent storage immediately, whereas `apply` will handle it in the background | Keep `.commit()` (token rotation/sign-in durability off UI thread); optional `Boolean` check later |
| 2 | `ApplySharedPref` | `Warning` | `Correctness` (p6) | `app/src/main/java/com/agritrack/field/data/local/SecureAuthStore.kt:107:14` | `—` | `—` | Unique (`G02`) | **INFORMATIONAL / MAINTENANCE** | Consider using `apply()` instead; `commit` writes its data to persistent storage immediately, whereas `apply` will handle it in the background | Keep `.commit()` (durable token purge/reauth off UI thread); optional `Boolean` check later |
| 3 | `ApplySharedPref` | `Warning` | `Correctness` (p6) | `app/src/main/java/com/agritrack/field/data/local/SecureAuthStore.kt:122:30` | `—` | `—` | Unique (`G03`) | **INFORMATIONAL / MAINTENANCE** | Consider using `apply()` instead; `commit` writes its data to persistent storage immediately, whereas `apply` will handle it in the background | Keep `.commit()` (durable sign-out wipe off UI thread); optional `Boolean` check later |
| 4 | `OldTargetApi` | `Warning` | `Correctness` (p6) | `app/build.gradle.kts:55:9` | `—` | `—` | Unique (`G04`) | **LOW** | Not targeting the latest versions of Android; compatibility modes apply. Consider testing and updating this version. Consult the `android.os.Build.VERSION_CODES` javadoc for details. | Defer to dedicated next-SDK upgrade phase (already targeting API 35) |
| 5 | `AndroidGradlePluginVersion` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:2:7` | `8.7.2` | `9.5.3 (patch: 8.7.3)` | Dup 1/3 (`G05`) | **INFORMATIONAL / MAINTENANCE** | A newer version of com.android.application than 8.7.2 is available: 9.5.3. (There is also a newer version of 8.7.𝑥 available, if upgrading to 9.5.3 is difficult: 8.7.3) | Defer major `8.7.2→9.5.3` (evaluate `8.7.3` patch or major bump separately with Gradle/Kotlin/KSP) |
| 6 | `AndroidGradlePluginVersion` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:2:7` | `8.7.2` | `9.5.3 (patch: 8.7.3)` | Dup 2/3 (`G05`) | **INFORMATIONAL / MAINTENANCE** | A newer version of com.android.application than 8.7.2 is available: 9.5.3. (There is also a newer version of 8.7.𝑥 available, if upgrading to 9.5.3 is difficult: 8.7.3) | Defer major `8.7.2→9.5.3` (evaluate `8.7.3` patch or major bump separately with Gradle/Kotlin/KSP) |
| 7 | `AndroidGradlePluginVersion` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:2:7` | `8.7.2` | `9.5.3 (patch: 8.7.3)` | Dup 3/3 (`G05`) | **INFORMATIONAL / MAINTENANCE** | A newer version of com.android.application than 8.7.2 is available: 9.5.3. (There is also a newer version of 8.7.𝑥 available, if upgrading to 9.5.3 is difficult: 8.7.3) | Defer major `8.7.2→9.5.3` (evaluate `8.7.3` patch or major bump separately with Gradle/Kotlin/KSP) |
| 8 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:5:11` | `1.15.0` | `1.20.0` | Dup 1/3 (`G06`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.core:core-ktx than 1.15.0 is available: 1.20.0 | Defer; align with Compose/AGP/targetSdk upgrade wave |
| 9 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:5:11` | `1.15.0` | `1.20.0` | Dup 2/3 (`G06`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.core:core-ktx than 1.15.0 is available: 1.20.0 | Defer; align with Compose/AGP/targetSdk upgrade wave |
| 10 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:5:11` | `1.15.0` | `1.20.0` | Dup 3/3 (`G06`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.core:core-ktx than 1.15.0 is available: 1.20.0 | Defer; align with Compose/AGP/targetSdk upgrade wave |
| 11 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:6:23` | `2.8.7` | `2.11.1` | Dup 1/3 (`G07`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.lifecycle:lifecycle-runtime-ktx than 2.8.7 is available: 2.11.1 | Defer; align with Compose/AGP/targetSdk upgrade wave |
| 12 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:6:23` | `2.8.7` | `2.11.1` | Dup 2/3 (`G07`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.lifecycle:lifecycle-runtime-ktx than 2.8.7 is available: 2.11.1 | Defer; align with Compose/AGP/targetSdk upgrade wave |
| 13 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:6:23` | `2.8.7` | `2.11.1` | Dup 3/3 (`G07`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.lifecycle:lifecycle-runtime-ktx than 2.8.7 is available: 2.11.1 | Defer; align with Compose/AGP/targetSdk upgrade wave |
| 14 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:7:19` | `1.9.3` | `1.13.1` | Dup 1/3 (`G08`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.activity:activity-compose than 1.9.3 is available: 1.13.1 | Defer; align with Compose/AGP/targetSdk upgrade wave |
| 15 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:7:19` | `1.9.3` | `1.13.1` | Dup 2/3 (`G08`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.activity:activity-compose than 1.9.3 is available: 1.13.1 | Defer; align with Compose/AGP/targetSdk upgrade wave |
| 16 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:7:19` | `1.9.3` | `1.13.1` | Dup 3/3 (`G08`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.activity:activity-compose than 1.9.3 is available: 1.13.1 | Defer; align with Compose/AGP/targetSdk upgrade wave |
| 17 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:8:14` | `2024.10.01` | `2026.12.00` | Dup 1/3 (`G09`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.compose:compose-bom than 2024.10.01 is available: 2026.12.00 | Defer; align with Compose/AGP/targetSdk upgrade wave |
| 18 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:8:14` | `2024.10.01` | `2026.12.00` | Dup 2/3 (`G09`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.compose:compose-bom than 2024.10.01 is available: 2026.12.00 | Defer; align with Compose/AGP/targetSdk upgrade wave |
| 19 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:8:14` | `2024.10.01` | `2026.12.00` | Dup 3/3 (`G09`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.compose:compose-bom than 2024.10.01 is available: 2026.12.00 | Defer; align with Compose/AGP/targetSdk upgrade wave |
| 20 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:9:8` | `2.6.1` | `2.8.5` | Dup 1/3 (`G10`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.room:room-compiler than 2.6.1 is available: 2.8.5 | Defer (`2.6.1→2.8.5`); isolated PR verifying KSP + schema v5 + migrations |
| 21 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:9:8` | `2.6.1` | `2.8.5` | Dup 2/3 (`G10`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.room:room-compiler than 2.6.1 is available: 2.8.5 | Defer (`2.6.1→2.8.5`); isolated PR verifying KSP + schema v5 + migrations |
| 22 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:9:8` | `2.6.1` | `2.8.5` | Dup 3/3 (`G10`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.room:room-compiler than 2.6.1 is available: 2.8.5 | Defer (`2.6.1→2.8.5`); isolated PR verifying KSP + schema v5 + migrations |
| 23 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:9:8` | `2.6.1` | `2.8.5` | Dup 1/3 (`G11`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.room:room-ktx than 2.6.1 is available: 2.8.5 | Defer (`2.6.1→2.8.5`); isolated PR verifying KSP + schema v5 + migrations |
| 24 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:9:8` | `2.6.1` | `2.8.5` | Dup 2/3 (`G11`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.room:room-ktx than 2.6.1 is available: 2.8.5 | Defer (`2.6.1→2.8.5`); isolated PR verifying KSP + schema v5 + migrations |
| 25 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:9:8` | `2.6.1` | `2.8.5` | Dup 3/3 (`G11`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.room:room-ktx than 2.6.1 is available: 2.8.5 | Defer (`2.6.1→2.8.5`); isolated PR verifying KSP + schema v5 + migrations |
| 26 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:9:8` | `2.6.1` | `2.8.5` | Dup 1/3 (`G12`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.room:room-runtime than 2.6.1 is available: 2.8.5 | Defer (`2.6.1→2.8.5`); isolated PR verifying KSP + schema v5 + migrations |
| 27 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:9:8` | `2.6.1` | `2.8.5` | Dup 2/3 (`G12`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.room:room-runtime than 2.6.1 is available: 2.8.5 | Defer (`2.6.1→2.8.5`); isolated PR verifying KSP + schema v5 + migrations |
| 28 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:9:8` | `2.6.1` | `2.8.5` | Dup 3/3 (`G12`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.room:room-runtime than 2.6.1 is available: 2.8.5 | Defer (`2.6.1→2.8.5`); isolated PR verifying KSP + schema v5 + migrations |
| 29 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:9:8` | `2.6.1` | `2.8.5` | Dup 1/3 (`G13`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.room:room-testing than 2.6.1 is available: 2.8.5 | Defer (`2.6.1→2.8.5`); isolated PR verifying KSP + schema v5 + migrations |
| 30 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:9:8` | `2.6.1` | `2.8.5` | Dup 2/3 (`G13`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.room:room-testing than 2.6.1 is available: 2.8.5 | Defer (`2.6.1→2.8.5`); isolated PR verifying KSP + schema v5 + migrations |
| 31 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:9:8` | `2.6.1` | `2.8.5` | Dup 3/3 (`G13`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.room:room-testing than 2.6.1 is available: 2.8.5 | Defer (`2.6.1→2.8.5`); isolated PR verifying KSP + schema v5 + migrations |
| 32 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:10:8` | `2.9.1` | `2.12.0` | Dup 1/3 (`G14`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.work:work-runtime-ktx than 2.9.1 is available: 2.12.0 | Defer (`2.9.1→2.12.0`); isolated PR verifying delayed retry/backoff/cooldown |
| 33 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:10:8` | `2.9.1` | `2.12.0` | Dup 2/3 (`G14`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.work:work-runtime-ktx than 2.9.1 is available: 2.12.0 | Defer (`2.9.1→2.12.0`); isolated PR verifying delayed retry/backoff/cooldown |
| 34 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:10:8` | `2.9.1` | `2.12.0` | Dup 3/3 (`G14`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.work:work-runtime-ktx than 2.9.1 is available: 2.12.0 | Defer (`2.9.1→2.12.0`); isolated PR verifying delayed retry/backoff/cooldown |
| 35 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:10:8` | `2.9.1` | `2.12.0` | Dup 1/3 (`G15`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.work:work-testing than 2.9.1 is available: 2.12.0 | Defer (`2.9.1→2.12.0`); isolated PR verifying delayed retry/backoff/cooldown |
| 36 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:10:8` | `2.9.1` | `2.12.0` | Dup 2/3 (`G15`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.work:work-testing than 2.9.1 is available: 2.12.0 | Defer (`2.9.1→2.12.0`); isolated PR verifying delayed retry/backoff/cooldown |
| 37 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:10:8` | `2.9.1` | `2.12.0` | Dup 3/3 (`G15`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.work:work-testing than 2.9.1 is available: 2.12.0 | Defer (`2.9.1→2.12.0`); isolated PR verifying delayed retry/backoff/cooldown |
| 38 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:13:24` | `21.3.0` | `21.4.0` | Dup 1/3 (`G16`) | **INFORMATIONAL / MAINTENANCE** | A newer version of com.google.android.gms:play-services-location than 21.3.0 is available: 21.4.0 | Evaluate separately (`21.3.0→21.4.0`) with foreground GPS regression check |
| 39 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:13:24` | `21.3.0` | `21.4.0` | Dup 2/3 (`G16`) | **INFORMATIONAL / MAINTENANCE** | A newer version of com.google.android.gms:play-services-location than 21.3.0 is available: 21.4.0 | Evaluate separately (`21.3.0→21.4.0`) with foreground GPS regression check |
| 40 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:13:24` | `21.3.0` | `21.4.0` | Dup 3/3 (`G16`) | **INFORMATIONAL / MAINTENANCE** | A newer version of com.google.android.gms:play-services-location than 21.3.0 is available: 21.4.0 | Evaluate separately (`21.3.0→21.4.0`) with foreground GPS regression check |
| 41 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:15:18` | `1.1.0-alpha06` | `1.1.0` | Dup 1/3 (`G17`) | **LOW** | A newer version of androidx.security:security-crypto than 1.1.0-alpha06 is available: 1.1.0 | Evaluate separately (`1.1.0-alpha06→1.1.0` stable); verify Keystore/existing prefs readability |
| 42 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:15:18` | `1.1.0-alpha06` | `1.1.0` | Dup 2/3 (`G17`) | **LOW** | A newer version of androidx.security:security-crypto than 1.1.0-alpha06 is available: 1.1.0 | Evaluate separately (`1.1.0-alpha06→1.1.0` stable); verify Keystore/existing prefs readability |
| 43 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:15:18` | `1.1.0-alpha06` | `1.1.0` | Dup 3/3 (`G17`) | **LOW** | A newer version of androidx.security:security-crypto than 1.1.0-alpha06 is available: 1.1.0 | Evaluate separately (`1.1.0-alpha06→1.1.0` stable); verify Keystore/existing prefs readability |
| 44 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:17:20` | `1.6.1` | `1.7.0` | Dup 1/3 (`G18`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.test:core-ktx than 1.6.1 is available: 1.7.0 | Defer (test-only); batch with Robolectric/test toolchain updates |
| 45 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:17:20` | `1.6.1` | `1.7.0` | Dup 2/3 (`G18`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.test:core-ktx than 1.6.1 is available: 1.7.0 | Defer (test-only); batch with Robolectric/test toolchain updates |
| 46 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:17:20` | `1.6.1` | `1.7.0` | Dup 3/3 (`G18`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.test:core-ktx than 1.6.1 is available: 1.7.0 | Defer (test-only); batch with Robolectric/test toolchain updates |
| 47 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:18:24` | `1.2.1` | `1.3.0` | Dup 1/3 (`G19`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.test.ext:junit than 1.2.1 is available: 1.3.0 | Defer (test-only); batch with Robolectric/test toolchain updates |
| 48 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:18:24` | `1.2.1` | `1.3.0` | Dup 2/3 (`G19`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.test.ext:junit than 1.2.1 is available: 1.3.0 | Defer (test-only); batch with Robolectric/test toolchain updates |
| 49 | `GradleDependency` | `Warning` | `Correctness` (p4) | `gradle/libs.versions.toml:18:24` | `1.2.1` | `1.3.0` | Dup 3/3 (`G19`) | **INFORMATIONAL / MAINTENANCE** | A newer version of androidx.test.ext:junit than 1.2.1 is available: 1.3.0 | Defer (test-only); batch with Robolectric/test toolchain updates |
| 50 | `DataExtractionRules` | `Warning` | `Security` (p3) | `app/src/main/AndroidManifest.xml:15:30` | `—` | `—` | Unique (`G20`) | **MEDIUM** | The attribute `android:allowBackup` is deprecated from Android 12 and higher and may be removed in future versions. Consider adding the attribute `android:dataExtractionRules` specifying an `@xml` resource which configures cloud backups and device transfers on Android 12 and higher. | Fix in dedicated security/privacy phase (`data_extraction_rules.xml` + `backup_rules.xml`) |
| 51 | `MissingApplicationIcon` | `Warning` | `Usability:Icons` (p5) | `app/src/main/AndroidManifest.xml:13:6` | `—` | `—` | Unique (`G21`) | **LOW** | Should explicitly set `android:icon`, there is no default | Add adaptive launcher icon assets & reference `android:icon` / `android:roundIcon` |

---

## 5. Deep Technical Analysis by Category

### A. `ApplySharedPref` — Entries `#1–#3` (`SecureAuthStore.kt`)

> **Phase 5.5-K Historical Clarification:** Phase 5.5-K (`K-04`) implemented checked-`Boolean` `.commit()` persistence inside **`SyncCooldownStore.kt:443`** (`val committed = editor.commit()`). In **`SecureAuthStore.kt`**, all 3 methods return `Unit` and currently do **not** inspect `.commit()`'s `Boolean` return value — **however**, `.commit()` IS **deliberately synchronous** and executes **off the main thread** inside `SyncCoordinator.withAuthStateLock(...)`.

1. **Entry `#1` — `SecureAuthStore.kt:74:14` (`saveSession`)**
   - **Callers:** `MainActivity.kt:294` (sign-in, `withContext(Dispatchers.IO)` + `withAuthStateLock`) and `SyncWorker.kt:2009` (token rotation, `withContext(NonCancellable)` + `withAuthStateLock`).
   - **Why `apply()` is unsafe:** Immediately after `saveSession()`, `SyncWorker.kt:2016-2017` bumps `sessionGeneration` and clears refresh failure count. Async `apply()` risks losing a newly rotated refresh token on process death after the backend already rotated/invalidated the prior token.
   - **Disposition:** **Keep `.commit()`.** Risk: `INFORMATIONAL / MAINTENANCE`. Optional future hardening: return/check `Boolean`.
2. **Entry `#2` — `SecureAuthStore.kt:107:14` (`markReauthRequired`)**
   - **Callers:** `SyncWorker.kt:358` inside `withContext(NonCancellable)` + `withAuthStateLock`, immediately after `dao.pauseQueueForAuth(...)` and before `SyncCoordinator.bumpSessionGeneration(...)`.
   - **Why `apply()` is unsafe:** Synchronous `.commit()` ensures revoked tokens are durably cleared and `reauth_reason` is flushed before releasing the lock and returning `Result.failure()`.
   - **Disposition:** **Keep `.commit()`.** Risk: `INFORMATIONAL / MAINTENANCE`. Optional future hardening: return/check `Boolean`.
3. **Entry `#3` — `SecureAuthStore.kt:122:30` (`clear`)**
   - **Callers:** `MainActivity.kt:350, 364` (sign-out, `withContext(Dispatchers.IO)` + `withAuthStateLock`), followed by a re-check `authStore.getSession() == null` (`MainActivity.kt:375, 379`) and `SyncScheduler.cancelSync(...)` (`MainActivity.kt:383`).
   - **Why `apply()` is unsafe:** Synchronous `.commit()` guarantees credentials are durably wiped before sign-out finishes and before work cancellation proceeds.
   - **Disposition:** **Keep `.commit()`.** Risk: `INFORMATIONAL / MAINTENANCE`. Optional future hardening: return/check `Boolean`.

### B. `OldTargetApi` — Entry `#4` (`app/build.gradle.kts:55:9`)

- **Verified SDK config:** `compileSdk = 35` (L50), `minSdk = 26` (L54), `targetSdk = 35` (L55).
- **Risk:** **LOW**. Already targets Android 15 (API 35). Changing `targetSdk` (e.g., to API 36 / Android 16) impacts location permissions, `FOREGROUND_SERVICE_LOCATION`, `POST_NOTIFICATIONS`, edge-to-edge UI insets, WorkManager/Doze behavior, `compileSdk`, AGP, and Robolectric. **Defer** to a dedicated SDK-upgrade phase.

### C. `AndroidGradlePluginVersion` — Entries `#5–#7` (`gradle/libs.versions.toml:2:7`, 1 Unique Decision)

- **Current:** `8.7.2` (Gradle wrapper `8.10.2`).
- **Lint-suggested:** **`9.5.3`** (major version jump; Lint also notes patch **`8.7.3`** if upgrading to `9.5.3` is difficult).
- **Compatibility risk:** `8.7.2 → 9.5.3` is a **major AGP upgrade** requiring a coordinated Gradle wrapper upgrade, Kotlin `2.0.21` / KSP `2.0.21-1.0.26` / Compose plugin compatibility checks, R8/minify verification, and full CI verification. Even `8.7.3` should be evaluated cleanly in a dedicated PR.
- **Risk:** **INFORMATIONAL / MAINTENANCE**. **Defer** (no CVE evidence).

### D. `GradleDependency` — Entries `#8–#49` (`gradle/libs.versions.toml`, 14 Unique Artifacts / 10 Unique `[versions]` Decisions)

| Version Key (Line) | Artifact(s) & XML Entries | Current | Lint Suggested | Update Scope | Compatibility / Runtime Implications | Risk | Recommendation |
|---|---|---:|---:|---|---|---|---|
| `coreKtx` (`L5:11`) | `androidx.core:core-ktx` (`#8–#10`, ×3) | `1.15.0` | **`1.20.0`** | 5 minor releases | Likely requires newer `compileSdk` & AGP; wraps notification/permission compat helpers | `INFORMATIONAL / MAINTENANCE` | **Defer**; align with `compileSdk`/AGP wave |
| `lifecycleRuntimeKtx` (`L6:23`) | `androidx.lifecycle:lifecycle-runtime-ktx` (`#11–#13`, ×3) | `2.8.7` | **`2.11.1`** | 3 minor releases | Align with Kotlin & Compose BOM; affects `lifecycleScope` in `MainActivity.kt` | `INFORMATIONAL / MAINTENANCE` | **Defer**; batch with Compose BOM wave |
| `activityCompose` (`L7:19`) | `androidx.activity:activity-compose` (`#14–#16`, ×3) | `1.9.3` | **`1.13.1`** | 4 minor releases | Edge-to-edge defaults & permission launcher behavior; check `compileSdk` requirement | `INFORMATIONAL / MAINTENANCE` | **Defer**; verify UI insets across Android 8–15+ |
| `composeBom` (`L8:14`) | `androidx.compose:compose-bom` (`#17–#19`, ×3) | `2024.10.01` | **`2026.12.00`** | ~2-year BOM jump | Coupled with Compose compiler plugin (`kotlin 2.0.21`) & Material3 updates | `INFORMATIONAL / MAINTENANCE` | **Defer**; upgrade with Kotlin/AGP/UI regression pass |
| `room` (`L9:8`) | `room-compiler` (`#20–#22`), `room-ktx` (`#23–#25`), `room-runtime` (`#26–#28`), `room-testing` (`#29–#31`) — **12 entries, 1 decision** | `2.6.1` | **`2.8.5`** | 2 minor releases | **High KSP sensitivity** (`ksp 2.0.21-1.0.26`). Protected invariant: Room **schema v5**, `MIGRATION_1_2`..`MIGRATION_4_5`, zero destructive fallback | `INFORMATIONAL / MAINTENANCE` | **Defer**; isolated PR with full `RoomMigrationAndDaoTest` |
| `work` (`L10:8`) | `work-runtime-ktx` (`#32–#34`), `work-testing` (`#35–#37`) — **6 entries, 1 decision** | `2.9.1` | **`2.12.0`** | 3 minor releases | **High behavioral sensitivity:** delayed retry scheduling, `ExistingWorkPolicy`, periodic sync, and removed `WorkManagerInitializer` | `INFORMATIONAL / MAINTENANCE` | **Defer**; isolated PR testing retries/backoff/cooldowns |
| `playServicesLocation` (`L13:24`) | `com.google.android.gms:play-services-location` (`#38–#40`, ×3) | `21.3.0` | **`21.4.0`** | 1 minor release | Check `kotlinx-coroutines-play-services` (`1.9.0`); drives `FusedLocationProviderClient` in `GpsTrackingForegroundService.kt` | `INFORMATIONAL / MAINTENANCE` | **Evaluate separately** with GPS regression check |
| `securityCrypto` (`L15:18`) | `androidx.security:security-crypto` (`#41–#43`, ×3) | `1.1.0-alpha06` | **`1.1.0`** | **Alpha → Stable** | Directly backs `SecureAuthStore.kt` (`EncryptedSharedPreferences` / Keystore `MasterKey`); verify existing `agritrack_secure_auth` prefs remain readable with no silent logout or `AEADBadTagException` | **`LOW`** | **Evaluate separately** (highest-value dependency upgrade) with Keystore migration/readability testing |
| `androidxTestCore` (`L17:20`) | `androidx.test:core-ktx` (`#44–#46`, ×3) | `1.6.1` | **`1.7.0`** | 1 minor release | Test-only; verify compatibility with Robolectric `4.14.1` and `junit:4.13.2` | `INFORMATIONAL / MAINTENANCE` | **Defer**; batch with test deps |
| `androidxTestExtJunit` (`L18:24`) | `androidx.test.ext:junit` (`#47–#49`, ×3) | `1.2.1` | **`1.3.0`** | 1 minor release | Test-only; verify compatibility with Robolectric `4.14.1` and `androidx.test:core-ktx` | `INFORMATIONAL / MAINTENANCE` | **Defer**; batch with test deps |

*(Note: No `GradleDependency` or `AndroidGradlePluginVersion` entry is classified as a security vulnerability; Lint reports version availability only, with no CVE evidence.)*

### E. `DataExtractionRules` — Entry `#50` (`AndroidManifest.xml:15:30`)

- **Lint metadata:** `Warning`, category `Security`, priority `3`, summary `"Missing data extraction rules"`.
- **Actual manifest state:** `android:allowBackup="false"` on `<application>`; no `android:dataExtractionRules` or `android:fullBackupContent`.
- **Security, privacy & reliability impact:** On Android 12+ (API 31+), `android:allowBackup="false"` applies only to cloud backups and **does not** disable device-to-device (D2D) transfer. This exposes Room GPS tracking records (`AgriTrackDatabase`) and `agritrack_sync_cooldown` to transfer, and transferring Keystore-bound `agritrack_secure_auth` (`EncryptedSharedPreferences`) causes unreadable ciphertext / potential `AEADBadTagException` crashes on a new device.
- **Risk:** **`MEDIUM`**. **Highest-priority real fix** for a future authorized phase (`res/xml/data_extraction_rules.xml` + `res/xml/backup_rules.xml`, keeping `android:allowBackup="false"`).

### F. `MissingApplicationIcon` — Entry `#51` (`AndroidManifest.xml:13:6`)

- **Lint metadata:** `Warning`, category `Usability:Icons`, priority `5`, summary `"Missing application icon"`.
- **Actual resource state:** Zero `drawable/`, `mipmap/`, `.png`, `.webp`, `.jpg`, or launcher icon files exist anywhere in `employee-android/` (`app/src/main/res/` contains only `values/strings.xml`, `values/themes.xml`, `values-ar/strings.xml`, and `xml/network_security_config.xml`). `GpsTrackingForegroundService.kt:326` uses system `android.R.drawable.ic_menu_mylocation` only for its notification.
- **Risk:** **`LOW`**. Add adaptive launcher icon assets and reference `android:icon` / `android:roundIcon` in a dedicated release-readiness phase.

---

## 6. Prioritized Remediation Plan (Future Authorized Phases Only)

1. **Priority 1 — `MEDIUM` (`DataExtractionRules`, `#50`):** Add explicit `res/xml/data_extraction_rules.xml` and `res/xml/backup_rules.xml` excluding `agritrack_secure_auth`, `agritrack_sync_cooldown`, and Room database files from **both** cloud backups and device transfers; retain `android:allowBackup="false"`.
2. **Priority 2 — `LOW` (`MissingApplicationIcon`, `#51`):** Create approved adaptive launcher icons and wire `android:icon` / `android:roundIcon`.
3. **Priority 3 — `LOW` (`security-crypto`, `#41–#43`):** Evaluate `1.1.0-alpha06 → 1.1.0` stable in an isolated PR with explicit existing-Keystore/prefs readability tests.
4. **Priority 4 — `LOW` / `INFORMATIONAL` (Scheduled Maintenance Waves, Never Combined):**
   - Test-only updates (`androidx.test:core-ktx 1.6.1→1.7.0`, `androidx.test.ext:junit 1.2.1→1.3.0`).
   - `play-services-location 21.3.0→21.4.0` with foreground GPS regression test.
   - `room 2.6.1→2.8.5` (isolated PR verifying KSP + schema v5 + migrations).
   - `work 2.9.1→2.12.0` (isolated PR verifying delayed retries/backoff/cooldowns).
   - AGP `8.7.2` (`8.7.3` patch first, or major `9.5.3` separately) + `targetSdk 35` (`OldTargetApi`) + `core-ktx`/`lifecycle`/`activity-compose`/`compose-bom` wave.
   - Optional code hardening: check/propagate `.commit()` `Boolean` results inside `SecureAuthStore.kt` (keeping synchronous `.commit()` intact).

---

## 7. Warnings That Should Intentionally Remain Temporarily

- **`ApplySharedPref` (`#1–#3`, `SecureAuthStore.kt:74, 107, 122`)** — keep synchronous `.commit()`; do not replace with `apply()` or suppress.
- **`OldTargetApi` (`#4`, `app/build.gradle.kts:55`)** — already targets API 35.
- **`AndroidGradlePluginVersion` (`#5–#7`) & `GradleDependency` (`#8–#49`)** — keep pinned until each isolated, regression-tested upgrade PR.

---

## 8. Protected Invariants & Read-Only Compliance

- **All 12 protected invariants unchanged:** Room schema v5, migrations `1→2..4→5`, no destructive fallback, no unintended GPS record deletion, batch size `100`, Partial ACK disabled, API endpoints & GPS fields unchanged, `acceptedIds`/`duplicateIds` unchanged, retry/cooldown & Phase 5.5-K checked-commit (`SyncCooldownStore.kt:443`) preserved, auth/session & `SecureAuthStore.kt` synchronous `.commit()` preserved.
- **Read-only compliance:** Only `employee-android/ci-reports/android-lint-warning-audit.md` was modified. No source, Manifest, Gradle, dependency, test, or workflow files were changed, no warnings were suppressed, and no commit/push/deploy occurred.
- **No remaining evidence gaps:** All 51 original XML `<issue>` entries from `lint-results-debug.xml` (`format="6"`, `by="lint 8.7.2"`, `47,927` bytes) are individually transcribed, deduplicated, and analyzed.
