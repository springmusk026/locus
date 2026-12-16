<?php
// Locus reply reports: receives the JSON body the app's Report sheet previews and posts
// (docs/design/report-reply.md), checks its shape and appends it as one line to a dated JSONL file
// kept outside the web root. No IP address is stored (see README.md, "What is kept"). One file, no
// dependencies (mbstring optional), PHP 7.4 or later.

declare(strict_types=1);
ini_set('display_errors', '0');

// ---- Settings ------------------------------------------------------------------------------------
// REQUIRED: an absolute path to a directory OUTSIDE the web root, writable by PHP. There is no
// default: until it's set every request is refused, and a directory under DOCUMENT_ROOT is refused too.
const REPORTS_DIR = '';

// Behind a reverse proxy or CDN, REMOTE_ADDR is the proxy's. List the proxy addresses here and the
// client is read from the last X-Forwarded-For entry instead, only for requests that came from one of
// them. Off (empty) by default: a header anyone can send must never decide who the client is.
const TRUSTED_PROXIES = [];

const MAX_BODY            = 65536;             // bytes; the app caps a report well under this
const MAX_PER_HOUR        = 20;                // reports per client (an IPv4 address, an IPv6 /64) per hour
const MAX_GLOBAL_PER_HOUR = 200;               // reports from everyone per hour
const MAX_TOTAL_BYTES     = 200 * 1024 * 1024; // the newest daily files are kept up to this; older ones are deleted
const STATE_TTL           = 7200;              // seconds rate-limit state is kept before deletion
const REASONS = ['offensive_or_hateful', 'sexual', 'violent_or_dangerous', 'harassment', 'misinformation', 'other'];
const LIMITS  = ['reply' => 16000, 'prompt' => 4000, 'note' => 1000, 'model' => 200, 'app_version' => 50];

function done(int $status, string $message): void {
    http_response_code($status);
    header('Content-Type: application/json');
    header('Cache-Control: no-store');
    echo json_encode(['status' => $message]);
    exit;
}

/** Code points in a string json_decode already checked is UTF-8; without mbstring, counted by regex. */
function chars(string $s): int {
    if (function_exists('mb_strlen')) return mb_strlen($s, 'UTF-8');
    $n = preg_match_all('/./su', $s);
    return $n === false ? PHP_INT_MAX : $n;
}

/** The storage directory, or null when it's unset, missing, unwritable or inside the web root. */
function storage(): ?string {
    if (REPORTS_DIR === '') return null;
    if (!is_dir(REPORTS_DIR) && !@mkdir(REPORTS_DIR, 0700, true)) return null;
    $dir = realpath(REPORTS_DIR);
    if ($dir === false || !is_writable($dir)) return null;
    $root = realpath($_SERVER['DOCUMENT_ROOT'] ?? '');
    if ($root !== false && $root !== '' && ($dir === $root || strpos($dir . '/', rtrim($root, '/') . '/') === 0)) return null;
    return $dir;
}

/** Who's asking, for the rate limit: an IPv4 address, or an IPv6 address's /64 (one subscriber's block). */
function clientKey(): string {
    $addr = $_SERVER['REMOTE_ADDR'] ?? '';
    if (in_array($addr, TRUSTED_PROXIES, true) && isset($_SERVER['HTTP_X_FORWARDED_FOR'])) {
        $hops = array_map('trim', explode(',', (string)$_SERVER['HTTP_X_FORWARDED_FOR']));
        $addr = (string)end($hops);
    }
    $bin = @inet_pton($addr);
    if ($bin === false) return 'unknown';
    return strlen($bin) === 16 ? substr($bin, 0, 8) : $bin;
}

/**
 * Counts this hour's request against the client's and the global limit, under one exclusive lock so
 * parallel requests can't both read the same count. The hour's file holds a random salt and salted-hash
 * counts only; files older than STATE_TTL are deleted on every request.
 */
