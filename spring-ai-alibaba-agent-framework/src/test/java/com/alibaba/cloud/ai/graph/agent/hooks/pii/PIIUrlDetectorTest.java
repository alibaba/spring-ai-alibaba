/*
 * Copyright 2025-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.graph.agent.hooks.pii;

import com.alibaba.cloud.ai.graph.agent.hook.pii.PIIDetectors;
import com.alibaba.cloud.ai.graph.agent.hook.pii.PIIMatch;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The URL detector must cover the whole URL, so that redaction does not leave the path
 * and query (tokens, keys, user names) in the text.
 */
class PIIUrlDetectorTest {

	@ParameterizedTest
	@CsvSource(delimiter = '|', value = {
			"See https://example.com/reset?token=abc123&user=alice now | https://example.com/reset?token=abc123&user=alice",
			"Key: https://api.example.com?key=SECRET. | https://api.example.com?key=SECRET",
			"Call https://api.example.com:8443/v1/items#top today | https://api.example.com:8443/v1/items#top",
			"(docs at https://example.com/docs) | https://example.com/docs",
			"Home page: http://example.com | http://example.com",
			"Home page: https://example.com/, thanks | https://example.com/" })
	void detectsTheWholeUrl(String text, String expectedUrl) {
		List<PIIMatch> matches = PIIDetectors.urlDetector().detect(text);

		assertEquals(1, matches.size(), () -> "matches: " + matches);
		assertEquals(expectedUrl, matches.get(0).value);
		assertEquals(text.indexOf(expectedUrl), matches.get(0).start);
	}

	/**
	 * Quotes, angle brackets and backticks cannot appear unescaped in a URL. The match
	 * must stop there, or redacting it would also remove the text that follows.
	 */
	@ParameterizedTest
	@MethodSource("urlsInQuotesAndMarkup")
	void stopsAtQuotesAndMarkup(String text, String expectedUrl) {
		List<PIIMatch> matches = PIIDetectors.urlDetector().detect(text);

		assertEquals(1, matches.size(), () -> "matches: " + matches);
		assertEquals(expectedUrl, matches.get(0).value);
		assertEquals(text.indexOf(expectedUrl), matches.get(0).start);
	}

	static Stream<Arguments> urlsInQuotesAndMarkup() {
		return Stream.of(
				Arguments.of("{\"url\":\"https://example.com/reset?token=x\",\"role\":\"admin\"}",
						"https://example.com/reset?token=x"),
				Arguments.of("{'url': 'https://example.com/a?k=1', 'role': 'admin'}", "https://example.com/a?k=1"),
				Arguments.of("<a href=\"https://example.com/p?q=1\">link</a>", "https://example.com/p?q=1"),
				Arguments.of("<https://example.com/x?y=1>", "https://example.com/x?y=1"),
				Arguments.of("Run `curl https://example.com/cmd?x=1` first", "https://example.com/cmd?x=1"));
	}

	/**
	 * A closing bracket that was not opened inside the URL ends it, so that each of two
	 * adjacent Markdown links is redacted on its own and the text between them is kept.
	 */
	@ParameterizedTest
	@MethodSource("urlsNextToBrackets")
	void stopsAtUnmatchedClosingBrackets(String text, List<String> expectedUrls) {
		List<PIIMatch> matches = PIIDetectors.urlDetector().detect(text);

		assertEquals(expectedUrls, matches.stream().map(match -> match.value).toList());
	}

	static Stream<Arguments> urlsNextToBrackets() {
		return Stream.of(
				Arguments.of("[a](https://a.test/x)[b](https://b.test/y)",
						List.of("https://a.test/x", "https://b.test/y")),
				Arguments.of("![i](https://a.test/p.png)(note)", List.of("https://a.test/p.png")),
				Arguments.of("[Java](https://en.wikipedia.org/wiki/Java_(programming_language))",
						List.of("https://en.wikipedia.org/wiki/Java_(programming_language)")),
				Arguments.of("See https://en.wikipedia.org/wiki/Java_(programming_language).",
						List.of("https://en.wikipedia.org/wiki/Java_(programming_language)")),
				Arguments.of("[ids](https://example.com/q?ids[]=1&ids[]=2)",
						List.of("https://example.com/q?ids[]=1&ids[]=2")));
	}

