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
package com.alibaba.cloud.ai.graph.agent.tools;

import com.alibaba.cloud.ai.graph.RunnableConfig;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Manages shell sessions and command execution.
 * Provides persistent shell execution capabilities with state preservation.
 *
 * <p>This class maintains a global registry of shell sessions keyed by {@code threadId},
 * enabling session recovery after Human-in-the-Loop (HITL) interrupts. When a graph
 * resumes with a fresh {@link RunnableConfig} (which has an empty context), the session
 * can be looked up from the registry using the same threadId, preserving working directory,
 * environment variables, and other shell state.</p>
 */
public class ShellSessionManager {

	private static final Logger log = LoggerFactory.getLogger(ShellSessionManager.class);
	private static final String DONE_MARKER_PREFIX = "__LC_SHELL_DONE__";
	private static final String SESSION_INSTANCE_CONTEXT_KEY = "_SHELL_SESSION_";
	private static final String SESSION_PATH_CONTEXT_KEY = "_SHELL_PATH_";

	/**
	 * Global registry of shell sessions, keyed by threadId.
	 * This enables session recovery after HITL interrupts where the original
	 * RunnableConfig.context is lost but the threadId is preserved.
	 */
	private static final ConcurrentHashMap<String, SessionEntry> SESSION_REGISTRY = new ConcurrentHashMap<>();

	/**
	 * Entry in the session registry, holding both the session and its workspace path.
	 */
	private record SessionEntry(ShellSession session, Path workspacePath) {
	}

	private final Path workspaceRoot;
	private final boolean useTemporaryWorkspace;
	private final List<String> startupCommands;
	private final List<String> shutdownCommands;
	private final long commandTimeout;
	private final long startupTimeout;
	private final long terminationTimeout;
	private final int maxOutputLines;
	private final Long maxOutputBytes;
	private final List<String> shellCommand;
	private final Map<String, String> environment;
	private final List<RedactionRule> redactionRules;

	private ShellSessionManager(Builder builder) {
		this.workspaceRoot = builder.workspaceRoot;
		this.useTemporaryWorkspace = builder.workspaceRoot == null;
		this.startupCommands = new ArrayList<>(builder.startupCommands);
		this.shutdownCommands = new ArrayList<>(builder.shutdownCommands);
		this.commandTimeout = builder.commandTimeout;
		this.startupTimeout = builder.startupTimeout;
		this.terminationTimeout = builder.terminationTimeout;
		this.maxOutputLines = builder.maxOutputLines;
		this.maxOutputBytes = builder.maxOutputBytes;
		this.shellCommand = new ArrayList<>(builder.shellCommand);
		this.environment = new HashMap<>(builder.environment);
		this.redactionRules = new ArrayList<>(builder.redactionRules);
	}

	public static Builder builder() {
		return new Builder();
	}

	/**
	 * Initialize shell session.
	 * The session is registered in the global registry using {@code threadId} as the key,
	 * enabling recovery after HITL interrupts.
	 */
	public void initialize(RunnableConfig config) {
		try {
			Path workspace = workspaceRoot;
			if (useTemporaryWorkspace) {
				Path tempDir = Files.createTempDirectory("shell_tool_");
				config.context().put(SESSION_PATH_CONTEXT_KEY, tempDir);

				workspace = tempDir;
			} else {
				Files.createDirectories(workspace);
			}

			ShellSession session = new ShellSession(workspace, shellCommand, environment, terminationTimeout);
			session.start();
			config.context().put(SESSION_INSTANCE_CONTEXT_KEY, session);

			// Register in global registry for HITL recovery
			final Path finalWorkspace = workspace;
			config.threadId().ifPresent(threadId -> {
				SESSION_REGISTRY.put(threadId, new SessionEntry(session, finalWorkspace));
				log.debug("Registered shell session in global registry with threadId: {}", threadId);
			});

			log.info("Started shell session in workspace: {}", workspace);

			// Run startup commands
			for (String command : startupCommands) {
				CommandResult result = session.execute(command, startupTimeout, maxOutputLines, maxOutputBytes);
				if (result.isTimedOut() || (result.getExitCode() != null && result.getExitCode() != 0)) {
					throw new RuntimeException("Startup command failed: " + command + ", exit code: " + result.getExitCode());
				}
			}
		} catch (Exception e) {
			cleanup(config);
			throw new RuntimeException("Failed to initialize shell session", e);
		}
	}

	/**
	 * Clean up shell session.
	 * This removes the session from both the context and the global registry.
	 */
	public void cleanup(RunnableConfig config) {
		try {
			// Try to get session from context first, then from registry
			ShellSession session = (ShellSession) config.context().get(SESSION_INSTANCE_CONTEXT_KEY);
			if (session == null) {
				session = getSessionFromRegistry(config);
			}
			if (session != null) {
				// Run shutdown commands
				for (String command : shutdownCommands) {
					try {
						session.execute(command, commandTimeout, maxOutputLines, maxOutputBytes);
					} catch (Exception e) {
						log.warn("Shutdown command failed: {}", command, e);
					}
				}
			}
		} finally {
			doCleanup(config);
		}
	}

	private void doCleanup(RunnableConfig config) {
		// Try to get session from context first
		ShellSession session = (ShellSession) config.context().get(SESSION_INSTANCE_CONTEXT_KEY);
		Path tempDir = (Path) config.context().get(SESSION_PATH_CONTEXT_KEY);

		// If not in context, try to get from registry (HITL resume scenario)
		SessionEntry registryEntry = null;
		if (session == null && config.threadId().isPresent()) {
			registryEntry = SESSION_REGISTRY.remove(config.threadId().get());
			if (registryEntry != null) {
				session = registryEntry.session();
				tempDir = registryEntry.workspacePath();
				log.debug("Removed shell session from global registry for threadId: {}", config.threadId().get());
			}
		} else if (session != null && config.threadId().isPresent()) {
			// Also remove from registry if we found it in context
			SESSION_REGISTRY.remove(config.threadId().get());
		}

		if (session != null) {
			session.close();
			config.context().remove(SESSION_INSTANCE_CONTEXT_KEY);
		}

		if (tempDir != null && useTemporaryWorkspace) {
			try {
				deleteDirectory(tempDir);
			} catch (IOException e) {
				log.warn("Failed to delete temporary directory: {}", tempDir, e);
			}
			config.context().remove(SESSION_PATH_CONTEXT_KEY);
		}
	}

	/**
	 * Attempt to recover a shell session from the global registry.
	 * This is used during HITL resume when the original context is lost.
	 *
	 * @param config the runnable config containing threadId
	 * @return the recovered session, or null if not found
	 */
	private ShellSession recoverSessionFromRegistry(RunnableConfig config) {
		return config.threadId().map(threadId -> {
			SessionEntry entry = SESSION_REGISTRY.get(threadId);
			if (entry != null) {
				log.info("Recovered shell session from global registry for threadId: {}. " +
						"Shell state (working directory, environment) is preserved.", threadId);
				// Put back into context for subsequent calls
				config.context().put(SESSION_INSTANCE_CONTEXT_KEY, entry.session());
				if (entry.workspacePath() != null) {
					config.context().put(SESSION_PATH_CONTEXT_KEY, entry.workspacePath());
				}
				return entry.session();
			}
			return null;
		}).orElse(null);
	}

	/**
	 * Get session from registry without removing it.
	 */
	private ShellSession getSessionFromRegistry(RunnableConfig config) {
		return config.threadId()
				.map(threadId -> SESSION_REGISTRY.get(threadId))
				.map(SessionEntry::session)
				.orElse(null);
	}

