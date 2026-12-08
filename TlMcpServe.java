/*
 * SPDX-FileCopyrightText: 2026 (c) Business Operation Systems GmbH <info@top-logic.com>
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-BOS-TopLogic-1.0
 */

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Launcher for the tl-mcp MCP server, invoked from the plugin's .mcp.json as a
 * single-file source program ({@code java TlMcpServe.java ...}, JDK 11+).
 *
 * <p>
 * Java instead of a shell script, so the same .mcp.json entry works on Linux,
 * macOS and Windows: Windows cannot start a .sh file as a process, and Java is
 * required for Maven anyway.
 * </p>
 *
 * <p>
 * Alongside the server it pulls dependency source jars into the local Maven
 * repository, so show_source can serve source for external dependencies and
 * not just for reactor modules. The pre-fetch runs in the background,
 * concurrently with the server: the MCP client allows the server a fixed
 * connect window (30 s by default) to answer the initialize request, and a
 * reactor-wide dependency:sources pass alone takes most of that. The two Maven
 * runs do not interfere, since the pre-fetch only writes -sources artifacts,
 * which the server never resolves. The pre-fetch is best-effort: artifacts
 * without published sources and offline runs must still start the server, so
 * a failure is ignored. Its build output is copied to stderr and its stdin
 * detached, because on the default stdio transport Maven's stdout would
 * otherwise corrupt the JSON-RPC stream the MCP client reads.
 * </p>
 *
 * <p>
 * Shared server (default): all sessions on a project - also from different
 * claude-box instances - use one server and one index, see {@link SharedClient}.
 * The launcher then only relays between its stdio and that server.
 * TL_MCP_SHARED=false gives the session a server of its own, as described
 * below.
 * </p>
 *
 * <p>
 * Shutdown of a server of its own: Maven runs as a child process (mvn/mvn.cmd, which starts the Maven
 * JVM as a grandchild), not in place of this launcher as with exec in a shell.
 * The server does not exit when its stdin closes, and on Windows the client
 * ends a stdio server with TerminateProcess, which runs no shutdown hook. So
 * the Maven process trees are destroyed
 * </p>
 * <ul>
 * <li>when the client closes stdin (this launcher forwards stdin to the
 * server),</li>
 * <li>on a regular shutdown of this launcher (shutdown hook, e.g. SIGTERM),</li>
 * <li>by a small watchdog process when this launcher is killed outright.</li>
 * </ul>
 *
 * <p>
 * Usage: {@code java TlMcpServe.java <mvn-settings.xml> [extra mvn args...]}.
 * The settings file (the plugin's mvn-settings.xml, declaring the TopLogic
 * Nexus) is passed by .mcp.json via ${CLAUDE_PLUGIN_ROOT}. When the working
 * directory has no pom.xml (e.g. a Git root with the Maven project one level
 * down), the launcher searches for one and passes it to Maven with {@code -f}.
 * The environment variable TL_MCP_PROJECT (a directory or a pom.xml) serves
 * another project instead of the working directory's.
 * </p>
 */
public class TlMcpServe {

	/** Coordinate of the serve goal; override with TL_MCP_COORD when testing a build. */
	private static final String DEFAULT_COORD = "com.top-logic:tl-mcp-server:0.1.4";

	private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

	/** tl-mcp-server is compiled for Java 17 (class file version 61). */
	private static final int MIN_JAVA = 17;

	/**
	 * Lets the server JVM return the heap it grew to while indexing (tl-mcp-server calls
	 * System.gc() once the index is built; G1 only shrinks the heap with these ratios).
	 */
	private static final String[] SERVER_JVM_OPTIONS = { "-XX:MaxHeapFreeRatio=20", "-XX:MinHeapFreeRatio=10" };

	/** The source pre-fetch only resolves artifacts; without a limit its JVM may take a quarter of the RAM. */
	private static final String[] PREFETCH_JVM_OPTIONS = { "-Xmx1g" };

	/** Set to false, 0 or no to give each session its own server instead of the shared one. */
	private static final String SHARED_ENV = "TL_MCP_SHARED";

	/** Internal mode: {@code --watch <launcher-pid> <pid>...}, see {@link #watch(String[])}. */
	private static final String WATCH = "--watch";

