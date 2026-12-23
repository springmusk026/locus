#!/usr/bin/env python3
"""Check that a screen recording of a streaming chat is steady.

While a reply streams, the transcript should only move up, and text should appear once, in its
final colour. This reads a screen recording and reports two kinds of fault:

- backward jumps: the content moves down. Moving up is how the view follows the end of a reply,
  so a jump up alone is not a fault, but sliding back down after it is.
- blinks: an area is shown for a frame or a few and then changes back, or text appears plain and
  is recoloured in place a frame later.

ffmpeg turns each frame into a small grid streamed through a pipe: the frame below the crop's top
is cut into COLS strips across and into rows of about 1/ROWS_PER_HEIGHT of the frame height, each
cell the average colour of its pixels. The rows of the crop are checked; the rows below it show
the dock, and a dock that changes as a whole means the keyboard opened or closed, which moves the
transcript too. The vertical shift between pictures is the best match of their grids. Blinks are
looked for after shifting the neighbouring pictures onto each other, so scrolling alone does not
look like a change. Sizes and times come from the recording, so any resolution and frame rate
(60 or 120 Hz, constant or variable) work.

Usage: tools/smoothness/check_recording.py VIDEO [--from S] [--to S] [--crop TOP:BOTTOM]
         [--ignore TOP:BOTTOM]... [--max-back F] [--max-unjudged F] [--json]
  --from S, --to S     check only this part of the recording (seconds)
  --crop TOP:BOTTOM    part of the frame height to check, as fractions (default 0.12:0.85, which
                       leaves out the status bar, the chat header and the message dock)
  --ignore TOP:BOTTOM  leave this band (fractions of the frame height) out of the blink check,
                       for a status mark or cursor that pulses; may be given more than once
  --max-back F         largest backward jump allowed, as a fraction of the frame height
  --max-unjudged F     largest share of changes of picture whose motion may stay unjudged
  --json               print the findings as JSON instead of the report
Exit codes: 0 pass, 1 fail (the check found a fault), 2 can't check (no ffmpeg, unreadable file,
too few frames, nothing moved, too much unjudged, or an unexpected error). A pass with some changes
left unjudged says so on the last line (JSON: "look_at"), because a jump could hide there. With
--json a can't-check also prints {"result": "CAN'T CHECK", "problem": ...} to stdout; the message
itself goes to stderr. Python standard library only; needs ffmpeg 5.1 or newer (for -fps_mode) and
ffprobe on PATH.
"""
import argparse
import json
import math
import os
import re
import shutil
import subprocess
import sys
import threading
from operator import sub

# Eight strips keep where lines end and which part of a line is coloured, and are what makes two
# lines of text look different; a single average per row would match any line to any other.
COLS = 8
# Rows of about 4 px on a 1560 px screen: a line of body text spans 10 rows, a line of code 5.
ROWS_PER_HEIGHT = 400

DEFAULT_CROP = (0.12, 0.85)

# Frames whose cells all differ by at most this much (0-255 gray) are one picture shown longer;
# encoders leave a few levels of noise on a still screen.
STILL_TOL = 3
# The largest shift looked for, as a share of the crop. The jumps in the samples are up to 58%;
# beyond 60% less than 40% of the crop overlaps and a match means little.
MAX_SHIFT = 0.6
# A shift is judged only if its match is clearly better than the best match at any other shift
# two or more rows away: at most CLEAR_RATIO of its cost and at least MIN_CONTRAST (mean 0-255 gray
# per cell) below it. Flat areas match everything about equally and lines of text repeat at the
# line spacing, so a lone low cost is not enough. In the samples, frames that follow the stream
# score 0-3 against 6-15 for the next best shift.
CLEAR_RATIO = 0.5
MIN_CONTRAST = 2.0
# Per-frame motion below this many rows is estimation noise (the sub-row fit wobbles by 0.1-0.3).
MOVE_EPS = 0.5
# Downward steps closer than this in time are one slide. A slide in the samples moves the content
# every frame for 200-400 ms; 100 ms (6 frames at 60 Hz) bridges an unjudged or still picture.
SLIDE_GAP_S = 0.1
# A jump up of at least JUMP_MIN of the frame height (following the stream moves 4-8 px a frame)
# at most JUMP_BEFORE_S before a slide is shown with it.
JUMP_MIN = 0.02
JUMP_BEFORE_S = 0.1

