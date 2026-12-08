import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const STATUS_KEY = "auggie-monthly-cost";
const SESSIONS_V2 = "sessions-v2";
const CONFIG_FILENAME = "monthly-cost.json";
const CLOCK_SKEW_BUFFER_MS = 86_400_000;
const STREAM_BUFFER_SIZE = 16 * 1024;
const MAX_BREAKDOWN_ROWS = 8;

// Security & resource bounds
const MAX_DECIMAL_INPUT_LENGTH = 64;
const MAX_CONFIG_FILE_BYTES = 256 * 1024;
const MAX_SCAN_DEPTH = 10;
const MAX_DISCOVERED_FILES = 10_000;
const MAX_JSON_OBJECT_BYTES = 16 * 1024 * 1024;
const MAX_TOTAL_SCAN_BYTES_PER_READ = 256 * 1024 * 1024;
const MAX_BUFFERED_OBJECTS_BYTES = 64 * 1024 * 1024;
const MAX_TEXT_FIELD_LENGTH = 256;
const MAX_ID_FIELD_LENGTH = 512;
const MAX_PATH_FIELD_LENGTH = 4096;

const DECIMAL_SCALE = 12;
const SCALE_FACTOR = 10n ** BigInt(DECIMAL_SCALE);
const ONE_HUNDRED = 100n;
const MAX_SYSTEM_CE_PERCENT_SCALED = 1000n * SCALE_FACTOR;

const OS_METADATA_FILENAMES = new Set([".ds_store", "thumbs.db", "desktop.ini"]);
const MONTH_FULL_NAMES = [
    "January", "February", "March", "April", "May", "June",
    "July", "August", "September", "October", "November", "December",
];

// Matches OSC/DCS/SOS/PM/APC (7-bit & 8-bit), CSI sequences, 2/3-byte ESC codes, and stray ESC
const ANSI_ESCAPE_SEQUENCES_RE = /(?:\x1B[\]PX^_][^\x07\x1B\x9C]*(?:\x07|\x1B\\|\x9C)?|[\x90\x98\x9D-\x9F][^\x07\x1B\x9C]*(?:\x07|\x1B\\|\x9C)?|(?:\x1B\[|\x9B)[0-?]*[ -\/]*[@-~]|\x1B(?:[ -\/]*[0-~])?)/g;
const UNSAFE_CONTROL_AND_BIDI_RE = /[\x00-\x1F\x7F-\x9F\u202A-\u202E\u2066-\u2069]/g;

export const DEFAULT_CONFIG = Object.freeze({
    customSessionsPath: "",
    includeSystemAndContextEngineCost: true,
    systemAndContextEnginePercent: "10",
    monthlyBudgetUsd: "",
    warningThresholdPercent: 80,
    criticalThresholdPercent: 90,
    refreshIntervalSeconds: 15,
    decimalPlaces: 2,
    useUtcTimezone: false,
    currentProjectOnly: false,
});

/**
 * Strips ANSI/OSC/DCS terminal escape sequences, C0/C1 control characters,
 * newlines/tabs, and Unicode BiDi override characters, then caps length.
 */
export function sanitizeTerminalText(raw, maxLength = MAX_TEXT_FIELD_LENGTH) {
    if (typeof raw !== "string") return "";
    const cleaned = raw
        .replace(ANSI_ESCAPE_SEQUENCES_RE, "")
        .replace(/[\r\n\t]+/g, " ")
        .replace(UNSAFE_CONTROL_AND_BIDI_RE, "");
    if (Number.isSafeInteger(maxLength) && maxLength > 0 && cleaned.length > maxLength) {
        return cleaned.slice(0, maxLength);
    }
    return cleaned;
}

// ---------------------------------------------------------------------------
// Exact decimal arithmetic (BigInt scaled by 10^12, zero float precision loss)
// ---------------------------------------------------------------------------

/**
 * Parses a decimal string or number (supporting optional sign and scientific notation)
 * into a BigInt scaled by 10^[DECIMAL_SCALE]. Returns `null` if unparseable.
 */
export function parseDecimalScaled(raw) {
    if (raw === null || raw === undefined) return null;
    let str;
    if (typeof raw === "number") {
        if (!Number.isFinite(raw)) return null;
        str = String(raw);
    } else if (typeof raw === "string") {
        str = raw.trim();
    } else {
        return null;
    }
    if (!str || str.length > MAX_DECIMAL_INPUT_LENGTH) return null;

    const match = /^([+-])?(?:(\d+)(?:\.(\d*))?|\.(\d+))(?:[eE]([+-]?\d+))?$/.exec(str);
    if (!match) return null;

    const sign = match[1] === "-" ? -1n : 1n;
    const intPart = match[2] ?? "";
    const fracPart = match[3] ?? match[4] ?? "";
    const exp = match[5] ? Number.parseInt(match[5], 10) : 0;
    if (!Number.isSafeInteger(exp) || Math.abs(exp) > 100) return null;

    const digits = `${intPart}${fracPart}`.replace(/^0+/, "") || "0";
    if (digits === "0") return 0n;

    const netShift = DECIMAL_SCALE - fracPart.length + exp;
    let absScaled;
    if (netShift >= 0) {
        absScaled = BigInt(digits) * (10n ** BigInt(netShift));
    } else {
        const divisor = 10n ** BigInt(-netShift);
        absScaled = divRoundHalfUp(BigInt(digits), divisor);
    }
    return sign * absScaled;
}

/**
 * Parses a strict non-negative user config decimal (no `+`, `-`, or `e`/`E`),
 * matching the validation rules of the IntelliJ plugin.
 */
export function parseNonNegativeConfigDecimalScaled(raw) {
    if (raw === null || raw === undefined) return null;
    const str = typeof raw === "number"
        ? (Number.isFinite(raw) ? String(raw) : "")
        : (typeof raw === "string" ? raw.trim() : "");
    if (
        !str
        || str.length > MAX_DECIMAL_INPUT_LENGTH
        || str.startsWith("+")
        || str.startsWith("-")
        || /[eE]/.test(str)
    ) {
        return null;
    }
    const parsed = parseDecimalScaled(str);
    return parsed !== null && parsed >= 0n ? parsed : null;
}

function divRoundHalfUp(numerator, denominator) {
    if (denominator === 0n) return 0n;
    const negative = (numerator < 0n) !== (denominator < 0n);
    const absNum = numerator < 0n ? -numerator : numerator;
    const absDen = denominator < 0n ? -denominator : denominator;
    const quotient = absNum / absDen;
    const remainder = absNum % absDen;
    const rounded = remainder * 2n >= absDen ? quotient + 1n : quotient;
    return negative && rounded !== 0n ? -rounded : rounded;
}

export function multiplyScaledByPercent(amountScaled, percentScaled) {
    if (amountScaled === 0n || percentScaled === 0n) return 0n;
    return divRoundHalfUp(amountScaled * percentScaled, ONE_HUNDRED * SCALE_FACTOR);
}

export function formatScaledDecimal(amountScaled, decimalPlaces = 2) {
    const places = Math.max(0, Math.min(DECIMAL_SCALE, decimalPlaces));
    const isNegative = amountScaled < 0n;
    const abs = isNegative ? -amountScaled : amountScaled;
    const dropFactor = 10n ** BigInt(DECIMAL_SCALE - places);
    const roundedUnits = dropFactor === 1n ? abs : divRoundHalfUp(abs, dropFactor);
    const pow = 10n ** BigInt(places);
    const intPart = roundedUnits / pow;
    if (places === 0) {
        return `${isNegative && roundedUnits !== 0n ? "-" : ""}${intPart}`;
    }
    const fracPart = String(roundedUnits % pow).padStart(places, "0");
    return `${isNegative && roundedUnits !== 0n ? "-" : ""}${intPart}.${fracPart}`;
}

export function formatUsdScaled(amountScaled, decimalPlaces = 2) {
    const formatted = formatScaledDecimal(amountScaled, decimalPlaces);
    if (formatted.startsWith("-")) {
        return `-$${formatted.slice(1)}`;
    }
    return `$${formatted}`;
}

export function formatCompactScaled(amountScaled) {
    if (amountScaled === 0n) return "0";
    const full = formatScaledDecimal(amountScaled, DECIMAL_SCALE);
    if (!full.includes(".")) return full;
    return full.replace(/\.?0+$/, "");
}

export function formatTokensCompact(tokens) {
    const safeTokens = Number.isFinite(tokens) && tokens > 0 ? tokens : 0;
    if (safeTokens < 1_000) return String(Math.trunc(safeTokens));
    if (safeTokens < 1_000_000) {
        const k = (safeTokens / 1_000).toFixed(1).replace(/\.0$/, "");
        return `${k}K`;
    }
    const m = (safeTokens / 1_000_000).toFixed(1).replace(/\.0$/, "");
    return `${m}M`;
}

export function formatRequestCount(count) {
    return count === 1 ? "1 request" : `${count} requests`;
}

// ---------------------------------------------------------------------------
// Configuration (~/.augment/monthly-cost.json — separate from IntelliJ settings)
// ---------------------------------------------------------------------------

export function getAugmentConfigDir(env = process.env, homeDir = os.homedir()) {
    const augmentHome = env.AUGMENT_HOME?.trim();
    if (augmentHome) return augmentHome;
    const baseHome = homeDir?.trim() || env.USERPROFILE?.trim() || os.homedir();
    return path.join(baseHome, ".augment");
}

export function getDefaultConfigPath(env = process.env, homeDir = os.homedir()) {
    return path.join(getAugmentConfigDir(env, homeDir), CONFIG_FILENAME);
}

function normalizeThresholdPercent(rawValue, fallback) {
    const parsed = Number(rawValue);
    return Number.isFinite(parsed)
        ? Math.max(1, Math.min(100, Math.round(parsed)))
        : fallback;
}

