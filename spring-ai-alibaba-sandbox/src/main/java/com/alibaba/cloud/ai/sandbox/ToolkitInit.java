/*
 * Copyright 2024-2026 the original author or authors.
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

package com.alibaba.cloud.ai.sandbox;

import com.alibaba.cloud.ai.sandbox.tools.base.SaaBasePythonRunner;
import com.alibaba.cloud.ai.sandbox.tools.base.SaaBaseShellRunner;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserBackNavigator;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserClicker;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserCloser;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserConsoleMessagesRetriever;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserDialogHandler;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserDragger;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserFileUploader;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserForwardNavigator;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserHoverer;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserKeyPresser;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserNavigator;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserNetworkRequestsRetriever;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserOptionSelector;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserPdfSaver;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserScreenshotTaker;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserSnapshotTaker;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserTabCloser;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserTabCreator;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserTabLister;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserTabSelector;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserTyper;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserWaiter;
import com.alibaba.cloud.ai.sandbox.tools.browser.SaaBrowserWindowResizer;
import com.alibaba.cloud.ai.sandbox.tools.fs.SaaFsAllowedDirectoriesLister;
import com.alibaba.cloud.ai.sandbox.tools.fs.SaaFsDirectoryCreator;
import com.alibaba.cloud.ai.sandbox.tools.fs.SaaFsDirectoryLister;
import com.alibaba.cloud.ai.sandbox.tools.fs.SaaFsFileEditor;
import com.alibaba.cloud.ai.sandbox.tools.fs.SaaFsFileInfoRetriever;
import com.alibaba.cloud.ai.sandbox.tools.fs.SaaFsFileMover;
import com.alibaba.cloud.ai.sandbox.tools.fs.SaaFsFileReader;
import com.alibaba.cloud.ai.sandbox.tools.fs.SaaFsFileSearcher;
import com.alibaba.cloud.ai.sandbox.tools.fs.SaaFsFileWriter;
import com.alibaba.cloud.ai.sandbox.tools.fs.SaaFsMultiFileReader;
import com.alibaba.cloud.ai.sandbox.tools.fs.SaaFsTreeBuilder;
import com.alibaba.cloud.ai.sandbox.spi.McpSandboxTools;
import com.alibaba.cloud.ai.sandbox.spi.SandboxSession;
import com.alibaba.cloud.ai.sandbox.tools.mcp.SaaMCPTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Creates Spring AI tool callbacks backed by a {@link SandboxSession}.
 *
 * <p>Each factory builds one callback for the model-visible tool listed in
 * {@link com.alibaba.cloud.ai.sandbox.spi.SandboxToolDefinitions}. The session provides the
 * execution backend; callbacks never reference a concrete sandbox runtime.
 */
public class ToolkitInit {

	public static Logger logger = LoggerFactory.getLogger(ToolkitInit.class);

	public static List<ToolCallback> getAllTools(SandboxSession session) {
		return List.of(
				RunPythonCodeTool(session),
				RunShellCommandTool(session),
				ReadFileTool(session),
				ReadMultipleFilesTool(session),
				WriteFileTool(session),
				EditFileTool(session),
				CreateDirectoryTool(session),
				ListDirectoryTool(session),
				DirectoryTreeTool(session),
				MoveFileTool(session),
				SearchFilesTool(session),
				GetFileInfoTool(session),
				ListAllowedDirectoriesTool(session),
				BrowserNavigateTool(session),
				BrowserClickTool(session),
				BrowserTypeTool(session),
				BrowserTakeScreenshotTool(session),
				BrowserSnapshotTool(session),
				BrowserTabNewTool(session),
				BrowserTabSelectTool(session),
				BrowserTabCloseTool(session),
				BrowserWaitForTool(session),
				BrowserResizeTool(session),
				BrowserCloseTool(session),
				BrowserConsoleMessagesTool(session),
				BrowserHandleDialogTool(session),
				BrowserFileUploadTool(session),
				BrowserPressKeyTool(session),
				BrowserNavigateBackTool(session),
				BrowserNavigateForwardTool(session),
				BrowserNetworkRequestsTool(session),
				BrowserPdfSaveTool(session),
				BrowserDragTool(session),
				BrowserHoverTool(session),
				BrowserSelectOptionTool(session),
				BrowserTabListTool(session)
		);
	}

