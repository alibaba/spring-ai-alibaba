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
package com.alibaba.cloud.ai.graph.agent.extension.file.internal;

import com.alibaba.cloud.ai.graph.agent.context.ContextPage;

/** Formats numbered lines for the file tool and the local filesystem backend. */
public final class FileContentFormatter {

	private static final int MAX_LINE_LENGTH = 10_000;

	private FileContentFormatter() {
	}

	public static String withLineNumbers(String[] lines, int startLine) {
		StringBuilder result = new StringBuilder();
		for (int i = 0; i < lines.length; i++) {
			if (i > 0) {
				result.append('\n');
			}
			String line = lines[i];
			int lineNumber = startLine + i;
			ContextPage page = ContextPage.read(line, 0, MAX_LINE_LENGTH);
			result.append(String.format("%6d\t%s", lineNumber, page.content()));

			// A page can end early to keep a surrogate pair in the next chunk.
			int continuation = 1;
			while (page.nextOffset() != null) {
				page = ContextPage.read(line, page.nextOffset(), MAX_LINE_LENGTH);
				result.append(String.format("\n%6s\t%s", lineNumber + "." + continuation, page.content()));
				continuation++;
			}
		}
		return result.toString();
	}

}