	public static void main(String[] args) throws Exception {
		if (args.length >= 1 && WATCH.equals(args[0])) {
			watch(args);
			return;
		}
		if (args.length < 1) {
			System.err.println("Usage: java TlMcpServe.java <mvn-settings.xml> [extra mvn args...]");
			System.exit(2);
		}
		if (Runtime.version().feature() < MIN_JAVA) {
			System.err.println("tl-mcp: needs Java " + MIN_JAVA + " or newer, but 'java' on the PATH is "
				+ Runtime.version() + " (" + System.getProperty("java.home") + ").");
			System.exit(1);
		}
		String settings = withUserSettings(args[0]);
		String coord = System.getenv().getOrDefault("TL_MCP_COORD", DEFAULT_COORD);
		List<String> extra = new ArrayList<>(List.of(args).subList(1, args.length));
		File pom = projectPom();
		if (pom != null) {
			System.err.println("tl-mcp: using " + pom.getAbsolutePath());
			extra.add("-f");
			extra.add(pom.getAbsolutePath());
		}

		warnIfMvnCmdPinsJavaHome();
		if (sharedMode()) {
			new SharedClient(settings, coord, extra, pom).run();
			return;
		}

		Process prefetch = startPrefetch(settings, extra);

		List<String> serve = mvn(settings);
		serve.add(coord + ":serve");
		serve.addAll(extra);
		ProcessBuilder serverBuilder = maven(serve)
			.redirectError(ProcessBuilder.Redirect.INHERIT);
		addJvmOptions(serverBuilder, SERVER_JVM_OPTIONS);
		Process server = serverBuilder.start();
		// Only JSON-RPC messages go to the client; anything else Maven prints on
		// stdout (its own errors, e.g. a JDK too old for the server, or a
		// command echoed by a customized mvn.cmd) goes to stderr, where it shows
		// up in the client's log instead of breaking the connection silently.
		Thread output = new Thread(() -> filterJsonLines(server.getInputStream()), "server-output");
		output.start();

		Runtime.getRuntime().addShutdownHook(new Thread(() -> {
			destroyTree(server.toHandle());
			destroyTree(prefetch == null ? null : prefetch.toHandle());
		}));
		startWatchdog(server, prefetch);

		// Forward the client's requests; their end means the client is gone.
		Thread forward = new Thread(() -> {
			copy(System.in, server.getOutputStream());
			destroyTree(server.toHandle());
		}, "stdin-forward");
		forward.setDaemon(true);
		forward.start();

		int exitCode = server.waitFor();
		output.join(5000);
		destroyTree(prefetch == null ? null : prefetch.toHandle());
		System.exit(exitCode);
	}

	private static Process startPrefetch(String settings, List<String> extra) {
		List<String> cmd = mvn(settings);
		cmd.add("-fn");
		cmd.add("dependency:sources");
		cmd.addAll(extra);
		try {
			ProcessBuilder builder = maven(cmd)
				.redirectInput(nullFile())
				.redirectErrorStream(true);
			addJvmOptions(builder, PREFETCH_JVM_OPTIONS);
			Process process = builder.start();
			Thread pump = new Thread(() -> copy(process.getInputStream(), System.err), "prefetch-output");
			pump.setDaemon(true);
			pump.start();
			return process;
		} catch (IOException ex) {
			System.err.println("tl-mcp: source pre-fetch not started: " + ex.getMessage());
			return null;
		}
	}

	/**
	 * Starts a second JVM on this same source file that destroys the Maven
	 * process trees once this launcher is gone - the only cleanup that still
	 * runs when the launcher is killed without a shutdown hook.
	 */
	private static void startWatchdog(Process server, Process prefetch) {
		String source = System.getProperty("jdk.launcher.sourcefile");
		if (source == null) {
			return;
		}
		List<String> cmd = new ArrayList<>();
		cmd.add(Paths.get(System.getProperty("java.home"), "bin", "java").toString());
		cmd.add(source);
		cmd.add(WATCH);
		cmd.add(Long.toString(ProcessHandle.current().pid()));
		cmd.add(Long.toString(server.pid()));
		if (prefetch != null) {
			cmd.add(Long.toString(prefetch.pid()));
		}
		try {
			new ProcessBuilder(cmd)
				.redirectInput(nullFile())
				.redirectOutput(ProcessBuilder.Redirect.DISCARD)
				.redirectError(ProcessBuilder.Redirect.DISCARD)
				.start();
		} catch (IOException ex) {
			System.err.println("tl-mcp: watchdog not started: " + ex.getMessage());
		}
	}

	/** Watchdog mode: wait for the launcher to end, then destroy the given process trees. */
	private static void watch(String[] args) {
		List<ProcessHandle> targets = new ArrayList<>();
		for (int i = 2; i < args.length; i++) {
			ProcessHandle.of(Long.parseLong(args[i])).ifPresent(targets::add);
		}
		ProcessHandle.of(Long.parseLong(args[1])).ifPresent(launcher -> launcher.onExit().join());
		for (ProcessHandle target : targets) {
			destroyTree(target);
		}
	}

