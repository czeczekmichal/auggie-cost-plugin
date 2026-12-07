[English](README.md) | [Polski](README.pl.md)

# Auggie Monthly Cost (Local)

A lightweight, **100% local and offline** solution for tracking your current calendar-month **Auggie CLI (`1.2.0+`)** usage cost — with no API tokens or network calls.

This repository provides **two ways** to monitor your local monthly spend:

1. **JetBrains IDE Plugin** *(this project's root)* — displays `Auggie: $...` in the bottom IDE **Status Bar** with hover tooltip, budget alerts, and click-to-open breakdown popup.
2. **Auggie CLI Extension (PowerShell / Terminal)** — a zero-dependency JavaScript extension for `auggie` (`~/.augment/extensions/monthly-cost.js`) that displays the monthly cost directly in the **bottom status line** of the Auggie terminal UI and adds the `/monthly-cost` breakdown command. See [**`auggie-cli-extension/README.md`**](auggie-cli-extension/README.md) ([Polski](auggie-cli-extension/README.pl.md)).

---

## Preview

### IDE Status Bar Widget

![JetBrains IDE status bar displaying Auggie monthly cost](docs/images/auggiePlugin.png)

### Breakdown Popup

![JetBrains IDE popup showing monthly, daily, budget, project, and model breakdowns](docs/images/auggiePluginMoreDetails.png)

---

## Key Features

* **Bottom Status Bar Widget (`Auggie: $12.34`):** Shows your current calendar-month spend in USD across all local projects (or only the currently open project), including the configurable System & Context Engine estimate when enabled.
* **100% Local & Offline (No API Token):** Reads session log files directly from your local machine (`~/.augment/sessions-v2`), without requiring Augment API tokens or sending any data off your computer.
* **System & Context Engine Overhead Estimate:** Because local session logs omit System & Context Engine charges, the plugin adds a configurable percentage overhead (enabled by default at `10%`, supporting fractional values like `12.6%`) to the status bar total, `Today` total, and budget tracking, while displaying **Usage (logs)** and **System & Context Engine (`<X>%`)** separately in the tooltip and popup report.
* **User-Configured Monthly Budget:** Set an optional monthly USD budget, warning threshold (default `80%`), and critical red threshold (default `90%`) to color-code the status bar indicator (`<80%` default → `>=80%` yellow/amber → `>=90%` / `>=100%` red) and optionally receive one-time IDE notifications.
* **Rich Hover Tooltip & Click Breakdown Popup:**
  * Hover for monthly spend, budget progress, today's spend, request count, active scope, and last refresh timestamp.
  * Left-click the widget to open a popup with monthly & daily totals, token/credit counters, budget progress bar, **Top Projects** and **Top Models** breakdowns, plus **Refresh Now**, **Settings...**, and **Open Sessions Folder** actions.
* **Zero Extra JSON Dependencies:** Uses IntelliJ Platform's bundled Gson parser with streaming object reading that safely handles `.jsonl`, concatenated multi-line JSON files, incomplete in-flight writes, and non-JSON files.
* **Low Overhead & Non-Blocking:** All file scanning and parsing run off the UI thread without IntelliJ VFS indexing, using `mtime` pruning, filesystem watching + periodic fallback polling, and incremental byte-offset tailing.

---

## Compatibility & Requirements

* **Supported Auggie CLI:** **Auggie CLI `1.2.0+`** (the `1.2.x+` architecture that writes local session logs to `~/.augment/sessions-v2`). Legacy `0.x` versions (using `~/.augment/sessions` without `-v2`) are not supported; after upgrading to `1.2.0+`, older sessions can be migrated using `/import-legacy-sessions` inside Auggie CLI.
* **Supported IDEs:** JetBrains IDEs **2025.3+** (`sinceBuild = "253"`), verified compatible with `2025.3` and `2026.1`–`2026.3` via `verifyPlugin` (depends only on `com.intellij.modules.platform`, so it works in IntelliJ IDEA, WebStorm, PyCharm, GoLand, Rider, CLion, RustRover, etc.).
* **To install a pre-built release:** No JDK, Gradle, or repository clone required — download the `.zip` from **GitHub Releases** and install it in your IDE.
* **To build from source:** **JDK 21** (Gradle Wrapper `./gradlew` / `gradlew.bat` is included in the repository — no separate Gradle installation is required).

---

## Installation (Recommended)

1. Download `auggie-cost-plugin-<version>.zip` from [**GitHub Releases**](https://github.com/czeczekmichal/auggie-cost-plugin/releases) (or build it from source below).
2. Open your JetBrains IDE (`2025.3+`).
3. Go to **Settings / Preferences** (`Ctrl+Alt+S` on Windows/Linux, `Cmd+,` on macOS) → **Plugins**.
4. Click the **⚙️ (gear icon)** at the top right of the Plugins panel and select **Install Plugin from Disk...**.
5. Choose the downloaded `auggie-cost-plugin-*.zip` file and confirm.
6. Restart the IDE if prompted (the plugin also supports dynamic loading).
7. Look at the **bottom-right Status Bar** — you will see **`Auggie: $...`** (or `Auggie: --` if no local `sessions-v2` directory exists yet).

### Updating an Existing Installation

You do **not** need to uninstall the previous version first — IntelliJ matches the plugin by its ID (`com.github.mc.auggiecost`) and preserves your existing settings in `auggieCost.xml`.

1. Download the new `auggie-cost-plugin-<version>.zip` from [**GitHub Releases**](https://github.com/czeczekmichal/auggie-cost-plugin/releases) (or build it from source).
2. Open **Settings / Preferences** (`Ctrl+Alt+S` on Windows/Linux, `Cmd+,` on macOS) → **Plugins** → **⚙️** → **Install Plugin from Disk...** (or drag and drop the `.zip` file onto the IDE window).
3. Select the new `.zip` archive, click **OK**, and click **Restart IDE** when prompted.
4. Confirm the updated version number under **Settings / Preferences → Plugins → Installed → Auggie Monthly Cost (Local)**.

---

## Building from Source (Optional)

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
   build/distributions/auggie-cost-plugin-<version>.zip
   ```

### Development & Verification Commands

* **Run all unit & IntelliJ Platform tests:** `./gradlew test`
* **Run JetBrains Plugin Verifier:** `./gradlew verifyPlugin`
* **Launch a sandboxed IDE with the plugin installed:** `./gradlew runIde`

---

## Configuration & Data Handling

Open **Settings / Preferences → Tools → Auggie Monthly Cost (Local)**:

* **Data Source (Local Only):**
  * **Sessions directory:** Leave empty to auto-detect local session directories (`~/.augment/sessions-v2` / `%USERPROFILE%\.augment\sessions-v2`, with fallbacks such as `~/augment/sessions-v2` and OS app-data directories), or select a custom folder.
  * **Test Scan:** Immediately scans the selected/detected folder and displays the file count and current-month total.
* **System & Context Engine (Estimated):**
  * **Include estimated System & Context Engine cost:** Enabled by default. Adds an estimated percentage overhead on top of logged usage costs to account for System & Context Engine charges not recorded in local `sessions-v2` files. The resulting total is reflected in the status bar widget, `Today` total, budget progress/alerts, and **Test Scan**.
  * **Overhead percentage (%):** Percentage from `0` to `1000` (default `10`; fractional values such as `12.6` are supported). When enabled, the hover tooltip displays **Usage (logs)** and **System & Context Engine (`<X>%`)** under both monthly spend and `Today` (while keeping the Status Bar compact as `Auggie: $...`), and the popup displays them for monthly spend, while **Top Projects** and **Top Models** continue to show raw direct log totals.
* **Monthly Budget:**
  * **Monthly budget (USD):** Optional monthly spending cap (blank or `0` disables budget tracking).
  * **Warning threshold (%):** Percentage (`1–100`, default `80`) at which the status bar text switches to yellow/amber.
  * **Critical (red) threshold (%):** Percentage (`1–100`, default `90`) at which the status bar text switches to red.
  * **Show notification once per month when budget threshold is reached:** Enables/disables one-time monthly IDE balloon alerts when reaching the warning, critical, or `100%` budget threshold.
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
├── auggie-cli-extension/               # Zero-dependency Auggie CLI extension (PowerShell/terminal status + /monthly-cost)
├── docs/images/                        # Documentation screenshots
└── src/main/kotlin/com/github/mc/auggiecost/
    ├── data/       # Streaming JSON reader, Gson parser, path resolver, monthly BigDecimal aggregator
    ├── service/    # App-level service, incremental FileChannel cache, WatchService, budget alerts
    ├── settings/   # PersistentStateComponent (auggieCost.xml) & Kotlin UI DSL v2 settings panel
    └── ui/         # StatusBarWidgetFactory, CustomStatusBarWidget, formatting helpers, breakdown JBPopup
```