# A blink is an area that stays on screen at most this long. In the sample, plain code stays for
# 8-25 ms and a wrong banner for 67 ms (the recorder adds no frame while nothing changes); a cursor
# that blinks keeps each state for about 500 ms, and a mark that pulses changes a little every
# frame, so neither fits.
BLINK_MAX_S = 0.1
# A cell takes part in a blink if it changed by at least BLINK_CAME when it came and by at least
# BLINK_OUT when it went (sums over R, G and B). Text arriving in a cell moves it by 30-180. When the content moved by a fraction of a row between the two pictures, the edges
# of text rows average differently and change by up to 60 for nothing, so a change while moving
# must be BLINK_OUT_MOVING; plain code that gets coloured as a whole changes by 100-170.
BLINK_CAME = 24
BLINK_OUT = 24
BLINK_OUT_MOVING = 90
# A line where only a few words get coloured changes a cell by less; a cell that changed by
# RECOLOUR_OUT and gained SAT_GAIN_CELL of saturation (max - min of R, G, B) also counts as
# recoloured. Scrolling and growing plain text gain none.
RECOLOUR_OUT = 12
SAT_GAIN_CELL = 5
# Recoloured bands must gain SAT_GAIN of saturation per cell on average: plain code that gets
# coloured gains 3-25 in the sample; plain text replaced by plain text (a table row that becomes a
# table) gains 0-1.
SAT_GAIN = 2
# Colours (sums over R, G and B) closer than this are the same background or the same ink.
INK_TOL = 8
# Shifts within this many rows of a whole row compare cells one to one.
ALIGNED = 0.15
# A band of at least BLINK_MIN_COLS strips (two cells each) and BLINK_MIN_H of the frame height
# (11 px on 1560, the height of small text). A word moving to the next line as it grows, or a
# small mark that pulses, covers one strip; a line of code covers three or more. Thinner bands
# are left by text edges that the shifted grid matches only roughly.
BLINK_MIN_COLS = 3
BLINK_MIN_H = 0.007
# A band whose cells differ from the next picture by less than LOCAL_TOL on average (sum over R,
# G and B) once shifted by up to LOCAL of the frame height (more than a line of text) moved on its
# own, as a list does when it follows the line above it a frame late; it did not blink. Real
# blinks in the samples score 13-90.
LOCAL = 0.04
LOCAL_TOL = 10
# The dock moved if at least this share of its cells changed by BLINK_OUT between two pictures.
# The keyboard opening or closing changes 35-80% of them a frame; the dock's own changes (the
# stop button and the placeholder at the end of a reply) change 16%.
DOCK_MOVED = 0.3

# Default limits. A backward jump of 1% of the frame height (16 px on 1560, a third of a line of
# body text) is plainly visible, and is well above the 1-5 px that estimation noise adds up to
# over a slide. Up to 10% of changed frames may stay unjudged, mostly the frame of a big jump
# where new text and a gap fill most of the screen; above that, too much could hide a fault.
# Below the limit a fault could still hide in an unjudged change, so a pass with unjudged changes
# says where to look (result["look_at"], the last line of the report).
MAX_BACK = 0.01
MAX_UNJUDGED = 0.1


class Grid:
    """Shape of the frames: rows x cols cells of 3 bytes (R, G, B), row by row, from the top.

    The first rows are checked; dock_rows more below them show the dock. top_px and px_per_row
    map rows to pixels of the recording; height is the frame height.
    """

    def __init__(self, rows, cols, top_px, px_per_row, height, dock_rows=0):
        self.rows, self.cols, self.dock_rows = rows, cols, dock_rows
        self.top_px, self.px_per_row, self.height = top_px, px_per_row, height

    def y_px(self, row):
        return self.top_px + row * self.px_per_row


class _State:
    """One picture: a frame, or several identical frames in a row, shown from time t."""

    def __init__(self, t, frame, gray):
        self.t, self.frame, self.gray = t, frame, gray


def _gray(frame):
    return [(2 * r + 5 * g + b) >> 3 for r, g, b in zip(frame[0::3], frame[1::3], frame[2::3])]


def _cost(a, b, s, cols, rows):
    """Mean absolute difference between rows r of b and rows r + s of a, over their overlap."""
    lo, hi = max(0, -s), min(rows, rows - s)
    x = b[lo * cols:hi * cols]
    y = a[(lo + s) * cols:(hi + s) * cols]
    return sum(map(abs, map(sub, x, y))) / len(x)


