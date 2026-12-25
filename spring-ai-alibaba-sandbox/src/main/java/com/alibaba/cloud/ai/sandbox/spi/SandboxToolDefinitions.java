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

package com.alibaba.cloud.ai.sandbox.spi;

import java.util.List;

/**
 * Built-in sandbox tool definitions: model-visible name, sandbox wire name, description,
 * and JSON Schema.
 *
 * <p>Definitions are captured from the AgentScope Runtime 1.0.2 sandbox tools so that tool
 * callbacks in this module carry their metadata without importing runtime classes. The
 * runtime adapter tests compare these definitions with the metadata exposed by the
 * bundled runtime adapter.
 */
public final class SandboxToolDefinitions {

	private SandboxToolDefinitions() {
	}

	public static final SandboxToolSchema BROWSER_CLICK = new SandboxToolSchema(
			"browser_click",
			"browser_click",
			"Click on an element in the browser",
			"""
			{"description":"Request object to click element","type":"object","properties":{"ref":{"description":"Exact target element reference from the page snapshot","type":"string"},"element":{"description":"Human-readable element description","type":"string"}},"required":["element","ref"]}
			""".strip());

	public static final SandboxToolSchema BROWSER_CLOSE = new SandboxToolSchema(
			"browser_close",
			"browser_close",
			"Close the browser",
			"""
			{"description":"Request object to close browser","type":"object","properties":{}}
			""".strip());

	public static final SandboxToolSchema BROWSER_CONSOLE_MESSAGES = new SandboxToolSchema(
			"browser_console_messages",
			"browser_console_messages",
			"Get console messages from the browser",
			"""
			{"description":"Request object to get console messages","type":"object","properties":{}}
			""".strip());

	public static final SandboxToolSchema BROWSER_DRAG = new SandboxToolSchema(
			"browser_drag",
			"browser_drag",
			"Drag and drop an element in the browser",
			"""
			{"description":"Request object to drag and drop","type":"object","properties":{"endElement":{"description":"Human-readable target element description","type":"string"},"startElement":{"description":"Human-readable source element description","type":"string"},"startRef":{"description":"Exact source element reference from the page snapshot","type":"string"},"endRef":{"description":"Exact target element reference from the page snapshot","type":"string"}},"required":["startElement","startRef","endElement","endRef"]}
			""".strip());

	public static final SandboxToolSchema BROWSER_FILE_UPLOAD = new SandboxToolSchema(
			"browser_file_upload",
			"browser_file_upload",
			"Upload files in the browser",
			"""
			{"description":"Request object to upload files","type":"object","properties":{"paths":{"description":"The absolute paths to the files to upload","type":"array"}},"required":["paths"]}
			""".strip());

	public static final SandboxToolSchema BROWSER_HANDLE_DIALOG = new SandboxToolSchema(
			"browser_handle_dialog",
			"browser_handle_dialog",
			"Handle browser dialogs (alert, confirm, prompt)",
			"""
			{"description":"Request object to handle dialog","type":"object","properties":{"promptText":{"description":"The text of the prompt in case of a prompt dialog","type":"string"},"accept":{"description":"Whether to accept the dialog","type":"boolean"}},"required":["accept"]}
			""".strip());

	public static final SandboxToolSchema BROWSER_HOVER = new SandboxToolSchema(
			"browser_hover",
			"browser_hover",
			"Hover over an element in the browser",
			"""
			{"description":"Request object to hover over element","type":"object","properties":{"ref":{"description":"Exact target element reference from the page snapshot","type":"string"},"element":{"description":"Human-readable element description","type":"string"}},"required":["element","ref"]}
			""".strip());

	public static final SandboxToolSchema BROWSER_NAVIGATE = new SandboxToolSchema(
			"browser_navigate",
			"browser_navigate",
			"Navigate to a URL in the browser",
			"""
			{"description":"Request object to navigate","type":"object","properties":{"url":{"description":"The URL to navigate to","type":"string"}},"required":["url"]}
			""".strip());