function allow(string $state): bool {
    $hour = gmdate('YmdH');
    foreach (glob($state . '/rate-*.json') ?: [] as $old) {
        if ($old !== "$state/rate-$hour.json" && @filemtime($old) < time() - STATE_TTL) @unlink($old);
    }
    $fh = @fopen("$state/rate-$hour.json", 'c+');
    if ($fh === false) done(500, 'storage');
    try {
        if (!flock($fh, LOCK_EX)) done(500, 'storage');
        $data = json_decode((string)stream_get_contents($fh), true);
        if (!is_array($data) || !isset($data['salt'], $data['all'], $data['by'])) {
            $data = ['salt' => bin2hex(random_bytes(32)), 'all' => 0, 'by' => []];
        }
        $id = substr(hash('sha256', $data['salt'] . clientKey()), 0, 32);
        $mine = (int)($data['by'][$id] ?? 0);
        if ($mine >= MAX_PER_HOUR || (int)$data['all'] >= MAX_GLOBAL_PER_HOUR) return false;
        $data['by'][$id] = $mine + 1;
        $data['all'] = (int)$data['all'] + 1;
        ftruncate($fh, 0);
        rewind($fh);
        fwrite($fh, json_encode($data));
        fflush($fh);
        return true;
    } finally {
        flock($fh, LOCK_UN);
        fclose($fh);
    }
}

/** Deletes the oldest daily files until the rest fit in MAX_TOTAL_BYTES; today's file is never deleted. */
function prune(string $dir, string $today): void {
    $files = glob($dir . '/reports-*.jsonl') ?: [];
    sort($files); // dated names sort oldest first
    $total = array_sum(array_map(fn($f) => (int)@filesize($f), $files));
    foreach ($files as $f) {
        if ($total <= MAX_TOTAL_BYTES || $f === $today) break;
        $total -= (int)@filesize($f);
        @unlink($f);
    }
}

if (($_SERVER['REQUEST_METHOD'] ?? '') !== 'POST') done(405, 'POST only');
if (stripos($_SERVER['CONTENT_TYPE'] ?? '', 'application/json') !== 0) done(415, 'JSON only');
if ((int)($_SERVER['CONTENT_LENGTH'] ?? 0) > MAX_BODY) done(413, 'too large');

$dir = storage();
if ($dir === null) done(500, 'storage');
$state = $dir . '/state';
if (!is_dir($state) && !@mkdir($state, 0700, true)) done(500, 'storage');

$raw = file_get_contents('php://input', false, null, 0, MAX_BODY + 1);
if ($raw === false || strlen($raw) > MAX_BODY) done(413, 'too large');

if (!allow($state)) done(429, 'too many reports, try later');

// ---- Shape: exactly the fields the app sends, nothing else. -------------------------------------
$report = json_decode($raw, true);
if (!is_array($report)) done(400, 'not JSON');
$allowed = ['v', 'reason', 'note', 'reply', 'prompt', 'model', 'app_version'];
if (array_diff(array_keys($report), $allowed)) done(400, 'unknown field');
if (($report['v'] ?? null) !== 1) done(400, 'version');
if (!in_array($report['reason'] ?? null, REASONS, true)) done(400, 'reason');
foreach (['reply', 'model', 'app_version'] as $required) {
    if (!is_string($report[$required] ?? null) || $report[$required] === '') done(400, $required);
}
foreach (LIMITS as $field => $max) {
    if (!array_key_exists($field, $report)) continue;
    if (!is_string($report[$field]) || chars($report[$field]) > $max) done(400, $field);
}

// ---- Store: one line per report in today's file; old days roll off instead of refusing new ones. -
$file = $dir . '/reports-' . gmdate('Y-m-d') . '.jsonl';
$line = json_encode(['received' => gmdate('c')] + $report, JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES) . "\n";
if (file_put_contents($file, $line, FILE_APPEND | LOCK_EX) === false) done(500, 'storage');
prune($dir, $file);
done(200, 'received');