def estimate_shift(a, b, cols, rows, hint=None):
    """Rows the content moved up from a to b (negative: down), or None if no shift is clearly best.

    a and b are gray cells. The search first matches row sums at half resolution, then checks the
    best few candidates, the previous shift and no shift on all cells, and fits the sub-row part
    to the costs on either side of the best whole row.
    """
    smax = int(rows * MAX_SHIFT)
    pa = [sum(a[i:i + cols]) for i in range(0, len(a), cols)]
    pb = [sum(b[i:i + cols]) for i in range(0, len(b), cols)]
    ha = [pa[i] + pa[i + 1] for i in range(0, rows - 1, 2)]
    hb = [pb[i] + pb[i + 1] for i in range(0, rows - 1, 2)]
    m2 = smax // 2
    coarse = {s: _cost(ha, hb, s, 1, len(ha)) for s in range(-m2, m2 + 1)}
    minima = [s for s, c in coarse.items()
              if c <= coarse.get(s - 1, float("inf")) and c <= coarse.get(s + 1, float("inf"))]
    minima.sort(key=coarse.get)
    cands = {0}
    if hint is not None:
        cands.add(max(-smax, min(smax, round(hint))))
    for s2 in minima[:5]:
        near = [s for s in range(2 * s2 - 2, 2 * s2 + 3) if -smax <= s <= smax]
        cands.add(min(near, key=lambda s: _cost(pa, pb, s, 1, rows)))

    full = {}

    def cost(s):
        if s not in full:
            full[s] = _cost(a, b, s, cols, rows) if -smax <= s <= smax else float("inf")
        return full[s]

    found = set()
    for s in cands:
        while True:
            if cost(s - 1) < cost(s):
                s -= 1
            elif cost(s + 1) < cost(s):
                s += 1
            else:
                break
        found.add(s)
    best = min(found, key=cost)
    if abs(best) >= smax:
        return None
    cost(best - 2), cost(best + 2)
    second = min(c for s, c in full.items() if abs(s - best) >= 2)
    c0, cm, cp = cost(best), cost(best - 1), cost(best + 1)
    # Absolute differences make a V around the true shift, so fit a V rather than a parabola.
    slope = max(cm, cp) - c0
    off = max(-0.5, min(0.5, (cm - cp) / (2 * slope))) if slope > 0 else 0.0
    low = max(0.0, c0 - slope * abs(off))
    if low > CLEAR_RATIO * second or second - low < MIN_CONTRAST:
        return None
    return best + off


def _outside(x, p, q):
    """How far x lies outside the range from p to q (p <= q)."""
    return x - q if x > q else (p - x if x < p else 0)


def _shifted(values, width, lo, hi, k):
    """Low and high of each value of rows lo..hi-1 over rows r + k - 1 .. r + k + 1 of values.

    values holds rows of width values each.
    """
    parts = [values[(lo + k + d) * width:(hi + k + d) * width] for d in (-1, 0, 1)]
    return list(map(min, *parts)), list(map(max, *parts))


def _range(frame, cols, row, k, ch):
    vals = [frame[(r * cols + k) * 3 + ch] for r in (row - 1, row, row + 1)]
    return min(vals), max(vals)


def _background(frame, cols, rows, row, cache):
    """The most common colour of the cells within 8 rows of row: the background behind the text."""
    if row not in cache:
        counts = {}
        for r in range(max(0, row - 8), min(rows, row + 9)):
            for k in range(cols):
                i = (r * cols + k) * 3
                key = (frame[i] >> 2, frame[i + 1] >> 2, frame[i + 2] >> 2)
                counts[key] = counts.get(key, 0) + 1
        best = max(counts, key=counts.get)
        cache[row] = tuple(v * 4 + 2 for v in best)
    return cache[row]


def _local_motion(b, c, cells, kc, grid):
    """Smallest mean change of cells [(row, col)] of b against c shifted by kc - LOCAL .. kc + LOCAL
    rows (sum over R, G and B, each cell against the range of three rows as elsewhere)."""
    cols, rows = grid.cols, grid.rows
    reach = max(1, round(LOCAL * grid.height / grid.px_per_row))
    fb, fc = b.frame, c.frame
    best = None
    for k in range(kc - reach, kc + reach + 1):
        if any(not 1 <= r + k < rows - 1 for r, _ in cells):
            continue
        total = 0
        for r, col in cells:
            for ch in range(3):
                u, v = _range(fc, cols, r + k, col, ch)
                total += _outside(fb[(r * cols + col) * 3 + ch], u, v)
        best = total if best is None else min(best, total)
    return None if best is None else best / len(cells)


