<?php
// Locus reply reports: receives the JSON body the app's Report sheet previews and posts
// (docs/design/report-reply.md), checks its shape and appends it as one line to a JSONL file kept
// outside the web root. No IP address is stored: the rate limit keys on a salted hash that is
// itself thrown away after an hour. One file, no dependencies, PHP 7.4 or later.

declare(strict_types=1);

// ---- Settings: change these two paths for your host. -------------------------------------------
// Both directories must be OUTSIDE the web root and writable by PHP.
const REPORTS_FILE = __DIR__ . '/../../locus-reports/reports.jsonl';
const STATE_DIR    = __DIR__ . '/../../locus-reports/state';

const MAX_BODY       = 65536;   // bytes; the app caps a report well under this
const MAX_PER_HOUR   = 20;      // reports per client per hour
const MAX_FILE_BYTES = 50 * 1024 * 1024; // stop accepting once the log reaches 50 MB
const REASONS = ['offensive_or_hateful', 'sexual', 'violent_or_dangerous', 'harassment', 'misinformation', 'other'];
const LIMITS  = ['reply' => 16000, 'prompt' => 4000, 'note' => 1000, 'model' => 200, 'app_version' => 50];

function done(int $status, string $message): void {
    http_response_code($status);
    header('Content-Type: application/json');
    header('Cache-Control: no-store');
    echo json_encode(['status' => $message]);
    exit;
}

if (($_SERVER['REQUEST_METHOD'] ?? '') !== 'POST') done(405, 'POST only');
if (stripos($_SERVER['CONTENT_TYPE'] ?? '', 'application/json') !== 0) done(415, 'JSON only');
if ((int)($_SERVER['CONTENT_LENGTH'] ?? 0) > MAX_BODY) done(413, 'too large');

$raw = file_get_contents('php://input', false, null, 0, MAX_BODY + 1);
if ($raw === false || strlen($raw) > MAX_BODY) done(413, 'too large');

// ---- Rate limit, without keeping addresses. -----------------------------------------------------
// The salt is random per hour and never written next to the counts' keys in clear; once the hour's
// file is deleted, a hash can't be tied back to an address.
if (!is_dir(STATE_DIR) && !mkdir(STATE_DIR, 0700, true)) done(500, 'storage');
$hour = gmdate('YmdH');
$saltFile = STATE_DIR . "/salt-$hour";
if (!is_file($saltFile)) file_put_contents($saltFile, bin2hex(random_bytes(32)), LOCK_EX);
$salt = (string)file_get_contents($saltFile);
$client = hash('sha256', $salt . ($_SERVER['REMOTE_ADDR'] ?? ''));
$countFile = STATE_DIR . "/count-$hour-" . substr($client, 0, 32);
$count = is_file($countFile) ? (int)file_get_contents($countFile) : 0;
if ($count >= MAX_PER_HOUR) done(429, 'too many reports, try later');
file_put_contents($countFile, (string)($count + 1), LOCK_EX);
foreach (glob(STATE_DIR . '/*') ?: [] as $old) {
    if (strpos(basename($old), $hour) === false && filemtime($old) < time() - 7200) @unlink($old);
}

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
    if (!is_string($report[$field]) || mb_strlen($report[$field], 'UTF-8') > $max) done(400, $field);
}

// ---- Store: one line per report, with the time it arrived. --------------------------------------
$dir = dirname(REPORTS_FILE);
if (!is_dir($dir) && !mkdir($dir, 0700, true)) done(500, 'storage');
if (is_file(REPORTS_FILE) && filesize(REPORTS_FILE) > MAX_FILE_BYTES) done(507, 'full');
$line = json_encode(['received' => gmdate('c')] + $report, JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES) . "\n";
if (file_put_contents(REPORTS_FILE, $line, FILE_APPEND | LOCK_EX) === false) done(500, 'storage');
done(200, 'received');
