[English](README.md) | [Polski](README.pl.md)

# Auggie Monthly Cost (Local)

A lightweight JetBrains IDE plugin that displays your current calendar-month **Auggie / Augment CLI** usage cost directly in the bottom **Status Bar** — **100% locally and offline**, with no API tokens or network calls.

---

## Key Features

* **Bottom Status Bar Widget (`Auggie: $12.34`):** Shows your current calendar-month spend in USD across all local projects (or only the currently open project), including the configurable System & Context Engine estimate when enabled.
* **100% Local & Offline (No API Token):** Reads session log files directly from your local machine (`~/.augment/sessions-v2`), without requiring Augment API tokens or sending any data off your computer.
* **System & Context Engine Overhead Estimate:** Because local session logs omit System & Context Engine charges, the plugin adds a configurable percentage overhead (enabled by default at `10%`, supporting fractional values like `12.6%`) to the status bar total, `Today` total, and budget tracking, while displaying **Usage (logs)** and **System & Context Engine (`<X>%`)** separately in the tooltip and popup report.
* **User-Configured Monthly Budget:** Set an optional monthly USD budget and warning threshold (default `80%`) to color-code the status bar indicator (default → warning amber → exceeded red) and optionally receive a once-per-month IDE notification.
* **Rich Hover Tooltip & Click Breakdown Popup:**
  * Hover for monthly spend, budget progress, today's spend, request count, active scope, and last refresh timestamp.
  * Left-click the widget to open a popup with monthly & daily totals, token/credit counters, budget progress bar, **Top Projects** and **Top Models** breakdowns, plus **Refresh Now**, **Settings...**, and **Open Sessions Folder** actions.
* **Zero Extra JSON Dependencies:** Uses IntelliJ Platform's bundled `com.google.gson.JsonParser` paired with a streaming JSON object reader (`JsonObjectStreamReader`) that safely handles `.jsonl`, concatenated multi-line JSON files, incomplete in-flight writes, and non-JSON files.
* **Low Overhead & Non-Blocking:** All file scanning and parsing run off the UI thread (`Dispatchers.IO`) without IntelliJ VFS indexing, using `mtime` pruning, `WatchService` + periodic fallback polling, and `FileChannel` incremental byte-offset tailing.

---

## Compatibility & Requirements

* **Supported IDEs:** JetBrains IDEs **2025.3+** (`sinceBuild = "253"`), verified compatible with `2025.3` and `2026.1`–`2026.3` via `verifyPlugin` (depends only on `com.intellij.modules.platform`, so it works in IntelliJ IDEA, WebStorm, PyCharm, GoLand, Rider, CLion, RustRover, etc.).
* **To install a pre-built release:** No JDK, Gradle, or repository clone required — download the `.zip` from **GitHub Releases** and install it in your IDE.
* **To build from source:** **JDK 21** (Gradle Wrapper `./gradlew` / `gradlew.bat` is included in the repository — no separate Gradle installation is required).

---

## Downloading Pre-built `.zip` from GitHub (Recommended)

Instead of compiling on every machine, you can download a ready-to-install `.zip` built automatically by GitHub Actions:

1. **From GitHub Releases (stable versions):**
   Open the repository's [**Releases**](https://github.com/czeczekmichal/auggie-cost-plugin/releases) page and download `auggie-cost-plugin-<version>.zip` from the latest release assets.
