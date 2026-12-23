"""Tests for tools/smoothness/check_recording.py. Run: python3 -m unittest discover -s tools -p 'test_*.py'

The recordings are made here as grids of cells, so neither ffmpeg nor a video is needed.
"""

import contextlib
import io
import json
import math
import os
import random
import sys
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "smoothness"))
import check_recording as cr  # noqa: E402

BG = (18, 18, 18)
ROWS, COLS = 286, 8
# The shape of the sample: a 1560 px tall screen checked from y 187, rows of 4 px.
GRID = cr.Grid(ROWS, COLS, 187, 4.0, 1560)
PLAIN = (110, 110, 110)
COLOURED = (120, 50, 120)


def document(lines, seed=1):
    """Rows of a page of text: lines 12 rows apart with 7 rows of ink, ragged right like prose.

    Each cell of a line has its own amount of ink, thinner at the top and bottom of the letters.
    """
    rng = random.Random(seed)
    rows = []
    for _ in range(lines):
        length = rng.randint(3, COLS)
        ink = [rng.randint(40, 110) for _ in range(COLS)]
        rows += [[BG] * COLS for _ in range(2)]
        for weight in (0.4, 0.8, 1, 1, 0.9, 0.8, 0.4):
            rows.append([tuple([BG[0] + round(ink[k] * weight) + rng.randint(-4, 4)] * 3) if k < length else BG
                         for k in range(COLS)])
        rows += [[BG] * COLS for _ in range(3)]
    return rows


def view(doc, offset, rows=ROWS):
    """The screen when the page is scrolled to offset rows; fractions mix neighbouring rows."""
    base, f = int(math.floor(offset)), offset - math.floor(offset)
    out = []
    for r in range(rows):
        a, b = doc[base + r], doc[base + r + 1]
        out.append([tuple(round(x * (1 - f) + y * f) for x, y in zip(ca, cb)) for ca, cb in zip(a, b)])
    return out


def pack(rows):
    return bytes(v for row in rows for cell in row for v in cell)


def paint(rows, r0, r1, k0, k1, colour):
    for r in range(r0, r1):
        for k in range(k0, k1):
            rows[r][k] = colour


def recording(offsets, hz=120, doc=None, edit=None):
    """[(time, frame)] for the page scrolled to each offset in turn; edit(i, rows) may change a frame."""
    doc = doc or document(80)
    frames = []
    for i, off in enumerate(offsets):
        rows = view(doc, off)
        if edit:
            edit(i, rows)
        frames.append((i / hz, pack(rows)))
    return frames


def steady(n, speed=1.25, start=0.0):
    return [start + speed * i for i in range(n)]


def check(frames, grid=GRID, ignore=()):
    result = cr.analyse(frames, grid, ignore)
    code = cr.verdict(result, grid)
    return code, result


class ShiftTest(unittest.TestCase):
    def test_finds_whole_and_part_rows(self):
        doc = document(60)
        for move in (1.0, 1.25, -2.5, 37.0, -60.0):
            a = cr._gray(pack(view(doc, 100)))
            b = cr._gray(pack(view(doc, 100 + move)))
            s = cr.estimate_shift(a, b, COLS, ROWS)
            self.assertIsNotNone(s, move)
            self.assertAlmostEqual(s, move, delta=0.3, msg=move)

    def test_no_clear_best_on_repeating_lines(self):
        # Every line alike: shifts a line apart match equally well, so the shift is unjudged.
        line = [[BG] * COLS] * 2 + [[(90, 90, 90)] * COLS] * 7 + [[BG] * COLS] * 3
        doc = line * 60
        a = cr._gray(pack(view(doc, 100)))
        b = cr._gray(pack(view(doc, 101)))
        self.assertIsNone(cr.estimate_shift(a, b, COLS, ROWS))

    def test_no_clear_best_on_a_flat_screen(self):
        flat = [[BG] * COLS for _ in range(ROWS)]
        bit = [row[:] for row in flat]
        paint(bit, 100, 101, 3, 4, (25, 25, 25))
        self.assertIsNone(cr.estimate_shift(cr._gray(pack(flat)), cr._gray(pack(bit)), COLS, ROWS))