export function normalizeConfig(raw = {}) {
    const customSessionsPath = typeof raw.customSessionsPath === "string"
        ? raw.customSessionsPath.trim().slice(0, MAX_PATH_FIELD_LENGTH)
        : "";
    const includeSystemAndContextEngineCost = typeof raw.includeSystemAndContextEngineCost === "boolean"
        ? raw.includeSystemAndContextEngineCost
        : DEFAULT_CONFIG.includeSystemAndContextEngineCost;

    const rawPercent = raw.systemAndContextEnginePercent;
    const validPercent = parseNonNegativeConfigDecimalScaled(rawPercent);
    const systemAndContextEnginePercent = validPercent !== null && validPercent <= MAX_SYSTEM_CE_PERCENT_SCALED
        ? (typeof rawPercent === "number" ? String(rawPercent) : String(rawPercent).trim())
        : DEFAULT_CONFIG.systemAndContextEnginePercent;

    const rawBudget = raw.monthlyBudgetUsd;
    const validBudget = parseNonNegativeConfigDecimalScaled(rawBudget);
    const monthlyBudgetUsd = validBudget !== null && validBudget > 0n
        ? (typeof rawBudget === "number" ? String(rawBudget) : String(rawBudget).trim())
        : "";

    const warningThresholdPercent = normalizeThresholdPercent(
        raw.warningThresholdPercent,
        DEFAULT_CONFIG.warningThresholdPercent,
    );
    const criticalThresholdPercent = normalizeThresholdPercent(
        raw.criticalThresholdPercent,
        DEFAULT_CONFIG.criticalThresholdPercent,
    );

    const rawRefresh = Number(raw.refreshIntervalSeconds);
    const refreshIntervalSeconds = Number.isFinite(rawRefresh)
        ? Math.max(5, Math.min(3600, Math.round(rawRefresh)))
        : DEFAULT_CONFIG.refreshIntervalSeconds;

    const decimalPlaces = Number(raw.decimalPlaces) === 4 ? 4 : 2;
    const useUtcTimezone = Boolean(raw.useUtcTimezone);
    const currentProjectOnly = Boolean(raw.currentProjectOnly);

    return {
        customSessionsPath,
        includeSystemAndContextEngineCost,
        systemAndContextEnginePercent,
        monthlyBudgetUsd,
        warningThresholdPercent,
        criticalThresholdPercent,
        refreshIntervalSeconds,
        decimalPlaces,
        useUtcTimezone,
        currentProjectOnly,
    };
}

export function effectiveSystemAndCePercentScaled(config) {
    if (!config.includeSystemAndContextEngineCost) return null;
    const parsed = parseNonNegativeConfigDecimalScaled(config.systemAndContextEnginePercent);
    if (parsed !== null && parsed <= MAX_SYSTEM_CE_PERCENT_SCALED) return parsed;
    return parseNonNegativeConfigDecimalScaled(DEFAULT_CONFIG.systemAndContextEnginePercent);
}

export function effectiveBudgetScaled(config) {
    const parsed = parseNonNegativeConfigDecimalScaled(config.monthlyBudgetUsd);
    return parsed !== null && parsed > 0n ? parsed : null;
}

export function loadConfigFromFile(configPath) {
    try {
        let stat;
        try {
            stat = fs.statSync(configPath);
        } catch (statErr) {
            if (statErr && typeof statErr === "object" && statErr.code === "ENOENT") {
                return { config: { ...DEFAULT_CONFIG }, exists: false, error: null };
            }
            throw statErr;
        }

        if (!stat.isFile()) {
            return {
                config: { ...DEFAULT_CONFIG },
                exists: true,
                error: "Config path is not a regular file.",
            };
        }
        if (stat.size > MAX_CONFIG_FILE_BYTES) {
            return {
                config: { ...DEFAULT_CONFIG },
                exists: true,
                error: `Config file exceeds maximum size (${MAX_CONFIG_FILE_BYTES} bytes).`,
            };
        }

        const rawText = fs.readFileSync(configPath, "utf8");
        const parsed = JSON.parse(rawText);
        if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
            return { config: { ...DEFAULT_CONFIG }, exists: true, error: "Config must be a JSON object." };
        }
        return { config: normalizeConfig(parsed), exists: true, error: null };
    } catch (err) {
        let exists = false;
        try {
            exists = fs.existsSync(configPath);
        } catch {
            exists = false;
        }
        const rawMsg = err instanceof Error ? err.message : String(err);
        return {
            config: { ...DEFAULT_CONFIG },
            exists,
            error: sanitizeTerminalText(rawMsg, MAX_TEXT_FIELD_LENGTH) || "Invalid config file.",
        };
    }
}

export function ensureConfigFile(configPath, configToWrite = DEFAULT_CONFIG) {
    const dir = path.dirname(configPath);
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
    try {
        fs.writeFileSync(
            configPath,
            `${JSON.stringify(configToWrite, null, 2)}\n`,
            { encoding: "utf8", mode: 0o600, flag: "wx" },
        );
        return { created: true, configPath };
    } catch (err) {
        if (err && typeof err === "object" && err.code === "EEXIST") {
            return { created: false, configPath };
        }
        throw err;
    }
}

// ---------------------------------------------------------------------------
// Path resolution & session discovery
// ---------------------------------------------------------------------------

function canonicalizeExistingDir(dirPath) {
    try {
        const stat = fs.statSync(dirPath);
        if (!stat.isDirectory()) return null;
        return fs.realpathSync(dirPath);
    } catch {
        return null;
    }
}

function canonicalizeExistingFile(filePath) {
    try {
        const stat = fs.statSync(filePath);
        if (!stat.isFile()) return null;
        return fs.realpathSync(filePath);
    } catch {
        return null;
    }
}

function isPathWithinRoot(targetPath, rootDir, platform = process.platform) {
    const normTarget = platform === "win32" ? targetPath.toLowerCase() : targetPath;
    const normRoot = platform === "win32" ? rootDir.toLowerCase() : rootDir;
    const rel = path.relative(normRoot, normTarget);
    return rel === "" || (!rel.startsWith("..") && !path.isAbsolute(rel));
}

function expandHomePrefix(rawPath, homeDir) {
    const trimmed = rawPath?.trim();
    if (!trimmed) return null;
    if (trimmed === "~") return homeDir || null;
    if (trimmed.startsWith("~/") || trimmed.startsWith("~\\")) {
        return homeDir ? path.join(homeDir, trimmed.slice(2)) : null;
    }
    return trimmed;
}

export function isOsMetadataFile(filePath) {
    const base = path.basename(filePath).toLowerCase();
    return OS_METADATA_FILENAMES.has(base);
}

export function resolveRoots(customSessionsPath = "", env = process.env, homeDir = os.homedir(), platform = process.platform) {
    const trimmedCustom = customSessionsPath?.trim();
    if (trimmedCustom) {
        const expanded = expandHomePrefix(trimmedCustom, homeDir);
        if (!expanded) return [];
        const dir = canonicalizeExistingDir(expanded);
        if (!dir) return [];
        const baseName = path.basename(dir).toLowerCase();
        if (baseName === ".augment" || baseName === "augment") {
            const child = canonicalizeExistingDir(path.join(dir, SESSIONS_V2));
            if (child) return [child];
        }
        return [dir];
    }

    const candidates = [];
    const nonBlank = (v) => (typeof v === "string" && v.trim() ? v.trim() : null);
    const home = nonBlank(homeDir);
    const userProfile = nonBlank(env.USERPROFILE);
    const augmentHome = nonBlank(env.AUGMENT_HOME);
    const augmentDataDir = nonBlank(env.AUGMENT_DATA_DIR);
    const localAppData = nonBlank(env.LOCALAPPDATA);
    const appData = nonBlank(env.APPDATA);
    const xdgDataHome = nonBlank(env.XDG_DATA_HOME);

    if (home) candidates.push(path.join(home, ".augment", SESSIONS_V2));
    if (userProfile) candidates.push(path.join(userProfile, ".augment", SESSIONS_V2));
    if (augmentHome) candidates.push(path.join(augmentHome, SESSIONS_V2));
    if (augmentDataDir) candidates.push(path.join(augmentDataDir, SESSIONS_V2));
    if (home) candidates.push(path.join(home, "augment", SESSIONS_V2));

    if (localAppData) {
        candidates.push(path.join(localAppData, "augment", SESSIONS_V2));
        candidates.push(path.join(localAppData, ".augment", SESSIONS_V2));
    }
    if (appData) {
        candidates.push(path.join(appData, "augment", SESSIONS_V2));
    }

    if (platform === "darwin" && home) {
        candidates.push(path.join(home, "Library", "Application Support", "augment", SESSIONS_V2));
    }

    if (xdgDataHome) {
        candidates.push(path.join(xdgDataHome, "augment", SESSIONS_V2));
    } else if (platform !== "win32" && platform !== "darwin" && home) {
        candidates.push(path.join(home, ".local", "share", "augment", SESSIONS_V2));
    }

    const resolved = new Set();
    for (const candidate of candidates) {
        const canonical = canonicalizeExistingDir(candidate);
        if (canonical) resolved.add(canonical);
    }
    return Array.from(resolved);
}