def find_blinks(history, shifts, c, s_bc, grid, ignore=()):
    """Bands of the picture before c that came at most BLINK_MAX_S before c and went with c.

    history holds the pictures (_State) before c, oldest first, ending with b, the one just
    before c; shifts[m] is the shift from history[m - 1] to history[m], and s_bc the one from b
    to c. Row r of b shows what row r - s_bc of c shows. Each cell is compared with the range of
    the three cells around where it went or came from, which absorbs sub-row shifts and small
    errors in the estimate.

    A cell of b went if c differs there. It is followed back through history, along the shifts,
    to the picture where it came: where it differs from the picture before, or where it entered
    the crop. It "changed back" if c is as the picture before it came was. Otherwise it was
    "recoloured" if it lost no ink in c (ink: distance from the most common colour around it) and
    gained saturation: growing text gains ink, plain text that gets coloured does not, and text
    that is replaced by other plain text (a table row that turns into a table) gains no colour.
    Bands that are explained by moving on their own, by up to LOCAL, are left out.

    Returns [(row0, row1, kind, start)] in rows of b; start is when its last cell came.
    """
    rows, cols = grid.rows, grid.cols
    b = history[-1]
    kc = round(-s_bc)
    lo, hi = max(1, 1 - kc), min(rows - 1, rows - 1 - kc)
    if hi - lo < 2:
        return []
    w = cols * 3
    fb, fc = b.frame, c.frame
    if abs(s_bc + kc) <= ALIGNED:
        c_lo = c_hi = fc[(lo + kc) * w:(hi + kc) * w]
        limit = BLINK_OUT
    else:
        c_lo, c_hi = _shifted(fc, w, lo, hi, kc)
        limit = BLINK_OUT_MOVING
    d = list(map(_outside, fb[lo * w:hi * w], c_lo, c_hi))
    went = [(i, x) for i, x in enumerate(map(sum, zip(d[0::3], d[1::3], d[2::3]))) if x >= RECOLOUR_OUT]
    backgrounds, c_backgrounds = {}, {}
    hits = {}
    for i, out in went:
        r, k = lo + i // cols, i % cols
        if any(r0 <= r < r1 for r0, r1 in ignore):
            continue
        ib, ic = (r * cols + k) * 3, ((r + kc) * cols + k) * 3
        came = before = None
        pos = float(r)
        for m in range(len(history) - 1, 0, -1):
            if shifts[m] is None:
                break
            pos += shifts[m]
            p = round(pos)
            if not 1 <= p < rows - 1:
                came = m
                break
            f = history[m - 1].frame
            if sum(_outside(fb[ib + ch], *_range(f, cols, p, k, ch)) for ch in range(3)) >= BLINK_CAME:
                came, before = m, p
                break
        if came is None or c.t - history[came].t > BLINK_MAX_S:
            continue
        start = history[came].t
        if before is not None:
            back = 0
            for ch in range(3):
                u, v = _range(fc, cols, r + kc, k, ch)
                p, q = _range(history[came - 1].frame, cols, before, k, ch)
                back += max(0, u - q, p - v)
            if back * 2 <= BLINK_OUT:
                if out >= limit:
                    hits.setdefault(r, {})[k] = ("changed back", start, 0)
                continue
        bg = _background(fb, cols, rows, r, backgrounds)
        if sum(abs(u - v) for u, v in zip(bg, _background(fc, cols, rows, r + kc, c_backgrounds))) > INK_TOL:
            continue  # the background changed: covered or uncovered, as by a card or a banner
        ink_b = sum(abs(fb[ib + ch] - bg[ch]) for ch in range(3))
        ink_c = sum(abs(fc[ic + ch] - bg[ch]) for ch in range(3))
        if ink_c <= ink_b + INK_TOL:
            gain = (max(fc[ic:ic + 3]) - min(fc[ic:ic + 3])) - (max(fb[ib:ib + 3]) - min(fb[ib:ib + 3]))
            if out >= limit or gain >= SAT_GAIN_CELL:
                hits.setdefault(r, {})[k] = ("recoloured", start, gain)
    bands = []
    for r in sorted(hits):
        if bands and r <= bands[-1][1] + 1:
            bands[-1][1] = r
        else:
            bands.append([r, r])
    min_rows = max(2, math.ceil(BLINK_MIN_H * grid.height / grid.px_per_row))
    found = []
    for r0, r1 in bands:
        cells = [(r, k) + hits[r][k] for r in range(r0, r1 + 1) if r in hits for k in hits[r]]
        per_strip = {}
        for _, k, _, _, _ in cells:
            per_strip[k] = per_strip.get(k, 0) + 1
        if r1 - r0 + 1 < min_rows or sum(1 for n in per_strip.values() if n >= 2) < BLINK_MIN_COLS:
            continue
        moved = _local_motion(b, c, [(r, k) for r, k, _, _, _ in cells], kc, grid)
        if moved is not None and moved < LOCAL_TOL:
            continue
        recoloured = [gain for _, _, kind, _, gain in cells if kind == "recoloured"]
        if len(recoloured) * 2 >= len(cells):
            if sum(recoloured) < SAT_GAIN * len(recoloured):
                continue
            kind = "recoloured"
        else:
            kind = "changed back"
        # Cells that look alike before and after (white in plain and in coloured code) trace back
        # to when the text first came, so the band came with the cell that came last.
        found.append((r0, r1 + 1, kind, max(start for _, _, _, start, _ in cells)))
    return found