class JumpTest(unittest.TestCase):
    def jump_and_slide(self, hz):
        # Following the stream at 150 rows a second, a jump up of 60 rows (240 px) in one frame,
        # a slide back down by 30 rows over 300 ms, then following again.
        n = round(0.3 * hz)
        speed = 150 / hz
        offs = steady(round(0.25 * hz) + 1, speed)
        offs.append(offs[-1] + 60)
        offs += [offs[-1] - 30 * (i + 1) / n for i in range(n)]
        offs += steady(round(0.2 * hz), speed, offs[-1] + speed)
        return check(recording(offs, hz)), round(0.25 * hz + 1) / hz

    def test_steady_scroll_passes(self):
        for hz in (60, 120):
            code, result = check(recording(steady(round(0.6 * hz), 150 / hz), hz))
            self.assertEqual(code, 0, (hz, cr.report("t", result, GRID)))
            self.assertEqual(result["blinks"], [])
            self.assertTrue(all(e["px"] <= result["limits"]["max_back_px"] for e in result["slides"]))
            self.assertEqual(result["unjudged"], [])

    def test_jump_up_and_slide_back_is_one_event(self):
        for hz in (60, 120):
            (code, result), jump_at = self.jump_and_slide(hz)
            self.assertEqual(code, 1, hz)
            big = [e for e in result["slides"] if e["px"] > result["limits"]["max_back_px"]]
            self.assertEqual(len(big), 1, (hz, result["slides"]))
            e = big[0]
            self.assertAlmostEqual(e["px"], 120, delta=8)
            self.assertAlmostEqual(e["start"], jump_at, delta=0.001)
            self.assertAlmostEqual(e["duration"], 0.3, delta=1.5 / hz)
            self.assertAlmostEqual(e["after_jump_px"], 240, delta=8)
            self.assertAlmostEqual(e["after_jump_at"], jump_at, delta=0.001)
            self.assertFalse(e["dock"])
            self.assertEqual(result["blinks"], [])

    def test_jump_up_alone_passes(self):
        offs = steady(30) + [37.5 + 60 + 1.25 * i for i in range(30)]
        code, result = check(recording(offs))
        self.assertEqual(code, 0, cr.report("t", result, GRID))

    def test_slide_while_the_dock_moves_is_not_counted(self):
        grid = cr.Grid(ROWS, COLS, 187, 4.0, 1560, dock_rows=20)
        offs = steady(20, start=100) + [123.75 - 2 * i for i in range(1, 30)] + steady(10, start=66)
        frames = []
        for i, (t, frame) in enumerate(recording(offs)):
            # The keyboard: the dock rows change as a whole while the content slides down.
            shade = 20 + (i * 37) % 200 if 20 <= i < 50 else 20
            frames.append((t, frame + bytes([shade] * (20 * COLS * 3))))
        code, result = check(frames, grid)
        self.assertEqual(code, 0, cr.report("t", result, grid))
        self.assertTrue(any(e["dock"] and e["px"] > 100 for e in result["slides"]))


class BlinkTest(unittest.TestCase):
    def test_one_frame_blink(self):
        def edit(i, rows):
            if i == 20:
                paint(rows, 150, 158, 1, 7, (220, 220, 220))

        code, result = check(recording(steady(40), edit=edit))
        self.assertEqual(code, 1)
        self.assertEqual(len(result["blinks"]), 1, result["blinks"])
        t, r0, r1, kind, shown, bands = result["blinks"][0]
        self.assertAlmostEqual(t, 20 / 120)
        self.assertEqual(kind, "changed back")
        self.assertAlmostEqual(shown, 1 / 120)
        self.assertLessEqual(abs(GRID.y_px(r0) - (187 + 150 * 4)), 8)
        self.assertLessEqual(abs(GRID.y_px(r1) - (187 + 158 * 4)), 8)

    def arriving_line(self, colour_at):
        """A line arriving at the bottom of a page that scrolls; colour_at(i) gives its colour in frame i."""
        doc = document(80)
        offs = steady(40)
        new_row = 230  # page row of the new line, near the bottom of the screen during the test

        def edit(i, rows):
            colour = colour_at(i)
            top = new_row - offs[i]
            for r in range(ROWS):
                if colour is not None and top <= r < top + 7:
                    rows[r][:6] = [colour] * 6
                elif top - 2 <= r < top + 9:
                    rows[r] = [BG] * COLS

        return check(recording(offs, doc=doc, edit=edit))

    def test_plain_then_coloured(self):
        code, result = self.arriving_line(lambda i: None if i < 20 else (PLAIN if i == 20 else COLOURED))
        self.assertEqual(code, 1)
        self.assertEqual([(round(b[0], 4), b[3]) for b in result["blinks"]], [(round(20 / 120, 4), "recoloured")])

    def test_text_arriving_in_its_colour_is_not_a_blink(self):
        for colour in (PLAIN, COLOURED):
            code, result = self.arriving_line(lambda i: None if i < 20 else colour)
            self.assertEqual(result["blinks"], [], colour)
            self.assertEqual(code, 0)

    def test_growing_text_is_not_a_blink(self):
        # A line grows by a strip a frame, plain or coloured, while the page scrolls.
        for colour in (PLAIN, COLOURED):
            offs = steady(40)

            def edit(i, rows, colour=colour):
                top = round(230 - offs[i])
                width = max(0, min(COLS, i - 15))
                paint(rows, top - 2, top + 9, 0, COLS, BG)
                paint(rows, top, top + 7, 0, width, colour)

            code, result = check(recording(offs, edit=edit))
            self.assertEqual(result["blinks"], [], colour)
            self.assertEqual(code, 0)

    def test_pulsing_mark_and_ignored_band(self):
        offs = steady(60)

        def pulse(i, rows):
            # A status mark that fades in and out over half a second: never a blink.
            v = round(60 + 50 * math.sin(i / 120 * 2 * math.pi * 2))
            paint(rows, 40, 46, 0, 3, (v, v, v))

        code, result = check(recording(offs, edit=pulse))
        self.assertEqual(result["blinks"], [])

        def toggle(i, rows):
            # A wide mark that flips every other frame blinks, unless its band is ignored.
            if i % 2:
                paint(rows, 40, 46, 0, COLS, (200, 200, 200))

        def cursor(i, rows):
            # A cursor one strip wide is too small to count.
            if i % 2:
                paint(rows, 40, 46, 2, 3, (200, 200, 200))

        _, result = check(recording(offs, edit=toggle))
        self.assertGreater(len(result["blinks"]), 0)
        _, result = check(recording(offs, edit=toggle), ignore=[(38, 48)])
        self.assertEqual(result["blinks"], [])
        _, result = check(recording(offs, edit=cursor))
        self.assertEqual(result["blinks"], [])