export function discoverSessionFiles(roots, {
    maxDepth = MAX_SCAN_DEPTH,
    maxFiles = MAX_DISCOVERED_FILES,
    platform = process.platform,
} = {}) {
    if (!Array.isArray(roots) || roots.length === 0) return [];
    const canonicalRoots = [];
    for (const root of roots) {
        const canonicalRoot = canonicalizeExistingDir(root);
        if (canonicalRoot && !canonicalRoots.includes(canonicalRoot)) {
            canonicalRoots.push(canonicalRoot);
        }
    }
    if (canonicalRoots.length === 0) return [];

    const discovered = new Set();
    const visitedDirs = new Set();

    function walk(dir, depth) {
        if (depth > maxDepth || discovered.size >= maxFiles) return;
        const canonicalDir = canonicalizeExistingDir(dir);
        if (!canonicalDir || visitedDirs.has(canonicalDir)) return;
        if (!canonicalRoots.some((r) => isPathWithinRoot(canonicalDir, r, platform))) return;
        visitedDirs.add(canonicalDir);

        let entries;
        try {
            entries = fs.readdirSync(canonicalDir, { withFileTypes: true });
        } catch {
            return;
        }
        for (const entry of entries) {
            if (discovered.size >= maxFiles) break;
            const fullPath = path.join(canonicalDir, entry.name);
            if (entry.isDirectory()) {
                walk(fullPath, depth + 1);
            } else if (entry.isFile() || entry.isSymbolicLink()) {
                if (!isOsMetadataFile(fullPath)) {
                    const canonicalFile = canonicalizeExistingFile(fullPath);
                    if (
                        canonicalFile
                        && canonicalRoots.some((r) => isPathWithinRoot(canonicalFile, r, platform))
                    ) {
                        discovered.add(canonicalFile);
                    }
                }
            }
        }
    }

    for (const root of canonicalRoots) {
        walk(root, 0);
    }
    return Array.from(discovered).sort();
}

// ---------------------------------------------------------------------------
// Streaming JSON object reader & Auggie session log parser
// ---------------------------------------------------------------------------

function isJsonWhitespaceByte(b) {
    return b === 0x20 || b === 0x09 || b === 0x0a || b === 0x0d;
}

/**
 * Streams complete top-level `{...}` JSON objects from `filePath` starting at `startByteOffset`.
 * Supports single-line `.jsonl`, concatenated pretty-printed JSON, UTF-8 BOM, non-JSON files,
 * incomplete trailing writes, and bounded memory streaming via `options.onObject`.
 */
export function readJsonObjectsFromFile(
    filePath,
    startByteOffset = 0,
    bufferSize = STREAM_BUFFER_SIZE,
    options = {},
) {
    const {
        onObject = null,
        onSkippedObject = null,
        maxObjectBytes = MAX_JSON_OBJECT_BYTES,
        maxTotalScanBytes = MAX_TOTAL_SCAN_BYTES_PER_READ,
        maxBufferedObjectsBytes = MAX_BUFFERED_OBJECTS_BYTES,
    } = options ?? {};

    const safeStartOffset = Number.isSafeInteger(startByteOffset) && startByteOffset > 0
        ? startByteOffset
        : 0;
    const safeBufferSize = Number.isSafeInteger(bufferSize) && bufferSize > 0
        ? Math.min(bufferSize, 4 * 1024 * 1024)
        : STREAM_BUFFER_SIZE;

    const objects = [];
    let bufferedObjectsBytes = 0;
    const fd = fs.openSync(filePath, "r");
    try {
        const stat = fs.fstatSync(fd);
        if (!stat.isFile()) {
            return { objects: [], nextByteOffset: 0, isNonJson: true };
        }
        const fileSize = stat.size;
        if (safeStartOffset >= fileSize) {
            return { objects: [], nextByteOffset: safeStartOffset, isNonJson: false };
        }

        const chunkBuf = Buffer.alloc(safeBufferSize);
        let fileOffset = safeStartOffset;
        let lastCompleteEndOffset = safeStartOffset;
        let scannedBytes = 0;
        let bomState = safeStartOffset === 0 ? 0 : 3; // 0: pending, 1: EF, 2: EF BB, 3: done
        let seenFirstObjectStart = false;

        let depth = 0;
        let inString = false;
        let escaped = false;
        let currentStartOffset = -1;
        let objectChunks = [];
        let objectByteLength = 0;
        let objectTooLarge = false;
        let stopRequested = false;

        while (fileOffset < fileSize && scannedBytes < maxTotalScanBytes && !stopRequested) {
            const remainingBudget = maxTotalScanBytes - scannedBytes;
            const toRead = Math.min(safeBufferSize, remainingBudget);
            const bytesRead = fs.readSync(fd, chunkBuf, 0, toRead, fileOffset);
            if (bytesRead <= 0) break;
            scannedBytes += bytesRead;

            let sliceStart = depth > 0 && !objectTooLarge ? 0 : -1;

            for (let i = 0; i < bytesRead; i++) {
                const b = chunkBuf[i];
                const currentPos = fileOffset;
                fileOffset++;

                if (bomState === 0) {
                    if (b === 0xef) {
                        bomState = 1;
                        continue;
                    }
                    bomState = 3;
                } else if (bomState === 1) {
                    if (b === 0xbb) {
                        bomState = 2;
                        continue;
                    }
                    return { objects: [], nextByteOffset: 0, isNonJson: true };
                } else if (bomState === 2) {
                    if (b === 0xbf) {
                        bomState = 3;
                        continue;
                    }
                    return { objects: [], nextByteOffset: 0, isNonJson: true };
                }

                if (b === 0x00 && safeStartOffset === 0) {
                    return { objects: [], nextByteOffset: 0, isNonJson: true };
                }

                if (depth === 0) {
                    if (isJsonWhitespaceByte(b)) continue;
                    if (b === 0x7b) { // '{'
                        seenFirstObjectStart = true;
                        depth = 1;
                        inString = false;
                        escaped = false;
                        currentStartOffset = currentPos;
                        sliceStart = i;
                        objectChunks = [];
                        objectByteLength = 0;
                        objectTooLarge = false;
                    } else if (safeStartOffset === 0 && !seenFirstObjectStart) {
                        return { objects: [], nextByteOffset: 0, isNonJson: true };
                    }
                } else if (inString) {
                    if (escaped) {
                        escaped = false;
                    } else if (b === 0x5c) { // '\'
                        escaped = true;
                    } else if (b === 0x22) { // '"'
                        inString = false;
                    }
                } else if (b === 0x22) { // '"'
                    inString = true;
                } else if (b === 0x7b) { // '{'
                    depth++;
                } else if (b === 0x7d) { // '}'
                    depth--;
                    if (depth === 0) {
                        if (!objectTooLarge && sliceStart >= 0 && i >= sliceStart) {
                            const tailLen = i + 1 - sliceStart;
                            if (objectByteLength + tailLen <= maxObjectBytes) {
                                const tailSlice = Buffer.from(chunkBuf.subarray(sliceStart, i + 1));
                                objectChunks.push(tailSlice);
                                objectByteLength += tailSlice.length;
                            } else {
                                objectTooLarge = true;
                                objectChunks = [];
                                objectByteLength = 0;
                            }
                        }
                        const endOffset = fileOffset;
                        if (!objectTooLarge) {
                            const rawJson = Buffer.concat(objectChunks, objectByteLength).toString("utf8");
                            const item = { rawJson, startOffset: currentStartOffset, endOffset };
                            if (typeof onObject === "function") {
                                onObject(item);
                            } else {
                                if (bufferedObjectsBytes + objectByteLength > maxBufferedObjectsBytes) {
                                    objectChunks = [];
                                    objectByteLength = 0;
                                    stopRequested = true;
                                    break;
                                }
                                bufferedObjectsBytes += objectByteLength;
                                objects.push(item);
                            }
                        } else if (typeof onSkippedObject === "function") {
                            onSkippedObject({ startOffset: currentStartOffset, endOffset, reason: "oversized" });
                        }
                        lastCompleteEndOffset = endOffset;
                        objectChunks = [];
                        objectByteLength = 0;
                        objectTooLarge = false;
                        sliceStart = -1;
                    }
                }
            }

            if (depth > 0 && !objectTooLarge && sliceStart >= 0 && sliceStart < bytesRead) {
                const partLen = bytesRead - sliceStart;
                if (objectByteLength + partLen <= maxObjectBytes) {
                    const part = Buffer.from(chunkBuf.subarray(sliceStart, bytesRead));
                    objectChunks.push(part);
                    objectByteLength += part.length;
                } else {
                    objectTooLarge = true;
                    objectChunks = [];
                    objectByteLength = 0;
                }
            }
        }

        if (bomState === 1 || bomState === 2) {
            return { objects: [], nextByteOffset: 0, isNonJson: true };
        }

        return { objects, nextByteOffset: lastCompleteEndOffset, isNonJson: false };
    } finally {
        fs.closeSync(fd);
    }
}

export function normalizeProjectPath(rawPath) {
    if (typeof rawPath !== "string") return "";
    const trimmed = rawPath.trim();
    if (!trimmed) return "";
    const forward = trimmed.replace(/\\/g, "/");
    const isUnc = forward.startsWith("//");
    const collapsed = isUnc
        ? `//${forward.slice(2).replace(/\/+/g, "/")}`
        : forward.replace(/\/+/g, "/");

    let stripped;
    if (collapsed === "/" || collapsed === "//") {
        stripped = collapsed;
    } else if (collapsed.length === 3 && /[a-zA-Z]/.test(collapsed[0]) && collapsed[1] === ":" && collapsed[2] === "/") {
        stripped = collapsed;
    } else {
        stripped = collapsed.replace(/\/+$/, "");
    }

    if (stripped.length >= 2 && /[a-zA-Z]/.test(stripped[0]) && stripped[1] === ":") {
        return stripped[0].toUpperCase() + stripped.slice(1);
    }
    return stripped;
}

