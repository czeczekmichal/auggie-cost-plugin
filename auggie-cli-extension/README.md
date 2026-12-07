[English](README.md) | [Polski](README.pl.md)

# Auggie Monthly Cost — CLI Extension (PowerShell / Terminal)

A zero-dependency **Auggie CLI (`1.2.0+`)** extension that displays your current calendar-month local usage cost directly in the **bottom status line** of the Auggie terminal UI, and provides a `/monthly-cost` command with the same breakdown view as the JetBrains IDE plugin — **100% locally and offline**, with separate configuration from the IDE plugin.

---

## Preview

### Bottom Terminal Status Line

![Auggie CLI bottom status line showing monthly and today cost breakdown](../docs/images/auggieCLI.png)

### Interactive `/monthly-cost` Breakdown Overlay

![Auggie CLI /monthly-cost interactive terminal overlay](../docs/images/auggieCLI-moreDetails.png)

---

## Features

* **Bottom Terminal Status Line:** Automatically displays `Auggie Month: $50.20 (model $45.64 / sys $4.56) • Today: $5.50 (model $5.00 / sys $0.50)` at the bottom of the interactive Auggie TUI (or `Auggie Month: $50.20/$60.00 (83.7%, model $45.64 / sys $4.56) • Today: $5.50 (model $5.00 / sys $0.50)` when a monthly budget is configured). The `(model ... / sys ...)` breakdown automatically disappears when `includeSystemAndContextEngineCost` is `false`. Status text turns yellow at `>= 80%` and red at `>= 90%` (default thresholds).
* **Interactive `/monthly-cost` Breakdown Overlay:** Opens a centered terminal report with:
  * **This month** total (with requests, tokens, and credits)
  * **Usage (logs)** and dedicated **System & Context Engine (`<X>%`)** estimate (enabled by default at `10%`, fractional percentages like `12.6%` supported)
  * **Today** spend & request count
  * **Monthly Budget** progress bar (when configured)
  * **Top Projects** & **Top Models** (direct log usage)
  * Quick shortcuts inside the overlay: `[r]` Refresh, `[p]` Toggle project scope (`All local projects` ↔ `Current project`), `[Esc/Enter/q]` Close.
* **Live Updates During Sessions:** Refreshes on startup (`session_start`), after every assistant turn (`turn_end` / `agent_end`), on session switches, and on a configurable background interval using incremental byte-offset reading (`fs.readSync`) without re-reading unchanged files.
* **Exact Decimal Math & Zero Dependencies:** Uses `BigInt` scaled arithmetic (no floating-point drift) and Node.js built-in modules only — no `npm install` required.
* **Separate Configuration:** Configured via its own `~/.augment/monthly-cost.json` (`%USERPROFILE%\.augment\monthly-cost.json`) file, completely independent of the JetBrains plugin.

---

## Requirements

* **Auggie CLI `1.2.0+`** (with `~/.augment/sessions-v2` and extension support; legacy `0.x` is not supported)
* **Node.js** (already installed alongside Auggie CLI)
* Works in **Windows PowerShell**, **Windows Terminal**, **macOS**, and **Linux** terminals (including SSH and IDE built-in terminals).

---

## Installation

1. **Create the `extensions` directory** inside your `.augment` folder (`~/.augment/extensions` on macOS/Linux, or `%USERPROFILE%\.augment\extensions` on Windows).
2. **Add the [`monthly-cost.js`](monthly-cost.js) file** into that `extensions` folder (`~/.augment/extensions/monthly-cost.js` / `%USERPROFILE%\.augment\extensions\monthly-cost.js`) — you can place the downloaded file there manually or copy it from the cloned repository using the commands below:

* **Windows (PowerShell):**
  ```powershell
  New-Item -ItemType Directory -Force -Path "$env:USERPROFILE\.augment\extensions" | Out-Null
  Copy-Item .\auggie-cli-extension\monthly-cost.js "$env:USERPROFILE\.augment\extensions\monthly-cost.js"
  ```
* **macOS / Linux:**
  ```bash
  mkdir -p ~/.augment/extensions
  cp ./auggie-cli-extension/monthly-cost.js ~/.augment/extensions/monthly-cost.js
  ```

### Verify in PowerShell / Terminal

3. Start Auggie in **PowerShell** (or your terminal):
   ```powershell
   auggie
   ```
4. **Verify that the cost information appears:** check the **bottom status line** of the interactive Auggie TUI for `Auggie Month: $... (Today: $...)`, and optionally run `/monthly-cost` inside the session to confirm that the breakdown overlay opens.