class VerdictTest(unittest.TestCase):
    def test_constant_picture_cant_be_checked(self):
        code, result = check(recording([100.0] * 30))
        self.assertEqual(code, 2)
        self.assertEqual(result["result"], "CAN'T CHECK")
        self.assertIn("the picture never changes", cr.report("t", result, GRID)[-1])

    def test_too_few_frames(self):
        code, result = check(recording([100.0, 101.0]))
        self.assertEqual(code, 2)
        self.assertIn("only 2 frames", result["problems"])

    def test_wrong_frame_size(self):
        with self.assertRaises(ValueError):
            cr.analyse([(0.0, b"\0" * 10)], GRID)


class MainTest(unittest.TestCase):
    def run_main(self, *args, frames=None):
        code, out, _ = self.run_main_err(*args, frames=frames)
        return code, out

    def run_main_err(self, *args, frames=None):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.ExitStack() as stack:
            stack.enter_context(contextlib.redirect_stdout(out))
            stack.enter_context(contextlib.redirect_stderr(err))
            if frames is not None:
                stack.enter_context(mock.patch.object(cr, "read_video", return_value=(GRID, iter(frames))))
                stack.enter_context(mock.patch.object(cr.os.path, "isfile", return_value=True))
                stack.enter_context(mock.patch.object(cr.shutil, "which", return_value="/bin/true"))
            code = cr.main(list(args))
        return code, out.getvalue(), err.getvalue()

    def test_report_pass(self):
        code, out = self.run_main("v.mp4", frames=recording(steady(60)))
        self.assertEqual(code, 0)
        lines = out.splitlines()
        self.assertTrue(lines[0].startswith("v.mp4: 60 frames, 0.00-0.49 s, checked y 187-1331 px of 1560 px"), lines[0])
        self.assertIn("Backward jumps (content moving down): 0", lines)
        self.assertIn("Blinks (an area shown briefly, then changed back or recoloured in place): 0", lines)
        self.assertIn("Limits: backward jumps at most 16 px (1% of the height); no blinks (areas shown at most "
                      "100 ms); unjudged at most 10% of changes", lines)
        self.assertEqual(lines[-1], "PASS")

    def test_report_fail_and_json(self):
        offs = steady(31) + [97.5 - 1.0 * i for i in range(30)] + steady(20, start=68.75)

        def edit(i, rows):
            if i == 10:
                paint(rows, 150, 158, 1, 7, (220, 220, 220))

        frames = recording(offs, edit=edit)
        code, out = self.run_main("v.mp4", frames=frames)
        self.assertEqual(code, 1)
        self.assertRegex(out, r"\n +0\.258 s  down +1[12]\d px in +2\d\d ms, after a jump up of 24\d px at 0\.258 s"
                              r"  OVER THE LIMIT\n")
        self.assertRegex(out, r"\n +0\.083 s  y +78\d- *8[12]\d px  changed back, shown 8 ms\n")
        self.assertTrue(out.rstrip().endswith("FAIL: 1 backward jump above 16 px; 1 blink"), out)

        code, out = self.run_main("v.mp4", "--json", frames=frames)
        self.assertEqual(code, 1)
        data = json.loads(out)
        self.assertEqual(data["result"], "FAIL")
        self.assertEqual(data["blinks"][0]["kind"], "changed back")
        self.assertEqual(data["blinks"][0]["t"], 0.083)
        self.assertEqual(len([s for s in data["slides"] if s["px"] > 16]), 1)
        self.assertEqual(data["limits"]["max_back_px"], 16)

    def test_limit_option(self):
        offs = steady(31) + [97.5 - 1.0 * i for i in range(30)] + steady(20, start=68.75)
        code, out = self.run_main("v.mp4", "--max-back", "0.2", frames=recording(offs))
        self.assertEqual(code, 0, out)
        self.assertIn("at most 312 px (20% of the height)", out)

    def test_cant_check(self):
        code, out, err = self.run_main_err("/no/such/video.mp4")
        self.assertEqual(code, 2)
        self.assertIn("can't check: no such file: /no/such/video.mp4", err)
        self.assertEqual(out, "")
        with mock.patch.object(cr.shutil, "which", return_value=None):
            code, out, err = self.run_main_err("/no/such/video.mp4")
        self.assertEqual(code, 2)
        self.assertIn("can't check: ffmpeg not found on PATH", err)
        code, out = self.run_main("v.mp4", frames=recording([100.0] * 10))
        self.assertEqual(code, 2)
        self.assertTrue(out.rstrip().endswith("CAN'T CHECK: the picture never changes"), out)

    def test_cant_check_json(self):
        code, out, err = self.run_main_err("/no/such/video.mp4", "--json")
        self.assertEqual(code, 2)
        self.assertEqual(json.loads(out), {"result": "CAN'T CHECK", "problem": "no such file: /no/such/video.mp4"})
        self.assertIn("can't check: no such file", err)

    def test_unexpected_error_is_2_not_1(self):
        with mock.patch.object(cr, "analyse", side_effect=KeyError("height")):
            code, out, err = self.run_main_err("v.mp4", frames=[])
        self.assertEqual(code, 2)
        self.assertIn("unexpected error: KeyError", err)
        with mock.patch.object(cr, "analyse", side_effect=RuntimeError("boom")):
            code, out, err = self.run_main_err("v.mp4", "--json", frames=[])
        self.assertEqual(code, 2)
        self.assertEqual(json.loads(out)["result"], "CAN'T CHECK")
        self.assertNotIn("Traceback", err)

    def test_broken_pipe_is_2(self):
        with mock.patch.object(cr, "report", side_effect=BrokenPipeError):
            code, out, err = self.run_main_err("v.mp4", frames=recording(steady(60)))
        self.assertEqual(code, 2)
        self.assertNotIn("Traceback", err)

    def test_probe_output_problems(self):
        for text in ('{"streams": [{"width": 640}]}', "not json", '{"streams": [{"width": "x", "height": 2}]}'):
            done = mock.Mock(returncode=0, stdout=text, stderr="")
            with mock.patch.object(cr.subprocess, "run", return_value=done):
                with self.assertRaises(cr.CantCheck, msg=text):
                    cr._probe("v.mp4")

    def test_pass_with_unjudged_says_where_to_look(self):
        _, result = check(recording(steady(60)))
        moves = [(0, 3.227, None, False), (0, 15.711, None, False), (0, 15.778, None, False)] + \
            [(0, 20.0 + i, 5.0, False) for i in range(97)]
        result.update({"moves": moves, "blinks": [], "frames": 100})
        result["slides"] = []
        with mock.patch.object(cr, "slides", return_value=[]):
            code = cr.verdict(result, GRID)
        self.assertEqual(code, 0)
        self.assertEqual(result["look_at"], [[3.227, 3.227], [15.711, 15.778]])
        self.assertEqual(cr.report("t", result, GRID)[-1], "PASS, but look at the recording at 3.227, "
                         "15.711-15.778 s: the motion there couldn't be judged")

    def test_plain_pass_has_no_look_at(self):
        code, out = self.run_main("v.mp4", "--json", frames=recording(steady(60)))
        self.assertEqual(code, 0)
        self.assertEqual(json.loads(out)["look_at"], [])

    def test_ffmpeg_error_line(self):
        lines = ["frame=   10 fps=0.0 q=-0.0 size=N/A time=00:00:00.08 speed=1x    \rframe=   20 fps=0.0",
                 "Unrecognized option 'fps_mode'.",
                 "Error splitting the argument list: Option not found",
                 "frame=   20 fps=0.0 q=-0.0 size=N/A speed=1x    "]
        self.assertEqual(cr.ffmpeg_error(lines), "Error splitting the argument list: Option not found")
        self.assertEqual(cr.ffmpeg_error(["frame=1 fps=0", "something odd"]), "something odd")
        self.assertEqual(cr.ffmpeg_error([]), "no message")

    def test_bad_options(self):
        for args in (["v", "--crop", "0.5:0.2"], ["v", "--max-back", "nan"], ["v", "--from", "5", "--to", "2"]):
            with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit) as e:
                cr.main(args)
            self.assertEqual(e.exception.code, 2, args)


if __name__ == "__main__":
    unittest.main()