export function decodeSessionDirName(rawDirName) {
    const trimmedOuter = typeof rawDirName === "string" ? rawDirName.trim() : "";
    if (!trimmedOuter) return "unknown";
    if (!trimmedOuter.startsWith("--") || !trimmedOuter.endsWith("--")) {
        return trimmedOuter;
    }
    const inner = trimmedOuter.replace(/^-+|-+$/g, "");
    if (!inner) return trimmedOuter;

    if (inner.includes("--")) {
        const parts = inner.split("--").filter(Boolean);
        if (parts.length === 0) return trimmedOuter;
        const first = parts[0];
        if (first.length === 1 && /[a-zA-Z]/.test(first[0])) {
            const drive = first[0].toUpperCase();
            return parts.length === 1 ? `${drive}:/` : `${drive}:/${parts.slice(1).join("/")}`;
        }
        return `/${parts.join("/")}`;
    }
    return inner;
}

export function extractProjectDisplayName(projectKey) {
    const normalized = normalizeProjectPath(projectKey);
    if (!normalized) return "unknown";
    if (normalized === "/" || normalized === "//") return normalized;
    if (normalized.length === 3 && /[a-zA-Z]/.test(normalized[0]) && normalized[1] === ":" && normalized[2] === "/") {
        return normalized;
    }
    const idx = normalized.lastIndexOf("/");
    return idx >= 0 && idx < normalized.length - 1 ? normalized.slice(idx + 1) : normalized;
}

function findProjectDirName(filePath) {
    const normalized = path.resolve(filePath);
    const parts = normalized.split(path.sep).filter(Boolean);
    for (let i = parts.length - 2; i >= 0; i--) {
        if (parts[i] === SESSIONS_V2 && i + 1 < parts.length - 1) {
            return parts[i + 1];
        }
    }
    return path.basename(path.dirname(normalized)) || null;
}

export function resolveProjectKey(sessionCwd, filePath) {
    const normalizedCwd = sessionCwd ? normalizeProjectPath(sessionCwd) : "";
    if (normalizedCwd) return normalizedCwd;
    const dirName = findProjectDirName(filePath);
    return dirName ? decodeSessionDirName(dirName) : "unknown";
}

function optNonBlankString(obj, key, maxLength = MAX_TEXT_FIELD_LENGTH) {
    if (!obj || typeof obj !== "object") return null;
    const val = obj[key];
    if (typeof val !== "string") return null;
    const bounded = val.length > maxLength * 2 ? val.slice(0, maxLength * 2) : val;
    const trimmed = bounded.trim();
    if (!trimmed) return null;
    return trimmed.length > maxLength ? trimmed.slice(0, maxLength) : trimmed;
}

function parseIsoTimestampMs(raw) {
    if (typeof raw !== "string" || raw.length > 64) return null;
    const trimmed = raw.trim();
    if (!trimmed) return null;
    // Require ISO-like date string to avoid Date.parse accepting arbitrary strings
    if (!/^\d{4}-\d{2}-\d{2}T/.test(trimmed)) return null;
    const ms = Date.parse(trimmed);
    return Number.isFinite(ms) ? ms : null;
}

function parseTurnTimestampMs(root, messageObj) {
    const iso = parseIsoTimestampMs(root?.timestamp);
    if (iso !== null) return iso;
    const msgTs = messageObj?.timestamp;
    if (typeof msgTs === "number" && Number.isSafeInteger(msgTs)) {
        return msgTs;
    }
    if (typeof msgTs === "string" && msgTs.length <= 64) {
        const trimmed = msgTs.trim();
        if (/^-?\d+$/.test(trimmed)) {
            const parsed = Number(trimmed);
            if (Number.isSafeInteger(parsed)) return parsed;
        }
        return parseIsoTimestampMs(trimmed);
    }
    return null;
}

function parseIntegerCount(raw) {
    if (typeof raw === "number") {
        return Number.isSafeInteger(raw) && raw >= 0 ? raw : 0;
    }
    if (typeof raw === "string") {
        const trimmed = raw.trim();
        if (trimmed.length <= 20 && /^\d+$/.test(trimmed)) {
            const parsed = Number(trimmed);
            if (Number.isSafeInteger(parsed) && parsed >= 0) return parsed;
        }
    }
    return 0;
}

export function parseSessionFile(
    filePath,
    startOffset = 0,
    initialSessionCwd = null,
    initialSessionId = null,
) {
    const turns = [];
    let sessionCwd = typeof initialSessionCwd === "string" && initialSessionCwd.trim()
        ? initialSessionCwd.trim().slice(0, MAX_PATH_FIELD_LENGTH)
        : null;
    let sessionId = typeof initialSessionId === "string" && initialSessionId.trim()
        ? initialSessionId.trim().slice(0, MAX_ID_FIELD_LENGTH)
        : null;
    let skippedMalformedObjects = 0;

    let canonicalFilePath;
    try {
        canonicalFilePath = fs.realpathSync(filePath);
    } catch {
        canonicalFilePath = path.resolve(filePath);
    }
    const safeCanonicalPath = canonicalFilePath.slice(0, MAX_PATH_FIELD_LENGTH);

    const processObject = (streamedObj) => {
        if (streamedObj.rawJson.includes("\u0000")) {
            skippedMalformedObjects++;
            return;
        }

        let root;
        try {
            root = JSON.parse(streamedObj.rawJson);
        } catch {
            skippedMalformedObjects++;
            return;
        }

        if (!root || typeof root !== "object" || Array.isArray(root)) {
            skippedMalformedObjects++;
            return;
        }

        const recordType = optNonBlankString(root, "type", 64);
        if (recordType === "session") {
            sessionId = optNonBlankString(root, "id", MAX_ID_FIELD_LENGTH) ?? sessionId;
            sessionCwd = optNonBlankString(root, "cwd", MAX_PATH_FIELD_LENGTH) ?? sessionCwd;
            return;
        }

        if (recordType !== "message") return;
        const messageObj = root.message;
        if (
            !messageObj
            || typeof messageObj !== "object"
            || optNonBlankString(messageObj, "role", 64) !== "assistant"
        ) {
            return;
        }

        const timestampMs = parseTurnTimestampMs(root, messageObj);
        if (timestampMs === null) return;

        const billing = messageObj.billingMetadata && typeof messageObj.billingMetadata === "object"
            ? messageObj.billingMetadata
            : null;
        const usage = messageObj.usage && typeof messageObj.usage === "object"
            ? messageObj.usage
            : null;
        const usageCost = usage?.cost && typeof usage.cost === "object" ? usage.cost : null;

        const costScaled = parseDecimalScaled(billing?.cost_usd)
            ?? parseDecimalScaled(usageCost?.total)
            ?? 0n;
        const creditsScaled = parseDecimalScaled(billing?.credits_consumed) ?? 0n;
        const totalTokens = parseIntegerCount(usage?.totalTokens);

        const entryId = optNonBlankString(root, "id", MAX_ID_FIELD_LENGTH);
        const dedupKey = optNonBlankString(billing, "transaction_id", MAX_ID_FIELD_LENGTH)
            ?? optNonBlankString(messageObj, "requestId", MAX_ID_FIELD_LENGTH)
            ?? `${sessionId ?? safeCanonicalPath}:${entryId ?? streamedObj.startOffset}`;

        const rawModel = optNonBlankString(messageObj, "model", MAX_TEXT_FIELD_LENGTH)
            ?? optNonBlankString(messageObj, "responseModel", MAX_TEXT_FIELD_LENGTH)
            ?? optNonBlankString(billing, "effective_model_name", MAX_TEXT_FIELD_LENGTH);
        const model = rawModel
            ? (sanitizeTerminalText(rawModel, MAX_TEXT_FIELD_LENGTH).trim() || "unknown")
            : "unknown";

        const resolvedProject = resolveProjectKey(sessionCwd, filePath);
        const projectKey = resolvedProject.length > MAX_PATH_FIELD_LENGTH
            ? resolvedProject.slice(0, MAX_PATH_FIELD_LENGTH)
            : resolvedProject;

        turns.push({
            dedupKey,
            timestampMs,
            costScaled,
            creditsScaled,
            totalTokens,
            model,
            projectKey,
            sessionId,
        });
    };

    const scanResult = readJsonObjectsFromFile(filePath, startOffset, STREAM_BUFFER_SIZE, {
        onObject: processObject,
        onSkippedObject: () => {
            skippedMalformedObjects++;
        },
    });

    if (scanResult.isNonJson) {
        return {
            turns: [],
            sessionCwd,
            sessionId,
            nextByteOffset: 0,
            isNonJson: true,
            skippedMalformedObjects: 0,
        };
    }

    return {
        turns,
        sessionCwd,
        sessionId,
        nextByteOffset: scanResult.nextByteOffset,
        isNonJson: false,
        skippedMalformedObjects,
    };
}

// ---------------------------------------------------------------------------
// Monthly Cost Aggregator
// ---------------------------------------------------------------------------

export function getCalendarParts(timestampMs, useUtc = false) {
    const d = new Date(timestampMs);
    const year = useUtc ? d.getUTCFullYear() : d.getFullYear();
    const month = (useUtc ? d.getUTCMonth() : d.getMonth()) + 1;
    const day = useUtc ? d.getUTCDate() : d.getDate();
    return {
        year,
        month,
        day,
        monthKey: `${year}-${String(month).padStart(2, "0")}`,
        dateKey: `${year}-${String(month).padStart(2, "0")}-${String(day).padStart(2, "0")}`,
    };
}

export function monthStartCutoffMs(targetYear, targetMonth, useUtc = false) {
    const startMs = useUtc
        ? Date.UTC(targetYear, targetMonth - 1, 1, 0, 0, 0, 0)
        : new Date(targetYear, targetMonth - 1, 1, 0, 0, 0, 0).getTime();
    return startMs - CLOCK_SKEW_BUFFER_MS;
}

function isWindowsDrivePath(p) {
    return p.length >= 2 && /[a-zA-Z]/.test(p[0]) && p[1] === ":";
}

