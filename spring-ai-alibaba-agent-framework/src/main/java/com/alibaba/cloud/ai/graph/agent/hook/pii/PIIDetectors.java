/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.graph.agent.hook.pii;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Built-in PII detectors for common types.
 */
public class PIIDetectors {

	private static final Pattern EMAIL_PATTERN =
			Pattern.compile("\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Z|a-z]{2,}\\b");

	private static final Pattern CREDIT_CARD_PATTERN =
			Pattern.compile("\\b\\d{4}[\\s-]?\\d{4}[\\s-]?\\d{4}[\\s-]?\\d{4}\\b");

	private static final Pattern IPV4_PATTERN =
			Pattern.compile("\\b(?:[0-9]{1,3}\\.){3}[0-9]{1,3}\\b");

	private static final Pattern MAC_ADDRESS_PATTERN =
			Pattern.compile("\\b([0-9A-Fa-f]{2}[:-]){5}([0-9A-Fa-f]{2})\\b");

	/**
	 * Where a URL starts. The rest of the URL is scanned by {@link #urlEnd}, not matched
	 * by a regex: Java matches a repeated group recursively, so a long host or query
	 * overflowed the stack, and a greedy match that is cut back afterwards rescans the
	 * rest of the text for every URL in it. The scheme must not follow an ASCII letter or
	 * digit. A word boundary would not do: '_' is a word character, and so is every
	 * non-ASCII letter before JDK 19, so the URL in "__https://example.com__" or directly
	 * after a CJK word would not be found.
	 */
	private static final Pattern URL_START = Pattern.compile("(?<![A-Za-z0-9])https?://");

	/** Characters that cannot appear unescaped in a URL. */
	private static final String URL_STOP_CHARACTERS = "\"'<>`{}|\\^";

	private static final String URL_TRAILING_PUNCTUATION = ".,;:!?";

	/** Markdown emphasis ('*', '_') and strikethrough ('~') delimiter characters. */
	private static final String EMPHASIS_DELIMITERS = "*_~";

	/** Characters that join parts of a path or query, so an emphasis run before them is literal. */
	private static final String URL_JOINING_CHARACTERS = "-/&=%+#@~$";

	/** The longest emphasis run, "***" or "___" for bold italic. */
	private static final int MAX_EMPHASIS_RUN = 3;

	private static final int STRIKETHROUGH_RUN = 2;

	public static PIIDetector emailDetector() {
		return content -> {
			List<PIIMatch> matches = new ArrayList<>();
			Matcher matcher = EMAIL_PATTERN.matcher(content);
			while (matcher.find()) {
				matches.add(new PIIMatch("email", matcher.group(),
						matcher.start(), matcher.end()));
			}
			return matches;
		};
	}

	public static PIIDetector creditCardDetector() {
		return content -> {
			List<PIIMatch> matches = new ArrayList<>();
			Matcher matcher = CREDIT_CARD_PATTERN.matcher(content);
			while (matcher.find()) {
				String cardNumber = matcher.group();
				if (passesLuhn(cardNumber)) {
					matches.add(new PIIMatch("credit_card", cardNumber,
							matcher.start(), matcher.end()));
				}
			}
			return matches;
		};
	}

	public static PIIDetector ipDetector() {
		return content -> {
			List<PIIMatch> matches = new ArrayList<>();
			Matcher matcher = IPV4_PATTERN.matcher(content);
			while (matcher.find()) {
				String ip = matcher.group();
				try {
					InetAddress.getByName(ip);
					matches.add(new PIIMatch("ip", ip, matcher.start(), matcher.end()));
				}
				catch (Exception e) {
					// Invalid IP, skip
				}
			}
			return matches;
		};
	}

	public static PIIDetector macAddressDetector() {
		return content -> {
			List<PIIMatch> matches = new ArrayList<>();
			Matcher matcher = MAC_ADDRESS_PATTERN.matcher(content);
			while (matcher.find()) {
				matches.add(new PIIMatch("mac_address", matcher.group(),
						matcher.start(), matcher.end()));
			}
			return matches;
		};
	}