	public static ToolCallback RunPythonCodeTool(SandboxSession session) {
		SaaBasePythonRunner saaBasePythonRunner = new SaaBasePythonRunner();
		saaBasePythonRunner.setSession(session);
		return saaBasePythonRunner.buildTool();
	}

	public static ToolCallback RunShellCommandTool(SandboxSession session) {
		SaaBaseShellRunner saaBaseShellRunner = new SaaBaseShellRunner();
		saaBaseShellRunner.setSession(session);
		return saaBaseShellRunner.buildTool();
	}

	public static ToolCallback BrowserNavigateTool(SandboxSession session) {
		SaaBrowserNavigator saaBrowserNavigator = new SaaBrowserNavigator();
		saaBrowserNavigator.setSession(session);
		return saaBrowserNavigator.buildTool();
	}

	public static ToolCallback BrowserClickTool(SandboxSession session) {
		SaaBrowserClicker saaBrowserClicker = new SaaBrowserClicker();
		saaBrowserClicker.setSession(session);
		return saaBrowserClicker.buildTool();
	}

	public static ToolCallback BrowserTypeTool(SandboxSession session) {
		SaaBrowserTyper saaBrowserTyper = new SaaBrowserTyper();
		saaBrowserTyper.setSession(session);
		return saaBrowserTyper.buildTool();
	}

	public static ToolCallback BrowserSnapshotTool(SandboxSession session) {
		SaaBrowserSnapshotTaker saaBrowserSnapshotTaker = new SaaBrowserSnapshotTaker();
		saaBrowserSnapshotTaker.setSession(session);
		return saaBrowserSnapshotTaker.buildTool();
	}

	public static ToolCallback BrowserTakeScreenshotTool(SandboxSession session) {
		SaaBrowserScreenshotTaker saaBrowserScreenshotTaker = new SaaBrowserScreenshotTaker();
		saaBrowserScreenshotTaker.setSession(session);
		return saaBrowserScreenshotTaker.buildTool();
	}

	public static ToolCallback BrowserCloseTool(SandboxSession session) {
		SaaBrowserCloser saaBrowserCloser = new SaaBrowserCloser();
		saaBrowserCloser.setSession(session);
		return saaBrowserCloser.buildTool();
	}

	public static ToolCallback BrowserHoverTool(SandboxSession session) {
		SaaBrowserHoverer saaBrowserHoverer = new SaaBrowserHoverer();
		saaBrowserHoverer.setSession(session);
		return saaBrowserHoverer.buildTool();
	}

	public static ToolCallback BrowserDragTool(SandboxSession session) {
		SaaBrowserDragger saaBrowserDragger = new SaaBrowserDragger();
		saaBrowserDragger.setSession(session);
		return saaBrowserDragger.buildTool();
	}

	public static ToolCallback BrowserConsoleMessagesTool(SandboxSession session) {
		SaaBrowserConsoleMessagesRetriever saaBrowserConsoleMessagesRetriever = new SaaBrowserConsoleMessagesRetriever();
		saaBrowserConsoleMessagesRetriever.setSession(session);
		return saaBrowserConsoleMessagesRetriever.buildTool();
	}

	public static ToolCallback BrowserFileUploadTool(SandboxSession session) {
		SaaBrowserFileUploader saaBrowserFileUploader = new SaaBrowserFileUploader();
		saaBrowserFileUploader.setSession(session);
		return saaBrowserFileUploader.buildTool();
	}

	public static ToolCallback BrowserHandleDialogTool(SandboxSession session) {
		SaaBrowserDialogHandler saaBrowserDialogHandler = new SaaBrowserDialogHandler();
		saaBrowserDialogHandler.setSession(session);
		return saaBrowserDialogHandler.buildTool();
	}