	public static final SandboxToolSchema BROWSER_NAVIGATE_BACK = new SandboxToolSchema(
			"browser_navigate_back",
			"browser_navigate_back",
			"Navigate back in browser history",
			"""
			{"description":"Request object to navigate back","type":"object","properties":{}}
			""".strip());

	public static final SandboxToolSchema BROWSER_NAVIGATE_FORWARD = new SandboxToolSchema(
			"browser_navigate_forward",
			"browser_navigate_forward",
			"Navigate forward in browser history",
			"""
			{"description":"Request object to navigate forward","type":"object","properties":{}}
			""".strip());

	public static final SandboxToolSchema BROWSER_NETWORK_REQUESTS = new SandboxToolSchema(
			"browser_network_requests",
			"browser_network_requests",
			"Get network requests from the browser",
			"""
			{"description":"Request object to get network requests","type":"object","properties":{}}
			""".strip());

	public static final SandboxToolSchema BROWSER_PDF_SAVE = new SandboxToolSchema(
			"browser_pdf_save",
			"browser_pdf_save",
			"Save the current page as PDF",
			"""
			{"description":"Request object to save PDF","type":"object","properties":{"filename":{"description":"File name to save the pdf to","type":"string"}}}
			""".strip());

	public static final SandboxToolSchema BROWSER_PRESS_KEY = new SandboxToolSchema(
			"browser_press_key",
			"browser_press_key",
			"Press a key in the browser",
			"""
			{"description":"Request object to press key","type":"object","properties":{"key":{"description":"Name of the key to press or a character to generate","type":"string"}},"required":["key"]}
			""".strip());

	public static final SandboxToolSchema BROWSER_RESIZE = new SandboxToolSchema(
			"browser_resize",
			"browser_resize",
			"Resize the browser window",
			"""
			{"description":"Request object to resize browser","type":"object","properties":{"width":{"description":"Width of the browser window","type":"number"},"height":{"description":"Height of the browser window","type":"number"}},"required":["width","height"]}
			""".strip());

	public static final SandboxToolSchema BROWSER_SELECT_OPTION = new SandboxToolSchema(
			"browser_select_option",
			"browser_select_option",
			"Select option(s) from a dropdown in the browser",
			"""
			{"description":"Request object to select option","type":"object","properties":{"ref":{"description":"Exact target element reference from the page snapshot","type":"string"},"values":{"description":"Array of values to select in the dropdown","type":"array"},"element":{"description":"Human-readable element description","type":"string"}},"required":["element","ref","values"]}
			""".strip());

	public static final SandboxToolSchema BROWSER_SNAPSHOT = new SandboxToolSchema(
			"browser_snapshot",
			"browser_snapshot",
			"Take a snapshot of the current browser state",
			"""
			{"description":"Request object to take snapshot","type":"object","properties":{}}
			""".strip());

	public static final SandboxToolSchema BROWSER_TAB_CLOSE = new SandboxToolSchema(
			"browser_tab_close",
			"browser_tab_close",
			"Close a browser tab",
			"""
			{"description":"Request object to close tab","type":"object","properties":{"index":{"description":"The index of the tab to close","type":"integer"}}}
			""".strip());

	public static final SandboxToolSchema BROWSER_TAB_LIST = new SandboxToolSchema(
			"browser_tab_list",
			"browser_tab_list",
			"List all browser tabs",
			"""
			{"description":"Request object to list tabs","type":"object","properties":{}}
			""".strip());

	public static final SandboxToolSchema BROWSER_TAB_NEW = new SandboxToolSchema(
			"browser_tab_new",
			"browser_tab_new",
			"Open a new browser tab",
			"""
			{"description":"Request object to create new tab","type":"object","properties":{"url":{"description":"The URL to navigate to in the new tab","type":"string"}}}
			""".strip());

	public static final SandboxToolSchema BROWSER_TAB_SELECT = new SandboxToolSchema(
			"browser_tab_select",
			"browser_tab_select",
			"Select a browser tab by index",
			"""
			{"description":"Request object to select tab","type":"object","properties":{"index":{"description":"The index of the tab to select","type":"integer"}},"required":["index"]}
			""".strip());