	public static PIIDetector urlDetector() {
		return content -> {
			List<PIIMatch> matches = new ArrayList<>();
			Matcher matcher = URL_START.matcher(content);
			int from = 0;
			while (from < content.length() && matcher.find(from)) {
				int end = urlEnd(content, matcher.start(), matcher.end());
				if (end < 0) {
					from = matcher.end();
					continue;
				}
				int start = matcher.start();
				matches.add(new PIIMatch("url", content.substring(start, end), start, end));
				from = end;
			}
			return matches;
		};
	}

	/**
	 * Where the URL that starts at {@code urlStart} and whose host starts at
	 * {@code hostStart} ends, or -1 if there is no host. Where a rule is ambiguous, the
	 * characters stay in the URL: redaction that leaves part of a URL, such as a token in
	 * its query, in the clear is worse than redaction that also removes a few characters
	 * next to it.
	 * <ul>
	 * <li>The host is two or more labels of letters (any script), digits, marks, '_' and
	 * '-', joined by single dots, then an optional port. The last label ends before CJK,
	 * kana or Hangul text that follows it without a space (see {@link #hostEnd}).</li>
	 * <li>Path, query and fragment run up to whitespace (Unicode spaces included), a
	 * control or bidirectional formatting character (see {@link #isBidiFormatting}), a
	 * character that cannot appear unescaped in a URL, or non-ASCII
	 * punctuation such as '。', '，' or '」', so that a URL inside JSON, markup, terminal
	 * output or CJK prose does not take the text after it. Redacting only the host would
	 * leave tokens and keys in the query string in the clear. Non-ASCII letters are path
	 * characters ({@code /wiki/北京}), so CJK text directly after a path, as in
	 * {@code 详见https://example.com/docs里的说明}, is redacted with it.</li>
	 * <li>A ')' or ']' belongs to the URL only when it closes a '(' or '[' opened inside
	 * the URL (as in Wikipedia links or {@code ids[]=1}), so a URL in a Markdown link or in
	 * parentheses ends before the closing bracket.</li>
	 * <li>A URL that directly follows a Markdown emphasis or strikethrough run (see
	 * {@link #openingEmphasisRun}), as in {@code **https://example.com/docs**:next}, ends
	 * before the first run of the same character that is at least as long and is not
	 * followed by a URL character (see {@link #continuesUrl}), so that the closing
	 * delimiter and the text after it are kept. Other runs are part of the URL:
	 * {@code **.../a*b**}, {@code *.../a*b*}, {@code _.../snake_case_},
	 * {@code _...?token=abc_-def_} and {@code *.../files/*.txt*} all end before the last
	 * run. Without an opening run, '*', '_' and '~' are ordinary URL characters, because
	 * cutting the URL there would leave the rest of it in the clear.</li>
	 * <li>Trailing sentence punctuation is not part of the URL.</li>
	 * </ul>
	 */
	private static int urlEnd(String text, int urlStart, int hostStart) {
		int end = hostEnd(text, hostStart);
		if (end < 0) {
			return -1;
		}
		int emphasisRun = openingEmphasisRun(text, urlStart);
		char emphasis = emphasisRun > 0 ? text.charAt(urlStart - 1) : 0;
		if (emphasis == '_') {
			// '_' is also a host character, so the run that closes a bare host is at its end.
			int closingRun = end;
			while (closingRun > hostStart && text.charAt(closingRun - 1) == '_') {
				closingRun--;
			}
			if (end - closingRun >= emphasisRun) {
				return closingRun;
			}
		}
		if (end + 1 < text.length() && text.charAt(end) == ':' && isAsciiDigit(text.charAt(end + 1))) {
			end++;
			while (end < text.length() && isAsciiDigit(text.charAt(end))) {
				end++;
			}
		}
		int authorityEnd = end;
		if (end < text.length() && "/?#".indexOf(text.charAt(end)) >= 0) {
			int openParens = 0;
			int openBrackets = 0;
			while (end < text.length()) {
				int c = text.codePointAt(end);
				if (Character.isWhitespace(c) || Character.isSpaceChar(c) || Character.isISOControl(c)
						|| isBidiFormatting(c) || URL_STOP_CHARACTERS.indexOf(c) >= 0 || isNonAsciiPunctuation(c)) {
					break;
				}
				if (emphasisRun > 0 && c == emphasis) {
					// Take the whole run at once, so that every character is read only once.
					int runEnd = end + 1;
					while (runEnd < text.length() && text.charAt(runEnd) == emphasis) {
						runEnd++;
					}
					if (runEnd - end >= emphasisRun && !continuesUrl(text, runEnd)) {
						break;
					}
					end = runEnd;
					continue;
				}
				if (c == '(') {
					openParens++;
				}
				else if (c == '[') {
					openBrackets++;
				}
				else if (c == ')') {
					if (openParens == 0) {
						break;
					}
					openParens--;
				}
				else if (c == ']') {
					if (openBrackets == 0) {
						break;
					}
					openBrackets--;
				}
				end += Character.charCount(c);
			}
		}
		while (end > authorityEnd && URL_TRAILING_PUNCTUATION.indexOf(text.charAt(end - 1)) >= 0) {
			end--;
		}
		return end;
	}