*(Note: By default, the extension adds an estimated **10% System & Context Engine** cost. To change this percentage, run `/monthly-cost config` inside Auggie and edit `"systemAndContextEnginePercent"` in the generated `monthly-cost.json` file — see [Configuration](#configuration-monthly-costjson) below. In headless `--print` mode, Auggie does not render the interactive TUI footer; use Auggie's built-in `--show-cost` flag for non-interactive runs.)*

---

## Updating from GitHub (One Command)

To update (or install without cloning the repository) `monthly-cost.js` directly into `~/.augment/extensions` (`%USERPROFILE%\.augment\extensions`), run:

* **Windows (PowerShell):**
  ```powershell
  & { $ErrorActionPreference = "Stop"; $d = "$env:USERPROFILE\.augment\extensions"; New-Item -ItemType Directory -Force -Path $d | Out-Null; Invoke-WebRequest -UseBasicParsing -Uri "https://raw.githubusercontent.com/czeczekmichal/auggie-cost-plugin/main/auggie-cli-extension/monthly-cost.js" -OutFile "$d\monthly-cost.js.tmp"; Move-Item -Force "$d\monthly-cost.js.tmp" "$d\monthly-cost.js" }
  ```
* **macOS / Linux:**
  ```bash
  mkdir -p ~/.augment/extensions && curl -fsSL "https://raw.githubusercontent.com/czeczekmichal/auggie-cost-plugin/main/auggie-cli-extension/monthly-cost.js" -o ~/.augment/extensions/monthly-cost.js.tmp && mv -f ~/.augment/extensions/monthly-cost.js.tmp ~/.augment/extensions/monthly-cost.js
  ```

Your existing `~/.augment/monthly-cost.json` settings are preserved. If `auggie` is currently running, restart it to load the updated script.

---

## Commands

Inside interactive `auggie`:

* `/monthly-cost` — opens the interactive monthly cost breakdown overlay.
* `/monthly-cost refresh` — forces an immediate rescan and shows the refreshed totals.
* `/monthly-cost config` — creates `~/.augment/monthly-cost.json` with default values (if it does not exist yet) and prints its full path.
* `/monthly-cost help` — prints command usage.

---

## Configuration (`monthly-cost.json`)

No configuration file is needed to get started — out of the box, the extension uses default settings, including a **default `10%` overhead for System & Context Engine** (matching the IntelliJ plugin).

To change the `System & Context Engine` percentage or customize other settings:
1. Run `/monthly-cost config` inside interactive `auggie` — this creates the config file with default values (if it does not exist yet) and prints its exact path:
   * **Windows:** `%USERPROFILE%\.augment\monthly-cost.json`
   * **macOS / Linux:** `~/.augment/monthly-cost.json` (or `$AUGMENT_HOME/monthly-cost.json`)
2. Open that file and edit `"systemAndContextEnginePercent"` (e.g. from `"10"` to `"12.6"` or `"0"`), or set `"includeSystemAndContextEngineCost": false` to disable the estimate completely.
3. Save the file — changes are picked up automatically on the next turn, timer tick, or `/monthly-cost refresh` without restarting `auggie`.

```json
{
  "customSessionsPath": "",
  "includeSystemAndContextEngineCost": true,
  "systemAndContextEnginePercent": "10",
  "monthlyBudgetUsd": "",
  "warningThresholdPercent": 80,
  "criticalThresholdPercent": 90,
  "refreshIntervalSeconds": 15,
  "decimalPlaces": 2,
  "useUtcTimezone": false,
  "currentProjectOnly": false
}
```

### Settings Reference

| Key | Default | Description |
|---|---|---|
| `customSessionsPath` | `""` | Custom `sessions-v2` folder path (supports `~/`). Leave empty to auto-detect `~/.augment/sessions-v2` and OS fallbacks. |
| `includeSystemAndContextEngineCost` | `true` | Adds an estimated System & Context Engine percentage on top of direct session log costs (when `false`, `(model ... / sys ...)` is hidden from the status bar). |
| `systemAndContextEnginePercent` | `"10"` | Overhead percentage (`0` to `1000`; fractional values such as `"12.6"` are supported). |
| `monthlyBudgetUsd` | `""` | Optional monthly USD spending limit (empty or `"0"` disables budget tracking). |
| `warningThresholdPercent` | `80` | Budget usage percentage (`1–100`) at which the status line switches to warning (yellow) color. |
| `criticalThresholdPercent` | `90` | Budget usage percentage (`1–100`) at which the status line switches to critical (red) color. |
| `refreshIntervalSeconds` | `15` | Background polling interval in seconds (`5–3600`); turns also refresh immediately after each assistant reply. |
| `decimalPlaces` | `2` | USD display precision (`2` for `$0.00` or `4` for `$0.0000`). |
| `useUtcTimezone` | `false` | Use UTC instead of the local system timezone for day and month boundaries. |
| `currentProjectOnly` | `false` | Filter totals to the current working directory (`cwd`) instead of all local projects. |

Changes saved to `monthly-cost.json` are picked up automatically on the next turn, timer tick, or `/monthly-cost refresh` — no need to restart `auggie`.

---

## Running Tests

```bash
cd auggie-cli-extension
node --test
```