	/**
	 * Java's {@code \s} matches only ASCII whitespace. A URL followed by a no-break, em or
	 * ideographic space must still end there, or redaction removes the following text.
	 */
	@ParameterizedTest
	@ValueSource(strings = { " ", " ", "　" })
	void stopsAtUnicodeSpaces(String space) {
		List<PIIMatch> matches = PIIDetectors.urlDetector().detect("https://example.com/x" + space + "role=admin");

		assertEquals(List.of("https://example.com/x"), matches.stream().map(match -> match.value).toList());
	}

	/**
	 * CJK prose puts no space between a URL and the next sentence. The URL must end at
	 * fullwidth and other non-ASCII punctuation, or redacting it also removes that sentence.
	 */
	@ParameterizedTest
	@MethodSource("urlsBeforeNonAsciiPunctuation")
	void stopsAtNonAsciiPunctuation(String text, String expectedUrl) {
		List<PIIMatch> matches = PIIDetectors.urlDetector().detect(text);

		assertEquals(1, matches.size(), () -> "matches: " + matches);
		assertEquals(expectedUrl, matches.get(0).value);
		assertEquals(text.indexOf(expectedUrl), matches.get(0).start);
	}

	static Stream<Arguments> urlsBeforeNonAsciiPunctuation() {
		return Stream.of(Arguments.of("访问 https://example.com/docs。请继续下一步。", "https://example.com/docs"),
				Arguments.of("打开 https://example.com/login，然后输入工号", "https://example.com/login"),
				Arguments.of("参考 https://example.com/a?x=1、文档和手册", "https://example.com/a?x=1"),
				Arguments.of("快看 https://example.com/new！很有用", "https://example.com/new"),
				Arguments.of("是 https://example.com/faq?id=7？对吗", "https://example.com/faq?id=7"),
				Arguments.of("主站 https://example.com/home；备用站点见下", "https://example.com/home"),
				Arguments.of("https://example.com/login?next=/home：请用工号登录", "https://example.com/login?next=/home"),
				Arguments.of("（https://example.com/docs）里有说明", "https://example.com/docs"),
				Arguments.of("见「https://example.com/guide」一节", "https://example.com/guide"),
				Arguments.of("他说“https://example.com/share?id=42”就是链接", "https://example.com/share?id=42"),
				Arguments.of("详见 https://example.com/docs…稍后再看", "https://example.com/docs"),
				Arguments.of("链接 https://example.com/docs—请勿外传", "https://example.com/docs"),
				Arguments.of("https://example.com。请继续", "https://example.com"),
				Arguments.of("搜索 https://example.com/search?q=1&lang=zh。然后翻页",
						"https://example.com/search?q=1&lang=zh"),
				Arguments.of("见 https://example.com/docs#安装，下一步", "https://example.com/docs#安装"),
				Arguments.of("维基 https://zh.wikipedia.org/wiki/北京。下一段", "https://zh.wikipedia.org/wiki/北京"),
				// No space before the URL either.
				Arguments.of("访问https://example.com/docs。请继续", "https://example.com/docs"));
	}

	/**
	 * A URL wrapped in Markdown emphasis ends before the closing delimiter, or redacting it
	 * removes that delimiter and the text that follows it without a space.
	 */
	@ParameterizedTest
	@MethodSource("urlsInEmphasis")
	void endsBeforeTheClosingEmphasisDelimiter(String text, String expectedUrl) {
		List<PIIMatch> matches = PIIDetectors.urlDetector().detect(text);

		assertEquals(List.of(expectedUrl), matches.stream().map(match -> match.value).toList());
	}

	static Stream<Arguments> urlsInEmphasis() {
		return Stream.of(
				Arguments.of("**https://example.com/docs**:please continue", "https://example.com/docs"),
				Arguments.of("**https://example.com/docs** more", "https://example.com/docs"),
				Arguments.of("*https://example.com/docs*, then more", "https://example.com/docs"),
				Arguments.of("***https://example.com/docs***", "https://example.com/docs"),
				Arguments.of("__https://example.com/docs__ more", "https://example.com/docs"),
				Arguments.of("~~https://example.com/old~~ has moved", "https://example.com/old"),
				Arguments.of("**https://example.com/docs?x=1**.", "https://example.com/docs?x=1"),
				Arguments.of("**https://example.com/docs.**", "https://example.com/docs"),
				Arguments.of("请看**https://example.com/docs**然后继续", "https://example.com/docs"),
				// A bare host takes '_' as a host character, a port or a path does not.
				Arguments.of("__https://example.com__", "https://example.com"),
				Arguments.of("_https://example.com_ and more", "https://example.com"),
				Arguments.of("**https://example.com:8443**:please", "https://example.com:8443"),
				// A shorter run than the opening one is a literal character.
				Arguments.of("**https://example.com/a*b**", "https://example.com/a*b"),
				Arguments.of("__https://example.com/a_b__", "https://example.com/a_b"),
				Arguments.of("~~https://example.com/~user/old~~", "https://example.com/~user/old"),
				// So is a run followed by an ASCII letter or digit.
				Arguments.of("*https://example.com/a*b*", "https://example.com/a*b"),
				Arguments.of("_https://example.com/snake_case_page_ is here", "https://example.com/snake_case_page"));
	}