function canonicalProjectLookupKey(normalizedProjectKey) {
    return isWindowsDrivePath(normalizedProjectKey)
        ? normalizedProjectKey.toLowerCase()
        : normalizedProjectKey;
}

function matchesProject(normalizedProjectKey, normalizedFilter) {
    if (normalizedProjectKey === normalizedFilter) return true;
    return isWindowsDrivePath(normalizedProjectKey)
        && isWindowsDrivePath(normalizedFilter)
        && normalizedProjectKey.toLowerCase() === normalizedFilter.toLowerCase();
}

export function aggregateMonthlyCost({
    turns,
    nowMs = Date.now(),
    useUtcTimezone = false,
    monthlyBudgetScaled = null,
    warningThresholdPercent = 80,
    criticalThresholdPercent = 90,
    projectFilter = null,
    systemAndCeOverheadPercentScaled = null,
}) {
    const target = getCalendarParts(nowMs, useUtcTimezone);
    const normalizedFilter = projectFilter ? normalizeProjectPath(projectFilter) : "";

    const seenDedupKeys = new Set();
    let rawMonthlyCostScaled = 0n;
    let rawTodayCostScaled = 0n;
    let monthlyCreditsScaled = 0n;
    let todayCreditsScaled = 0n;
    let monthlyRequests = 0;
    let todayRequests = 0;
    let monthlyTokens = 0;

    const projectTotals = new Map();
    const modelTotals = new Map();

    for (const turn of turns) {
        const turnParts = getCalendarParts(turn.timestampMs, useUtcTimezone);
        if (turnParts.monthKey !== target.monthKey) continue;
        if (seenDedupKeys.has(turn.dedupKey)) continue;
        seenDedupKeys.add(turn.dedupKey);

        const normalizedProjectKey = normalizeProjectPath(turn.projectKey) || "unknown";
        if (normalizedFilter && !matchesProject(normalizedProjectKey, normalizedFilter)) {
            continue;
        }

        rawMonthlyCostScaled += turn.costScaled;
        monthlyCreditsScaled += turn.creditsScaled;
        monthlyRequests++;
        monthlyTokens = Math.min(Number.MAX_SAFE_INTEGER, monthlyTokens + Math.max(0, turn.totalTokens || 0));

        if (turnParts.dateKey === target.dateKey) {
            rawTodayCostScaled += turn.costScaled;
            todayCreditsScaled += turn.creditsScaled;
            todayRequests++;
        }

        const projectLookupKey = canonicalProjectLookupKey(normalizedProjectKey);
        let projectAcc = projectTotals.get(projectLookupKey);
        if (!projectAcc) {
            const safeDisplayName = sanitizeTerminalText(
                extractProjectDisplayName(normalizedProjectKey),
                MAX_TEXT_FIELD_LENGTH,
            ).trim() || "unknown";
            projectAcc = {
                projectKey: normalizedProjectKey,
                displayName: safeDisplayName,
                costScaled: 0n,
                creditsScaled: 0n,
                requestCount: 0,
            };
            projectTotals.set(projectLookupKey, projectAcc);
        }
        projectAcc.costScaled += turn.costScaled;
        projectAcc.creditsScaled += turn.creditsScaled;
        projectAcc.requestCount++;

        const modelName = sanitizeTerminalText(turn.model || "", MAX_TEXT_FIELD_LENGTH).trim() || "unknown";
        let modelAcc = modelTotals.get(modelName);
        if (!modelAcc) {
            modelAcc = {
                model: modelName,
                costScaled: 0n,
                creditsScaled: 0n,
                requestCount: 0,
            };
            modelTotals.set(modelName, modelAcc);
        }
        modelAcc.costScaled += turn.costScaled;
        modelAcc.creditsScaled += turn.creditsScaled;
        modelAcc.requestCount++;
    }

    const compareBigIntDesc = (a, b) => (a > b ? -1 : a < b ? 1 : 0);

    const byProject = Array.from(projectTotals.values()).sort((a, b) =>
        compareBigIntDesc(a.costScaled, b.costScaled)
        || compareBigIntDesc(a.creditsScaled, b.creditsScaled)
        || (b.requestCount - a.requestCount)
        || a.projectKey.localeCompare(b.projectKey));

    const byModel = Array.from(modelTotals.values()).sort((a, b) =>
        compareBigIntDesc(a.costScaled, b.costScaled)
        || compareBigIntDesc(a.creditsScaled, b.creditsScaled)
        || (b.requestCount - a.requestCount)
        || a.model.localeCompare(b.model));

    const effectivePercent = systemAndCeOverheadPercentScaled !== null && systemAndCeOverheadPercentScaled >= 0n
        ? systemAndCeOverheadPercentScaled
        : null;

    let systemAndCeMonthlyCostScaled = 0n;
    let systemAndCeTodayCostScaled = 0n;
    let monthlyCostScaled = rawMonthlyCostScaled;
    let todayCostScaled = rawTodayCostScaled;

    if (effectivePercent !== null) {
        systemAndCeMonthlyCostScaled = multiplyScaledByPercent(rawMonthlyCostScaled, effectivePercent);
        systemAndCeTodayCostScaled = multiplyScaledByPercent(rawTodayCostScaled, effectivePercent);
        monthlyCostScaled = rawMonthlyCostScaled + systemAndCeMonthlyCostScaled;
        todayCostScaled = rawTodayCostScaled + systemAndCeTodayCostScaled;
    }

    const effectiveBudget = monthlyBudgetScaled !== null && monthlyBudgetScaled > 0n
        ? monthlyBudgetScaled
        : null;

    let budgetUsagePercentScaled = null;
    let budgetStatus = "NONE";
    if (effectiveBudget !== null) {
        // Compute usage percent scaled by 10^12: (monthlyCostScaled * 100 * SCALE_FACTOR) / effectiveBudget
        budgetUsagePercentScaled = divRoundHalfUp(monthlyCostScaled * ONE_HUNDRED * SCALE_FACTOR, effectiveBudget);
        if (monthlyCostScaled >= effectiveBudget) {
            budgetStatus = "EXCEEDED";
        } else if (
            criticalThresholdPercent > 0
            && monthlyCostScaled * ONE_HUNDRED >= effectiveBudget * BigInt(criticalThresholdPercent)
        ) {
            budgetStatus = "CRITICAL";
        } else if (
            warningThresholdPercent > 0
            && monthlyCostScaled * ONE_HUNDRED >= effectiveBudget * BigInt(warningThresholdPercent)
        ) {
            budgetStatus = "WARNING";
        } else {
            budgetStatus = "NORMAL";
        }
    }

    return {
        year: target.year,
        month: target.month,
        monthKey: target.monthKey,
        dateKey: target.dateKey,
        useUtcTimezone,
        monthlyCostScaled,
        todayCostScaled,
        rawMonthlyCostScaled,
        rawTodayCostScaled,
        systemAndCePercentScaled: effectivePercent,
        systemAndCeMonthlyCostScaled,
        systemAndCeTodayCostScaled,
        monthlyCreditsScaled,
        todayCreditsScaled,
        monthlyRequests,
        todayRequests,
        monthlyTokens,
        byProject,
        byModel,
        budgetScaled: effectiveBudget,
        budgetUsagePercentScaled,
        budgetStatus,
    };
}

// ---------------------------------------------------------------------------
// Incremental RAM-cached tracker
// ---------------------------------------------------------------------------

export class MonthlyCostTracker {
    constructor({
        env = process.env,
        homeDir = os.homedir(),
        platform = process.platform,
        nowFn = () => Date.now(),
        configPath = getDefaultConfigPath(env, homeDir),
    } = {}) {
        this.env = env;
        this.homeDir = homeDir;
        this.platform = platform;
        this.nowFn = nowFn;
        this.configPath = configPath;
        this.fileCache = new Map();
        this.lastSnapshot = null;
        this.scopeOverride = null; // In-memory toggle for interactive /monthly-cost [p]
    }

    clear() {
        this.fileCache.clear();
        this.lastSnapshot = null;
    }