	/**
	 * Length of the Markdown emphasis or strikethrough run that opens directly before
	 * {@code urlStart}: 1 to 3 for '*' or '_', 2 for '~', or 0 if there is none. A run that
	 * follows an ASCII letter or digit is not emphasis but a product or part of a name, as
	 * in "2*https://example.com/a*b" or "snake_https://example.com". Only the few
	 * characters before the URL are read.
	 */
	private static int openingEmphasisRun(String text, int urlStart) {
		if (urlStart == 0 || EMPHASIS_DELIMITERS.indexOf(text.charAt(urlStart - 1)) < 0) {
			return 0;
		}
		char delimiter = text.charAt(urlStart - 1);
		int runStart = urlStart - 1;
		while (runStart > 0 && urlStart - runStart < MAX_EMPHASIS_RUN && text.charAt(runStart - 1) == delimiter) {
			runStart--;
		}
		if (runStart > 0 && isAsciiLetterOrDigit(text.charAt(runStart - 1))) {
			return 0;
		}
		int length = urlStart - runStart;
		if (delimiter == '~') {
			return length >= STRIKETHROUGH_RUN ? STRIKETHROUGH_RUN : 0;
		}
		return length;
	}

	/**
	 * Whether the character at {@code index}, directly after an emphasis run inside a URL,
	 * continues the URL: an ASCII letter or digit, a character that joins parts of a path
	 * or query, or a '.' followed by an ASCII letter or digit, as in "*.txt". Then the run
	 * is literal. Sentence punctuation such as ':' or ',' does not continue the URL, so the
	 * run before it closes the emphasis, as in "**https://example.com/docs**:next".
	 */
	private static boolean continuesUrl(String text, int index) {
		if (index == text.length()) {
			return false;
		}
		char c = text.charAt(index);
		return isAsciiLetterOrDigit(c) || URL_JOINING_CHARACTERS.indexOf(c) >= 0
				|| (c == '.' && index + 1 < text.length() && isAsciiLetterOrDigit(text.charAt(index + 1)));
	}

	/**
	 * End of the host that starts at {@code start}, or -1 unless it has two or more
	 * labels. A label is never empty, so "example.com...more" ends after "com". If the
	 * last label starts with an ASCII letter or digit, it ends before the first letter of
	 * a script other than Latin: Chinese, Japanese and Korean text often follows a URL
	 * without a space ("example.com获取", "example.comをご覧"), and no top-level domain mixes
	 * ASCII with another script. Labels before the last one and labels that start in
	 * another script are kept whole ("abc中文.cn", "例え.jp").
	 */
	private static int hostEnd(String text, int start) {
		int labels = 0;
		int end = -1;
		int i = start;
		while (true) {
			int labelStart = i;
			boolean asciiStart = i < text.length() && isAsciiLetterOrDigit(text.charAt(i));
			int otherScript = -1;
			while (i < text.length() && isHostCharacter(text.codePointAt(i))) {
				int c = text.codePointAt(i);
				if (asciiStart && otherScript < 0 && c > 0x7F && Character.isLetter(c)
						&& Character.UnicodeScript.of(c) != Character.UnicodeScript.LATIN) {
					otherScript = i;
				}
				i += Character.charCount(c);
			}
			if (i == labelStart) {
				break;
			}
			labels++;
			// The next label, if there is one, overwrites this end.
			end = otherScript >= 0 ? otherScript : i;
			if (i + 1 < text.length() && text.charAt(i) == '.') {
				i++;
			}
			else {
				break;
			}
		}
		return labels >= 2 ? end : -1;
	}