	/**
	 * Execute a command in the current shell session.
	 * <p>If the session is missing from the context (e.g. after a Human-in-the-Loop resume
	 * where a fresh {@link RunnableConfig} with an empty context is used), the method will:
	 * <ol>
	 *   <li>First attempt to recover the existing session from the global registry using threadId</li>
	 *   <li>If not found in registry, create a new session as fallback</li>
	 * </ol>
	 * This ensures shell state (working directory, environment variables) is preserved across HITL interrupts.</p>
	 */
	public CommandResult executeCommand(String command, RunnableConfig config) {
		ShellSession session = (ShellSession) config.context().get(SESSION_INSTANCE_CONTEXT_KEY);
		if (session == null) {
			// Try to recover from global registry using threadId
			session = recoverSessionFromRegistry(config);
			if (session == null) {
				// Only auto-initialize in the HITL recovery case (threadId present).
				// For truly uninitialized usage (no threadId), preserve the previous
				// behavior and fail fast rather than starting a new shell process
				// without lifecycle management.
				if (config.threadId().isPresent()) {
					log.warn("Shell session not found in context or registry for threadId {}. " +
							"Creating new session for HITL recovery.", config.threadId().get());
					initialize(config);
					session = (ShellSession) config.context().get(SESSION_INSTANCE_CONTEXT_KEY);
				}
				else {
					throw new IllegalStateException(
							"Shell session not initialized. Call initialize() before executeCommand() " +
									"or ensure lifecycle management (e.g., ShellToolAgentHook) is installed.");
				}
			}
		}

		log.info("Executing shell command: {}", command);
		CommandResult result = session.execute(command, commandTimeout, maxOutputLines, maxOutputBytes);

		// Apply redactions and track matches
		String output = result.getOutput();
		Map<String, List<String>> allMatches = new HashMap<>();

		for (RedactionRule rule : redactionRules) {
			RedactionResult redactionResult = rule.applyWithMatches(output);
			output = redactionResult.getRedactedContent();
			if (!redactionResult.getMatches().isEmpty()) {
				allMatches.computeIfAbsent(rule.getPiiType(), k -> new ArrayList<>())
					.addAll(redactionResult.getMatches());
			}
		}

		return new CommandResult(output, result.getExitCode(), result.isTimedOut(),
			result.isTruncatedByLines(), result.isTruncatedByBytes(),
			result.getTotalLines(), result.getTotalBytes(), allMatches,
			result.isSessionRestarted());
	}

	/**
	 * Restart the shell session.
	 * <p>If the session is missing from the context (e.g. after HITL resume),
	 * it will first attempt to recover from the global registry.</p>
	 */
	public void restartSession(RunnableConfig config) {
		ShellSession session = (ShellSession) config.context().get(SESSION_INSTANCE_CONTEXT_KEY);
		if (session == null) {
			// Try to recover from global registry (HITL resume scenario)
			session = recoverSessionFromRegistry(config);
		}
		if (session == null) {
			throw new IllegalStateException("Shell session not initialized. " +
					"Cannot restart a session that does not exist.");
		}

		// Keep the process and both output readers with the command that owns them.
		synchronized (session) {
			log.info("Restarting shell session");
			if (!session.restart()) {
				throw new IllegalStateException("Shell session has been closed");
			}
			for (String command : startupCommands) {
				session.execute(command, startupTimeout, maxOutputLines, maxOutputBytes);
			}
		}
	}

	public int getMaxOutputLines() {
		return maxOutputLines;
	}

	/**
	 * Clear the global session registry. Package-private for test isolation.
	 */
	static void clearSessionRegistry() {
		SESSION_REGISTRY.clear();
	}

	/**
	 * Check if a session is registered for the given threadId. Package-private for testing.
	 */
	static boolean isSessionInRegistry(String threadId) {
		return SESSION_REGISTRY.containsKey(threadId);
	}

	/**
	 * Characters that force quoting when embedding an argv element into a
	 * {@code cmd.exe /c} command string: whitespace, {@code "}, and cmd
	 * metacharacters {@code ()%!^<>&|}.
	 */
	private static final String WINDOWS_CMD_QUOTE_TRIGGERS = " \t\n\u000B\"()%!^<>&|";

	/**
	 * Quote a single argument for embedding into a {@code cmd.exe /c} command string so
	 * that cmd.exe and {@code CommandLineToArgvW} preserve its boundaries.
	 * <p>
	 * Implements the Windows {@code ArgvQuote} rules (escape {@code "} and trailing
	 * {@code \} sequences) and also quotes when cmd metacharacters are present. In
	 * addition, each {@code %} uses a reserved environment variable because cmd expands
	 * {@code %VAR%} even inside double quotes — otherwise a literal directory named
	 * {@code %USERNAME%} would be rewritten before the child process starts. Package
	 * visibility for unit tests.
	 *
	 * @see <a href="https://learn.microsoft.com/en-us/archive/blogs/twistylittlepassagesallalike/everyone-quotes-command-line-arguments-the-wrong-way">
	 * Everyone quotes command line arguments the wrong way</a>
	 */
	static String quoteWindowsCmdArgument(String argument) {
		if (argument == null) {
			return "\"\"";
		}
		boolean needsQuotes = argument.isEmpty();
		if (!needsQuotes) {
			for (int i = 0; i < argument.length(); i++) {
				if (WINDOWS_CMD_QUOTE_TRIGGERS.indexOf(argument.charAt(i)) >= 0) {
					needsQuotes = true;
					break;
				}
			}
		}
		if (!needsQuotes) {
			return argument;
		}

		StringBuilder out = new StringBuilder(argument.length() + 2);
		out.append('"');
		int numBackslashes = 0;
		for (int i = 0; i < argument.length(); i++) {
			char c = argument.charAt(i);
			if (c == '\\') {
				numBackslashes++;
			}
			else if (c == '"') {
				appendAsciiBackslashes(out, numBackslashes * 2 + 1);
				out.append('"');
				numBackslashes = 0;
			}
			else {
				appendAsciiBackslashes(out, numBackslashes);
				numBackslashes = 0;
				// cmd expands the reserved variable once; its percent value is not expanded again.
				if (c == '%') {
					out.append("%__LC_LITERAL_PERCENT__%");
				}
				else {
					out.append(c);
				}
			}
		}
		// Escape trailing backslashes so the closing quote is a metacharacter, not literal.
		appendAsciiBackslashes(out, numBackslashes * 2);
		out.append('"');
		// cmd parses quotes before the child applies Windows argv parsing.
		// Escape all cmd metacharacters when literal quotes occur in an argument.
		if (argument.indexOf('"') >= 0) {
			StringBuilder escaped = new StringBuilder();
			for (int i = 0; i < out.length(); i++) {
				char c = out.charAt(i);
				if (c == '"' || "()!^<>&|".indexOf(c) >= 0) {
					escaped.append('^');
				}
				escaped.append(c);
			}
			return escaped.toString();
		}
		return out.toString();
	}