	public static ToolCallback BrowserNavigateBackTool(SandboxSession session) {
		SaaBrowserBackNavigator saaBrowserBackNavigator = new SaaBrowserBackNavigator();
		saaBrowserBackNavigator.setSession(session);
		return saaBrowserBackNavigator.buildTool();
	}

	public static ToolCallback BrowserNavigateForwardTool(SandboxSession session) {
		SaaBrowserForwardNavigator saaBrowserForwardNavigator = new SaaBrowserForwardNavigator();
		saaBrowserForwardNavigator.setSession(session);
		return saaBrowserForwardNavigator.buildTool();
	}

	public static ToolCallback BrowserNetworkRequestsTool(SandboxSession session) {
		SaaBrowserNetworkRequestsRetriever saaBrowserNetworkRequestsRetriever = new SaaBrowserNetworkRequestsRetriever();
		saaBrowserNetworkRequestsRetriever.setSession(session);
		return saaBrowserNetworkRequestsRetriever.buildTool();
	}

	public static ToolCallback BrowserPdfSaveTool(SandboxSession session) {
		SaaBrowserPdfSaver saaBrowserPdfSaver = new SaaBrowserPdfSaver();
		saaBrowserPdfSaver.setSession(session);
		return saaBrowserPdfSaver.buildTool();
	}

	public static ToolCallback BrowserPressKeyTool(SandboxSession session) {
		SaaBrowserKeyPresser saaBrowserKeyPresser = new SaaBrowserKeyPresser();
		saaBrowserKeyPresser.setSession(session);
		return saaBrowserKeyPresser.buildTool();
	}

	public static ToolCallback BrowserResizeTool(SandboxSession session) {
		SaaBrowserWindowResizer saaBrowserWindowResizer = new SaaBrowserWindowResizer();
		saaBrowserWindowResizer.setSession(session);
		return saaBrowserWindowResizer.buildTool();
	}

	public static ToolCallback BrowserSelectOptionTool(SandboxSession session) {
		SaaBrowserOptionSelector saaBrowserOptionSelector = new SaaBrowserOptionSelector();
		saaBrowserOptionSelector.setSession(session);
		return saaBrowserOptionSelector.buildTool();
	}

	public static ToolCallback BrowserTabCloseTool(SandboxSession session) {
		SaaBrowserTabCloser saaBrowserTabCloser = new SaaBrowserTabCloser();
		saaBrowserTabCloser.setSession(session);
		return saaBrowserTabCloser.buildTool();
	}

	public static ToolCallback BrowserTabListTool(SandboxSession session) {
		SaaBrowserTabLister saaBrowserTabLister = new SaaBrowserTabLister();
		saaBrowserTabLister.setSession(session);
		return saaBrowserTabLister.buildTool();
	}

	public static ToolCallback BrowserTabNewTool(SandboxSession session) {
		SaaBrowserTabCreator saaBrowserTabCreator = new SaaBrowserTabCreator();
		saaBrowserTabCreator.setSession(session);
		return saaBrowserTabCreator.buildTool();
	}

	public static ToolCallback BrowserTabSelectTool(SandboxSession session) {
		SaaBrowserTabSelector saaBrowserTabSelector = new SaaBrowserTabSelector();
		saaBrowserTabSelector.setSession(session);
		return saaBrowserTabSelector.buildTool();
	}

	public static ToolCallback BrowserWaitForTool(SandboxSession session) {
		SaaBrowserWaiter saaBrowserWaiter = new SaaBrowserWaiter();
		saaBrowserWaiter.setSession(session);
		return saaBrowserWaiter.buildTool();
	}

	public static ToolCallback ReadFileTool(SandboxSession session) {
		SaaFsFileReader saaFsFileReader = new SaaFsFileReader();
		saaFsFileReader.setSession(session);
		return saaFsFileReader.buildTool();
	}