	public static final SandboxToolSchema BROWSER_TAKE_SCREENSHOT = new SandboxToolSchema(
			"browser_take_screenshot",
			"browser_take_screenshot",
			"Take a screenshot of the browser",
			"""
			{"description":"Request object to take screenshot","type":"object","properties":{"ref":{"description":"Element reference for partial screenshot","type":"string"},"filename":{"description":"Filename to save screenshot","type":"string"},"raw":{"description":"Whether to return raw image data","type":"boolean"},"element":{"description":"Element description for partial screenshot","type":"string"}}}
			""".strip());

	public static final SandboxToolSchema BROWSER_TYPE = new SandboxToolSchema(
			"browser_type",
			"browser_type",
			"Type text into an element in the browser",
			"""
			{"description":"Request object to type text","type":"object","properties":{"ref":{"description":"Exact target element reference","type":"string"},"submit":{"description":"Whether to submit after typing","type":"boolean"},"text":{"description":"Text to type","type":"string"},"slowly":{"description":"Whether to type slowly","type":"boolean"},"element":{"description":"Human-readable element description","type":"string"}},"required":["element","ref","text"]}
			""".strip());

	public static final SandboxToolSchema BROWSER_WAIT_FOR = new SandboxToolSchema(
			"browser_wait_for",
			"browser_wait_for",
			"Wait for a condition in the browser",
			"""
			{"description":"Request object to wait for condition","type":"object","properties":{"time":{"description":"time in seconds","type":"number"},"text":{"description":"Text to wait for","type":"string"},"textGone":{"description":"Text to wait to disappear","type":"string"}}}
			""".strip());

	public static final SandboxToolSchema FS_CREATE_DIRECTORY = new SandboxToolSchema(
			"fs_create_directory",
			"create_directory",
			"Create a new directory",
			"""
			{"description":"Request object to create directory","type":"object","properties":{"path":{"description":"Path to the directory to create","type":"string"}},"required":["path"]}
			""".strip());

	public static final SandboxToolSchema FS_DIRECTORY_TREE = new SandboxToolSchema(
			"fs_directory_tree",
			"directory_tree",
			"Get directory tree structure",
			"""
			{"description":"Request object to get directory tree","type":"object","properties":{"path":{"description":"Path to get tree structure","type":"string"}},"required":["path"]}
			""".strip());

	public static final SandboxToolSchema FS_EDIT_FILE = new SandboxToolSchema(
			"fs_edit_file",
			"edit_file",
			"Edit a file with find-replace operations",
			"""
			{"description":"Request object to edit file","type":"object","properties":{"path":{"description":"Path to the file to edit","type":"string"},"edits":{"description":"Array of edit objects with oldText and newText properties","type":"array"}},"required":["path","edits"]}
			""".strip());

	public static final SandboxToolSchema FS_GET_FILE_INFO = new SandboxToolSchema(
			"fs_get_file_info",
			"get_file_info",
			"Get information about a file or directory",
			"""
			{"description":"Request object to get file information","type":"object","properties":{"path":{"description":"Path to the file or directory","type":"string"}},"required":["path"]}
			""".strip());

	public static final SandboxToolSchema FS_LIST_ALLOWED_DIRECTORIES = new SandboxToolSchema(
			"fs_list_allowed_directories",
			"list_allowed_directories",
			"List allowed directories for the current session",
			"""
			{"description":"Request object to list allowed directories","type":"object","properties":{}}
			""".strip());

	public static final SandboxToolSchema FS_LIST_DIRECTORY = new SandboxToolSchema(
			"fs_list_directory",
			"list_directory",
			"List contents of a directory",
			"""
			{"description":"Request object to list directory","type":"object","properties":{"path":{"description":"Path to list contents","type":"string"}},"required":["path"]}
			""".strip());

	public static final SandboxToolSchema FS_MOVE_FILE = new SandboxToolSchema(
			"fs_move_file",
			"move_file",
			"Move or rename a file or directory",
			"""
			{"description":"Request object to move file","type":"object","properties":{"destination":{"description":"Destination path to move to","type":"string"},"source":{"description":"Source path to move from","type":"string"}},"required":["source","destination"]}
			""".strip());