	/**
	 * Join argv elements into a single {@code cmd.exe /c} command fragment with each
	 * element quoted/escaped. Package visibility for unit tests.
	 */
	static String joinWindowsCmdArguments(List<String> args) {
		if (args == null || args.isEmpty()) {
			return "";
		}
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < args.size(); i++) {
			if (i > 0) {
				sb.append(' ');
			}
			sb.append(quoteWindowsCmdArgument(args.get(i)));
		}
		return sb.toString();
	}

	/**
	 * Ensure a PowerShell launch runs under {@code chcp 65001} so redirected stdin is
	 * decoded as UTF-8.
	 * <p>
	 * Bare {@code powershell}/{@code pwsh} argv is wrapped as
	 * {@code cmd.exe /d /c chcp 65001>nul & …}. An existing {@code cmd.exe /c}|{@code /k}
	 * host that already launches PowerShell gets {@code chcp 65001>nul &} injected into
	 * that tail — nest-wrapping would append {@code -Command -} after the {@code /c}
	 * string and break interactive launch. Preserves an existing stdin command selector
	 * ({@code -Command -}, {@code -c -}, or {@code /Command}/{@code /c} forms); otherwise
	 * bare PowerShell wraps append {@code -NoLogo -NoProfile -Command -}. Package
	 * visibility for unit tests.
	 */
	static List<String> wrapPowerShellWithUtf8CodePage(List<String> command) {
		if (command == null || command.isEmpty()) {
			return command;
		}
		// Already under cmd.exe — inject into the /c|/k tail; never treat cmd argv as
		// PowerShell switches (hasPowerShellStdinCommandMode would miss -Command nested
		// in the /c string and append another -Command -).
		if (detectWindowsCmd(command)) {
			return injectUtf8CodePageIntoCmdLaunch(command);
		}
		List<String> psArgs = new ArrayList<>(command);
		if (!hasPowerShellStdinCommandMode(psArgs)) {
			if (!hasIgnoreCaseFlag(psArgs, "-nologo")) {
				psArgs.add("-NoLogo");
			}
			if (!hasIgnoreCaseFlag(psArgs, "-noprofile")) {
				psArgs.add("-NoProfile");
			}
			psArgs.add("-Command");
			psArgs.add("-");
		}
		// /d skips cmd AutoRun; each argv element must be quoted/escaped — a bare
		// String.join breaks paths such as C:\Program Files\…\pwsh.exe.
		// Embedded " in an executable path remains a Windows cmd limitation; normal
		// Program Files / metacharacter / %literal% paths are covered by ArgvQuote + tests.
		return Arrays.asList("cmd.exe", "/d", "/v:off", "/c",
				"chcp 65001>nul & " + joinWindowsCmdArguments(psArgs));
	}

	/**
	 * Prefix an existing {@code cmd.exe /c}|{@code /k} command tail with
	 * {@code chcp 65001>nul &} while keeping the original cmd switches and avoiding a
	 * nested {@code cmd /d /c …} wrapper. Package visibility for unit tests.
	 */
	static List<String> injectUtf8CodePageIntoCmdLaunch(List<String> command) {
		if (!detectWindowsCmd(command)) {
			return command;
		}
		int switchAt = indexOfCmdCommandSwitch(command);
		if (switchAt < 0 || switchAt + 1 >= command.size()) {
			return command;
		}
		String tail = windowsCmdCommandTail(command);
		if (tail.isEmpty()) {
			return command;
		}
		List<String> launched = new ArrayList<>(command.subList(0, switchAt + 1));
		launched.add("chcp 65001>nul & " + tail);
		return launched;
	}

	/**
	 * Charset for process stdin/stdout/stderr.
	 * <p>
	 * PowerShell (under the CP65001 wrap) and Unix shells use UTF-8. Interactive
	 * {@code cmd.exe} with redirected pipes does <em>not</em> reliably parse multibyte
	 * UTF-8 after {@code chcp 65001} (cmd emits {@code More?} continuation prompts), so
	 * custom cmd sessions keep the Windows native/ANSI encoding ({@code native.encoding}
	 * / {@code sun.jnu.encoding}, typically GBK on CP936 systems) to match the OEM code
	 * page cmd already uses. Package visibility for unit tests.
	 */
	static Charset processIoCharset(List<String> command) {
		if (detectWindowsCmd(command) && !detectPowerShell(command)) {
			return windowsNativeIoCharset();
		}
		return StandardCharsets.UTF_8;
	}

	/**
	 * Windows ANSI/OEM charset used by bare {@code cmd.exe} for redirected pipes.
	 * Prefers {@code native.encoding} (JDK 18+) then {@code sun.jnu.encoding}.
	 */
	static Charset windowsNativeIoCharset() {
		for (String key : List.of("native.encoding", "sun.jnu.encoding")) {
			String name = System.getProperty(key);
			if (name != null && !name.isBlank()) {
				try {
					return Charset.forName(name);
				}
				catch (IllegalArgumentException ignored) {
					// fall through
				}
			}
		}
		return Charset.defaultCharset();
	}

	/**
	 * True when argv already selects PowerShell stdin command mode: a {@code -Command}/
	 * {@code -c} (or {@code /}-prefixed) switch whose value is {@code -}. Package
	 * visibility for unit tests.
	 */
	static boolean hasPowerShellStdinCommandMode(List<String> command) {
		if (command == null) {
			return false;
		}
		for (int i = 0; i < command.size(); i++) {
			if (isPowerShellCommandSwitch(command.get(i))
					&& i + 1 < command.size()
					&& "-".equals(command.get(i + 1))) {
				return true;
			}
		}
		return false;
	}

	/**
	 * PowerShell {@code -Command}/{@code -c} (also {@code /Command}/{@code /c}). Case
	 * insensitive; does not treat longer names such as {@code -Configuration} as a match.
	 */
	private static boolean isPowerShellCommandSwitch(String arg) {
		if (arg == null || arg.length() < 2) {
			return false;
		}
		char prefix = arg.charAt(0);
		if (prefix != '-' && prefix != '/') {
			return false;
		}
		String name = arg.substring(1);
		return name.equalsIgnoreCase("Command") || name.equalsIgnoreCase("c");
	}

	private static boolean hasIgnoreCaseFlag(List<String> command, String flag) {
		for (String arg : command) {
			if (arg != null && arg.equalsIgnoreCase(flag)) {
				return true;
			}
		}
		return false;
	}

	private static void appendAsciiBackslashes(StringBuilder out, int count) {
		for (int i = 0; i < count; i++) {
			out.append('\\');
		}
	}

	/**
	 * True when the argv already runs {@code chcp 65001} as a <em>statement-leading</em>
	 * command (typically {@code cmd.exe /c "chcp 65001>nul & …"}). Path or argument
	 * substrings such as {@code C:\chcp\65001\tool.ps1} must not match — otherwise
	 * {@link ShellSession#resolveLaunchCommand()} would skip the UTF-8 wrapper and
	 * PowerShell would again decode stdin with the ANSI/OEM code page.
	 * Package visibility for unit tests.
	 */
	static boolean isUtf8CodePageConfigured(List<String> command) {
		if (command == null || command.isEmpty()) {
			return false;
		}
		// Prefer the full cmd /c|/k command tail (one logical command line) so
		// multi-argv tails such as ["chcp", "65001", "&", …] still match.
		// Do not scan arbitrary argv text (e.g. powershell -Command "chcp 65001") —
		// that is script content, not launch code-page configuration.
		String cmdTail = windowsCmdCommandTail(command);
		if (!cmdTail.isEmpty()) {
			for (String statement : splitCmdStatements(cmdTail)) {
				if (isExecutableNamed(firstCmdToken(statement), "powershell", "pwsh")) {
					return false;
				}
				if (isChcpUtf8Statement(statement)) {
					return true;
				}
			}
			return false;
		}
		// Rare launch-root form: ["chcp", "65001"] — not script args under powershell -Command.
		return command.size() >= 2
				&& isExecutableNamed(command.get(0), "chcp")
				&& codePageTokenIsUtf8(command.get(1));
	}

	private static boolean isChcpUtf8Statement(String statement) {
		String lead = firstCmdToken(statement);
		if (!isExecutableNamed(lead, "chcp")) {
			return false;
		}
		int afterLead = indexAfterFirstCmdToken(statement);
		if (afterLead < 0 || afterLead >= statement.length()) {
			return false;
		}
		return codePageTokenIsUtf8(firstCmdToken(statement.substring(afterLead)));
	}

	/**
	 * {@code 65001}, or {@code 65001} with cmd redirection glued on ({@code 65001>nul}).
	 */
	private static boolean codePageTokenIsUtf8(String token) {
		if (token == null || token.isEmpty()) {
			return false;
		}
		int i = 0;
		while (i < token.length() && Character.isDigit(token.charAt(i))) {
			i++;
		}
		return i > 0 && "65001".equals(token.substring(0, i))
				&& (i == token.length() || token.charAt(i) == '>' || token.charAt(i) == '<');
	}

	private static int indexAfterFirstCmdToken(String statement) {
		if (statement == null || statement.isBlank()) {
			return -1;
		}
		boolean inQuotes = false;
		boolean started = false;
		for (int i = 0; i < statement.length(); i++) {
			char c = statement.charAt(i);
			if (c == '"') {
				inQuotes = !inQuotes;
				started = true;
				continue;
			}
			if (!inQuotes && (c == ' ' || c == '\t' || c == '\n' || c == '\r'
					|| c == '<' || c == '>' || c == ';')) {
				if (started) {
					return i;
				}
				continue;
			}
			started = true;
		}
		return started ? statement.length() : -1;
	}

	/**
	 * Whether the launch argv denotes a Windows {@code cmd.exe} shell (possibly wrapping
	 * another program). Detection uses executable <em>tokens</em> only — path segments in
	 * unrelated arguments such as {@code --rcfile /tmp/cmd-config/bashrc} must not match.
	 * Package visibility for unit tests.
	 */
	static boolean isWindowsShellCommand(List<String> command) {
		return detectWindowsCmd(command) || detectPowerShell(command);
	}

	/**
	 * Whether the launch argv denotes PowerShell ({@code powershell}/{@code pwsh}),
	 * including when wrapped under {@code cmd.exe /c …}. Package visibility for unit tests.
	 */
	static boolean isPowerShellCommand(List<String> command) {
		return detectPowerShell(command);
	}

	/**
	 * Windows launch argv after the optional UTF-8 PowerShell {@code chcp 65001} wrap.
	 * Mirrors {@link ShellSession#resolveLaunchCommand()} when the host OS is Windows —
	 * non-PowerShell argv (including caret-escaped cmd tails) is returned unchanged so
	 * {@code execute()} keeps {@code %ERRORLEVEL%} markers and {@link #processIoCharset}
	 * can pair bare cmd with the native ANSI/OEM encoding. Bare PowerShell is nest-wrapped
	 * under a fresh {@code cmd /d /c}; PowerShell already hosted by {@code cmd /c}|{@code /k}
	 * gets {@code chcp} injected into that tail instead. Package visibility for unit
	 * tests.
	 */
	static List<String> resolveWindowsLaunchCommand(List<String> command) {
		if (!isPowerShellCommand(command) || isUtf8CodePageConfigured(command)) {
			return command;
		}
		return wrapPowerShellWithUtf8CodePage(command);
	}

	/**
	 * Whether {@code execute()} would emit PowerShell completion syntax for this launch
	 * argv ({@code Write-Output} / {@code $LASTEXITCODE}) rather than {@code %ERRORLEVEL%}
	 * or Unix {@code $?}. Package visibility for unit tests.
	 */
	static boolean usesPowerShellCompletionMarker(List<String> command) {
		return isPowerShellCommand(command);
	}

	private static boolean detectWindowsCmd(List<String> command) {
		return command != null && !command.isEmpty()
				&& isExecutableNamed(command.get(0), "cmd");
	}

	private static boolean detectPowerShell(List<String> command) {
		if (command == null || command.isEmpty()) {
			return false;
		}
		if (isExecutableNamed(command.get(0), "powershell", "pwsh")) {
			return true;
		}
		// Wrapper form produced by resolveLaunchCommand / manual chcp setup:
		// cmd.exe /c "chcp 65001>nul & powershell.exe …"
		// Parse the /c|/k command tail as one string — Windows processes receive the
		// whole command line as a single string, so argv ["echo","powershell"] is still
		// one statement (`echo powershell`), not a PowerShell launch.
		if (!detectWindowsCmd(command)) {
			return false;
		}
		return containsExecutableNamedInCmdTail(windowsCmdCommandTail(command), "powershell", "pwsh");
	}

	/**
	 * True when {@code token} is a path or bare name whose final path segment equals one of
	 * {@code names} (case-insensitive, optional {@code .exe} suffix).
	 */
	static boolean isExecutableNamed(String token, String... names) {
		if (token == null || token.isBlank() || names == null || names.length == 0) {
			return false;
		}
		String base = executableBaseName(token);
		if (base.isEmpty()) {
			return false;
		}
		for (String name : names) {
			if (name != null && base.equals(name.toLowerCase(Locale.ROOT))) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Reconstruct the {@code cmd.exe /c} or {@code /k} command string from argv.
	 * <p>
	 * A single tail element is returned as-is (already a full cmd fragment, possibly with
	 * {@code &}/{@code |}). Multiple elements are joined for statement parsing: bare
	 * statement separators stay unquoted so {@link #splitCmdStatements(String)} still
	 * splits, while other args use Windows argv quoting so spaced paths remain one token.
	 * Package visibility for unit tests.
	 */
	static String windowsCmdCommandTail(List<String> command) {
		// Only meaningful for cmd.exe — PowerShell's short -c (= -Command) must not
		// be treated as a cmd /c command switch.
		if (!detectWindowsCmd(command) || command.size() < 2) {
			return "";
		}
		int switchAt = indexOfCmdCommandSwitch(command);
		if (switchAt < 0 || switchAt + 1 >= command.size()) {
			return "";
		}
		List<String> tail = command.subList(switchAt + 1, command.size());
		if (tail.size() == 1) {
			String only = tail.get(0);
			return only != null ? only : "";
		}
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < tail.size(); i++) {
			String arg = tail.get(i);
			if (arg == null) {
				continue;
			}
			if (sb.length() > 0) {
				sb.append(' ');
			}
			// Keep &, |, &&, || bare — ArgvQuote would wrap them and hide statement breaks.
			if (isCmdStatementSeparator(arg)) {
				sb.append(arg);
			}
			else {
				sb.append(quoteWindowsCmdArgument(arg));
			}
		}
		return sb.toString();
	}

	/**
	 * Index of the first {@code /c} or {@code /k} switch in a {@code cmd.exe} argv, or
	 * {@code -1} when absent.
	 */
	private static int indexOfCmdCommandSwitch(List<String> command) {
		if (command == null) {
			return -1;
		}
		for (int i = 1; i < command.size(); i++) {
			if (isCmdCommandSwitch(command.get(i))) {
				return i;
			}
		}
		return -1;
	}

	/**
	 * {@code /c} or {@code /k} (any case). Slash-only — do not treat PowerShell
	 * {@code -c}/{@code -Command} as a cmd command switch. Longer switches such as
	 * {@code /d} are ignored.
	 */
	private static boolean isCmdCommandSwitch(String arg) {
		if (arg == null || arg.length() != 2 || arg.charAt(0) != '/') {
			return false;
		}
		char flag = Character.toLowerCase(arg.charAt(1));
		return flag == 'c' || flag == 'k';
	}

	private static boolean isCmdStatementSeparator(String arg) {
		return "&".equals(arg) || "|".equals(arg) || "&&".equals(arg) || "||".equals(arg);
	}

	private static boolean containsExecutableNamedInCmdTail(String cmdTail, String... names) {
		if (cmdTail == null || cmdTail.isEmpty()) {
			return false;
		}
		// Only statement-leading tokens: `echo powershell` / `dir D:\powershell` must
		// not count, while `… & powershell.exe` after cmd.exe /c must.
		for (String token : statementLeadingTokens(cmdTail)) {
			if (isExecutableNamed(token, names)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * First argv-like token of each statement in a {@code cmd.exe /c} fragment.
	 * Statements are split on unescaped {@code &} and {@code |} outside double quotes so
	 * wrapped launches such as {@code chcp 65001>nul & "C:\Program Files\…\pwsh.exe"}
	 * still expose {@code pwsh} while argument basenames are ignored. Caret escapes
	 * ({@code ^&}, {@code ^|}) stay inside the current statement — cmd interprets
	 * {@code ^} when first called. Package visibility for unit tests.
	 */
	static List<String> statementLeadingTokens(String fragment) {
		List<String> leads = new ArrayList<>();
		if (fragment == null || fragment.isEmpty()) {
			return leads;
		}
		for (String statement : splitCmdStatements(fragment)) {
			String lead = firstCmdToken(statement);
			if (lead != null && !lead.isEmpty()) {
				leads.add(lead);
			}
		}
		return leads;
	}

	/**
	 * Split a {@code cmd.exe /c}|{@code /k} fragment on statement separators.
	 * Outside double quotes, {@code &} and {@code |} start a new statement unless
	 * escaped by a preceding {@code ^}. A doubled caret ({@code ^^}) escapes the caret
	 * itself, so {@code ^^&} still separates statements.
	 */
	private static List<String> splitCmdStatements(String fragment) {
		List<String> statements = new ArrayList<>();
		StringBuilder current = new StringBuilder();
		boolean inQuotes = false;
		for (int i = 0; i < fragment.length(); i++) {
			char c = fragment.charAt(i);
			if (c == '"') {
				inQuotes = !inQuotes;
				current.append(c);
				continue;
			}
			// cmd.exe: ^ escapes the next character when the /c|/k tail is first parsed.
			if (!inQuotes && c == '^' && i + 1 < fragment.length()) {
				current.append(c);
				current.append(fragment.charAt(++i));
				continue;
			}
			if (!inQuotes && (c == '&' || c == '|')) {
				statements.add(current.toString());
				current.setLength(0);
				continue;
			}
			current.append(c);
		}
		statements.add(current.toString());
		return statements;
	}

	private static String firstCmdToken(String statement) {
		if (statement == null || statement.isBlank()) {
			return null;
		}
		StringBuilder token = new StringBuilder();
		boolean inQuotes = false;
		boolean started = false;
		for (int i = 0; i < statement.length(); i++) {
			char c = statement.charAt(i);
			if (c == '"') {
				inQuotes = !inQuotes;
				started = true;
				continue;
			}
			if (!inQuotes && (c == ' ' || c == '\t' || c == '\n' || c == '\r'
					|| c == '<' || c == '>' || c == ';')) {
				if (started) {
					break;
				}
				continue;
			}
			started = true;
			token.append(c);
		}
		return token.isEmpty() ? null : token.toString();
	}

	private static String executableBaseName(String token) {
		String trimmed = token.trim();
		if (trimmed.length() >= 2
				&& ((trimmed.charAt(0) == '"' && trimmed.charAt(trimmed.length() - 1) == '"')
				|| (trimmed.charAt(0) == '\'' && trimmed.charAt(trimmed.length() - 1) == '\''))) {
			trimmed = trimmed.substring(1, trimmed.length() - 1);
		}
		int sep = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
		String fileName = sep >= 0 ? trimmed.substring(sep + 1) : trimmed;
		String lower = fileName.toLowerCase(Locale.ROOT);
		if (lower.endsWith(".exe")) {
			lower = lower.substring(0, lower.length() - 4);
		}
		return lower;
	}

	public Long getMaxOutputBytes() {
		return maxOutputBytes;
	}

	private void deleteDirectory(Path directory) throws IOException {
		if (Files.exists(directory)) {
			try (var stream = Files.walk(directory)) {
				stream.sorted(Comparator.reverseOrder())
					.forEach(path -> {
						try {
							Files.delete(path);
						} catch (IOException e) {
							log.warn("Failed to delete: {}", path, e);
						}
					});
			}
		}
	}

	/**
	 * Persistent shell session that executes commands sequentially.
	 * <p>This is a static nested class to avoid implicit reference to the outer
	 * {@link ShellSessionManager} instance, which could cause memory leaks when
	 * sessions are stored in the static {@link #SESSION_REGISTRY}.</p>
	 */
	private static class ShellSession {
		private static final Logger log = LoggerFactory.getLogger(ShellSession.class);
		private static final String DONE_MARKER_PREFIX = "__LC_SHELL_DONE__";

		private final Path workspace;
		private final List<String> command;
		private final Map<String, String> env;
		private final long terminationTimeout;
		private final boolean isWindows;
		private final boolean isPowerShell;
		private final Charset ioCharset;
		private Process process;
		private BufferedWriter stdin;
		private BlockingQueue<OutputLine> outputQueue;
		// Cleanup must be able to stop an active command without taking the execute monitor.
		private final Object lifecycle = new Object();
		private volatile boolean closed;

		ShellSession(Path workspace, List<String> command, Map<String, String> env, long terminationTimeout) {
			this.workspace = workspace;
			this.command = command;
			this.env = env;
			this.terminationTimeout = terminationTimeout;
			this.outputQueue = new LinkedBlockingQueue<>();
			// Detect shell type from executable tokens (argv[0] and wrapped binaries),
			// not substrings in unrelated arguments — e.g. bash --rcfile /tmp/cmd-config/…
			// must remain a Unix shell for $? markers, not cmd.exe %ERRORLEVEL%.
			this.isPowerShell = isPowerShellCommand(command);
			this.isWindows = isWindowsShellCommand(command);
			this.ioCharset = processIoCharset(command);
		}

		void start() throws IOException {
			ProcessBuilder pb = new ProcessBuilder(resolveLaunchCommand());
			pb.directory(workspace.toFile());
			pb.environment().putAll(env);
			pb.environment().put("__LC_LITERAL_PERCENT__", "%");
			pb.redirectErrorStream(false); // Keep stderr separate for better error tracking

			process = pb.start();
			// Charset must match the shell: UTF-8 for PowerShell (CP65001 wrap) / Unix;
			// native ANSI/OEM for bare cmd (see processIoCharset).
			stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), ioCharset));
			// Fresh queue per process generation: reader threads of a previous
			// process may still offer their EOF markers after a restart, and those
			// stale markers must not leak into the new session's command output.
			outputQueue = new LinkedBlockingQueue<>();
			BlockingQueue<OutputLine> queue = outputQueue;
			// Capture this generation's process as well: a reader thread that
			// is only scheduled after a restart must not read the replacement
			// shell's streams into this generation's queue.
			Process currentProcess = process;
			Charset charset = ioCharset;

			// Start stdout reader thread
			new Thread(() -> {
				try (BufferedReader reader = new BufferedReader(
						new InputStreamReader(currentProcess.getInputStream(), charset))) {
					String line;
					while ((line = reader.readLine()) != null) {
						queue.offer(new OutputLine("stdout", line));
					}
				} catch (IOException e) {
					log.debug("Stdout reader terminated", e);
				} finally {
					queue.offer(new OutputLine("stdout", null)); // EOF marker
				}
			}, "shell-stdout-reader").start();

			// Start stderr reader thread
			new Thread(() -> {
				try (BufferedReader reader = new BufferedReader(
						new InputStreamReader(currentProcess.getErrorStream(), charset))) {
					String line;
					while ((line = reader.readLine()) != null) {
						queue.offer(new OutputLine("stderr", line));
					}
				} catch (IOException e) {
					log.debug("Stderr reader terminated", e);
				} finally {
					queue.offer(new OutputLine("stderr", null)); // EOF marker
				}
			}, "shell-stderr-reader").start();
		}

		/**
		 * Windows PowerShell 5.x reads redirected stdin using the process ANSI/OEM code
		 * page (often GBK). Setting {@code [Console]::InputEncoding} after start does
		 * not fix that.
		 * <p>
		 * Launch under {@code cmd.exe /d /c chcp 65001>nul & …} with
		 * {@code -NoLogo -NoProfile -Command -} so the child OEM code page is UTF-8 and
		 * the host stays non-interactive (no prompt/logo/profile noise in tool output).
		 * Bare {@code cmd.exe} is left unwrapped — interactive cmd+pipe cannot parse
		 * multibyte UTF-8 after {@code chcp 65001}; those sessions use native I/O
		 * charset instead ({@link #processIoCharset}). Callers that need a custom
		 * PowerShell profile or an already-UTF-8 PS launch should pass a preconfigured
		 * {@code shellCommand} (including {@code chcp 65001}) so this wrapper is skipped.
		 */
		private List<String> resolveLaunchCommand() {
			if (!isOsWindows()) {
				return command;
			}
			return resolveWindowsLaunchCommand(command);
		}

		private static boolean isOsWindows() {
			return System.getProperty("os.name", "").toLowerCase().contains("windows");
		}

		boolean restart() {
			return restart(false);
		}

		/**
		 * @param forceDestroy when {@code true}, skip the graceful {@code exit} wait and
		 * tear the process tree down immediately. Timeout-driven restarts must use this:
		 * a stuck foreground command will not process {@code exit}, so waiting up to
		 * {@link #terminationTimeout} leaves Bash/PowerShell runnable and can still run
		 * later statements of the timed-out line before forced teardown begins.
		 */
		boolean restart(boolean forceDestroy) {
			synchronized (lifecycle) {
				if (closed) {
					return false;
				}
				stopProcess(forceDestroy);
				try {
					start();
					return true;
				}
				catch (IOException e) {
					throw new RuntimeException("Failed to restart shell session", e);
				}
			}
		}

		void close() {
			synchronized (lifecycle) {
				closed = true;
				stopProcess(false);
				// Wake the collector even if a child inherited the shell's output pipe.
				outputQueue.offer(new OutputLine("stdout", null));
			}
		}

		private void stopProcess(boolean forceDestroy) {
			if (process == null || !process.isAlive()) {
				return;
			}

			if (forceDestroy) {
				// Timeout path: do not wait for a polite exit — the busy shell cannot
				// drain "exit" until the foreground command finishes, which is exactly
				// the window that lets remaining statements of a timed-out line run.
				destroyProcessTree(process);
			}
			else {
				try {
					stdin.write("exit\n");
					stdin.flush();
				}
				catch (IOException e) {
					log.debug("Failed to send exit command", e);
				}

				try {
					if (!process.waitFor(terminationTimeout, TimeUnit.MILLISECONDS)) {
						// On Windows, PowerShell is launched under a cmd.exe wrapper
						// (chcp 65001). Process.destroyForcibly() only terminates that
						// wrapper and leaves the busy PowerShell child running; kill the
						// whole tree so restart/cleanup cannot orphan timed-out work.
						destroyProcessTree(process);
					}
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					destroyProcessTree(process);
				}
			}

			try {
				stdin.close();
			}
			catch (IOException e) {
				log.debug("Failed to close stdin", e);
			}
		}

		/**
		 * Forcibly destroy {@code process} and all of its descendants, then wait
		 * (bounded by {@link #terminationTimeout}) for them to exit.
		 * <p>
		 * Descendants are destroyed deepest-first so intermediate parents are not
		 * removed before their children can be targeted. This matters on Windows
		 * where killing a process does not terminate its children, and where
		 * {@code TerminateProcess} is asynchronous — without an await,
		 * {@link #restart()} can return while timed-out PowerShell work is still alive.
		 * <p>
		 * On Unix the shell is {@code SIGSTOP}'d <em>before</em> descendants are
		 * killed. Leaving Bash runnable while awaiting children lets it resume the
		 * rest of a timed-out command line ({@code sleep 2; publish…}) after the
		 * prerequisite is SIGKILL'd. A stopped shell cannot reap, so children become
		 * zombies; on Linux {@link ProcessHandle#isAlive()} stays true for unreaped
		 * zombies (JDK-8284282). Only the Java-owned shell {@link Process} is awaited
		 * ({@code waitFor} reaps it). Descendant handles are not polled — under a
		 * non-reaping container PID 1 that would burn the full {@link #terminationTimeout}.
		 * <p>
		 * Exit waits use bounded {@link ProcessHandle#isAlive()} polling — never
		 * {@link ProcessHandle#onExit()}. On JDK 17, {@code onExit()} installs a
		 * process-reaper thread that keeps polling after {@code Future.get} times out;
		 * unreaped zombies then exhaust native threads across repeated timeouts.
		 * <p>
		 * When {@link ProcessHandle#descendants()} fails or anything in the tree is
		 * still alive afterward, fall back to {@code taskkill /F /T} on Windows so a
		 * busy PowerShell child under the {@code cmd.exe} chcp wrapper is not orphaned.
		 */
		private void destroyProcessTree(Process process) {
			boolean windows = isOsWindows();
			long pid = process.pid();
			if (windows) {
				taskkillProcessTree(pid);
			}
			else {
				// Freeze before killing children so the shell cannot continue the
				// timed-out command between descendant SIGKILL and shell destroy.
				suspendProcess(pid);
			}
			List<ProcessHandle> descendants = List.of();

			try {
				descendants = process.toHandle().descendants().toList();

				for (int i = descendants.size() - 1; i >= 0; i--) {
					try {
						descendants.get(i).destroyForcibly();
					}
					catch (Exception e) {
						log.debug("Failed to destroy descendant process {}", descendants.get(i).pid(), e);
					}
				}
			}
			catch (Exception e) {
				log.debug("Failed to enumerate process descendants", e);
			}

			long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(terminationTimeout, 1L));

			process.destroyForcibly();
			// Windows: await the tree (TerminateProcess is async; taskkill may race).
			// Unix: await only the shell Process — see class javadoc above.
			awaitProcessExit(process, windows ? descendants : List.of(), deadlineNanos);
		}

		/**
		 * Best-effort {@code SIGSTOP} so a timed-out Unix shell cannot execute
		 * remaining statements while its children are being torn down.
		 * <p>
		 * {@link InterruptedException} from {@code waitFor} clears the interrupt flag;
		 * restore it and destroy the helper so cancellation from
		 * {@link #stopProcess()} is not silently consumed.
		 */
		private void suspendProcess(long pid) {
			Process kill = null;
			try {
				kill = new ProcessBuilder("kill", "-STOP", Long.toString(pid))
						.redirectErrorStream(true)
						.redirectOutput(ProcessBuilder.Redirect.DISCARD)
						.start();
				if (!kill.waitFor(Math.max(terminationTimeout, 1L), TimeUnit.MILLISECONDS)) {
					kill.destroyForcibly();
					log.debug("kill -STOP for pid {} did not finish within {} ms", pid, terminationTimeout);
				}
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				if (kill != null) {
					kill.destroyForcibly();
				}
				log.debug("kill -STOP for pid {} interrupted", pid);
			}
			catch (Exception e) {
				log.debug("kill -STOP failed for pid {}", pid, e);
			}
		}

		private void awaitProcessExit(Process process, List<ProcessHandle> descendants, long deadlineNanos) {
			try {
				long remaining = remainingMillis(deadlineNanos);
				if (remaining > 0 && process.isAlive()
						&& !process.waitFor(remaining, TimeUnit.MILLISECONDS)) {
					log.debug("Shell process did not exit within {} ms after forced destroy",
							terminationTimeout);
				}
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return;
			}

			awaitHandlesExit(descendants, deadlineNanos);
		}

		/**
		 * Bounded poll of {@link ProcessHandle#isAlive()}. Prefer this over
		 * {@link ProcessHandle#onExit()}, whose JDK 17 reaper threads are not cancelled
		 * when {@code get(timeout)} times out.
		 */
		private void awaitHandlesExit(List<ProcessHandle> handles, long deadlineNanos) {
			for (ProcessHandle ph : handles) {
				if (Thread.currentThread().isInterrupted()) {
					return;
				}
				try {
					while (ph.isAlive()) {
						long remaining = remainingMillis(deadlineNanos);
						if (remaining <= 0) {
							log.debug("Descendant process {} still alive after destroy wait", ph.pid());
							break;
						}
						Thread.sleep(Math.min(50L, remaining));
					}
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return;
				}
				catch (Exception e) {
					log.debug("Descendant process {} did not confirm exit after destroy", ph.pid(), e);
				}
			}
		}

		private static boolean anyHandleAlive(List<ProcessHandle> handles) {
			for (ProcessHandle ph : handles) {
				try {
					if (ph.isAlive()) {
						return true;
					}
				}
				catch (Exception ignored) {
					// treat as not confirmably alive
				}
			}
			return false;
		}

		/**
		 * Windows {@code taskkill /F /T} terminates the pid and its entire child tree.
		 * Used when {@link ProcessHandle} enumeration/destroy is incomplete.
		 * <p>
		 * {@link InterruptedException} from {@code waitFor} clears the interrupt flag;
		 * restore it and destroy the helper so cancellation from
		 * {@link #stopProcess()} / {@link #awaitProcessExit} is not silently consumed.
		 */
		private void taskkillProcessTree(long pid) {
			Process taskkill = null;
			try {
				taskkill = new ProcessBuilder(
						"taskkill.exe", "/F", "/T", "/PID", Long.toString(pid))
						.redirectErrorStream(true)
						.redirectOutput(ProcessBuilder.Redirect.DISCARD)
						.start();
				if (!taskkill.waitFor(Math.max(terminationTimeout, 1L), TimeUnit.MILLISECONDS)) {
					taskkill.destroyForcibly();
					log.debug("taskkill /T for pid {} did not finish within {} ms", pid, terminationTimeout);
				}
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				if (taskkill != null) {
					taskkill.destroyForcibly();
				}
				log.debug("taskkill /T for pid {} interrupted", pid);
			}
			catch (Exception e) {
				log.debug("taskkill /T failed for pid {}", pid, e);
			}
		}

		private static long remainingMillis(long deadlineNanos) {
			return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
		}

		synchronized CommandResult execute(String command, long timeoutMs, int maxOutputLines, Long maxOutputBytes) {
			if (closed || process == null || !process.isAlive()) {
				throw new IllegalStateException("Shell session is not running");
			}

			String marker = DONE_MARKER_PREFIX + UUID.randomUUID().toString().replace("-", "");
			long deadline = System.currentTimeMillis() + timeoutMs;

			try {
				// Clear output queue
				outputQueue.clear();

				// Send command
				stdin.write(command);
				if (!command.endsWith("\n")) {
					stdin.write("\n");
				}

				// Send marker command based on shell type
				if (isPowerShell) {
					// PowerShell only sets $LASTEXITCODE for native programs and scripts. Capture
					// $? first so successful cmdlets still produce a numeric completion status,
					// while preserving the native exit code when one is available.
					stdin.write(String.format(
							"$__lcSucceeded = $?; $__lcNativeExit = $LASTEXITCODE; "
									+ "if ($__lcSucceeded) { $__lcExitCode = 0 } "
									+ "elseif ($null -ne $__lcNativeExit) { $__lcExitCode = $__lcNativeExit } "
									+ "else { $__lcExitCode = 1 }; "
									+ "Write-Output \"%s $__lcExitCode\"\n",
							marker));
				} else if (isWindows) {
					// Windows cmd.exe: use ERRORLEVEL
					stdin.write(String.format("echo %s %%ERRORLEVEL%%\n", marker));
				} else {
					// Unix/Linux: use $? for exit code
					stdin.write(String.format("printf '%s %%s\\n' $?\n", marker));
				}
				stdin.flush();

				// Collect output
				return collectOutput(marker, deadline, maxOutputLines, maxOutputBytes);

			} catch (IOException e) {
				throw new RuntimeException("Failed to execute command", e);
			}
		}

		private CommandResult collectOutput(String marker, long deadline, int maxOutputLines, Long maxOutputBytes) {
			OutputCollector collector = new OutputCollector(maxOutputLines, maxOutputBytes);
			Integer exitCode = null;
			boolean timedOut = false;
			boolean sessionRestarted = false;
			// Redirecting stdout can close the pipe while the command is still running.
			// Wait for the shell itself to exit or for the original command deadline.
			boolean stdoutEnded = false;
			boolean stderrEnded = false;

			while (true) {
				if (closed) {
					exitCode = -1;
					break;
				}
				if (stdoutEnded && !process.isAlive()) {
					exitCode = process.exitValue();
					drainRemaining(outputQueue, collector, stderrEnded);
					sessionRestarted = restart(false);
					break;
				}

				long remaining = deadline - System.currentTimeMillis();
				if (remaining <= 0) {
					timedOut = true;
					log.warn("Command timed out, restarting session");
					// Force-destroy: graceful exit wait would leave the shell runnable
					// for up to terminationTimeout and can still execute remaining
					// statements of the timed-out command line.
					sessionRestarted = restart(true);
					break;
				}

				try {
					// Poll in short slices once stdout has ended so shell exit
					// is noticed promptly even when no stderr is produced.
					OutputLine outputLine = outputQueue.poll(
							stdoutEnded ? Math.min(remaining, 50) : remaining, TimeUnit.MILLISECONDS);
					if (outputLine == null) {
						continue;
					}

					if (outputLine.content == null) {
						if ("stdout".equals(outputLine.source)) {
							stdoutEnded = true;
						}
						else if ("stderr".equals(outputLine.source)) {
							stderrEnded = true;
						}
						continue;
					}

					String line = outputLine.content;
					boolean completed = false;

					// Detect the completion marker (only in stdout). The marker is emitted by a
					// follow-up echo command, so it usually arrives on its own line. But when the
					// command's output has no trailing newline (e.g. `cat` of a file without a final
					// newline, or `printf` without `\n`), the line reader merges that trailing output
					// and the marker into a single line, so we look for the marker anywhere in the
					// line and preserve any real output that precedes it.
					//
					// We only treat the line as completion when the text following the marker parses
					// as the expected exit-status integer. A command that reads from stdin (e.g.
					// `cat`, `read`, `head -n1`) can consume and echo the injected marker command
					// itself before it ever runs; that echoed line contains the marker substring but
					// no valid trailing exit code, so it must NOT be treated as completion (otherwise
					// the command would be falsely reported as a successful run while still owning the
					// session). See #4740.
					if ("stdout".equals(outputLine.source)) {
						int markerIndex = line.indexOf(marker);
						if (markerIndex >= 0) {
							Integer parsedExitCode = parseExitCode(line.substring(markerIndex + marker.length()));
							if (parsedExitCode != null) {
								exitCode = parsedExitCode;
								// Keep any real output that was merged onto the marker line.
								line = line.substring(0, markerIndex);
								completed = true;
							}
						}
					}

					if (completed && line.isEmpty()) {
						break;
					}
					collector.add(outputLine.source, line);
					if (completed) {
						break;
					}

				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					break;
				}
			}

			return new CommandResult(collector.output(), exitCode, timedOut,
					collector.truncatedByLines, collector.truncatedByBytes,
					collector.totalLines, collector.totalBytes, sessionRestarted);
		}

		/**
		 * After the shell process has exited, briefly drain lines its reader
		 * threads may still be enqueueing (stderr diagnostics written just
		 * before exit), stopping at the stderr EOF marker or when the queue
		 * stays empty.
		 */
		private void drainRemaining(BlockingQueue<OutputLine> queue, OutputCollector collector,
				boolean stderrEnded) {
			if (stderrEnded) {
				return;
			}
			long drainDeadline = System.currentTimeMillis() + 1000;
			try {
				OutputLine line = queue.poll(200, TimeUnit.MILLISECONDS);
				while (line != null) {
					if (line.content == null) {
						if ("stderr".equals(line.source)) {
							return;
						}
					}
					else {
						collector.add(line.source, line.content);
					}
					long remaining = drainDeadline - System.currentTimeMillis();
					if (remaining <= 0) {
						return;
					}
					line = queue.poll(Math.min(remaining, 100), TimeUnit.MILLISECONDS);
				}
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}

		/**
		 * Parse the exit status that the completion marker echoes after it (e.g. the {@code 0}
		 * in {@code <marker> 0}). Returns {@code null} when the text is empty or its first token
		 * is not an integer, which signals that this occurrence of the marker is not a genuine
		 * completion line (for example the marker command echoed back by a stdin-reading command).
		 */
		private Integer parseExitCode(String afterMarker) {
			String trimmed = afterMarker.trim();
			if (trimmed.isEmpty()) {
				return null;
			}
			try {
				return Integer.parseInt(trimmed.split("\\s+")[0]);
			} catch (NumberFormatException e) {
				return null;
			}
		}
	}

	/**
	 * Accumulates command output lines with the line/byte truncation limits.
	 */
	private static class OutputCollector {
		private final int maxOutputLines;
		private final Long maxOutputBytes;
		private final List<String> lines = new ArrayList<>();
		private int totalLines;
		private long totalBytes;
		private boolean truncatedByLines;
		private boolean truncatedByBytes;

		OutputCollector(int maxOutputLines, Long maxOutputBytes) {
			this.maxOutputLines = maxOutputLines;
			this.maxOutputBytes = maxOutputBytes;
		}

		void add(String source, String line) {
			totalLines++;
			// Format line with stderr label if needed
			String formattedLine = "stderr".equals(source) ? "[stderr] " + line : line;
			// Match UTF-8 process I/O: default charset under-counts CJK (e.g. windows-1252).
			totalBytes += formattedLine.getBytes(StandardCharsets.UTF_8).length + 1; // +1 for newline
			if (totalLines <= maxOutputLines) {
				if (maxOutputBytes == null || totalBytes <= maxOutputBytes) {
					lines.add(formattedLine);
				}
				else {
					truncatedByBytes = true;
				}
			}
			else {
				truncatedByLines = true;
			}
		}

		String output() {
			return String.join("\n", lines);
		}
	}

	/**
	 * Output line with source (stdout/stderr).
	 */
	private static class OutputLine {
		final String source;
		final String content;

		OutputLine(String source, String content) {
			this.source = source;
			this.content = content;
		}
	}

	/**
	 * Result of command execution.
	 */
	public static class CommandResult {
		private final String output;
		private final Integer exitCode;
		private final boolean timedOut;
		private final boolean truncatedByLines;
		private final boolean truncatedByBytes;
		private final int totalLines;
		private final long totalBytes;
		private final Map<String, List<String>> redactionMatches;
		private final boolean sessionRestarted;

		public CommandResult(String output, Integer exitCode, boolean timedOut,
					  boolean truncatedByLines, boolean truncatedByBytes,
					  int totalLines, long totalBytes) {
			this(output, exitCode, timedOut, truncatedByLines, truncatedByBytes,
				 totalLines, totalBytes, new HashMap<>(), false);
		}

		public CommandResult(String output, Integer exitCode, boolean timedOut,
					  boolean truncatedByLines, boolean truncatedByBytes,
					  int totalLines, long totalBytes, boolean sessionRestarted) {
			this(output, exitCode, timedOut, truncatedByLines, truncatedByBytes,
				 totalLines, totalBytes, new HashMap<>(), sessionRestarted);
		}

		public CommandResult(String output, Integer exitCode, boolean timedOut,
					  boolean truncatedByLines, boolean truncatedByBytes,
					  int totalLines, long totalBytes, Map<String, List<String>> redactionMatches) {
			this(output, exitCode, timedOut, truncatedByLines, truncatedByBytes,
				 totalLines, totalBytes, redactionMatches, false);
		}

		public CommandResult(String output, Integer exitCode, boolean timedOut,
					  boolean truncatedByLines, boolean truncatedByBytes,
					  int totalLines, long totalBytes, Map<String, List<String>> redactionMatches,
					  boolean sessionRestarted) {
			this.output = output;
			this.exitCode = exitCode;
			this.timedOut = timedOut;
			this.truncatedByLines = truncatedByLines;
			this.truncatedByBytes = truncatedByBytes;
			this.totalLines = totalLines;
			this.totalBytes = totalBytes;
			this.redactionMatches = new HashMap<>(redactionMatches);
			this.sessionRestarted = sessionRestarted;
		}

		public String getOutput() { return output; }
		public Integer getExitCode() { return exitCode; }
		public boolean isTimedOut() { return timedOut; }
		/**
		 * Whether the shell session was restarted while running this command, so
		 * shell state (working directory, environment variables) was reset. This
		 * happens when the command ends the shell itself (e.g. `exit`) or times out.
		 */
		public boolean isSessionRestarted() { return sessionRestarted; }
		public boolean isTruncatedByLines() { return truncatedByLines; }
		public boolean isTruncatedByBytes() { return truncatedByBytes; }
		public int getTotalLines() { return totalLines; }
		public long getTotalBytes() { return totalBytes; }
		public Map<String, List<String>> getRedactionMatches() { return new HashMap<>(redactionMatches); }

		public boolean isSuccess() {
			return !timedOut && (exitCode == null || exitCode == 0);
		}
	}

	/**
	 * Result of redaction operation with match information.
	 */
	public static class RedactionResult {
		private final String redactedContent;
		private final List<String> matches;

		public RedactionResult(String redactedContent, List<String> matches) {
			this.redactedContent = redactedContent;
			this.matches = new ArrayList<>(matches);
		}

		public String getRedactedContent() { return redactedContent; }
		public List<String> getMatches() { return new ArrayList<>(matches); }
	}

	/**
	 * Redaction rule for sanitizing command output.
	 */
	public interface RedactionRule {
		/**
		 * Apply redaction to content and return redacted content with matches.
		 */
		RedactionResult applyWithMatches(String content);

		/**
		 * Get the PII type this rule detects.
		 */
		String getPiiType();
	}

	/**
	 * Simple pattern-based redaction rule.
	 */
	public static class PatternRedactionRule implements RedactionRule {
		private final Pattern pattern;
		private final String replacement;
		private final String piiType;

		public PatternRedactionRule(String pattern, String replacement, String piiType) {
			this.pattern = Pattern.compile(pattern);
			this.replacement = replacement;
			this.piiType = piiType;
		}

		@Override
		public RedactionResult applyWithMatches(String content) {
			List<String> matches = new ArrayList<>();
			java.util.regex.Matcher matcher = pattern.matcher(content);

			while (matcher.find()) {
				matches.add(matcher.group());
			}

			String redacted = matcher.replaceAll(replacement);
			return new RedactionResult(redacted, matches);
		}

		@Override
		public String getPiiType() {
			return piiType;
		}
	}

	public static class Builder {
		private Path workspaceRoot;
		private final List<String> startupCommands = new ArrayList<>();
		private final List<String> shutdownCommands = new ArrayList<>();
		private long commandTimeout = 30000; // 30 seconds
		private long startupTimeout = 10000; // 10 seconds
		private long terminationTimeout = 5000; // 5 seconds
		private int maxOutputLines = 1000;
		private Long maxOutputBytes = null;
		private List<String> shellCommand = getDefaultShellCommand();
		private final Map<String, String> environment = new HashMap<>();
		private final List<RedactionRule> redactionRules = new ArrayList<>();

		/**
		 * Get default shell command based on the operating system.
		 */
		private static List<String> getDefaultShellCommand() {
			String os = System.getProperty("os.name").toLowerCase();

			if (os.contains("windows")) {
				// Windows: use PowerShell for better compatibility and features
				return Arrays.asList("powershell.exe");
			} else if (os.contains("mac")) {
				// macOS: prefer zsh (default since Catalina), fallback to bash, then sh
				if (new File("/bin/zsh").exists()) {
					return Arrays.asList("/bin/zsh");
				} else if (new File("/bin/bash").exists()) {
					return Arrays.asList("/bin/bash");
				} else {
					return Arrays.asList("/bin/sh");
				}
			} else {
				// Linux and other Unix-like systems: prefer bash, fallback to sh
				if (new File("/bin/bash").exists()) {
					return Arrays.asList("/bin/bash");
				} else {
					return Arrays.asList("/bin/sh");
				}
			}
		}

		public Builder workspaceRoot(String path) {
			this.workspaceRoot = Path.of(path);
			return this;
		}

		public Builder workspaceRoot(Path path) {
			this.workspaceRoot = path;
			return this;
		}

		public Builder addStartupCommand(String command) {
			this.startupCommands.add(command);
			return this;
		}

		public Builder addShutdownCommand(String command) {
			this.shutdownCommands.add(command);
			return this;
		}

		public Builder setStartupCommand(List<String> commands) {
			this.startupCommands.addAll(commands);
			return this;
		}

		public Builder setShutdownCommand(List<String> commands) {
			this.shutdownCommands.addAll(commands);
			return this;
		}

		public Builder commandTimeout(long millis) {
			this.commandTimeout = millis;
			return this;
		}

		public Builder startupTimeout(long millis) {
			this.startupTimeout = millis;
			return this;
		}

		public Builder terminationTimeout(long millis) {
			this.terminationTimeout = millis;
			return this;
		}

		public Builder maxOutputLines(int lines) {
			this.maxOutputLines = lines;
			return this;
		}

		public Builder maxOutputBytes(long bytes) {
			this.maxOutputBytes = bytes;
			return this;
		}

		/**
		 * Override the shell executable argv (default: {@code powershell.exe} on Windows,
		 * {@code /bin/bash} elsewhere).
		 * <p>
		 * On Windows, bare PowerShell launches are wrapped as
		 * {@code cmd.exe /d /c chcp 65001>nul & … -NoLogo -NoProfile -Command -} so
		 * redirected stdin matches UTF-8 process I/O. Custom {@code cmd.exe} sessions are
		 * not chcp-wrapped (interactive cmd+pipe mishandles multibyte UTF-8 after
		 * {@code chcp 65001}); they use the Windows native/ANSI charset for process I/O
		 * instead. Pass a PowerShell command that already runs statement-leading
		 * {@code chcp 65001} (not a path substring) to skip the PS wrapper — for example
		 * when you need a custom profile or host mode.
		 */
		public Builder shellCommand(List<String> command) {
			this.shellCommand = new ArrayList<>(command);
			return this;
		}

		public Builder environment(Map<String, String> env) {
			this.environment.putAll(env);
			return this;
		}

		public Builder addRedactionRule(RedactionRule rule) {
			this.redactionRules.add(rule);
			return this;
		}

		public ShellSessionManager build() {
			return new ShellSessionManager(this);
		}
	}
}