	public static ToolCallback WriteFileTool(SandboxSession session) {
		SaaFsFileWriter saaFsFileWriter = new SaaFsFileWriter();
		saaFsFileWriter.setSession(session);
		return saaFsFileWriter.buildTool();
	}

	public static ToolCallback ListDirectoryTool(SandboxSession session) {
		SaaFsDirectoryLister saaFsDirectoryLister = new SaaFsDirectoryLister();
		saaFsDirectoryLister.setSession(session);
		return saaFsDirectoryLister.buildTool();
	}

	public static ToolCallback CreateDirectoryTool(SandboxSession session) {
		SaaFsDirectoryCreator saaFsDirectoryCreator = new SaaFsDirectoryCreator();
		saaFsDirectoryCreator.setSession(session);
		return saaFsDirectoryCreator.buildTool();
	}

	public static ToolCallback DirectoryTreeTool(SandboxSession session) {
		SaaFsTreeBuilder saaFsTreeBuilder = new SaaFsTreeBuilder();
		saaFsTreeBuilder.setSession(session);
		return saaFsTreeBuilder.buildTool();
	}

	public static ToolCallback EditFileTool(SandboxSession session) {
		SaaFsFileEditor saaFsFileEditor = new SaaFsFileEditor();
		saaFsFileEditor.setSession(session);
		return saaFsFileEditor.buildTool();
	}

	public static ToolCallback GetFileInfoTool(SandboxSession session) {
		SaaFsFileInfoRetriever saaFsFileInfoRetriever = new SaaFsFileInfoRetriever();
		saaFsFileInfoRetriever.setSession(session);
		return saaFsFileInfoRetriever.buildTool();
	}

	public static ToolCallback ListAllowedDirectoriesTool(SandboxSession session) {
		SaaFsAllowedDirectoriesLister saaFsAllowedDirectoriesLister = new SaaFsAllowedDirectoriesLister();
		saaFsAllowedDirectoriesLister.setSession(session);
		return saaFsAllowedDirectoriesLister.buildTool();
	}

	public static ToolCallback MoveFileTool(SandboxSession session) {
		SaaFsFileMover saaFsFileMover = new SaaFsFileMover();
		saaFsFileMover.setSession(session);
		return saaFsFileMover.buildTool();
	}

	public static ToolCallback ReadMultipleFilesTool(SandboxSession session) {
		SaaFsMultiFileReader saaFsMultiFileReader = new SaaFsMultiFileReader();
		saaFsMultiFileReader.setSession(session);
		return saaFsMultiFileReader.buildTool();
	}

	public static ToolCallback SearchFilesTool(SandboxSession session) {
		SaaFsFileSearcher saaFsFileSearcher = new SaaFsFileSearcher();
		saaFsFileSearcher.setSession(session);
		return saaFsFileSearcher.buildTool();
	}

	// MCP tools

	/**
	 * Create Spring AI callbacks for MCP tools hosted inside the sandbox session.
	 * @param session sandbox session
	 * @param serverConfigs MCP server configuration containing an {@code mcpServers} entry
	 * @return tool callbacks bound to the session
	 */
	public static List<ToolCallback> getMcpTools(SandboxSession session, Map<String, Object> serverConfigs) {
		return getMcpTools(session, serverConfigs, Set.of(), Set.of());
	}

	/**
	 * Create Spring AI callbacks for whitelisted MCP tools hosted inside the sandbox session.
	 * @param session sandbox session
	 * @param serverConfigs MCP server configuration
	 * @param whitelist allowed tool names; empty means all
	 * @param blacklist denied tool names
	 * @return tool callbacks bound to the session
	 */
	public static List<ToolCallback> getMcpTools(SandboxSession session, Map<String, Object> serverConfigs,
			Set<String> whitelist, Set<String> blacklist) {
		return McpSandboxTools.create(session, serverConfigs, whitelist, blacklist)
			.stream()
			.map(SaaMCPTool::buildTool)
			.map(callback -> (ToolCallback) callback)
			.toList();
	}

}