def _dock_moved(b, c, grid):
    """Whether most of the dock changed from picture b to c, as when the keyboard opens or closes."""
    if not grid.dock_rows:
        return False
    size = grid.rows * grid.cols * 3
    d = list(map(lambda u, v: abs(u - v), b.frame[size:], c.frame[size:]))
    changed = sum(1 for x in map(sum, zip(d[0::3], d[1::3], d[2::3])) if x >= BLINK_OUT)
    return changed >= DOCK_MOVED * grid.dock_rows * grid.cols


def analyse(frames, grid, ignore=()):
    """Look at a stream of (time in seconds, frame bytes) and return what was seen.

    Frames are grid.rows + grid.dock_rows rows of grid.cols cells of R, G, B bytes; only the
    first grid.rows rows are checked, the rest show whether the dock moved. ignore is a list of
    (row0, row1) bands left out of the blink check. The result holds every change of picture as
    (time before, time after, shift, dock moved), the shift being rows the content moved up
    (None when unjudged), and the blinks, one per picture that went, as (time it came, row0, row1,
    kind, seconds shown, number of bands); time, kind and seconds are those of the tallest band.
    """
    rows, cols = grid.rows, grid.cols
    size = rows * cols * 3
    total = (rows + grid.dock_rows) * cols * 3
    count = 0
    moves = []
    blinks = []
    first = last = None
    history, shifts, docks = [], [], []
    hint = None
    for t, frame in frames:
        if len(frame) != total:
            raise ValueError(f"frame of {len(frame)} bytes, expected {total}")
        count += 1
        first = t if first is None else first
        last = t
        gray = _gray(frame[:size])
        if history and max(map(abs, map(sub, gray, history[-1].gray))) <= STILL_TOL:
            continue
        c = _State(t, frame, gray)
        s_bc, dock = None, False
        if history:
            b = history[-1]
            s_bc = estimate_shift(b.gray, gray, cols, rows, hint)
            dock = _dock_moved(b, c, grid)
            moves.append((b.t, t, s_bc, dock))
            if s_bc is not None:
                hint = s_bc
                if not dock and not docks[-1]:
                    found = find_blinks(history, shifts, c, s_bc, grid, ignore)
                    if found:
                        main = max(found, key=lambda f: f[1] - f[0])
                        blinks.append((main[3], min(f[0] for f in found), max(f[1] for f in found),
                                       main[2], t - main[3], len(found)))
        history.append(c)
        shifts.append(s_bc)
        docks.append(dock)
        # Keep the pictures of the last BLINK_MAX_S and the one before them.
        while len(history) > 2 and history[1].t < t - BLINK_MAX_S:
            del history[0], shifts[0], docks[0]
    return {"frames": count, "first": first, "last": last, "moves": moves, "blinks": blinks}


def slides(moves, grid):
    """Backward motion merged into slides: [{"start", "px", "duration", "dock", "after_jump_at", "after_jump_px"}].

    A slide starts with a change that moves the content down by MOVE_EPS rows or more and takes
    in every downward step until none comes for SLIDE_GAP_S or the content jumps up by JUMP_MIN;
    smaller steps up (new lines that arrive while it slides) do not end it. px is the downward
    motion added up. dock is whether
    the dock moved during the slide (the keyboard opening or closing moves the transcript too).
    A jump up of JUMP_MIN of the height or more at most JUMP_BEFORE_S before the start is given.
    Unjudged changes neither add to a slide nor end it.
    """
    found = []
    cur = None
    jump = None
    for t0, t1, s, dock in moves:
        if cur is not None and dock and t0 <= cur["_last"] + SLIDE_GAP_S:
            cur["dock"] = True
        if s is None:
            continue
        if s > 0:
            if s * grid.px_per_row >= JUMP_MIN * grid.height:
                jump = (t1, s)
                cur = None
            continue
        if cur is not None and t1 - cur["_last"] <= SLIDE_GAP_S:
            cur["_rows"] -= s
            cur["_last"] = t1
            cur["duration"] = t1 - cur["_from"]
        elif s <= -MOVE_EPS:
            cur = {"start": t0, "_from": t0, "_last": t1, "_rows": -s, "duration": t1 - t0, "dock": dock}
            if any(m[3] and t0 - SLIDE_GAP_S <= m[1] <= t1 for m in moves):
                cur["dock"] = True
            if jump is not None and t0 - jump[0] <= JUMP_BEFORE_S:
                cur["after_jump_at"], cur["after_jump_px"] = jump[0], round(jump[1] * grid.px_per_row)
            found.append(cur)
    for e in found:
        e["px"] = round(e.pop("_rows") * grid.px_per_row)
        del e["_from"], e["_last"]
    return found


