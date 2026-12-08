import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

import auggieMonthlyCostExtension, {
    DEFAULT_CONFIG,
    MonthlyCostTracker,
    aggregateMonthlyCost,
    buildMonthlyCostReportLines,
    discoverSessionFiles,
    ensureConfigFile,
    formatCompactScaled,
    formatStatusBarText,
    formatUsdScaled,
    loadConfigFromFile,
    multiplyScaledByPercent,
    normalizeOverlayKey,
    parseDecimalScaled,
    parseSessionFile,
    readJsonObjectsFromFile,
    resolveRoots,
    sanitizeTerminalText,
} from "./monthly-cost.js";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const FIXTURE_PATH = path.resolve(__dirname, "../src/test/resources/fixtures/gemini-code-1796134754155.json");

async function withTempDir(fn) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "auggie-cli-ext-test-"));
    try {
        return await fn(dir);
    } finally {
        fs.rmSync(dir, { recursive: true, force: true });
    }
}

test("exact decimal math avoids float drift and applies fractional overhead", () => {
    const a = parseDecimalScaled("0.1");
    const b = parseDecimalScaled("0.2");
    assert.equal(formatUsdScaled(a + b, 2), "$0.30");
    assert.equal(formatUsdScaled(a + b, 4), "$0.3000");

    const base = parseDecimalScaled("10.00");
    const pct12_6 = parseDecimalScaled("12.6");
    const overhead = multiplyScaledByPercent(base, pct12_6);
    assert.equal(formatUsdScaled(overhead, 2), "$1.26");
    assert.equal(formatCompactScaled(parseDecimalScaled("10.00")), "10");
    assert.equal(formatCompactScaled(pct12_6), "12.6");
});

test("parses repository sample fixture into 23 objects and exact 7 turns summing to $0.077397376", () => {
    const stream = readJsonObjectsFromFile(FIXTURE_PATH);
    assert.equal(stream.isNonJson, false);
    assert.equal(stream.objects.length, 23);

    const parsed = parseSessionFile(FIXTURE_PATH);
    assert.equal(parsed.isNonJson, false);
    assert.equal(parsed.sessionId, "00000000-0000-4000-8000-000000000001");
    assert.equal(parsed.sessionCwd, "C:/Users/...");
    assert.equal(parsed.turns.length, 7);

    const rawSum = parsed.turns.reduce((acc, t) => acc + t.costScaled, 0n);
    assert.equal(rawSum, parseDecimalScaled("0.077397376"));
    assert.equal(formatUsdScaled(rawSum, 2), "$0.08");
    assert.equal(formatUsdScaled(rawSum, 4), "$0.0774");

    // 0.077397376 + 10% = 0.0851371136 -> $0.09 (2 decimals), $0.0851 (4 decimals)
    const summary = aggregateMonthlyCost({
        turns: parsed.turns,
        nowMs: Date.parse("2026-12-01T15:00:00Z"),
        useUtcTimezone: true,
        systemAndCeOverheadPercentScaled: parseDecimalScaled("10"),
    });
    assert.equal(formatUsdScaled(summary.rawMonthlyCostScaled, 4), "$0.0774");
    assert.equal(formatUsdScaled(summary.monthlyCostScaled, 2), "$0.09");
    assert.equal(formatUsdScaled(summary.monthlyCostScaled, 4), "$0.0851");
});

