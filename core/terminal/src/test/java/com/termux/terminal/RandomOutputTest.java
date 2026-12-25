package com.termux.terminal;

import java.nio.charset.StandardCharsets;
import java.util.Random;

/** Whatever a program prints, the emulator takes it: seeded random control sequences, cut off and mixed up. */
public class RandomOutputTest extends TerminalTestCase {

	private static final int SEEDS = 3000;
	private static final String FINALS = "@ABCDEFGHIJKLMPSTXZ`abcdefghlmnqrstuvwxz{|}~";
	private static final String[] INTERMEDIATES = {"", "", "", "?", ">", "!", "$", "*", "\"", "'", " ", "?$"};
	private static final String[] TEXT = {"a", "Z", " ", "\r", "\n", "\b", "\t", "\u000e", "\u000f", "\u00e9", "\u6f22", "\u0301", "\ud83d\ude00", "\033", "\007", ";", "0"};
	private static final String[] MODES = {"\033[?6h", "\033[?69h", "\033[2*x", "\033[?1049h", "\033[?1049l", "\033[4h", "\033[?7l", "\033#8", "\033c", "\0337", "\0338", "\033M", "\033D", "\033E", "\033H"};

	private static String number(Random r) {
		switch (r.nextInt(8)) {
			case 0: return "";
			case 1: return "0";
			case 2: return String.valueOf(r.nextInt(10000));
			case 3: return "99999999999";
			default: return String.valueOf(r.nextInt(30));
		}
	}

	private static String numbers(Random r) {
		StringBuilder out = new StringBuilder(number(r));
		for (int i = r.nextInt(8); i > 0; i--) out.append(r.nextInt(12) == 0 ? ':' : ';').append(number(r));
		return out.toString();
	}

	private static String sequence(Random r) {
		switch (r.nextInt(6)) {
			case 0:
				return TEXT[r.nextInt(TEXT.length)];
			case 1:
				return MODES[r.nextInt(MODES.length)];
			case 2: {
				// Not 52: android.util.Base64 is a stub in JVM tests (RemoteClipboardTest covers it).
				int[] codes = {0, 2, 4, 10, 11, 12, 104, 110, 111, 112, 119, 777};
				String[] values = {"?", "x", "#fff", "rgb:1/2/3", "rgb:", "#", "-1", ""};
				String body = codes[r.nextInt(codes.length)] + ";" + numbers(r) + ";" + values[r.nextInt(values.length)];
				return "\033]" + body + (r.nextBoolean() ? "\007" : "\033\\");
			}
			case 3:
				return "\033P" + new String[]{"+q544e", "+q5", "+qzz", "$qm", "$q\"p", "$qr", "x"}[r.nextInt(7)] + "\033\\";
			default: {
				String mark = INTERMEDIATES[r.nextInt(INTERMEDIATES.length)];
				String before = mark.startsWith("?") || mark.equals(">") || mark.equals("!") ? mark.substring(0, 1) : "";
				return "\033[" + before + numbers(r) + mark.substring(before.length()) + FINALS.charAt(r.nextInt(FINALS.length()));
			}
		}
	}

	public void testRandomOutputIsTaken() {
		for (int seed = 0; seed < SEEDS; seed++) {
			Random r = new Random(seed);
			withTerminalSized(4 + r.nextInt(20), 4 + r.nextInt(20));
			StringBuilder sent = new StringBuilder();
			try {
				for (int i = 0; i < 60; i++) {
					String next = sequence(r);
					if (r.nextInt(10) == 0) next = next.substring(0, r.nextInt(next.length() + 1));
					sent.append(next);
					byte[] bytes = next.getBytes(StandardCharsets.UTF_8);
					mTerminal.append(bytes, bytes.length);
					if (r.nextInt(40) == 0) resize(4 + r.nextInt(20), 4 + r.nextInt(20));
				}
			} catch (RuntimeException e) {
				throw new AssertionError("Seed " + seed + ": " + sent.toString().replace("\033", "<ESC>"), e);
			}
		}
	}
}