def verdict(result, grid, max_back=MAX_BACK, max_unjudged=MAX_UNJUDGED):
    """Add the findings and limits to result and return the exit code: 0 pass, 1 fail, 2 can't check."""
    moves = result["moves"]
    unjudged = [m for m in moves if m[2] is None and not m[3]]
    moving = [m for m in moves if m[2] is not None and abs(m[2]) >= MOVE_EPS]
    back = slides(moves, grid)
    limit_px = max_back * grid.height
    result.update({
        "changed": len(moves),
        "unjudged": [m[1] for m in unjudged],
        "dock_moving": sum(1 for m in moves if m[3]),
        "moving": len(moving),
        "slides": back,
        "limits": {"max_back_px": round(limit_px), "max_back": max_back, "max_unjudged": max_unjudged,
                   "blink_max_ms": round(BLINK_MAX_S * 1000)},
    })
    faults = []
    big = [e for e in back if e["px"] > limit_px and not e["dock"]]
    if big:
        faults.append(_count(len(big), "backward jump") + f" above {limit_px:.0f} px")
    if result["blinks"]:
        faults.append(_count(len(result["blinks"]), "blink"))
    problems = []
    if result["frames"] < 3:
        problems.append("only " + _count(result["frames"], "frame"))
    elif not moves:
        problems.append("the picture never changes")
    elif not moving:
        problems.append("nothing moved, so there was no motion to check")
    elif len(unjudged) > max_unjudged * len(moves):
        problems.append(f"motion unjudged in {len(unjudged)} of {len(moves)} changed frames")
    result["faults"], result["problems"] = faults, problems
    code = 1 if faults else (2 if problems else 0)
    result["result"] = ("PASS", "FAIL", "CAN'T CHECK")[code]
    result["look_at"] = _ranges(result["unjudged"]) if code == 0 else []
    return code


def _count(n, word):
    return f"{n} {word}{'' if n == 1 else 's'}"


def _ranges(times, gap=SLIDE_GAP_S):
    out = []
    for t in times:
        if out and t - out[-1][1] <= gap:
            out[-1][1] = t
        else:
            out.append([t, t])
    return out


def report(name, result, grid, limit=30):
    """The report as a list of lines."""
    lim = result["limits"]
    span = f", {result['first']:.2f}-{result['last']:.2f} s" if result["first"] is not None else ""
    lines = [f"{name}: {result['frames']} frames{span}, checked y {grid.y_px(0):.0f}-{grid.y_px(grid.rows):.0f} px "
             f"of {grid.height} px",
             f"Motion: {result['changed']} changes of picture, {result['moving']} moving, "
             f"{len(result['unjudged'])} unjudged, {result['dock_moving']} while the dock moved"]
    if result["unjudged"]:
        rs = _ranges(result["unjudged"])
        shown = ", ".join(f"{a:.3f}" if a == b else f"{a:.3f}-{b:.3f}" for a, b in rs[:limit])
        lines.append(f"  unjudged (no clear best shift) at {shown}{' ...' if len(rs) > limit else ''} s")
    sl = result["slides"]
    lines.append(f"Backward jumps (content moving down): {len(sl)}")
    for e in sl[:limit]:
        jump = f", after a jump up of {e['after_jump_px']} px at {e['after_jump_at']:.3f} s" if "after_jump_px" in e else ""
        if e["dock"]:
            note = "  dock moved (keyboard), not counted"
        else:
            note = "  OVER THE LIMIT" if e["px"] > lim["max_back_px"] else ""
        lines.append(f"  {e['start']:7.3f} s  down {e['px']:4d} px in {e['duration'] * 1000:4.0f} ms{jump}{note}")
    if len(sl) > limit:
        lines.append(f"  ... and {len(sl) - limit} more")
    bl = result["blinks"]
    lines.append(f"Blinks (an area shown briefly, then changed back or recoloured in place): {len(bl)}")
    for t, r0, r1, kind, shown, bands in bl[:limit]:
        more = f", {bands} bands" if bands > 1 else ""
        lines.append(f"  {t:7.3f} s  y {grid.y_px(r0):4.0f}-{grid.y_px(r1):4.0f} px  {kind}, shown {shown * 1000:.0f} ms{more}")
    if len(bl) > limit:
        lines.append(f"  ... and {len(bl) - limit} more")
    lines.append(f"Limits: backward jumps at most {lim['max_back_px']} px ({lim['max_back'] * 100:g}% of the height); "
                 f"no blinks (areas shown at most {lim['blink_max_ms']} ms); "
                 f"unjudged at most {lim['max_unjudged'] * 100:g}% of changes")
    why = "; ".join(result["faults"] + result["problems"])
    if result.get("look_at"):
        rs = result["look_at"]
        shown = ", ".join(f"{a:.3f}" if a == b else f"{a:.3f}-{b:.3f}" for a, b in rs[:limit])
        lines.append(f"PASS, but look at the recording at {shown}{' ...' if len(rs) > limit else ''} s: "
                     "the motion there couldn't be judged")
    else:
        lines.append(f"{result['result']}{': ' + why if why else ''}")
    return lines