	/**
	 * {@code mvn -s} replaces the user's ~/.m2/settings.xml, and with it the
	 * repositories, mirrors, server credentials and local repository a project
	 * may need (e.g. artifacts only available from a customer's repository). So
	 * when that file exists, the plugin's profiles and active profiles are added
	 * to a copy of it, which is passed instead. The global settings of the Maven
	 * installation stay in effect either way. If the user's file cannot be read,
	 * the plugin's settings are used alone, as before.
	 */
	static String withUserSettings(String pluginSettings) {
		File user = new File(System.getProperty("user.home"), ".m2" + File.separator + "settings.xml");
		// A -s in MAVEN_ARGS beats the -s of this launcher (Maven takes the first
		// one), e.g. the copy of settings.xml that claude-box hands to Maven in
		// its sandbox. That file takes the place of the user's settings here, and
		// the variable is passed on without the -s, so the merged file counts.
		List<String> otherArgs = new ArrayList<>();
		String named = takeSettings(System.getenv("MAVEN_ARGS"), otherArgs);
		if (named != null) {
			user = new File(named);
		}
		if (!user.isFile()) {
			return pluginSettings;
		}
		try {
			DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
			factory.setExpandEntityReferences(false);
			DocumentBuilder builder = factory.newDocumentBuilder();
			Document doc = builder.parse(user);
			Document plugin = builder.parse(new File(pluginSettings));
			Element root = doc.getDocumentElement();
			Element profiles = child(doc, root, "profiles");
			Element active = child(doc, root, "activeProfiles");
			NodeList add = plugin.getElementsByTagName("profile");
			for (int i = 0; i < add.getLength(); i++) {
				profiles.appendChild(doc.importNode(add.item(i), true));
			}
			NodeList ids = plugin.getElementsByTagName("activeProfile");
			for (int i = 0; i < ids.getLength(); i++) {
				active.appendChild(doc.importNode(ids.item(i), true));
			}
			File merged = File.createTempFile("tl-mcp-settings-", ".xml");
			merged.deleteOnExit();
			TransformerFactory.newInstance().newTransformer()
				.transform(new DOMSource(doc), new StreamResult(merged));
			System.err.println("tl-mcp: using " + user + " plus the TopLogic Nexus profile");
			if (named != null) {
				mavenArgs = String.join(" ", otherArgs);
			}
			return merged.getAbsolutePath();
		} catch (Exception ex) {
			System.err.println("tl-mcp: warning: cannot read " + user + " (" + ex.getMessage()
				+ "); using only the plugin's Maven settings");
			return pluginSettings;
		}
	}

	/** MAVEN_ARGS without its -s option, once the file it named is merged; else null (leave as is). */
	private static String mavenArgs;

	private static final Pattern ARGUMENT = Pattern.compile("(?:[^\\s\"]|\"[^\"]*\")+");

	/**
	 * Splits {@code -s <file>}, {@code --settings <file>} and
	 * {@code --settings=<file>} out of the MAVEN_ARGS value.
	 *
	 * @param args
	 *        The value of MAVEN_ARGS, may be {@code null}.
	 * @param rest
	 *        Receives all other arguments, quotes kept.
	 * @return The settings file named first (as Maven would use it), or {@code null}.
	 */
	static String takeSettings(String args, List<String> rest) {
		if (args == null) {
			return null;
		}
		String settings = null;
		Matcher matcher = ARGUMENT.matcher(args);
		while (matcher.find()) {
			String arg = matcher.group();
			String value;
			if (arg.equals("-s") || arg.equals("--settings")) {
				value = matcher.find() ? matcher.group() : null;
			} else if (arg.startsWith("--settings=")) {
				value = arg.substring("--settings=".length());
			} else {
				rest.add(arg);
				continue;
			}
			if (value != null && settings == null) {
				settings = value.replace("\"", "");
			}
		}
		return settings;
	}

	/** The direct child element of root with the given name, created if missing. */
	private static Element child(Document doc, Element root, String name) {
		for (Node n = root.getFirstChild(); n != null; n = n.getNextSibling()) {
			if (n instanceof Element && name.equals(((Element) n).getTagName())) {
				return (Element) n;
			}
		}
		Element created = doc.createElement(name);
		root.appendChild(created);
		return created;
	}