    refresh({ cwd = process.cwd() } = {}) {
        const nowMs = this.nowFn();
        const loaded = loadConfigFromFile(this.configPath);
        const config = { ...loaded.config };
        if (this.scopeOverride !== null) {
            config.currentProjectOnly = this.scopeOverride;
        }

        const target = getCalendarParts(nowMs, config.useUtcTimezone);
        const cutoffMs = monthStartCutoffMs(target.year, target.month, config.useUtcTimezone);
        const roots = resolveRoots(config.customSessionsPath, this.env, this.homeDir, this.platform);
        const discoveredFiles = discoverSessionFiles(roots, { platform: this.platform });
        const discoveredSet = new Set(discoveredFiles);

        for (const cachedPath of this.fileCache.keys()) {
            if (!discoveredSet.has(cachedPath)) {
                this.fileCache.delete(cachedPath);
            }
        }

        const currentMonthTurns = [];
        let parsedJsonFileCount = 0;

        for (const file of discoveredFiles) {
            let stat;
            try {
                stat = fs.statSync(file);
            } catch {
                this.fileCache.delete(file);
                continue;
            }
            if (!stat.isFile()) continue;

            const mtimeMs = Math.trunc(stat.mtimeMs);
            const fileSize = stat.size;
            const fileIno = stat.ino;
            const cached = this.fileCache.get(file);

            if (
                cached
                && cached.ino === fileIno
                && cached.monthKey === target.monthKey
                && cached.useUtcTimezone === config.useUtcTimezone
            ) {
                if (cached.mtimeMs === mtimeMs && cached.fileSize === fileSize) {
                    if (!cached.isNonJson) {
                        parsedJsonFileCount++;
                        currentMonthTurns.push(...cached.turns);
                    }
                    continue;
                }

                if (!cached.isNonJson && fileSize > cached.fileSize && fileSize > cached.parsedByteOffset) {
                    try {
                        const appended = parseSessionFile(
                            file,
                            cached.parsedByteOffset,
                            cached.sessionCwd,
                            cached.sessionId,
                        );
                        const addedMonthTurns = appended.turns.filter(
                            (t) => getCalendarParts(t.timestampMs, config.useUtcTimezone).monthKey === target.monthKey,
                        );
                        const mergedTurns = addedMonthTurns.length === 0
                            ? cached.turns
                            : cached.turns.concat(addedMonthTurns);
                        this.fileCache.set(file, {
                            ino: fileIno,
                            mtimeMs,
                            fileSize,
                            parsedByteOffset: appended.nextByteOffset,
                            isNonJson: false,
                            sessionCwd: appended.sessionCwd,
                            sessionId: appended.sessionId,
                            monthKey: target.monthKey,
                            useUtcTimezone: config.useUtcTimezone,
                            turns: mergedTurns,
                        });
                        parsedJsonFileCount++;
                        currentMonthTurns.push(...mergedTurns);
                        continue;
                    } catch {
                        this.fileCache.delete(file);
                        continue;
                    }
                }
            } else if (mtimeMs < cutoffMs) {
                this.fileCache.delete(file);
                continue;
            }

            try {
                const parsed = parseSessionFile(file, 0);
                const monthTurns = parsed.isNonJson
                    ? []
                    : parsed.turns.filter(
                        (t) => getCalendarParts(t.timestampMs, config.useUtcTimezone).monthKey === target.monthKey,
                    );
                this.fileCache.set(file, {
                    ino: fileIno,
                    mtimeMs,
                    fileSize,
                    parsedByteOffset: parsed.nextByteOffset,
                    isNonJson: parsed.isNonJson,
                    sessionCwd: parsed.sessionCwd,
                    sessionId: parsed.sessionId,
                    monthKey: target.monthKey,
                    useUtcTimezone: config.useUtcTimezone,
                    turns: monthTurns,
                });
                if (!parsed.isNonJson) {
                    parsedJsonFileCount++;
                    currentMonthTurns.push(...monthTurns);
                }
            } catch {
                this.fileCache.delete(file);
            }
        }

        const budgetScaled = effectiveBudgetScaled(config);
        const overheadPercentScaled = effectiveSystemAndCePercentScaled(config);
        const projectFilter = config.currentProjectOnly && cwd ? cwd : null;

        const summary = aggregateMonthlyCost({
            turns: currentMonthTurns,
            nowMs,
            useUtcTimezone: config.useUtcTimezone,
            monthlyBudgetScaled: budgetScaled,
            warningThresholdPercent: config.warningThresholdPercent,
            criticalThresholdPercent: config.criticalThresholdPercent,
            projectFilter,
            systemAndCeOverheadPercentScaled: overheadPercentScaled,
        });

        const snapshot = {
            summary,
            config,
            configPath: this.configPath,
            configError: loaded.error,
            roots,
            scannedFileCount: discoveredFiles.length,
            parsedJsonFileCount,
            lastUpdatedMs: nowMs,
            cwd,
        };
        this.lastSnapshot = snapshot;
        return snapshot;
    }
}

// ---------------------------------------------------------------------------
// Terminal formatting & /monthly-cost interactive overlay
// ---------------------------------------------------------------------------

export function formatMonthYear(year, month) {
    const name = MONTH_FULL_NAMES[month - 1] ?? String(month);
    return `${name} ${year}`;
}

export function formatTimeHms(timestampMs, useUtc = false) {
    const d = new Date(timestampMs);
    const hh = String(useUtc ? d.getUTCHours() : d.getHours()).padStart(2, "0");
    const mm = String(useUtc ? d.getUTCMinutes() : d.getMinutes()).padStart(2, "0");
    const ss = String(useUtc ? d.getUTCSeconds() : d.getSeconds()).padStart(2, "0");
    return `${hh}:${mm}:${ss}`;
}

export function formatScopeLabel(cwd, currentProjectOnly) {
    if (!currentProjectOnly) return "All local projects";
    const rawName = cwd ? extractProjectDisplayName(cwd) : "";
    const name = sanitizeTerminalText(rawName, MAX_TEXT_FIELD_LENGTH).trim();
    return name ? `Current project (${name})` : "Current project";
}

function safeThemeFg(theme, colorName, text) {
    if (!theme || typeof theme.fg !== "function") return text;
    try {
        return theme.fg(colorName, text);
    } catch {
        return text;
    }
}

function safeThemeBold(theme, text) {
    if (!theme || typeof theme.bold !== "function") return text;
    try {
        return theme.bold(text);
    } catch {
        return text;
    }
}

export function formatStatusBarText(snapshot, theme = null) {
    const { summary, config, roots, cwd } = snapshot;
    const decimals = config.decimalPlaces;

    let label;
    if (roots.length === 0 && summary.monthlyRequests === 0) {
        label = "Auggie Month: --";
    } else {
        const monthlyStr = formatUsdScaled(summary.monthlyCostScaled, decimals);
        const todayStr = formatUsdScaled(summary.todayCostScaled, decimals);
        const safeProjName = config.currentProjectOnly && cwd
            ? sanitizeTerminalText(extractProjectDisplayName(cwd), MAX_TEXT_FIELD_LENGTH).trim()
            : "";
        const scopePrefix = safeProjName ? `[${safeProjName}] ` : "";
        const showOverheadBreakdown = summary.systemAndCePercentScaled !== null;

        let monthlyBreakdown = "";
        let todayBreakdown = "";
        if (showOverheadBreakdown) {
            const monthlyRawStr = formatUsdScaled(summary.rawMonthlyCostScaled ?? 0n, decimals);
            const monthlySysStr = formatUsdScaled(summary.systemAndCeMonthlyCostScaled ?? 0n, decimals);
            const todayRawStr = formatUsdScaled(summary.rawTodayCostScaled ?? 0n, decimals);
            const todaySysStr = formatUsdScaled(summary.systemAndCeTodayCostScaled ?? 0n, decimals);
            monthlyBreakdown = `model ${monthlyRawStr} / sys ${monthlySysStr}`;
            todayBreakdown = ` (model ${todayRawStr} / sys ${todaySysStr})`;
        }

        if (summary.budgetScaled !== null && summary.budgetUsagePercentScaled !== null) {
            const budgetStr = formatUsdScaled(summary.budgetScaled, decimals);
            const pctStr = formatScaledDecimal(summary.budgetUsagePercentScaled, 1);
            const monthMeta = showOverheadBreakdown ? `${pctStr}%, ${monthlyBreakdown}` : `${pctStr}%`;
            label = `${scopePrefix}Auggie Month: ${monthlyStr}/${budgetStr} (${monthMeta}) • Today: ${todayStr}${todayBreakdown}`;
        } else if (showOverheadBreakdown) {
            label = `${scopePrefix}Auggie Month: ${monthlyStr} (${monthlyBreakdown}) • Today: ${todayStr}${todayBreakdown}`;
        } else {
            label = `${scopePrefix}Auggie Month: ${monthlyStr} (Today: ${todayStr})`;
        }
    }

    if (summary.budgetStatus === "EXCEEDED" || summary.budgetStatus === "CRITICAL") {
        return safeThemeFg(theme, "error", label);
    }
    if (summary.budgetStatus === "WARNING") {
        return safeThemeFg(theme, "warning", label);
    }
    return label;
}

function stripAnsi(str) {
    if (typeof str !== "string") return "";
    return str.replace(ANSI_ESCAPE_SEQUENCES_RE, "");
}

function fitToWidth(text, maxWidth) {
    if (maxWidth <= 0 || typeof text !== "string") return "";
    if (stripAnsi(text).length <= maxWidth) return text;
    const limit = maxWidth > 3 ? maxWidth - 3 : maxWidth;
    let out = "";
    let vis = 0;
    let sawAnsi = false;
    for (let i = 0; i < text.length; ) {
        if (text.charCodeAt(i) === 0x1b && text[i + 1] === "[") {
            let j = i + 2;
            while (j < text.length && text.charCodeAt(j) >= 0x30 && text.charCodeAt(j) <= 0x3f) j++;
            while (j < text.length && text.charCodeAt(j) >= 0x20 && text.charCodeAt(j) <= 0x2f) j++;
            if (j < text.length && text.charCodeAt(j) >= 0x40 && text.charCodeAt(j) <= 0x7e) {
                if (text.charCodeAt(j) === 0x6d) { // Preserve SGR ('m') styling only
                    out += text.slice(i, j + 1);
                    sawAnsi = true;
                }
                i = j + 1;
                continue;
            }
        }
        if (vis >= limit) break;
        out += text[i];
        vis++;
        i++;
    }
    if (maxWidth > 3) out += "...";
    if (sawAnsi) out += "\x1B[0m";
    return out;
}

function padRightVisible(text, targetWidth) {
    const fitted = fitToWidth(text, targetWidth);
    const visLen = stripAnsi(fitted).length;
    return visLen < targetWidth ? `${fitted}${" ".repeat(targetWidth - visLen)}` : fitted;
}

function formatKeyValueLine(leftText, valueText, metaText, innerWidth, theme, valueColor = null) {
    const baseCol = Math.min(34, Math.max(20, Math.floor(innerWidth * 0.48)));
    const labelCol = Math.min(Math.max(baseCol, leftText.length + 2), Math.max(18, innerWidth - 18));
    const paddedLeft = safeThemeFg(theme, "dim", padRightVisible(leftText, labelCol));
    const styledValue = valueColor
        ? safeThemeFg(theme, valueColor, safeThemeBold(theme, valueText))
        : safeThemeBold(theme, valueText);
    const styledMeta = metaText ? `  ${safeThemeFg(theme, "muted", metaText)}` : "";
    return fitToWidth(`${paddedLeft}${styledValue}${styledMeta}`, innerWidth);
}