class CantCheck(Exception):
    """The recording can't be read or checked; exit code 2."""


def _probe(path):
    """Width and height of the first video stream as shown (after rotation)."""
    try:
        out = subprocess.run(
            ["ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries",
             "stream=width,height:stream_side_data=rotation", "-of", "json", path],
            capture_output=True, text=True)
    except OSError as e:
        raise CantCheck(f"cannot run ffprobe: {e}")
    if out.returncode != 0:
        lines = out.stderr.strip().splitlines()
        raise CantCheck(f"ffprobe cannot read {path}" + (f": {lines[-1]}" if lines else ""))
    try:
        streams = json.loads(out.stdout).get("streams") or []
        if not streams or not streams[0].get("width"):
            raise CantCheck(f"no video stream in {path}")
        st = streams[0]
        w, h = int(st["width"]), int(st["height"])
        rot = next((int(d["rotation"]) for d in st.get("side_data_list", []) if "rotation" in d), 0)
    except (ValueError, KeyError, TypeError, AttributeError) as e:
        raise CantCheck(f"ffprobe gave output that can't be understood for {path} "
                        f"({type(e).__name__}: {e})")
    return (h, w) if rot % 180 else (w, h)


_ERROR_WORDS = re.compile(r"error|unrecogni[sz]ed|invalid|no such|not found|failed|unknown|cannot|unable|"
                          r"does not|not supported|permission", re.I)
_NOISE = re.compile(r"^(frame=|size=|video:|Press |\[out#|\[vost#)|Parsed_showinfo|^\s*$")


def ffmpeg_error(lines):
    """The line of ffmpeg's stderr that says what went wrong, skipping progress and other noise."""
    clean = [part.strip() for line in lines for part in line.split("\r")
             if part.strip() and not _NOISE.search(part.strip())]
    errors = [line for line in clean if _ERROR_WORDS.search(line)]
    return (errors or clean or ["no message"])[-1]