	/**
	 * The pom.xml to pass with {@code -f}, or {@code null} to use the one in the
	 * working directory.
	 *
	 * <p>
	 * TL_MCP_PROJECT (a directory or a pom.xml) selects another project than the
	 * session directory, e.g. the customer application a module is developed
	 * against, while the session runs on the module, which cannot be built or
	 * run on its own. A directory is searched like the working directory below.
	 * If it has no pom, the launcher fails instead of serving the wrong project.
	 * </p>
	 */
	private static File projectPom() {
		String project = System.getenv("TL_MCP_PROJECT");
		if (project == null || project.isBlank()) {
			File cwd = new File(".").getAbsoluteFile().getParentFile();
			if (new File(cwd, "pom.xml").isFile()) {
				return null; // already in the right directory
			}
			return findPom(cwd);
		}
		File given = new File(project).getAbsoluteFile();
		File pom = given.isFile() ? given : given.isDirectory() ? findPom(given) : null;
		if (pom == null) {
			System.err.println("tl-mcp: TL_MCP_PROJECT=" + project + " is no Maven project (no pom.xml found).");
			System.exit(1);
		}
		return pom;
	}

	/**
	 * Finds the project pom.xml for a directory. Search order: the directory
	 * itself, the child directory named like it, the only child directory with a
	 * pom, parent directories. Returns {@code null} if none is found (Maven's own
	 * error is clear enough). The tl-docs-index hook locates the project the same
	 * way.
	 */
	private static File findPom(File cwd) {
		if (new File(cwd, "pom.xml").isFile()) {
			return new File(cwd, "pom.xml");
		}
		File named = new File(new File(cwd, cwd.getName()), "pom.xml");
		if (named.isFile()) {
			return named;
		}
		File[] children = cwd.listFiles(File::isDirectory);
		if (children != null) {
			File match = null;
			int count = 0;
			for (File child : children) {
				File pom = new File(child, "pom.xml");
				if (pom.isFile()) {
					match = pom;
					count++;
				}
			}
			if (count == 1) {
				return match;
			}
		}
		// Walk up to parent directories.
		for (File dir = cwd.getParentFile(); dir != null; dir = dir.getParentFile()) {
			if (new File(dir, "pom.xml").isFile()) {
				return new File(dir, "pom.xml");
			}
		}
		return null;
	}

	/**
	 * Maven runs on this launcher's own JDK (at least {@link #MIN_JAVA}): the
	 * server needs Java 17, while JAVA_HOME or a mavenrc file (mavenrc_pre.bat,
	 * ~/.mavenrc - often used to pin an older JDK for the user's builds) may
	 * point elsewhere. MAVEN_SKIP_RC keeps the mavenrc files from overriding
	 * JAVA_HOME again.
	 */
	private static ProcessBuilder maven(List<String> cmd) {
		ProcessBuilder builder = new ProcessBuilder(cmd);
		builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
		builder.environment().put("MAVEN_SKIP_RC", "1");
		if (mavenArgs != null) {
			builder.environment().put("MAVEN_ARGS", mavenArgs);
		}
		return builder;
	}

	/**
	 * mvn -s settings -q; on Windows Maven's launcher is mvn.cmd, run via
	 * {@code cmd.exe /q /c}: with echo off from the start, a command placed
	 * before {@code @echo off} in a customized mvn.cmd (or in mavenrc_pre.bat)
	 * is not echoed to stdout, which is the server's JSON-RPC channel.
	 */
	private static List<String> mvn(String settings) {
		List<String> cmd = new ArrayList<>();
		if (WINDOWS) {
			cmd.add("cmd.exe");
			cmd.add("/q");
			cmd.add("/c");
			cmd.add("mvn.cmd");
		} else {
			cmd.add("mvn");
		}
		cmd.add("-s");
		cmd.add(settings);
		cmd.add("-q");
		return cmd;
	}

	private static ProcessBuilder.Redirect nullFile() {
		return ProcessBuilder.Redirect.from(new File(WINDOWS ? "NUL" : "/dev/null"));
	}

	/**
	 * Copies the server's stdout line by line: JSON-RPC messages (one per line,
	 * starting with '{', or "[{" for a batch) to stdout, everything else to
	 * stderr.
	 */
	private static void filterJsonLines(InputStream in) {
		ByteArrayOutputStream line = new ByteArrayOutputStream();
		try {
			for (int b; (b = in.read()) >= 0;) {
				line.write(b);
				if (b == '\n') {
					writeLine(line);
				}
			}
			writeLine(line);
		} catch (IOException ex) {
			// The server is gone; main handles the shutdown.
		}
	}

	private static void writeLine(ByteArrayOutputStream line) {
		if (line.size() == 0) {
			return;
		}
		byte[] bytes = line.toByteArray();
		line.reset();
		int i = skipBlanks(bytes, 0);
		// '[' only as a JSON-RPC batch ("[{"), not Maven's "[ERROR]"/"[INFO]".
		boolean json = i < bytes.length && (bytes[i] == '{'
			|| bytes[i] == '[' && skipBlanks(bytes, i + 1) < bytes.length && bytes[skipBlanks(bytes, i + 1)] == '{');
		PrintStream target = json ? System.out : System.err;
		target.write(bytes, 0, bytes.length);
		target.flush();
	}