	private static boolean isHostCharacter(int c) {
		int type = Character.getType(c);
		return Character.isLetterOrDigit(c) || c == '_' || c == '-' || type == Character.NON_SPACING_MARK
				|| type == Character.COMBINING_SPACING_MARK || type == Character.ENCLOSING_MARK;
	}

	/**
	 * Fullwidth and other non-ASCII punctuation, such as '。', '、', '（', '“', '…' or '—'.
	 * CJK prose puts no space between a URL and the next sentence, so the URL ends here.
	 * This also cuts a URL whose path holds such a character unescaped (a Japanese
	 * Wikipedia title with '・', say): losing the end of that path is better than redacting
	 * the sentence after the URL. ASCII punctuation is left to the other rules.
	 */
	private static boolean isNonAsciiPunctuation(int c) {
		if (c <= 0x7F) {
			return false;
		}
		return switch (Character.getType(c)) {
			case Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
					Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION,
					Character.FINAL_QUOTE_PUNCTUATION, Character.OTHER_PUNCTUATION -> true;
			default -> false;
		};
	}

	/**
	 * The bidirectional formatting characters: the Arabic letter mark (U+061C), the
	 * left-to-right and right-to-left marks (U+200E, U+200F), embeddings and overrides
	 * (U+202A to U+202E) and isolates (U+2066 to U+2069). RFC 3987 (section 4.1) does not
	 * allow the marks, embeddings and overrides in an IRI; the isolates and the Arabic
	 * letter mark were added to Unicode later for the same use. So one of them after a
	 * URL, such as the U+2069 that closes an isolate around it, ends the URL. They are not
	 * host characters either. Other format characters, such as the zero-width joiner and
	 * non-joiner and the soft hyphen, can occur inside a URL and stay in it.
	 */
	private static boolean isBidiFormatting(int c) {
		return c == 0x061C || c == 0x200E || c == 0x200F || (c >= 0x202A && c <= 0x202E)
				|| (c >= 0x2066 && c <= 0x2069);
	}

	private static boolean isAsciiDigit(char c) {
		return c >= '0' && c <= '9';
	}

	private static boolean isAsciiLetterOrDigit(char c) {
		return isAsciiDigit(c) || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
	}

	public static PIIDetector regexDetector(String type, String pattern) {
		Pattern compiledPattern = Pattern.compile(pattern);
		return content -> {
			List<PIIMatch> matches = new ArrayList<>();
			Matcher matcher = compiledPattern.matcher(content);
			while (matcher.find()) {
				matches.add(new PIIMatch(type, matcher.group(),
						matcher.start(), matcher.end()));
			}
			return matches;
		};
	}

	/**
	 * Validates a credit card number using the Luhn algorithm.
	 */
	private static boolean passesLuhn(String cardNumber) {
		String digits = cardNumber.replaceAll("[\\s-]", "");
		if (digits.length() < 13 || digits.length() > 19) {
			return false;
		}

		int sum = 0;
		boolean alternate = false;
		for (int i = digits.length() - 1; i >= 0; i--) {
			int digit = Character.getNumericValue(digits.charAt(i));
			if (alternate) {
				digit *= 2;
				if (digit > 9) {
					digit -= 9;
				}
			}
			sum += digit;
			alternate = !alternate;
		}
		return (sum % 10) == 0;
	}
}