def read_video(path, crop, start=None, end=None):
    """(grid, frames): frames yields (time, frame bytes) as ffmpeg decodes them, nothing is written to disk."""
    width, height = _probe(path)
    top = round(crop[0] * height)
    # One scale for the checked part and the dock below it, so rows split at the crop's bottom.
    total = max(8, round((height - top) * ROWS_PER_HEIGHT / height))
    px_per_row = (height - top) / total
    rows = min(total, max(8, round((crop[1] * height - top) / px_per_row)))
    grid = Grid(rows, COLS, top, px_per_row, height, total - rows)
    cmd = ["ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "info", "-nostats"]
    if start is not None:
        cmd += ["-ss", str(start)]
    if end is not None:
        cmd += ["-to", str(end)]
    vf = f"crop={width}:{height - top}:0:{top},scale={COLS}:{total}:flags=area,format=rgb24,showinfo"
    cmd += ["-copyts", "-i", path, "-map", "0:v:0", "-fps_mode", "passthrough", "-vf", vf,
            "-f", "rawvideo", "pipe:1"]

    def frames():
        proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        times, tail = [], []
        ready = threading.Condition()
        done = []
        pts = re.compile(rb"Parsed_showinfo.* pts_time:\s*(-?[0-9.]+)")

        def read_err():
            for line in proc.stderr:
                m = pts.search(line)
                with ready:
                    if m:
                        times.append(float(m.group(1)))
                    else:
                        tail[:] = (tail + [line.decode(errors="replace").rstrip()])[-40:]
                    ready.notify()
            with ready:
                done.append(True)
                ready.notify()

        reader = threading.Thread(target=read_err, daemon=True)
        reader.start()
        size = total * COLS * 3
        n = 0
        try:
            while True:
                frame = proc.stdout.read(size)
                if len(frame) < size:
                    break
                with ready:
                    while len(times) <= n and not done:
                        ready.wait()
                    if len(times) <= n:
                        raise CantCheck("ffmpeg gave a frame without a time")
                    t = times[n]
                n += 1
                yield t, frame
        finally:
            proc.stdout.close()
            proc.wait()
            reader.join()
        if proc.returncode != 0:
            msg = ffmpeg_error(tail)
            hint = " (ffmpeg 5.1 or newer is needed)" if "fps_mode" in msg else ""
            raise CantCheck(f"ffmpeg failed on {path}: {msg}{hint}")

    return grid, frames()


def _band(text):
    try:
        a, b = (float(x) for x in text.split(":"))
    except ValueError:
        raise argparse.ArgumentTypeError(f"expected TOP:BOTTOM fractions, got {text!r}")
    if not 0 <= a < b <= 1:
        raise argparse.ArgumentTypeError(f"need 0 <= TOP < BOTTOM <= 1, got {text!r}")
    return a, b


def main(argv):
    p = argparse.ArgumentParser(description="Check that a screen recording of a streaming chat is steady.")
    p.add_argument("video")
    p.add_argument("--from", dest="start", type=float, default=None, metavar="S", help="start at S seconds")
    p.add_argument("--to", dest="end", type=float, default=None, metavar="S", help="stop at S seconds")
    p.add_argument("--crop", type=_band, default=DEFAULT_CROP, metavar="TOP:BOTTOM",
                   help="part of the frame height to check, as fractions (default %g:%g)" % DEFAULT_CROP)
    p.add_argument("--ignore", type=_band, action="append", default=[], metavar="TOP:BOTTOM",
                   help="band of the frame height (fractions) to leave out of the blink check")
    p.add_argument("--max-back", type=float, default=MAX_BACK, metavar="F",
                   help="largest backward jump allowed, as a fraction of the frame height (default %g)" % MAX_BACK)
    p.add_argument("--max-unjudged", type=float, default=MAX_UNJUDGED, metavar="F",
                   help="largest share of changed frames left unjudged (default %g)" % MAX_UNJUDGED)
    p.add_argument("--json", action="store_true", help="print the findings as JSON")
    args = p.parse_args(argv)
    if not args.max_back >= 0 or not 0 <= args.max_unjudged <= 1:  # also rejects nan
        p.error("--max-back must be 0 or more and --max-unjudged between 0 and 1")
    if args.start is not None and args.end is not None and args.end <= args.start:
        p.error("--to must be after --from")

    try:
        return _run(args)
    except BrokenPipeError:
        # The reader of our output went away. Point stdout at /dev/null so closing it at exit is quiet.
        try:
            os.dup2(os.open(os.devnull, os.O_WRONLY), sys.stdout.fileno())
        except (OSError, ValueError):
            pass
        print("check_recording: output closed before the report was written", file=sys.stderr)
        return 2
    except CantCheck as e:
        return _cant_check(str(e), args.json)
    except Exception as e:  # anything unexpected is not "failed the check": exit 2, not a traceback
        return _cant_check(f"unexpected error: {type(e).__name__}: {e}", args.json)


def _cant_check(problem, as_json):
    print(f"check_recording: can't check: {problem}", file=sys.stderr)
    if as_json:
        try:
            print(json.dumps({"result": "CAN'T CHECK", "problem": problem}, indent=2))
        except BrokenPipeError:
            pass
    return 2


def _run(args):
    for tool in ("ffmpeg", "ffprobe"):
        if shutil.which(tool) is None:
            raise CantCheck(f"{tool} not found on PATH")
    if not os.path.isfile(args.video):
        raise CantCheck(f"no such file: {args.video}")
    grid, frames = read_video(args.video, args.crop, args.start, args.end)
    ignore = [(int((a * grid.height - grid.top_px) // grid.px_per_row),
               int(-(-(b * grid.height - grid.top_px) // grid.px_per_row))) for a, b in args.ignore]
    result = analyse(frames, grid, ignore)
    code = verdict(result, grid, args.max_back, args.max_unjudged)
    if args.json:
        out = {k: v for k, v in result.items() if k != "moves"}
        out["video"] = args.video
        out["first"], out["last"] = (None if t is None else round(t, 3) for t in (result["first"], result["last"]))
        out["unjudged"] = [round(t, 3) for t in result["unjudged"]]
        out["look_at"] = [{"from": round(a, 3), "to": round(b, 3)} for a, b in result["look_at"]]
        out["blinks"] = [{"t": round(t, 3), "y_px": [round(grid.y_px(r0)), round(grid.y_px(r1))], "kind": kind,
                          "shown_ms": round(shown * 1000), "bands": bands}
                         for t, r0, r1, kind, shown, bands in result["blinks"]]
        out["slides"] = [{k: round(v, 3) if isinstance(v, float) else v for k, v in e.items()}
                         for e in result["slides"]]
        print(json.dumps(out, indent=2))
    else:
        print("\n".join(report(os.path.basename(args.video), result, grid)))
    return code


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