	/**
	 * Outside emphasis, '*', '_' and '~' are ordinary URL characters: cutting the URL there
	 * would leave the rest of its path or query in the text.
	 */
	@ParameterizedTest
	@MethodSource("urlsOutsideEmphasis")
	void keepsEmphasisCharactersInAnUnwrappedUrl(String text, String expectedUrl) {
		List<PIIMatch> matches = PIIDetectors.urlDetector().detect(text);

		assertEquals(List.of(expectedUrl), matches.stream().map(match -> match.value).toList());
	}

	static Stream<Arguments> urlsOutsideEmphasis() {
		return Stream.of(Arguments.of("see https://example.com/a*b now", "https://example.com/a*b"),
				Arguments.of("https://example.com/snake_case_page", "https://example.com/snake_case_page"),
				Arguments.of("https://example.com/~user", "https://example.com/~user"),
				Arguments.of("https://example.com/search?q=** next", "https://example.com/search?q=**"),
				Arguments.of("* https://example.com/a*b", "https://example.com/a*b"),
				// One '~' is not strikethrough.
				Arguments.of("~https://example.com/~user~", "https://example.com/~user~"),
				// A run after an ASCII letter or digit is a product or part of a name, not emphasis.
				Arguments.of("2*https://example.com/a*b", "https://example.com/a*b"),
				Arguments.of("snake_https://example.com/a_b_", "https://example.com/a_b_"));
	}

	/**
	 * Long URLs must be matched, not overflow the stack: the detector runs on every
	 * message, and an error there fails the agent call.
	 */
	@ParameterizedTest
	@MethodSource("longUrls")
	void matchesLongUrls(String url) {
		List<PIIMatch> matches = PIIDetectors.urlDetector().detect("See " + url + " now");

		assertEquals(List.of(url), matches.stream().map(match -> match.value).toList());
	}

	/**
	 * The host is labels joined by single dots, in any script, so the URL neither ends
	 * inside an internationalized label nor runs on over an ellipsis into the next word.
	 */
	@ParameterizedTest
	@MethodSource("hostsAndTheirUrls")
	void findsTheWholeHost(String text, String expectedUrl) {
		List<PIIMatch> matches = PIIDetectors.urlDetector().detect(text);

		assertEquals(List.of(expectedUrl), matches.stream().map(match -> match.value).toList());
	}

	static Stream<Arguments> hostsAndTheirUrls() {
		return Stream.of(Arguments.of("See https://example.com...please retry", "https://example.com"),
				Arguments.of("https://example.vermögensberater", "https://example.vermögensberater"),
				Arguments.of("Visit https://www.müller.de/kontakt today", "https://www.müller.de/kontakt"),
				Arguments.of("Is it https://example.com?", "https://example.com"));
	}

	/**
	 * Each URL is scanned once: many URLs in one message must not make detection rescan
	 * the rest of the message for every URL.
	 */
	@Test
	void findsManyAdjacentLinksInLinearTime() {
		String text = "[x](https://example.com/x)".repeat(20_000);

		List<PIIMatch> matches = assertTimeoutPreemptively(Duration.ofSeconds(5),
				() -> PIIDetectors.urlDetector().detect(text));

		assertEquals(20_000, matches.size());
		assertTrue(matches.stream().allMatch(match -> match.value.equals("https://example.com/x")));
	}

	static Stream<String> longUrls() {
		return Stream.of("https://example.com/reset?token=" + "a".repeat(100_000),
				"https://example.com/wiki/" + "(a)".repeat(20_000),
				"https://a" + ".a".repeat(20_000) + "/p?t=1");
	}

}