	private static int skipBlanks(byte[] bytes, int i) {
		while (i < bytes.length && (bytes[i] == ' ' || bytes[i] == '\t')) {
			i++;
		}
		return i;
	}

	/**
	 * A mvn.cmd edited to set JAVA_HOME itself (e.g. to an older JDK for the
	 * user's builds) overrides the JDK this launcher hands to Maven; the server
	 * then fails to load. Say so on stderr - the fix belongs in mavenrc_pre.bat,
	 * which MAVEN_SKIP_RC keeps out of this launcher's Maven runs.
	 */
	private static void warnIfMvnCmdPinsJavaHome() {
		if (!WINDOWS) {
			return;
		}
		String path = System.getenv().getOrDefault("PATH", "");
		for (String dir : path.split(File.pathSeparator)) {
			File mvnCmd = new File(dir.replace("\"", ""), "mvn.cmd");
			if (!mvnCmd.isFile()) {
				continue;
			}
			try {
				for (String l : Files.readAllLines(mvnCmd.toPath(), StandardCharsets.ISO_8859_1)) {
					if (l.matches("(?i)\\s*@?set\\s+\"?JAVA_HOME=.*")) {
						System.err.println("tl-mcp: warning: " + mvnCmd + " sets JAVA_HOME itself (" + l.trim()
							+ "). The server needs Java " + MIN_JAVA + "; move that line to %USERPROFILE%\\mavenrc_pre.bat.");
						break;
					}
				}
			} catch (IOException ex) {
				// Unreadable: nothing to warn about.
			}
			return;
		}
	}

	private static void copy(InputStream in, OutputStream out) {
		byte[] buffer = new byte[8192];
		try {
			for (int n; (n = in.read(buffer)) >= 0;) {
				out.write(buffer, 0, n);
				out.flush();
			}
		} catch (IOException ex) {
			// The other side is gone; the caller handles the shutdown.
		}
	}

	/** The mvn script starts the actual Maven JVM as a child, so destroy descendants too. */
	private static void destroyTree(ProcessHandle process) {
		if (process == null || !process.isAlive()) {
			return;
		}
		process.descendants().forEach(ProcessHandle::destroy);
		process.destroy();
	}


	/** Whether sessions share one server per project (default), see {@link SharedClient}. */
	private static boolean sharedMode() {
		String value = System.getenv(SHARED_ENV);
		return value == null
			|| !(value.equalsIgnoreCase("false") || value.equals("0") || value.equalsIgnoreCase("no"));
	}

	/**
	 * Appends JVM options to the MAVEN_OPTS of a Maven process, each only if the user's MAVEN_OPTS
	 * do not set it already (an -Xmx of the user wins over the launcher's).
	 */
	static void addJvmOptions(ProcessBuilder builder, String... options) {
		String current = builder.environment().get("MAVEN_OPTS");
		builder.environment().put("MAVEN_OPTS", withJvmOptions(current, options));
	}

	static String withJvmOptions(String current, String... options) {
		StringBuilder result = new StringBuilder(current == null ? "" : current.trim());
		for (String option : options) {
			int eq = option.indexOf('=');
			String name = option.startsWith("-Xmx") ? "-Xmx" : eq > 0 ? option.substring(0, eq + 1) : option;
			if (result.indexOf(name) >= 0) {
				continue;
			}
			if (result.length() > 0) {
				result.append(' ');
			}
			result.append(option);
		}
		return result.toString();
	}

	/**
	 * The raw text of the given members at the top level of a JSON object - strings with their
	 * quotes, numbers as written - for routing JSON-RPC messages by "id" and "method" without a
	 * JSON library. Members of nested objects are skipped.
	 */
	static Map<String, String> topLevel(String json, String... keys) {
		Map<String, String> result = new HashMap<>();
		List<String> wanted = List.of(keys);
		int depth = 0;
		boolean expectKey = false;
		String key = null;
		int n = json.length();
		for (int i = 0; i < n;) {
			char c = json.charAt(i);
			if (c == '"') {
				int end = stringEnd(json, i);
				if (depth == 1) {
					String text = json.substring(i, end);
					if (expectKey) {
						key = text.substring(1, text.length() - 1);
						expectKey = false;
					} else if (key != null) {
						if (wanted.contains(key)) {
							result.put(key, text);
						}
						key = null;
					}
				}
				i = end;
				continue;
			}
			if (c == '{' || c == '[') {
				depth++;
				if (depth == 1) {
					expectKey = c == '{';
				} else if (depth == 2) {
					key = null;
				}
			} else if (c == '}' || c == ']') {
				depth--;
			} else if (depth == 1) {
				if (c == ',') {
					expectKey = true;
					key = null;
				} else if (c != ':' && !Character.isWhitespace(c) && key != null) {
					int end = i;
					while (end < n && ",}] \t\r\n".indexOf(json.charAt(end)) < 0) {
						end++;
					}
					if (wanted.contains(key)) {
						result.put(key, json.substring(i, end));
					}
					key = null;
					i = end;
					continue;
				}
			}
			i++;
		}
		return result;
	}