test("streaming reader handles UTF-8 BOM, tiny buffer splits, incomplete trailing writes, and binary files", async () => {
    await withTempDir((dir) => {
        const bomFile = path.join(dir, "bom-utf8.jsonl");
        const bom = Buffer.from([0xef, 0xbb, 0xbf]);
        const jsonPart = Buffer.from('{"a":"zażółć { } \\"ok\\""}\n{"b":"🚀"}\n', "utf8");
        fs.writeFileSync(bomFile, Buffer.concat([bom, jsonPart]));

        for (const bufSize of [1, 2, 3, 7]) {
            const res = readJsonObjectsFromFile(bomFile, 0, bufSize);
            assert.equal(res.isNonJson, false);
            assert.equal(res.objects.length, 2);
            assert.deepEqual(JSON.parse(res.objects[0].rawJson), { a: 'zażółć { } "ok"' });
            assert.deepEqual(JSON.parse(res.objects[1].rawJson), { b: "🚀" });
        }

        const tailFile = path.join(dir, "tail.jsonl");
        const line1 = '{"type":"session","id":"s1","cwd":"/work/demo"}';
        const partial = '{"type":"message","id":"m1","timestamp":"2026-12-07T10:00:00Z","message":{"role":"assistant",';
        fs.writeFileSync(tailFile, `${line1}\n${partial}`, "utf8");

        const pass1 = parseSessionFile(tailFile, 0);
        assert.equal(pass1.turns.length, 0);
        assert.equal(pass1.sessionCwd, "/work/demo");
        assert.equal(pass1.nextByteOffset, Buffer.byteLength(line1, "utf8"));

        const rest = '"model":"gpt-5","billingMetadata":{"transaction_id":"tx-1","cost_usd":"1.50"}}}\n';
        fs.appendFileSync(tailFile, rest, "utf8");

        const pass2 = parseSessionFile(tailFile, pass1.nextByteOffset, pass1.sessionCwd, pass1.sessionId);
        assert.equal(pass2.turns.length, 1);
        assert.equal(pass2.turns[0].dedupKey, "tx-1");
        assert.equal(pass2.turns[0].projectKey, "/work/demo");
        assert.equal(formatUsdScaled(pass2.turns[0].costScaled, 2), "$1.50");

        const binaryFile = path.join(dir, ".DS_Store");
        fs.writeFileSync(binaryFile, Buffer.from([0x00, 0x00, 0x01, 0x42]));
        const binRes = readJsonObjectsFromFile(binaryFile);
        assert.equal(binRes.isNonJson, true);
    });
});

test("separate config loading, defaults, validation, and incremental MonthlyCostTracker", async () => {
    await withTempDir((dir) => {
        const augmentDir = path.join(dir, ".augment");
        const sessionsRoot = path.join(augmentDir, "sessions-v2");
        const projDir = path.join(sessionsRoot, "--work--alpha--");
        fs.mkdirSync(projDir, { recursive: true });

        const configPath = path.join(augmentDir, "monthly-cost.json");
        const missing = loadConfigFromFile(configPath);
        assert.equal(missing.exists, false);
        assert.deepEqual(missing.config, DEFAULT_CONFIG);
        assert.equal(missing.config.includeSystemAndContextEngineCost, true);
        assert.equal(missing.config.systemAndContextEnginePercent, "10");

        const created = ensureConfigFile(configPath);
        assert.equal(created.created, true);
        assert.equal(fs.existsSync(configPath), true);

        const sessionFile = path.join(projDir, "s1.jsonl");
        fs.writeFileSync(
            sessionFile,
            '{"type":"session","id":"s1","cwd":"/work/alpha"}\n'
            + '{"type":"message","id":"m1","timestamp":"2026-12-07T09:00:00Z","message":{"role":"assistant","model":"claude-sonnet-4","usage":{"totalTokens":1200},"billingMetadata":{"transaction_id":"tx-a","cost_usd":"10.00","credits_consumed":"2"}}}\n',
            "utf8",
        );

        let nowMs = Date.parse("2026-12-07T12:00:00Z");
        const tracker = new MonthlyCostTracker({
            env: { AUGMENT_HOME: augmentDir },
            homeDir: dir,
            nowFn: () => nowMs,
            configPath,
        });

        // Write custom separate config: UTC, 12.6% System & CE, $12.00 budget, 80% warning / 90% critical
        fs.writeFileSync(
            configPath,
            JSON.stringify({
                includeSystemAndContextEngineCost: true,
                systemAndContextEnginePercent: "12.6",
                monthlyBudgetUsd: "12.00",
                warningThresholdPercent: 80,
                criticalThresholdPercent: 90,
                useUtcTimezone: true,
                decimalPlaces: 2,
            }),
            "utf8",
        );

        const snap1 = tracker.refresh({ cwd: "/work/alpha" });
        assert.equal(snap1.summary.monthlyRequests, 1);
        assert.equal(formatUsdScaled(snap1.summary.rawMonthlyCostScaled, 2), "$10.00");
        assert.equal(formatUsdScaled(snap1.summary.systemAndCeMonthlyCostScaled, 2), "$1.26");
        assert.equal(formatUsdScaled(snap1.summary.monthlyCostScaled, 2), "$11.26");
        assert.equal(snap1.summary.budgetStatus, "CRITICAL"); // 11.26 / 12.00 = 93.8% >= 90%

        // Append turn in another project and bump mtime
        const otherFile = path.join(sessionsRoot, "--work--beta--", "s2.jsonl");
        fs.mkdirSync(path.dirname(otherFile), { recursive: true });
        fs.writeFileSync(
            otherFile,
            '{"type":"session","id":"s2","cwd":"/work/beta"}\n'
            + '{"type":"message","id":"m2","timestamp":"2026-12-07T11:00:00Z","message":{"role":"assistant","model":"gpt-5","usage":{"totalTokens":800},"billingMetadata":{"transaction_id":"tx-b","cost_usd":"5.00"}}}\n',
            "utf8",
        );

        const snap2 = tracker.refresh({ cwd: "/work/alpha" });
        assert.equal(formatUsdScaled(snap2.summary.rawMonthlyCostScaled, 2), "$15.00");
        assert.equal(formatUsdScaled(snap2.summary.monthlyCostScaled, 2), "$16.89");
        assert.equal(snap2.summary.budgetStatus, "EXCEEDED");

        // Filter to current project only
        tracker.scopeOverride = true;
        const scopedSnap = tracker.refresh({ cwd: "/work/alpha" });
        assert.equal(formatUsdScaled(scopedSnap.summary.monthlyCostScaled, 2), "$11.26");
        assert.equal(scopedSnap.summary.byProject.length, 1);
        assert.equal(scopedSnap.summary.byProject[0].displayName, "alpha");

        // Month rollover resets to $0.00
        nowMs = Date.parse("2027-01-01T00:05:00Z");
        const janSnap = tracker.refresh({ cwd: "/work/alpha" });
        assert.equal(formatUsdScaled(janSnap.summary.monthlyCostScaled, 2), "$0.00");
        assert.equal(janSnap.summary.monthlyRequests, 0);
    });
});