	public static final SandboxToolSchema FS_READ_FILE = new SandboxToolSchema(
			"fs_read_file",
			"read_file",
			"Read contents of a file",
			"""
			{"description":"Request object to read file","type":"object","properties":{"path":{"description":"Path to the file to read","type":"string"}},"required":["path"]}
			""".strip());

	public static final SandboxToolSchema FS_READ_MULTIPLE_FILES = new SandboxToolSchema(
			"fs_read_multiple_files",
			"read_multiple_files",
			"Read contents of multiple files",
			"""
			{"description":"Request object to read multiple files","type":"object","properties":{"paths":{"description":"Paths to the files to read","type":"array"}},"required":["paths"]}
			""".strip());

	public static final SandboxToolSchema FS_SEARCH_FILES = new SandboxToolSchema(
			"fs_search_files",
			"search_files",
			"Search for files matching a pattern",
			"""
			{"description":"Request object to search files","type":"object","properties":{"path":{"description":"Starting path for the search","type":"string"},"excludePatterns":{"description":"Patterns to exclude from search","type":"array"},"pattern":{"description":"Pattern to match files/directories","type":"string"}},"required":["path","pattern"]}
			""".strip());

	public static final SandboxToolSchema FS_WRITE_FILE = new SandboxToolSchema(
			"fs_write_file",
			"write_file",
			"Write content to a file",
			"""
			{"description":"Request object to write file","type":"object","properties":{"path":{"description":"Path to the file to write to","type":"string"},"content":{"description":"Content to write into the file","type":"string"}},"required":["path","content"]}
			""".strip());

	public static final SandboxToolSchema RUN_IPYTHON_CELL = new SandboxToolSchema(
			"run_ipython_cell",
			"run_ipython_cell",
			"Execute Python code snippets and return the output or errors.",
			"""
			{"description":"Request object to perform Python code execution","type":"object","properties":{"code":{"description":"Python code to be executed","type":"string"}},"required":["code"]}
			""".strip());

	public static final SandboxToolSchema RUN_SHELL_COMMAND = new SandboxToolSchema(
			"run_shell_command",
			"run_shell_command",
			"Execute shell commands and return the output or errors.",
			"""
			{"description":"Request object to perform shell command execution","type":"object","properties":{"command":{"description":"Shell command to be executed","type":"string"}},"required":["command"]}
			""".strip());

	public static final List<SandboxToolSchema> ALL = List.of(
			BROWSER_CLICK,
			BROWSER_CLOSE,
			BROWSER_CONSOLE_MESSAGES,
			BROWSER_DRAG,
			BROWSER_FILE_UPLOAD,
			BROWSER_HANDLE_DIALOG,
			BROWSER_HOVER,
			BROWSER_NAVIGATE,
			BROWSER_NAVIGATE_BACK,
			BROWSER_NAVIGATE_FORWARD,
			BROWSER_NETWORK_REQUESTS,
			BROWSER_PDF_SAVE,
			BROWSER_PRESS_KEY,
			BROWSER_RESIZE,
			BROWSER_SELECT_OPTION,
			BROWSER_SNAPSHOT,
			BROWSER_TAB_CLOSE,
			BROWSER_TAB_LIST,
			BROWSER_TAB_NEW,
			BROWSER_TAB_SELECT,
			BROWSER_TAKE_SCREENSHOT,
			BROWSER_TYPE,
			BROWSER_WAIT_FOR,
			FS_CREATE_DIRECTORY,
			FS_DIRECTORY_TREE,
			FS_EDIT_FILE,
			FS_GET_FILE_INFO,
			FS_LIST_ALLOWED_DIRECTORIES,
			FS_LIST_DIRECTORY,
			FS_MOVE_FILE,
			FS_READ_FILE,
			FS_READ_MULTIPLE_FILES,
			FS_SEARCH_FILES,
			FS_WRITE_FILE,
			RUN_IPYTHON_CELL,
			RUN_SHELL_COMMAND);

}