function formatBreakdownRow(name, tooltipHint, meta, amount, innerWidth, theme) {
    const amountCol = Math.max(10, amount.length + 1);
    const metaCol = Math.max(12, meta.length + 2);
    const nameMax = Math.max(12, innerWidth - amountCol - metaCol);
    const safeName = sanitizeTerminalText(name || tooltipHint || "", MAX_TEXT_FIELD_LENGTH).trim() || "unknown";
    const nameStr = fitToWidth(safeName, nameMax);
    const left = padRightVisible(nameStr, nameMax);
    const mid = padRightVisible(safeThemeFg(theme, "muted", meta), metaCol);
    const right = safeThemeBold(theme, amount.padStart(amountCol));
    return `${left}${mid}${right}`;
}

export function buildMonthlyCostReportLines(snapshot, innerWidth = 68, theme = null) {
    const { summary, config, roots, lastUpdatedMs, cwd, configPath, configError } = snapshot;
    const decimals = config.decimalPlaces;
    const lines = [];
    const sep = safeThemeFg(theme, "borderMuted", "─".repeat(Math.max(10, innerWidth)));

    lines.push(safeThemeBold(theme, safeThemeFg(theme, "accent", "Auggie Monthly Cost (Local)")));
    lines.push(
        safeThemeFg(
            theme,
            "muted",
            `${formatMonthYear(summary.year, summary.month)}  •  ${formatScopeLabel(cwd, config.currentProjectOnly)}`,
        ),
    );
    lines.push("");

    const budgetColor = summary.budgetStatus === "EXCEEDED" || summary.budgetStatus === "CRITICAL"
        ? "error"
        : summary.budgetStatus === "WARNING"
            ? "warning"
            : null;

    const monthlyValue = formatUsdScaled(summary.monthlyCostScaled, decimals);
    const monthlyMetaParts = [
        formatRequestCount(summary.monthlyRequests),
        `${formatTokensCompact(summary.monthlyTokens)} tokens`,
    ];
    if (summary.monthlyCreditsScaled > 0n) {
        monthlyMetaParts.push(`${formatCompactScaled(summary.monthlyCreditsScaled)} credits`);
    }
    lines.push(formatKeyValueLine("This month", monthlyValue, monthlyMetaParts.join(" • "), innerWidth, theme, budgetColor));

    if (summary.systemAndCePercentScaled !== null) {
        const pctLabel = formatCompactScaled(summary.systemAndCePercentScaled);
        lines.push(
            formatKeyValueLine(
                "Usage (logs)",
                formatUsdScaled(summary.rawMonthlyCostScaled, decimals),
                "direct session logs",
                innerWidth,
                theme,
            ),
        );
        lines.push(
            formatKeyValueLine(
                `System & Context Engine (${pctLabel}%)`,
                formatUsdScaled(summary.systemAndCeMonthlyCostScaled, decimals),
                "estimated",
                innerWidth,
                theme,
            ),
        );
    }

    const todayValue = formatUsdScaled(summary.todayCostScaled, decimals);
    const todayMetaParts = [formatRequestCount(summary.todayRequests)];
    if (summary.todayCreditsScaled > 0n) {
        todayMetaParts.push(`${formatCompactScaled(summary.todayCreditsScaled)} credits`);
    }
    if (summary.systemAndCePercentScaled !== null && summary.rawTodayCostScaled > 0n) {
        todayMetaParts.push(`+${formatUsdScaled(summary.systemAndCeTodayCostScaled, decimals)} est.`);
    }
    lines.push(formatKeyValueLine("Today", todayValue, todayMetaParts.join(" • "), innerWidth, theme));

    if (summary.budgetScaled !== null && summary.budgetUsagePercentScaled !== null) {
        lines.push("");
        const pctStr = formatScaledDecimal(summary.budgetUsagePercentScaled, 1);
        const budgetText = `${formatUsdScaled(summary.monthlyCostScaled, decimals)} / ${formatUsdScaled(summary.budgetScaled, decimals)} (${pctStr}%)`;
        const barWidth = Math.max(12, Math.min(28, innerWidth - 18));
        const pctNumber = Math.max(0, Math.min(100, Number.parseFloat(pctStr) || 0));
        const filled = Math.round((pctNumber / 100) * barWidth);
        const bar = `[${"█".repeat(filled)}${"░".repeat(barWidth - filled)}]`;
        const coloredBar = budgetColor ? safeThemeFg(theme, budgetColor, bar) : safeThemeFg(theme, "accent", bar);
        lines.push(formatKeyValueLine("Monthly Budget", budgetText, "", innerWidth, theme, budgetColor));
        lines.push(`  ${coloredBar}`);
    }

    lines.push("");
    lines.push(sep);
    lines.push(safeThemeBold(theme, "Top Projects"));
    if (summary.byProject.length === 0) {
        const emptyMsg = roots.length === 0
            ? "No sessions-v2 directory found"
            : "No usage recorded this month";
        lines.push(safeThemeFg(theme, "muted", emptyMsg));
    } else {
        const visible = summary.byProject.slice(0, MAX_BREAKDOWN_ROWS);
        for (const proj of visible) {
            lines.push(
                formatBreakdownRow(
                    proj.displayName,
                    proj.projectKey,
                    formatRequestCount(proj.requestCount),
                    formatUsdScaled(proj.costScaled, decimals),
                    innerWidth,
                    theme,
                ),
            );
        }
        const remaining = summary.byProject.length - visible.length;
        if (remaining > 0) {
            lines.push(safeThemeFg(theme, "muted", `+ ${remaining} more ${remaining === 1 ? "project" : "projects"}`));
        }
    }

    lines.push("");
    lines.push(safeThemeBold(theme, "Top Models"));
    if (summary.byModel.length === 0) {
        lines.push(safeThemeFg(theme, "muted", "No model usage recorded this month"));
    } else {
        const visible = summary.byModel.slice(0, MAX_BREAKDOWN_ROWS);
        for (const m of visible) {
            lines.push(
                formatBreakdownRow(
                    m.model,
                    m.model,
                    formatRequestCount(m.requestCount),
                    formatUsdScaled(m.costScaled, decimals),
                    innerWidth,
                    theme,
                ),
            );
        }
        const remaining = summary.byModel.length - visible.length;
        if (remaining > 0) {
            lines.push(safeThemeFg(theme, "muted", `+ ${remaining} more ${remaining === 1 ? "model" : "models"}`));
        }
    }

    if (summary.systemAndCePercentScaled !== null && (summary.byProject.length > 0 || summary.byModel.length > 0)) {
        lines.push("");
        lines.push(safeThemeFg(theme, "muted", "Project and model rows show direct log usage (excl. System & CE)."));
    }

    lines.push("");
    lines.push(sep);
    const updatedStr = formatTimeHms(lastUpdatedMs, config.useUtcTimezone);
    const safeConfigPath = sanitizeTerminalText(String(configPath ?? ""), MAX_PATH_FIELD_LENGTH);
    lines.push(safeThemeFg(theme, "muted", `Local machine session logs only  •  Updated ${updatedStr}`));
    lines.push(safeThemeFg(theme, "dim", `Config: ${safeConfigPath}`));
    if (configError) {
        const safeConfigError = sanitizeTerminalText(String(configError), MAX_TEXT_FIELD_LENGTH);
        lines.push(safeThemeFg(theme, "warning", `Config warning (using defaults): ${safeConfigError}`));
    }

    return lines;
}

