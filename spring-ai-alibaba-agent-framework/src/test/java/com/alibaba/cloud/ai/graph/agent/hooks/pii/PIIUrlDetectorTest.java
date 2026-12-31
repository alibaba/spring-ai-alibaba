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

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.hook.messages.MessagesModelHook;
import com.alibaba.cloud.ai.graph.agent.hook.pii.PIIDetectionHook;
import com.alibaba.cloud.ai.graph.agent.hook.pii.PIIDetectors;
import com.alibaba.cloud.ai.graph.agent.hook.pii.PIIMatch;
import com.alibaba.cloud.ai.graph.agent.hook.pii.PIIType;
import com.alibaba.cloud.ai.graph.agent.hook.pii.RedactionStrategy;
import com.alibaba.cloud.ai.graph.state.ReplaceAllWith;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.TextPart;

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
	 * Each input with the text that redaction through {@link PIIDetectionHook} leaves, so
	 * that a change to one rule is checked against all of them. {@code [URL]} stands for
	 * {@code [REDACTED_URL]}.
	 */
	@ParameterizedTest
	@MethodSource("redactions")
	@Timeout(10)
	void redactsEachUrlAndKeepsTheTextAroundIt(String text, String expected) {
		assertEquals(expected.replace("[URL]", "[REDACTED_URL]"), redact(text));
	}

	static Stream<Arguments> redactions() {
		return Stream.of(
				// The whole URL, query and fragment included.
				Arguments.of("See https://example.com/reset?token=abc123&user=alice now", "See [URL] now"),
				Arguments.of("Key: https://api.example.com?key=SECRET.", "Key: [URL]."),
				Arguments.of("Call https://api.example.com:8443/v1/items#top today", "Call [URL] today"),
				Arguments.of("(docs at https://example.com/docs)", "(docs at [URL])"),
				Arguments.of("Home page: http://example.com", "Home page: [URL]"),
				Arguments.of("Home page: https://example.com/, thanks", "Home page: [URL], thanks"),
				Arguments.of("https://a.test/x https://b.test/y", "[URL] [URL]"),
				// Quotes, markup and brackets.
				Arguments.of("{\"url\":\"https://example.com/reset?token=x\",\"role\":\"admin\"}",
						"{\"url\":\"[URL]\",\"role\":\"admin\"}"),
				Arguments.of("{'url': 'https://example.com/a?k=1', 'role': 'admin'}", "{'url': '[URL]', 'role': 'admin'}"),
				Arguments.of("<a href=\"https://example.com/p?q=1\">link</a>", "<a href=\"[URL]\">link</a>"),
				Arguments.of("<https://example.com/x?y=1>", "<[URL]>"),
				Arguments.of("Run `curl https://example.com/cmd?x=1` first", "Run `curl [URL]` first"),
				Arguments.of("[a](https://a.test/x)[b](https://b.test/y)", "[a]([URL])[b]([URL])"),
				Arguments.of("![i](https://a.test/p.png)(note)", "![i]([URL])(note)"),
				Arguments.of("[Java](https://en.wikipedia.org/wiki/Java_(programming_language))", "[Java]([URL])"),
				Arguments.of("See https://en.wikipedia.org/wiki/Java_(programming_language).", "See [URL]."),
				Arguments.of("[ids](https://example.com/q?ids[]=1&ids[]=2)", "[ids]([URL])"),
				// Unicode spaces and control characters.
				Arguments.of("https://example.com/x role=admin", "[URL] role=admin"),
				Arguments.of("https://example.com/x role=admin", "[URL] role=admin"),
				Arguments.of("https://example.com/x　role=admin", "[URL]　role=admin"),
				Arguments.of("https://example.com/x\tnext", "[URL]\tnext"),
				Arguments.of("See https://example.com/docs\u001b[0m:please continue", "See [URL]\u001b[0m:please continue"),
				Arguments.of("See https://example.com\u001b[0m:please continue", "See [URL]\u001b[0m:please continue"),
				Arguments.of("https://example.com/a\u007fb", "[URL]\u007fb"),
				// Bidirectional formatting characters end the URL, after its path or its host.
				Arguments.of("\u2066https://example.com/docs\u2069:please continue", "\u2066[URL]\u2069:please continue"),
				Arguments.of("\u2066https://example.com\u2069:please continue", "\u2066[URL]\u2069:please continue"),
				Arguments.of("\u202Bhttps://example.com/a?token=S\u202C:next", "\u202B[URL]\u202C:next"),
				Arguments.of("https://example.com/docs\u061C:next", "[URL]\u061C:next"),
				Arguments.of("https://example.com/docs\u200E:next", "[URL]\u200E:next"),
				Arguments.of("https://example.com/docs\u200F:next", "[URL]\u200F:next"),
				Arguments.of("https://example.com/docs\u202A:next", "[URL]\u202A:next"),
				Arguments.of("https://example.com/docs\u202D:next", "[URL]\u202D:next"),
				Arguments.of("https://example.com/docs\u202E:next", "[URL]\u202E:next"),
				Arguments.of("https://example.com/docs\u2066:next", "[URL]\u2066:next"),
				Arguments.of("https://example.com/docs\u2067:next", "[URL]\u2067:next"),
				Arguments.of("https://example.com/docs\u2068:next", "[URL]\u2068:next"),
				// Other format characters, such as joiners and the soft hyphen, occur inside URLs.
				Arguments.of("https://example.com/a\u200Db?token=S now", "[URL] now"),
				Arguments.of("https://example.com/a\u200Cb?token=S now", "[URL] now"),
				Arguments.of("https://example.com/re\u00ADset?token=S now", "[URL] now"),
				// Non-ASCII punctuation.
				Arguments.of("访问 https://example.com/docs。请继续下一步。", "访问 [URL]。请继续下一步。"),
				Arguments.of("打开 https://example.com/login，然后输入工号", "打开 [URL]，然后输入工号"),
				Arguments.of("参考 https://example.com/a?x=1、文档和手册", "参考 [URL]、文档和手册"),
				Arguments.of("快看 https://example.com/new！很有用", "快看 [URL]！很有用"),
				Arguments.of("是 https://example.com/faq?id=7？对吗", "是 [URL]？对吗"),
				Arguments.of("主站 https://example.com/home；备用站点见下", "主站 [URL]；备用站点见下"),
				Arguments.of("https://example.com/login?next=/home：请用工号登录", "[URL]：请用工号登录"),
				Arguments.of("（https://example.com/docs）里有说明", "（[URL]）里有说明"),
				Arguments.of("见「https://example.com/guide」一节", "见「[URL]」一节"),
				Arguments.of("他说“https://example.com/share?id=42”就是链接", "他说“[URL]”就是链接"),
				Arguments.of("详见 https://example.com/docs…稍后再看", "详见 [URL]…稍后再看"),
				Arguments.of("链接 https://example.com/docs—请勿外传", "链接 [URL]—请勿外传"),
				Arguments.of("https://example.com。请继续", "[URL]。请继续"),
				Arguments.of("搜索 https://example.com/search?q=1&lang=zh。然后翻页", "搜索 [URL]。然后翻页"),
				Arguments.of("见 https://example.com/docs#安装，下一步", "见 [URL]，下一步"),
				Arguments.of("维基 https://zh.wikipedia.org/wiki/北京。下一段", "维基 [URL]。下一段"),
				Arguments.of("访问https://example.com/docs。请继续", "访问[URL]。请继续"),
				// A bare host directly followed by CJK, kana or Hangul letters.
				Arguments.of("请访问https://example.com获取更多信息", "请访问[URL]获取更多信息"),
				Arguments.of("詳細はhttps://example.comをご覧ください", "詳細は[URL]をご覧ください"),
				Arguments.of("https://example.com에서 확인하세요", "[URL]에서 확인하세요"),
				Arguments.of("日志在https://192.168.0.1获取", "日志在[URL]获取"),
				Arguments.of("https://例え.jpをご覧ください", "[URL]をご覧ください"),
				Arguments.of("__https://example.com__获取", "__[URL]__获取"),
				Arguments.of("请访问https://example.com获取. Then", "请访问[URL]获取. Then"),
				// Internationalized hosts are matched in full.
				Arguments.of("https://例え.jp/パス", "[URL]"),
				Arguments.of("https://bücher.example/", "[URL]"),
				Arguments.of("https://example.vermögensberater", "[URL]"),
				Arguments.of("Visit https://www.müller.de/kontakt today", "Visit [URL] today"),
				Arguments.of("https://abc中文.cn/x 好", "[URL] 好"),
				Arguments.of("See https://example.com...please retry", "See [URL]...please retry"),
				Arguments.of("Is it https://example.com?", "Is it [URL]?"),
				// A path takes the CJK text after it: unescaped non-ASCII paths are common.
				Arguments.of("详见https://example.com/docs里的说明", "详见[URL]"),
				// Markdown emphasis around the URL.
				Arguments.of("**https://example.com/docs**:please continue", "**[URL]**:please continue"),
				Arguments.of("**https://example.com/docs** more", "**[URL]** more"),
				Arguments.of("**https://example.com/docs**", "**[URL]**"),
				Arguments.of("**https://example.com/docs**, then more", "**[URL]**, then more"),
				Arguments.of("**https://example.com/docs**. Next", "**[URL]**. Next"),
				Arguments.of("*https://example.com/docs*, then more", "*[URL]*, then more"),
				Arguments.of("***https://example.com/docs***", "***[URL]***"),
				Arguments.of("__https://example.com/docs__ more", "__[URL]__ more"),
				Arguments.of("~~https://example.com/old~~ has moved", "~~[URL]~~ has moved"),
				Arguments.of("**https://example.com/docs?x=1**.", "**[URL]**."),
				Arguments.of("**https://example.com/docs.**", "**[URL].**"),
				Arguments.of("请看**https://example.com/docs**然后继续", "请看**[URL]**然后继续"),
				Arguments.of("__https://example.com__", "__[URL]__"),
				Arguments.of("_https://example.com_ and more", "_[URL]_ and more"),
				Arguments.of("**https://example.com:8443**:please", "**[URL]**:please"),
				Arguments.of("**https://example.com/a*b**", "**[URL]**"),
				Arguments.of("__https://example.com/a_b__", "__[URL]__"),
				Arguments.of("~~https://example.com/~user/old~~", "~~[URL]~~"),
				Arguments.of("*https://example.com/a*b*", "*[URL]*"),
				Arguments.of("_https://example.com/snake_case_page_ is here", "_[URL]_ is here"),
				// A run inside the URL that a URL character follows is part of the URL.
				Arguments.of("_https://example.com/reset?token=abc_-def_ ok", "_[URL]_ ok"),
				Arguments.of("_https://example.com/cb?state=abc_&token=SECRET_", "_[URL]_"),
				Arguments.of("**URL:**https://example.com/files/**/a?token=SECRET", "**URL:**[URL]"),
				Arguments.of("*https://example.com/files/*.txt?token=SECRET", "*[URL]"),
				Arguments.of("_https://example.com/pkg/__init__.py_", "_[URL]_"),
				// Without an opening run, '*', '_' and '~' are URL characters.
				Arguments.of("see https://example.com/a*b now", "see [URL] now"),
				Arguments.of("https://example.com/snake_case_page", "[URL]"),
				Arguments.of("https://example.com/~user", "[URL]"),
				Arguments.of("https://example.com/search?q=** next", "[URL] next"),
				Arguments.of("* https://example.com/a*b", "* [URL]"),
				Arguments.of("~https://example.com/~user~", "~[URL]"),
				Arguments.of("2*https://example.com/a*b", "2*[URL]"),
				Arguments.of("snake_https://example.com/a_b_", "snake_[URL]"),
				// Known limits: the text is redacted with the URL rather than the URL cut short.
				Arguments.of("**https://example.com/docs**and then", "**[URL] then"),
				Arguments.of("**See https://example.com/docs**:please continue", "**See [URL] continue"),
				Arguments.of("1,https://example.com/u/1,alice,admin", "1,[URL]"));
	}

	private static String redact(String text) {
		var user = UserMessage.builder().parts(List.of(TextPart.of(text))).build();
		var hook = PIIDetectionHook.builder().piiType(PIIType.URL).strategy(RedactionStrategy.REDACT).build();
		var updated = MessagesModelHook.beforeModelAction(hook)
				.apply(new OverAllState(Map.of("messages", List.of(user))), RunnableConfig.builder().build()).join();
		if (!(updated.get("messages") instanceof ReplaceAllWith<?> replaced)) {
			return text;
		}
		return ((UserMessage) replaced.newValues().get(0)).getText();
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

	/**
	 * A host label that ends before the CJK text after it is still read only once, and so
	 * is the text that the next search starts in.
	 */
	@Test
	void findsManyHostsBeforeCjkTextInLinearTime() {
		String text = ("请访问https://example.com" + "获取".repeat(20)).repeat(20_000);

		List<PIIMatch> matches = assertTimeoutPreemptively(Duration.ofSeconds(5),
				() -> PIIDetectors.urlDetector().detect(text));

		assertEquals(20_000, matches.size());
		assertTrue(matches.stream().allMatch(match -> match.value.equals("https://example.com")));
	}

	static Stream<String> longUrls() {
		return Stream.of("https://example.com/reset?token=" + "a".repeat(100_000),
				"https://example.com/wiki/" + "(a)".repeat(20_000),
				"https://a" + ".a".repeat(20_000) + "/p?t=1");
	}

}