	/** Index after the closing quote of the JSON string starting at start. */
	private static int stringEnd(String json, int start) {
		for (int i = start + 1; i < json.length(); i++) {
			char c = json.charAt(i);
			if (c == '\\') {
				i++;
			} else if (c == '"') {
				return i + 1;
			}
		}
		return json.length();
	}

	/**
	 * Client side of the shared mode of tl-mcp-server (0.1.4 and later): all sessions on a
	 * project use one server, and with it one index, instead of starting one each.
	 *
	 * <p>
	 * The server announces its loopback port and a token in a registry file; a client connects,
	 * sends {@code TL-MCP <token>} and gets {@code OK} (the connection then carries the session's
	 * newline-delimited JSON-RPC, exactly like stdio) or {@code STALE} (the classpath changed since
	 * indexing; the server retires). This launcher relays between its stdio and that connection.
	 * </p>
	 *
	 * <p>
	 * The files live in {@code ~/.cache/tl-mcp/}, named by a hash of the project's pom and the
	 * server coordinate, so a launcher never joins a server of another version: {@code <key>.properties}
	 * (the registry, written by the server), {@code <key>.lock} and {@code <key>.log} (the server's
	 * output). Not in the temp directory: claude-box gives every instance its own /tmp, while
	 * ~/.cache and the loopback network are shared, so instances of claude-box find each other's
	 * server.
	 * </p>
	 *
	 * <p>
	 * Joining or starting a server happens under a lock on {@code <key>.lock}, so sessions starting
	 * at the same time end up with one server. A started server is not tied to the session that
	 * started it: it ends after its idle timeout. In claude-box it still ends with the instance
	 * that started it (bwrap --die-with-parent), and its port is all another instance can check,
	 * since every instance has its own PID namespace. So a broken connection is normal: the
	 * launcher then joins or starts another server, replays the session's {@code initialize}
	 * handshake (dropping the response, which the client already has) and resends the requests
	 * still unanswered - every tl-mcp tool only reads.
	 * </p>
	 */
	static final class SharedClient {

		private static final String HELLO = "TL-MCP";

		private static final int CONNECT_TIMEOUT_MS = 2_000;

		private static final int HANDSHAKE_TIMEOUT_MS = 10_000;

		/** A first start resolves the reactor and may download the server and dependencies. */
		private static final long START_TIMEOUT_MS = 15 * 60_000L;

		/** More reconnects than this within RECONNECT_WINDOW_MS end the session. */
		private static final int MAX_RECONNECTS = 3;

		private static final long RECONNECT_WINDOW_MS = 120_000L;

		private static final long MAX_LOG_BYTES = 1L << 20;

		private final String _settings;

		private final String _coord;

		private final List<String> _extra;

		private final Path _registry;

		private final Path _lock;

		private final Path _log;

		/** Guards the connection, the pending requests and the remembered handshake. */
		private final Object _writeLock = new Object();

		private Socket _socket;

		private OutputStream _out;

		private BufferedReader _in;

		/** Requests of the client not answered yet, by raw JSON id, in the order sent. */
		private final Map<String, String> _pending = new LinkedHashMap<>();

		private String _initialize;

		private String _initializeId;

		private String _initialized;

		/** Id of a replayed initialize, whose response the client must not see. */
		private volatile String _swallowId;

		private Process _prefetch;

		private final List<Long> _reconnects = new ArrayList<>();

		/** Set when the session ends; a closed connection is then no reason to reconnect. */
		private volatile boolean _closing;

		SharedClient(String settings, String coord, List<String> extra, File pom) {
			_settings = settings;
			_coord = coord;
			_extra = extra;
			File project = pom != null ? pom : new File("pom.xml").getAbsoluteFile();
			String path;
			try {
				path = project.getCanonicalPath();
			} catch (IOException ex) {
				path = project.getAbsolutePath();
			}
			String key = sha256(path + "\n" + coord).substring(0, 16);
			Path dir = Paths.get(System.getProperty("user.home"), ".cache", "tl-mcp");
			_registry = dir.resolve(key + ".properties");
			_lock = dir.resolve(key + ".lock");
			_log = dir.resolve(key + ".log");
		}