const KITTY_CSI_U_RE = /^\x1B\[(\d+)(?::[0-9:]*)?(?:;(\d*)(?::(\d+))?(?:;[0-9:]*)?)?u$/;
const XTERM_MODIFY_OTHER_KEYS_RE = /^\x1B\[27;(\d+);(\d+)~$/;
const KITTY_UP_ARROW_RE = /^\x1B\[1;\d+(?::[12])?A$/;
const KITTY_DOWN_ARROW_RE = /^\x1B\[1;\d+(?::[12])?B$/;

function parseKittyCsiU(data) {
    const match = KITTY_CSI_U_RE.exec(data);
    if (!match) return null;
    const codepoint = Number(match[1]);
    const modifiers = match[2] ? Number(match[2]) : 1;
    const eventType = match[3] ? Number(match[3]) : 1;
    return { codepoint, modifiers, eventType };
}

export function normalizeOverlayKey(data) {
    if (typeof data !== "string" || data.length === 0) return "";
    const kitty = parseKittyCsiU(data);
    if (kitty) {
        if (kitty.eventType === 3) return ""; // Ignore key-release events
        if (kitty.codepoint === 27) return "\x1b";
        if (kitty.codepoint === 13 || kitty.codepoint === 10 || kitty.codepoint === 57414) return "\r";
        if (kitty.codepoint === 99 && ((kitty.modifiers - 1) & 4) !== 0) return "\x03";
        if ((kitty.modifiers === 1 || kitty.modifiers === 2) && kitty.codepoint >= 32 && kitty.codepoint <= 126) {
            return String.fromCharCode(kitty.codepoint);
        }
        return data;
    }
    const xterm = XTERM_MODIFY_OTHER_KEYS_RE.exec(data);
    if (xterm) {
        const keyCode = Number(xterm[2]);
        const modifiers = Number(xterm[1]);
        if (keyCode === 27) return "\x1b";
        if (keyCode === 13 || keyCode === 10) return "\r";
        if ((keyCode === 99 || keyCode === 67) && ((modifiers - 1) & 4) !== 0) return "\x03";
    }
    return data;
}

function matchesKeybinding(kb, data, actionIds) {
    if (!kb || typeof kb.matches !== "function") return false;
    for (const actionId of actionIds) {
        try {
            if (kb.matches(data, actionId)) return true;
        } catch {
            // Ignore unknown action identifiers across host versions
        }
    }
    return false;
}

class MonthlyCostOverlayComponent {
    constructor({ tui, theme, kb = null, done, tracker, ctx, onStatusUpdated }) {
        this.tui = tui;
        this.theme = theme;
        this.kb = kb;
        this.done = done;
        this.tracker = tracker;
        this.ctx = ctx;
        this.onStatusUpdated = onStatusUpdated;
        this.scrollOffset = 0;
        this.lastTotalLines = 0;
        this.lastMaxBodyLines = 20;
    }

    invalidate() {}

    handleInput(data) {
        if (typeof data !== "string" || data.length === 0) return;
        const key = normalizeOverlayKey(data);

        if (
            matchesKeybinding(this.kb, data, ["tui.select.cancel", "tui.select.confirm", "selectCancel", "selectConfirm"])
            || key === "\x1b"
            || key === "\x1b\x1b"
            || key === "\r"
            || key === "\n"
            || key === "q"
            || key === "Q"
            || key === "\x03"
        ) {
            this.done(undefined);
            return;
        }
        if (key === "r" || key === "R") {
            this.tracker.refresh({ cwd: this.ctx.cwd });
            this.onStatusUpdated(this.ctx);
            this.tui.requestRender();
            return;
        }
        if (key === "p" || key === "P") {
            const current = this.tracker.lastSnapshot?.config?.currentProjectOnly ?? false;
            this.tracker.scopeOverride = !current;
            this.tracker.refresh({ cwd: this.ctx.cwd });
            this.onStatusUpdated(this.ctx);
            this.scrollOffset = 0;
            this.tui.requestRender();
            return;
        }
        if (
            matchesKeybinding(this.kb, data, ["tui.select.up", "selectUp"])
            || key === "\x1b[A"
            || key === "\x1bOA"
            || KITTY_UP_ARROW_RE.test(key)
            || key === "k"
        ) {
            this.scrollOffset = Math.max(0, this.scrollOffset - 1);
            this.tui.requestRender();
            return;
        }
        if (
            matchesKeybinding(this.kb, data, ["tui.select.down", "selectDown"])
            || key === "\x1b[B"
            || key === "\x1bOB"
            || KITTY_DOWN_ARROW_RE.test(key)
            || key === "j"
        ) {
            const maxOffset = Math.max(0, this.lastTotalLines - this.lastMaxBodyLines);
            this.scrollOffset = Math.min(maxOffset, this.scrollOffset + 1);
            this.tui.requestRender();
        }
    }

    render(width) {
        const boxWidth = Math.max(36, width);
        const innerWidth = Math.max(20, boxWidth - 4);
        const snapshot = this.tracker.lastSnapshot ?? this.tracker.refresh({ cwd: this.ctx.cwd });
        const bodyLines = buildMonthlyCostReportLines(snapshot, innerWidth, this.theme);
        this.lastTotalLines = bodyLines.length;

        const termRows = this.tui?.terminal?.rows ?? 32;
        const maxBodyLines = Math.max(8, Math.floor(termRows * 0.8) - 5);
        this.lastMaxBodyLines = maxBodyLines;
        const maxOffset = Math.max(0, bodyLines.length - maxBodyLines);
        if (this.scrollOffset > maxOffset) this.scrollOffset = maxOffset;

        const visible = bodyLines.slice(this.scrollOffset, this.scrollOffset + maxBodyLines);
        const borderTop = safeThemeFg(this.theme, "borderAccent", `┌${"─".repeat(boxWidth - 2)}┐`);
        const borderBottom = safeThemeFg(this.theme, "borderAccent", `└${"─".repeat(boxWidth - 2)}┘`);
        const leftBar = safeThemeFg(this.theme, "borderAccent", "│");
        const rightBar = safeThemeFg(this.theme, "borderAccent", "│");

        const out = [borderTop];
        for (const line of visible) {
            out.push(`${leftBar} ${padRightVisible(line, innerWidth)} ${rightBar}`);
        }
        if (maxOffset > 0) {
            const scrollHint = safeThemeFg(
                this.theme,
                "dim",
                `[${this.scrollOffset + 1}-${this.scrollOffset + visible.length}/${bodyLines.length}] ↑/↓ scroll`,
            );
            out.push(`${leftBar} ${padRightVisible(scrollHint, innerWidth)} ${rightBar}`);
        }
        const footerHint = safeThemeFg(this.theme, "dim", "[r] Refresh  [p] Toggle project  [Esc/Enter/q] Close");
        out.push(`${leftBar} ${padRightVisible(footerHint, innerWidth)} ${rightBar}`);
        out.push(borderBottom);
        return out;
    }
}

// ---------------------------------------------------------------------------
// Auggie CLI Extension Entrypoint
// ---------------------------------------------------------------------------

export default function auggieMonthlyCostExtension(pi) {
    const tracker = new MonthlyCostTracker();
    let activeCtx = null;
    let pollTimer = null;
    let currentPollIntervalSec = null;
    let isShutDown = false;

    function updateStatus(ctx) {
        if (isShutDown || !ctx?.hasUI || !ctx.ui?.setStatus) return;
        const snapshot = tracker.refresh({ cwd: ctx.cwd });
        const text = formatStatusBarText(snapshot, ctx.ui.theme);
        ctx.ui.setStatus(STATUS_KEY, text);
        if (!isShutDown && snapshot.config.refreshIntervalSeconds !== currentPollIntervalSec) {
            schedulePolling(ctx);
        }
    }

    function schedulePolling(ctx) {
        if (pollTimer) {
            clearInterval(pollTimer);
            pollTimer = null;
        }
        if (isShutDown || !ctx?.hasUI) return;
        const intervalSec = tracker.lastSnapshot?.config?.refreshIntervalSeconds ?? DEFAULT_CONFIG.refreshIntervalSeconds;
        currentPollIntervalSec = intervalSec;
        pollTimer = setInterval(() => {
            if (!isShutDown && activeCtx) {
                try {
                    updateStatus(activeCtx);
                } catch {
                    // Never crash interactive CLI loop on transient filesystem errors
                }
            }
        }, intervalSec * 1000);
        if (typeof pollTimer.unref === "function") {
            pollTimer.unref();
        }
    }

    function stopPolling() {
        isShutDown = true;
        if (pollTimer) {
            clearInterval(pollTimer);
            pollTimer = null;
        }
        currentPollIntervalSec = null;
        activeCtx = null;
        tracker.clear();
    }

    pi.on("session_start", async (_event, ctx) => {
        isShutDown = false;
        activeCtx = ctx;
        if (ctx?.hasUI) {
            try {
                updateStatus(ctx);
            } catch {
                // Ignore transient filesystem errors on startup
            }
            if (!pollTimer) {
                schedulePolling(ctx);
            }
        }
    });

    for (const evt of ["turn_end", "agent_end", "session_switch", "session_tree", "session_compact"]) {
        pi.on(evt, async (_event, ctx) => {
            if (isShutDown) return;
            if (ctx?.hasUI) {
                activeCtx = ctx;
                try {
                    updateStatus(ctx);
                } catch {
                    // Never crash interactive CLI loop on transient filesystem errors
                }
            }
        });
    }

    pi.on("session_shutdown", async () => {
        stopPolling();
    });

    pi.registerCommand("monthly-cost", {
        description: "Show local monthly Auggie cost breakdown (with System & Context Engine estimate)",
        handler: async (args, ctx) => {
            const subcmd = (args || "").trim().toLowerCase();

            if (subcmd === "help" || subcmd === "-h" || subcmd === "--help") {
                ctx.ui.notify(
                    "Usage: /monthly-cost [refresh | config | help]  (run without arguments for the full breakdown)",
                    "info",
                );
                return;
            }

            if (subcmd === "config") {
                try {
                    const { created, configPath } = ensureConfigFile(tracker.configPath);
                    updateStatus(ctx);
                    const safePath = sanitizeTerminalText(configPath, MAX_PATH_FIELD_LENGTH);
                    ctx.ui.notify(
                        `${created ? "Created" : "Using"} config file: ${safePath}`,
                        "info",
                    );
                } catch (err) {
                    const rawMsg = err instanceof Error ? err.message : String(err);
                    const safeMsg = sanitizeTerminalText(rawMsg, MAX_TEXT_FIELD_LENGTH) || "Unable to create config file.";
                    ctx.ui.notify(`Config error: ${safeMsg}`, "warning");
                }
                return;
            }

            if (subcmd === "refresh") {
                const snapshot = tracker.refresh({ cwd: ctx.cwd });
                updateStatus(ctx);
                const decimals = snapshot.config.decimalPlaces;
                const monthStr = formatUsdScaled(snapshot.summary.monthlyCostScaled, decimals);
                const todayStr = formatUsdScaled(snapshot.summary.todayCostScaled, decimals);
                ctx.ui.notify(`Auggie monthly cost refreshed: ${monthStr} (Today: ${todayStr})`, "info");
                return;
            }

            const snapshot = tracker.refresh({ cwd: ctx.cwd });
            updateStatus(ctx);

            if (!ctx?.hasUI || typeof ctx.ui.custom !== "function") {
                const plain = buildMonthlyCostReportLines(snapshot, 72, null)
                    .map(stripAnsi)
                    .join("\n");
                ctx?.ui?.notify?.(plain, "info");
                return;
            }

            await ctx.ui.custom(
                (tui, theme, kb, done) => new MonthlyCostOverlayComponent({
                    tui,
                    theme,
                    kb,
                    done,
                    tracker,
                    ctx,
                    onStatusUpdated: updateStatus,
                }),
                {
                    overlay: true,
                    overlayOptions: {
                        anchor: "center",
                        width: 74,
                        maxHeight: "85%",
                        margin: 1,
                    },
                },
            );
        },
    });
}