test("Auggie extension registers footer status and /monthly-cost command with interactive overlay", async () => {
    await withTempDir(async (dir) => {
        const augmentDir = path.join(dir, ".augment");
        const sessionsRoot = path.join(augmentDir, "sessions-v2", "proj");
        fs.mkdirSync(sessionsRoot, { recursive: true });
        const nowIso = new Date().toISOString();
        fs.writeFileSync(
            path.join(sessionsRoot, "sess.jsonl"),
            '{"type":"session","id":"s1","cwd":"/repo/my-app"}\n'
            + `{"type":"message","id":"m1","timestamp":"${nowIso}","message":{"role":"assistant","model":"gpt-6-2-sol","usage":{"totalTokens":5000},"billingMetadata":{"transaction_id":"tx-1","cost_usd":"10.00"}}}\n`,
            "utf8",
        );

        const prevAugmentHome = process.env.AUGMENT_HOME;
        process.env.AUGMENT_HOME = augmentDir;
        try {
            const handlers = new Map();
            const commands = new Map();
            const pi = {
                on(evt, fn) {
                    if (!handlers.has(evt)) handlers.set(evt, []);
                    handlers.get(evt).push(fn);
                },
                registerCommand(name, def) {
                    commands.set(name, def);
                },
            };

            auggieMonthlyCostExtension(pi);
            assert.equal(commands.has("monthly-cost"), true);

            const statuses = new Map();
            const notifications = [];
            let customOverlayResult = null;
            const fakeTheme = {
                fg: (color, text) => {
                    const codes = {
                        accent: "\x1B[36m",
                        borderAccent: "\x1B[36m",
                        borderMuted: "\x1B[90m",
                        warning: "\x1B[33m",
                        error: "\x1B[31m",
                        muted: "\x1B[90m",
                        dim: "\x1B[2m",
                    };
                    return `${codes[color] ?? ""}${text}\x1B[39m`;
                },
                bold: (text) => `\x1B[1m${text}\x1B[22m`,
            };
            const compHandles = [];
            const ctx = {
                hasUI: true,
                cwd: "/repo/my-app",
                ui: {
                    theme: fakeTheme,
                    setStatus: (k, v) => statuses.set(k, v),
                    notify: (msg, type) => notifications.push({ msg, type }),
                    custom: async (factory, opts) => {
                        let closed = false;
                        const comp = factory(
                            { terminal: { rows: 40 }, requestRender: () => {} },
                            fakeTheme,
                            {},
                            () => { closed = true; },
                        );
                        compHandles.push(comp);
                        customOverlayResult = {
                            opts,
                            linesBeforeClose: comp.render(74),
                            toggleProject: () => {
                                comp.handleInput("p");
                                return comp.render(74).join("\n").replace(/\x1B\[[0-9;]*m/g, "");
                            },
                            refresh: () => {
                                comp.handleInput("r");
                                return comp.render(74).join("\n").replace(/\x1B\[[0-9;]*m/g, "");
                            },
                            close: () => {
                                comp.handleInput("\x1b");
                                return closed;
                            },
                        };
                    },
                },
            };

            for (const fn of handlers.get("session_start") ?? []) {
                await fn({}, ctx);
            }

            const statusText = statuses.get("auggie-monthly-cost");
            assert.ok(statusText, "Expected footer status to be set on session_start");
            assert.ok(statusText.includes("Auggie Month: $11.00"), `Unexpected status: ${statusText}`);

            const cmd = commands.get("monthly-cost");
            await cmd.handler("config", ctx);
            assert.equal(notifications.length, 1);
            assert.ok(notifications[0].msg.includes("monthly-cost.json"));

            await cmd.handler("", ctx);
            assert.ok(customOverlayResult);
            assert.equal(customOverlayResult.opts.overlay, true);
            const renderedText = customOverlayResult.linesBeforeClose.join("\n");
            const plainRendered = renderedText.replace(/\x1B\[[0-9;]*m/g, "");
            assert.ok(plainRendered.includes("Auggie Monthly Cost (Local)"));
            assert.ok(plainRendered.includes("Usage (logs)"));
            assert.ok(plainRendered.includes("System & Context Engine (10%)"));
            assert.ok(plainRendered.includes("$10.00"), `Missing $10.00 in:\n${plainRendered}`);
            assert.ok(plainRendered.includes("$1.00"));
            assert.ok(plainRendered.includes("$11.00"));
            assert.ok(plainRendered.includes("my-app"));
            assert.ok(plainRendered.includes("gpt-6-2-sol"));

            const scopedView = customOverlayResult.toggleProject();
            assert.ok(scopedView.includes("Current project (my-app)"));
            assert.ok(statuses.get("auggie-monthly-cost").includes("[my-app]"));

            const refreshedView = customOverlayResult.refresh();
            assert.ok(refreshedView.includes("Current project (my-app)"));
            assert.equal(customOverlayResult.close(), true);

            await cmd.handler("refresh", ctx);
            assert.ok(notifications.at(-1).msg.includes("Auggie monthly cost refreshed: $11.00"));

            await cmd.handler("help", ctx);
            assert.ok(notifications.at(-1).msg.includes("/monthly-cost"));

            for (const fn of handlers.get("session_shutdown") ?? []) {
                await fn({}, ctx);
            }
        } finally {
            if (prevAugmentHome === undefined) {
                delete process.env.AUGMENT_HOME;
            } else {
                process.env.AUGMENT_HOME = prevAugmentHome;
            }
        }
    });
});

test("buildMonthlyCostReportLines and formatStatusBarText format budget warning and root resolution", async () => {
    await withTempDir((dir) => {
        const augmentDir = path.join(dir, ".augment");
        const sessionsV2 = path.join(augmentDir, "sessions-v2");
        fs.mkdirSync(sessionsV2, { recursive: true });
        assert.deepEqual(resolveRoots(augmentDir, {}, dir, "win32"), [fs.realpathSync(sessionsV2)]);

        const snapshot = {
            summary: {
                year: 2026,
                month: 12,
                monthKey: "2026-12",
                dateKey: "2026-12-07",
                useUtcTimezone: false,
                monthlyCostScaled: parseDecimalScaled("42.00"),
                todayCostScaled: parseDecimalScaled("5.50"),
                rawMonthlyCostScaled: parseDecimalScaled("37.30"),
                rawTodayCostScaled: parseDecimalScaled("4.88"),
                systemAndCePercentScaled: parseDecimalScaled("12.6"),
                systemAndCeMonthlyCostScaled: parseDecimalScaled("4.70"),
                systemAndCeTodayCostScaled: parseDecimalScaled("0.62"),
                monthlyCreditsScaled: 0n,
                todayCreditsScaled: 0n,
                monthlyRequests: 12,
                todayRequests: 3,
                monthlyTokens: 45_200,
                byProject: [{ projectKey: "/repo/a", displayName: "a", costScaled: parseDecimalScaled("37.30"), creditsScaled: 0n, requestCount: 12 }],
                byModel: [{ model: "gpt-6-2-sol", costScaled: parseDecimalScaled("37.30"), creditsScaled: 0n, requestCount: 12 }],
                budgetScaled: parseDecimalScaled("50.00"),
                budgetUsagePercentScaled: parseDecimalScaled("84.0"),
                budgetStatus: "WARNING",
            },
            config: {
                ...DEFAULT_CONFIG,
                systemAndContextEnginePercent: "12.6",
                monthlyBudgetUsd: "50.00",
            },
            configPath: path.join(augmentDir, "monthly-cost.json"),
            configError: null,
            roots: [sessionsV2],
            scannedFileCount: 1,
            parsedJsonFileCount: 1,
            lastUpdatedMs: Date.parse("2026-12-07T14:00:00Z"),
            cwd: "/repo/a",
        };

        const fakeTheme = { fg: (c, t) => `[${c}:${t}]`, bold: (t) => t };
        const status = formatStatusBarText(snapshot, fakeTheme);
        assert.equal(
            status,
            "[warning:Auggie Month: $42.00/$50.00 (84.0%, model $37.30 / sys $4.70) • Today: $5.50 (model $4.88 / sys $0.62)]",
        );

        // >= 90% switches status bar and report to error (red)
        const criticalSnap = {
            ...snapshot,
            summary: {
                ...snapshot.summary,
                monthlyCostScaled: parseDecimalScaled("46.00"),
                rawMonthlyCostScaled: parseDecimalScaled("40.85"),
                systemAndCeMonthlyCostScaled: parseDecimalScaled("5.15"),
                budgetUsagePercentScaled: parseDecimalScaled("92.0"),
                budgetStatus: "CRITICAL",
            },
        };
        assert.equal(
            formatStatusBarText(criticalSnap, fakeTheme),
            "[error:Auggie Month: $46.00/$50.00 (92.0%, model $40.85 / sys $5.15) • Today: $5.50 (model $4.88 / sys $0.62)]",
        );

        // No budget with overhead enabled shows Option A without budget segment
        const noBudgetSnap = {
            ...snapshot,
            summary: {
                ...snapshot.summary,
                budgetScaled: null,
                budgetUsagePercentScaled: null,
                budgetStatus: "NONE",
            },
        };
        assert.equal(
            formatStatusBarText(noBudgetSnap, fakeTheme),
            "Auggie Month: $42.00 (model $37.30 / sys $4.70) • Today: $5.50 (model $4.88 / sys $0.62)",
        );

        // Disabling System & Context Engine removes the breakdown parentheses completely
        const noOverheadSnap = {
            ...snapshot,
            config: {
                ...snapshot.config,
                includeSystemAndContextEngineCost: false,
            },
            summary: {
                ...snapshot.summary,
                systemAndCePercentScaled: null,
                systemAndCeMonthlyCostScaled: 0n,
                systemAndCeTodayCostScaled: 0n,
            },
        };
        assert.equal(
            formatStatusBarText(noOverheadSnap, fakeTheme),
            "[warning:Auggie Month: $42.00/$50.00 (84.0%) • Today: $5.50]",
        );
        assert.equal(
            formatStatusBarText(
                {
                    ...noOverheadSnap,
                    summary: {
                        ...noOverheadSnap.summary,
                        budgetScaled: null,
                        budgetUsagePercentScaled: null,
                        budgetStatus: "NONE",
                    },
                },
                fakeTheme,
            ),
            "Auggie Month: $42.00 (Today: $5.50)",
        );

        const report = buildMonthlyCostReportLines(snapshot, 68, null).join("\n");
        assert.ok(report.includes("System & Context Engine (12.6%)"));
        assert.ok(report.includes("$42.00 / $50.00 (84.0%)"));
        assert.ok(report.includes("45.2K tokens"));
    });
});

test("sanitizeTerminalText strips ANSI, OSC, BiDi, and control sequences while preserving Windows paths", () => {
    const winPath = "C:\\Users\\nbkomp\\.augment\\monthly-cost.json";
    assert.equal(sanitizeTerminalText(winPath, 4096), winPath);

    const malicious = "\x1B]0;pwned\x07\x1B[31mevil\x1B[39m\u202Eabc\r\n\t\x00\x9B1m";
    assert.equal(sanitizeTerminalText(malicious, 256), "evilabc ");

    const capped = sanitizeTerminalText("abcdef", 4);
    assert.equal(capped, "abcd");
});

test("sanitizes untrusted model and project strings in status bar and report rendering", async () => {
    await withTempDir((dir) => {
        const augmentDir = path.join(dir, ".augment");
        const sessionsRoot = path.join(augmentDir, "sessions-v2", "proj");
        fs.mkdirSync(sessionsRoot, { recursive: true });

        const nowIso = new Date().toISOString();
        const sessionFile = path.join(sessionsRoot, "evil.jsonl");
        fs.writeFileSync(
            sessionFile,
            JSON.stringify({
                type: "session",
                id: "s1",
                cwd: "/work/\x1B]0;title\x07\u202Emy-proj",
            }) + "\n"
            + JSON.stringify({
                type: "message",
                id: "m1",
                timestamp: nowIso,
                message: {
                    role: "assistant",
                    model: "\x1B[31mgpt-evil\x1B[0m\n\r\u2066hack",
                    usage: { totalTokens: -50 },
                    billingMetadata: { transaction_id: "tx-evil", cost_usd: "1.00" },
                },
            }) + "\n",
            "utf8",
        );

        const tracker = new MonthlyCostTracker({
            env: { AUGMENT_HOME: augmentDir },
            homeDir: dir,
            configPath: path.join(augmentDir, "monthly-cost.json"),
        });
        tracker.scopeOverride = true;
        const snapshot = tracker.refresh({ cwd: "/work/\x1B]0;title\x07\u202Emy-proj" });

        assert.equal(snapshot.summary.monthlyTokens, 0);
        const statusText = formatStatusBarText(snapshot, null);
        assert.ok(!statusText.includes("\x1B"));
        assert.ok(!statusText.includes("\u202E"));
        assert.ok(statusText.includes("[my-proj]"));

        const reportText = buildMonthlyCostReportLines(snapshot, 72, null).join("\n");
        assert.ok(!reportText.includes("\x1B"));
        assert.ok(!reportText.includes("\u202E"));
        assert.ok(!reportText.includes("\u2066"));
        assert.ok(reportText.includes("gpt-evil hack"));
        assert.ok(reportText.includes("my-proj"));
    });
});

test("discoverSessionFiles blocks symlink traversal outside roots and enforces depth and file limits", async () => {
    await withTempDir((dir) => {
        const root = path.join(dir, "sessions-v2");
        const insideDir = path.join(root, "inside");
        const outsideDir = path.join(dir, "outside");
        fs.mkdirSync(insideDir, { recursive: true });
        fs.mkdirSync(outsideDir, { recursive: true });

        const insideFile = path.join(insideDir, "ok.jsonl");
        const outsideFile = path.join(outsideDir, "secret.jsonl");
        fs.writeFileSync(insideFile, "{}\n", "utf8");
        fs.writeFileSync(outsideFile, "{}\n", "utf8");

        fs.symlinkSync(outsideFile, path.join(insideDir, "escape-file.jsonl"));
        fs.symlinkSync(outsideDir, path.join(root, "escape-dir"));
        fs.symlinkSync(root, path.join(insideDir, "loop-dir"));

        const discovered = discoverSessionFiles([root]);
        assert.deepEqual(discovered, [fs.realpathSync(insideFile)]);

        // Depth and maxFiles bounds
        const deepDir = path.join(root, "d1", "d2", "d3");
        fs.mkdirSync(deepDir, { recursive: true });
        const deepFile = path.join(deepDir, "deep.jsonl");
        fs.writeFileSync(deepFile, "{}\n", "utf8");

        assert.deepEqual(discoverSessionFiles([root], { maxDepth: 1 }), [fs.realpathSync(insideFile)]);
        assert.equal(discoverSessionFiles([root], { maxFiles: 1 }).length, 1);
    });
});

test("streaming reader skips oversized JSON objects, enforces buffer limits, and config loader rejects oversized/non-file configs", async () => {
    await withTempDir((dir) => {
        const jsonFile = path.join(dir, "oversized.jsonl");
        const bigObj = JSON.stringify({ type: "message", pad: "x".repeat(400) });
        const smallObj = JSON.stringify({ type: "message", ok: true });
        fs.writeFileSync(jsonFile, `${bigObj}\n${smallObj}\n`, "utf8");

        const skipped = [];
        const stream = readJsonObjectsFromFile(jsonFile, 0, 64, {
            maxObjectBytes: 256,
            onSkippedObject: (info) => skipped.push(info),
        });
        assert.equal(stream.isNonJson, false);
        assert.equal(skipped.length, 1);
        assert.equal(skipped[0].reason, "oversized");
        assert.equal(stream.objects.length, 1);
        assert.deepEqual(JSON.parse(stream.objects[0].rawJson), { type: "message", ok: true });

        // Buffered objects cap stops cleanly without corrupting nextByteOffset
        const multiFile = path.join(dir, "multi.jsonl");
        const item = JSON.stringify({ a: "1234567890" });
        fs.writeFileSync(multiFile, `${item}\n${item}\n${item}\n`, "utf8");
        const capped = readJsonObjectsFromFile(multiFile, 0, 64, { maxBufferedObjectsBytes: 25 });
        assert.equal(capped.objects.length, 1);
        assert.equal(capped.nextByteOffset, Buffer.byteLength(item, "utf8"));

        // Reject directory as config path & oversized config file
        const dirAsConfig = path.join(dir, "cfg-dir");
        fs.mkdirSync(dirAsConfig);
        const dirLoaded = loadConfigFromFile(dirAsConfig);
        assert.ok(dirLoaded.error);
        assert.deepEqual(dirLoaded.config, DEFAULT_CONFIG);

        const hugeConfig = path.join(dir, "huge.json");
        fs.writeFileSync(hugeConfig, JSON.stringify({ pad: "x".repeat(300 * 1024) }), "utf8");
        const hugeLoaded = loadConfigFromFile(hugeConfig);
        assert.ok(hugeLoaded.error?.includes("maximum size"));
        assert.deepEqual(hugeLoaded.config, DEFAULT_CONFIG);

        // ensureConfigFile is atomic (wx) and sets 0600 on POSIX
        const newCfg = path.join(dir, "secure", "monthly-cost.json");
        assert.equal(ensureConfigFile(newCfg).created, true);
        assert.equal(ensureConfigFile(newCfg).created, false);
        if (process.platform !== "win32") {
            const mode = fs.statSync(newCfg).mode & 0o777;
            assert.equal(mode, 0o600);
        }
    });
});

test("MonthlyCostTracker invalidates cache when file inode changes and clears state on shutdown", async () => {
    await withTempDir(async (dir) => {
        const augmentDir = path.join(dir, ".augment");
        const sessionsRoot = path.join(augmentDir, "sessions-v2", "proj");
        fs.mkdirSync(sessionsRoot, { recursive: true });

        const nowIso = new Date().toISOString();
        const targetFile = path.join(sessionsRoot, "active.jsonl");
        const writeTurn = (costStr, txId) =>
            '{"type":"session","id":"s1","cwd":"/repo/app"}\n'
            + `{"type":"message","id":"m1","timestamp":"${nowIso}","message":{"role":"assistant","model":"gpt-5","billingMetadata":{"transaction_id":"${txId}","cost_usd":"${costStr}"}}}\n`;

        fs.writeFileSync(targetFile, writeTurn("1.00", "tx-001"), "utf8");
        const fixedTime = new Date(Date.now() - 1_000);
        fs.utimesSync(targetFile, fixedTime, fixedTime);

        const tracker = new MonthlyCostTracker({
            env: { AUGMENT_HOME: augmentDir },
            homeDir: dir,
            configPath: path.join(augmentDir, "monthly-cost.json"),
        });

        const snap1 = tracker.refresh({ cwd: "/repo/app" });
        assert.equal(formatUsdScaled(snap1.summary.monthlyCostScaled, 2), "$1.10");

        // Replace via atomic rename with identical byte size and identical mtime, different inode
        const replacementFile = path.join(dir, "replacement.jsonl");
        fs.writeFileSync(replacementFile, writeTurn("2.00", "tx-002"), "utf8");
        fs.utimesSync(replacementFile, fixedTime, fixedTime);
        fs.renameSync(replacementFile, targetFile);

        const snap2 = tracker.refresh({ cwd: "/repo/app" });
        assert.equal(formatUsdScaled(snap2.summary.monthlyCostScaled, 2), "$2.20");

        tracker.clear();
        assert.equal(tracker.fileCache.size, 0);
        assert.equal(tracker.lastSnapshot, null);
    });
});

test("overlay closes on legacy Esc, Kitty/xterm Esc sequences, and host keybindings (ignoring key release)", async () => {
    // Unit checks for key normalization across terminal protocols
    assert.equal(normalizeOverlayKey("\x1b"), "\x1b");
    assert.equal(normalizeOverlayKey("\x1b[27u"), "\x1b");
    assert.equal(normalizeOverlayKey("\x1b[27;1u"), "\x1b");
    assert.equal(normalizeOverlayKey("\x1b[27;1:1u"), "\x1b");
    assert.equal(normalizeOverlayKey("\x1b[27;1:2u"), "\x1b");
    assert.equal(normalizeOverlayKey("\x1b[27:27;1u"), "\x1b");
    assert.equal(normalizeOverlayKey("\x1b[27;1;27~"), "\x1b");
    assert.equal(normalizeOverlayKey("\x1b[27;1:3u"), ""); // release ignored
    assert.equal(normalizeOverlayKey("\x1b[13u"), "\r");
    assert.equal(normalizeOverlayKey("\x1b[57414;1u"), "\r");
    assert.equal(normalizeOverlayKey("\x1b[99;5u"), "\x03");
    assert.equal(normalizeOverlayKey("\x1b[113u"), "q");
    assert.equal(normalizeOverlayKey("\x1b[114;2u"), "r");

    await withTempDir(async (dir) => {
        const augmentDir = path.join(dir, ".augment");
        fs.mkdirSync(path.join(augmentDir, "sessions-v2"), { recursive: true });
        const prevAugmentHome = process.env.AUGMENT_HOME;
        process.env.AUGMENT_HOME = augmentDir;

        try {
            const commands = new Map();
            const handlers = new Map();
            const pi = {
                on: (evt, fn) => {
                    if (!handlers.has(evt)) handlers.set(evt, []);
                    handlers.get(evt).push(fn);
                },
                registerCommand: (name, def) => commands.set(name, def),
            };
            auggieMonthlyCostExtension(pi);

            const fakeTheme = { fg: (_c, t) => t, bold: (t) => t };
            const testOverlayInput = async (inputSeq, kbArg = {}) => {
                let doneCount = 0;
                const ctx = {
                    hasUI: true,
                    cwd: dir,
                    ui: {
                        theme: fakeTheme,
                        setStatus: () => {},
                        notify: () => {},
                        custom: async (factory) => {
                            const comp = factory(
                                { terminal: { rows: 14 }, requestRender: () => {} },
                                fakeTheme,
                                kbArg,
                                () => { doneCount++; },
                            );
                            comp.render(74);
                            comp.handleInput(inputSeq);
                        },
                    },
                };
                await commands.get("monthly-cost").handler("", ctx);
                return doneCount;
            };

            // Various Esc encodings close the overlay cleanly
            assert.equal(await testOverlayInput("\x1b"), 1);
            assert.equal(await testOverlayInput("\x1b\x1b"), 1);
            assert.equal(await testOverlayInput("\x1b[27u"), 1);
            assert.equal(await testOverlayInput("\x1b[27;1u"), 1);
            assert.equal(await testOverlayInput("\x1b[27;1:1u"), 1);
            assert.equal(await testOverlayInput("\x1b[27;1;27~"), 1);
            assert.equal(await testOverlayInput("\x1b[99;5u"), 1);

            // Key release event must not close
            assert.equal(await testOverlayInput("\x1b[27;1:3u"), 0);

            // Host KeybindingsManager delegation (e.g. pi-tui tui.select.cancel) + safe error handling
            assert.equal(
                await testOverlayInput("custom-cancel-seq", {
                    matches: (seq, action) => seq === "custom-cancel-seq" && action === "tui.select.cancel",
                }),
                1,
            );
            assert.equal(
                await testOverlayInput("\x1b[27u", {
                    matches: () => { throw new Error("unknown action id"); },
                }),
                1,
            );

            for (const fn of handlers.get("session_shutdown") ?? []) {
                await fn({}, { hasUI: false });
            }
        } finally {
            if (prevAugmentHome === undefined) {
                delete process.env.AUGMENT_HOME;
            } else {
                process.env.AUGMENT_HOME = prevAugmentHome;
            }
        }
    });
});