		void run() throws IOException {
			Files.createDirectories(_registry.getParent());
			Runtime.getRuntime().addShutdownHook(new Thread(() -> {
				_closing = true;
				synchronized (_writeLock) {
					closeConnection();
				}
				destroyTree(_prefetch == null ? null : _prefetch.toHandle());
			}));
			synchronized (_writeLock) {
				try {
					connect();
				} catch (IOException ex) {
					fail(ex.getMessage());
				}
			}
			Thread fromClient = new Thread(this::forwardClient, "client-to-server");
			fromClient.setDaemon(true);
			fromClient.start();
			forwardServer();
		}

		/** Client to server; the end of stdin means the client is gone. */
		private void forwardClient() {
			try {
				BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
				for (String line; (line = in.readLine()) != null;) {
					if (line.isBlank()) {
						continue;
					}
					Map<String, String> top = topLevel(line, "id", "method");
					String id = top.get("id");
					String method = top.get("method");
					synchronized (_writeLock) {
						if ("\"initialize\"".equals(method)) {
							_initialize = line;
							_initializeId = id;
						} else if ("\"notifications/initialized\"".equals(method)) {
							_initialized = line;
						}
						if (id != null && method != null) {
							_pending.put(id, line);
						}
						// A failed write is noticed by the reader, which reconnects and resends.
						send(line);
					}
				}
			} catch (IOException ex) {
				// Client gone.
			}
			_closing = true;
			System.exit(0);
		}

		/** Server to client, reconnecting when the server goes away. */
		private void forwardServer() {
			while (true) {
				BufferedReader in;
				synchronized (_writeLock) {
					in = _in;
				}
				try {
					for (String line; (line = in.readLine()) != null;) {
						toClient(line);
					}
				} catch (IOException ex) {
					// Server gone.
				}
				if (_closing) {
					return;
				}
				reconnect();
			}
		}

		private void toClient(String line) {
			Map<String, String> top = topLevel(line, "id", "method");
			String id = top.get("id");
			if (id != null && top.get("method") == null) {
				synchronized (_writeLock) {
					_pending.remove(id);
				}
				if (id.equals(_swallowId)) {
					_swallowId = null;
					return;
				}
			}
			byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
			System.out.write(bytes, 0, bytes.length);
			System.out.flush();
			if (System.out.checkError()) {
				System.exit(0);
			}
		}

		private void reconnect() {
			long now = System.currentTimeMillis();
			_reconnects.removeIf(t -> t < now - RECONNECT_WINDOW_MS);
			_reconnects.add(now);
			synchronized (_writeLock) {
				closeConnection();
				try {
					if (_reconnects.size() > MAX_RECONNECTS) {
						throw new IOException("the server went away " + _reconnects.size() + " times within "
							+ RECONNECT_WINDOW_MS / 1000 + " s; see " + _log);
					}
					System.err.println("tl-mcp: connection to the shared server lost, reconnecting.");
					connect();
					if (_initialize != null && !_pending.containsKey(_initializeId)) {
						_swallowId = _initializeId;
						send(_initialize);
						if (_initialized != null) {
							send(_initialized);
						}
					}
					for (String request : _pending.values()) {
						send(request);
					}
				} catch (IOException ex) {
					fail(ex.getMessage());
				}
			}
		}

		/** Answers the open requests with an error and ends the session. */
		private void fail(String message) {
			System.err.println("tl-mcp: " + message);
			String text = ("tl-mcp: " + message).replace("\\", "\\\\").replace("\"", "\\\"")
				.replace("\r", "").replace("\n", "\\n").replace("\t", " ");
			for (String id : _pending.keySet()) {
				if (!id.equals(_swallowId)) {
					byte[] error = ("{\"jsonrpc\":\"2.0\",\"id\":" + id
						+ ",\"error\":{\"code\":-32603,\"message\":\"" + text + "\"}}\n").getBytes(StandardCharsets.UTF_8);
					System.out.write(error, 0, error.length);
				}
			}
			System.out.flush();
			System.exit(1);
		}