2. **From GitHub Actions (latest `main` / PR builds):**
   Open the [**Actions**](https://github.com/czeczekmichal/auggie-cost-plugin/actions) tab → select the latest green **CI** workflow run → download the **`auggie-cost-plugin-zip`** artifact.

### Publishing a New Release (Maintainers)

* **Via Git tag:**
  ```bash
  git tag v0.1.0
  git push origin v0.1.0
  ```
* **Or manually in GitHub UI:** Go to **Actions → Release Plugin → Run workflow**, optionally enter a version (or leave blank to use `pluginVersion` from `gradle.properties`) and optionally check **`Run IntelliJ Plugin Verifier`** if you also want full multi-IDE API verification, then click **Run workflow**.

The release workflow runs `./gradlew test buildPlugin` (plus `./gradlew verifyPlugin` when the checkbox is enabled) and attaches the `.zip` directly to a GitHub Release.

---

## Building the Plugin `.zip` from Source

1. **Clone the repository:**
   ```bash
   git clone https://github.com/czeczekmichal/auggie-cost-plugin.git
   cd auggie-cost-plugin
   ```

2. **Ensure JDK 21 is active** (if your default `java` is a different version, point `JAVA_HOME` to JDK 21):
   * **macOS / Linux:**
     ```bash
     export JAVA_HOME=/path/to/jdk-21
     ./gradlew buildPlugin
     ```
   * **Windows (PowerShell):**
     ```powershell
     $env:JAVA_HOME = "C:\Path\To\jdk-21"
     .\gradlew.bat buildPlugin
     ```
   * **Windows (Command Prompt):**
     ```cmd
     set JAVA_HOME=C:\Path\To\jdk-21
     gradlew.bat buildPlugin
     ```

3. **Locate the generated archive:**
   After the build finishes, the installable plugin archive is created at:
   ```text
   build/distributions/auggie-cost-plugin-0.1.0.zip
   ```

### Useful Development & Verification Commands

* **Run all unit & IntelliJ Platform tests:**
  ```bash
  ./gradlew test
  ```
* **Run JetBrains Plugin Verifier against recommended IDE builds:**
  ```bash
  ./gradlew verifyPlugin
  ```
* **Launch a sandboxed IntelliJ IDEA instance with the plugin installed:**
  ```bash
  ./gradlew runIde
  ```

---

## Installing in IntelliJ IDEA (and Other JetBrains IDEs)

1. Download `auggie-cost-plugin-<version>.zip` from [**GitHub Releases**](https://github.com/czeczekmichal/auggie-cost-plugin/releases) (or build `build/distributions/auggie-cost-plugin-0.1.0.zip` locally).
2. Open your JetBrains IDE (`2025.3+`).
3. Go to **Settings / Preferences** (`Ctrl+Alt+S` on Windows/Linux, `Cmd+,` on macOS) → **Plugins**.
4. Click the **⚙️ (gear icon)** at the top right of the Plugins panel and select **Install Plugin from Disk...**.
5. Choose the downloaded `auggie-cost-plugin-*.zip` file and confirm.
6. Restart the IDE if prompted (the plugin also supports dynamic loading).
7. Look at the **bottom-right Status Bar** — you will see **`Auggie: $...`** (or `Auggie: --` if no local `sessions-v2` directory exists yet).

---

## Configuration & Data Handling

Open **Settings / Preferences → Tools → Auggie Monthly Cost (Local)**:

* **Data Source (Local Only):**
  * **Sessions directory:** Leave empty to auto-detect local session directories (`~/.augment/sessions-v2` / `%USERPROFILE%\.augment\sessions-v2`, with fallbacks such as `~/augment/sessions-v2` and OS app-data directories), or select a custom folder.
  * **Test Scan:** Immediately scans the selected/detected folder and displays the file count and current-month total.
* **System & Context Engine (Estimated):**
  * **Include estimated System & Context Engine cost:** Enabled by default. Adds an estimated percentage overhead on top of logged usage costs to account for System & Context Engine charges not recorded in local `sessions-v2` files. The resulting total is reflected in the status bar widget, `Today` total, budget progress/alerts, and **Test Scan**.
  * **Overhead percentage (%):** Percentage from `0` to `1000` (default `10`; fractional values such as `12.6` are supported). When enabled, the hover tooltip and breakdown popup display **Usage (logs)** alongside a dedicated **System & Context Engine (`<X>%`)** item showing the configured percentage and calculated USD cost, while **Top Projects** and **Top Models** continue to show raw direct log totals.
* **Monthly Budget:**
  * **Monthly budget (USD):** Optional monthly spending cap (blank or `0` disables budget tracking).
  * **Warning threshold (%):** Percentage (`1–100`, default `80`) at which the status bar text switches to the warning color.
  * **Show notification once per month when budget threshold is reached:** Enables/disables one-time monthly IDE balloon alerts when reaching the warning threshold or `100%` of the budget.
* **Display & Behavior:**
  * **Refresh interval (seconds):** Fallback polling interval (`5–3600`, default `15`; filesystem changes also trigger debounced updates via `WatchService`).
  * **Decimal places:** Display `$0.00` (`2`) or `$0.0000` (`4`).
  * **Use UTC timezone instead of local system timezone:** Controls which calendar day/month boundary applies to timestamps.
  * **Show cost for current project only:** Filters the status bar and popup to the active IDE project's `cwd` instead of all local projects on this machine.

### Privacy & Disk Usage

* **Local machine scope:** Only local session logs on the current workstation are included (cloud agents, CI runs, or other machines are not tracked).
* **Exact math & deduplication:** Parses `billingMetadata.cost_usd` (falling back to `usage.cost.total`) using `BigDecimal`, applies any configured System & Context Engine percentage in `BigDecimal`, and deduplicates globally by `transaction_id` / `requestId`.
* **Minimal disk footprint:** Parsed turn records are cached **in memory only** for the current calendar month; the only file written by the plugin is JetBrains' standard settings file (`auggieCost.xml` in the IDE configuration directory).

---

## Project Structure

```text
src/main/kotlin/com/github/mc/auggiecost/
├── data/       # Streaming JSON reader, Gson parser, path resolver, monthly BigDecimal aggregator
├── service/    # App-level service, incremental FileChannel cache, WatchService, budget alerts
├── settings/   # PersistentStateComponent (auggieCost.xml) & Kotlin UI DSL v2 settings panel
└── ui/         # StatusBarWidgetFactory, CustomStatusBarWidget, formatting helpers, breakdown JBPopup
```
