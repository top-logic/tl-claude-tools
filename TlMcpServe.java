/*
 * SPDX-FileCopyrightText: 2026 (c) Business Operation Systems GmbH <info@top-logic.com>
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-BOS-TopLogic-1.0
 */

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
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
 * Shutdown: Maven runs as a child process (mvn/mvn.cmd, which starts the Maven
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
	private static final String DEFAULT_COORD = "com.top-logic:tl-mcp-server:0.1.3";

	private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

	/** tl-mcp-server is compiled for Java 17 (class file version 61). */
	private static final int MIN_JAVA = 17;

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

		Process prefetch = startPrefetch(settings, extra);

		List<String> serve = mvn(settings);
		serve.add(coord + ":serve");
		serve.addAll(extra);
		warnIfMvnCmdPinsJavaHome();
		Process server = maven(serve)
			.redirectError(ProcessBuilder.Redirect.INHERIT)
			.start();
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
			Process process = maven(cmd)
				.redirectInput(nullFile())
				.redirectErrorStream(true)
				.start();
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

}