		/** Joins the announced server, or starts one and joins it. Caller holds _writeLock. */
		private void connect() throws IOException {
			try (FileChannel channel = FileChannel.open(_lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
					FileLock lock = channel.lock()) {
				Properties announced = readRegistry();
				if (announced != null && join(announced)) {
					return;
				}
				String deadToken = announced == null ? null : announced.getProperty("token");
				Process server = startServer();
				long deadline = System.currentTimeMillis() + START_TIMEOUT_MS;
				while (true) {
					Properties next = readRegistry();
					if (next != null && !Objects.equals(next.getProperty("token"), deadToken) && join(next)) {
						return;
					}
					if (!server.isAlive()) {
						throw new IOException("the server ended with exit code " + server.exitValue()
							+ " before announcing itself; its output is in " + _log + tail());
					}
					if (System.currentTimeMillis() > deadline) {
						throw new IOException("the server did not announce itself within "
							+ START_TIMEOUT_MS / 60_000 + " minutes; see " + _log);
					}
					try {
						Thread.sleep(250);
					} catch (InterruptedException ex) {
						throw new IOException("interrupted while waiting for the server");
					}
				}
			}
		}

		/** Connects to an announced server; false if it is gone, stale or someone else. */
		private boolean join(Properties announced) {
			String token = announced.getProperty("token");
			int port;
			try {
				port = Integer.parseInt(announced.getProperty("port", ""));
			} catch (NumberFormatException ex) {
				return false;
			}
			if (token == null || port <= 0) {
				return false;
			}
			Socket socket = new Socket();
			try {
				socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), CONNECT_TIMEOUT_MS);
				socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
				OutputStream out = socket.getOutputStream();
				out.write((HELLO + " " + token + "\n").getBytes(StandardCharsets.US_ASCII));
				out.flush();
				String reply = readAsciiLine(socket.getInputStream());
				if (!"OK".equals(reply)) {
					if ("STALE".equals(reply)) {
						System.err.println("tl-mcp: the shared server's index is out of date, starting a new server.");
					}
					socket.close();
					return false;
				}
				socket.setSoTimeout(0);
				_socket = socket;
				_out = out;
				_in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
				System.err.println("tl-mcp: using the shared server on port " + port + " (" + _registry + ").");
				return true;
			} catch (IOException ex) {
				try {
					socket.close();
				} catch (IOException ignored) {
					// Closing anyway.
				}
				return false;
			}
		}

		/**
		 * Starts a server for the project. Not destroyed with this launcher: it serves other
		 * sessions and ends by its idle timeout. On Linux in a session of its own (setsid), so a
		 * client that ends the process group of its MCP servers does not take it along.
		 */
		private Process startServer() throws IOException {
			if (Files.isRegularFile(_log) && Files.size(_log) > MAX_LOG_BYTES) {
				Files.delete(_log);
			}
			List<String> cmd = new ArrayList<>();
			if (!WINDOWS && new File("/usr/bin/setsid").canExecute()) {
				cmd.add("/usr/bin/setsid");
			}
			cmd.addAll(mvn(_settings));
			cmd.add(_coord + ":serve");
			cmd.add("-Dtl-mcp.registry=" + _registry);
			cmd.addAll(_extra);
			ProcessBuilder builder = maven(cmd)
				.redirectInput(nullFile())
				.redirectErrorStream(true)
				.redirectOutput(ProcessBuilder.Redirect.appendTo(_log.toFile()));
			addJvmOptions(builder, SERVER_JVM_OPTIONS);
			System.err.println("tl-mcp: starting a shared server, output in " + _log);
			Process server = builder.start();
			if (_prefetch == null) {
				_prefetch = startPrefetch(_settings, _extra);
			}
			return server;
		}

		private Properties readRegistry() {
			if (!Files.isRegularFile(_registry)) {
				return null;
			}
			Properties props = new Properties();
			try (InputStream in = Files.newInputStream(_registry)) {
				props.load(in);
				return props;
			} catch (IOException ex) {
				return null;
			}
		}

		/** Caller holds _writeLock. */
		private void send(String line) {
			if (_out == null) {
				return;
			}
			try {
				_out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
				_out.flush();
			} catch (IOException ex) {
				// The reader notices the broken connection.
			}
		}

		/** Caller holds _writeLock. */
		private void closeConnection() {
			if (_socket != null) {
				try {
					_socket.close();
				} catch (IOException ex) {
					// Closing anyway.
				}
			}
			_socket = null;
			_out = null;
		}

		private String tail() {
			try {
				List<String> lines = Files.readAllLines(_log, StandardCharsets.UTF_8);
				return ":\n" + String.join("\n", lines.subList(Math.max(0, lines.size() - 20), lines.size()));
			} catch (IOException | RuntimeException ex) {
				return ".";
			}
		}

		/** Reads one short ASCII line byte by byte, so nothing after it is consumed. */
		private static String readAsciiLine(InputStream in) throws IOException {
			ByteArrayOutputStream line = new ByteArrayOutputStream();
			for (int b; (b = in.read()) >= 0 && b != '\n';) {
				if (line.size() > 256) {
					return null;
				}
				line.write(b);
			}
			return line.toString(StandardCharsets.US_ASCII).trim();
		}

		private static String sha256(String text) {
			try {
				return HexFormat.of().formatHex(
					MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
			} catch (Exception ex) {
				return Integer.toHexString(text.hashCode());
			}
		}
	}

}
