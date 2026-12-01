package tabgoblin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Setup: the skill in its place, and the rest said with the paths of the server that is asked. */
class SetupTest {

    /** A download as it lies on the disk once it is unpacked, in a folder with a space in its name. */
    private static Path download(Path dir, boolean windows) throws Exception {
        Path folder = dir.resolve("my tools").resolve("tabgoblin");
        Files.createDirectories(folder.resolve("runtime").resolve("bin"));
        Files.createDirectories(folder.resolve("extension"));
        Files.writeString(folder.resolve("extension").resolve("manifest.json"), "{}");
        Files.writeString(folder.resolve("tabgoblin.jar"), "jar");
        Files.writeString(folder.resolve(windows ? "tabgoblin.cmd" : "tabgoblin"), "launcher");
        for (String java : windows ? new String[] {"java.exe", "javaw.exe"} : new String[] {"java"}) {
            Files.writeString(folder.resolve("runtime").resolve("bin").resolve(java), "java");
        }
        return folder;
    }

    @Test
    void aDownloadKnowsItsLauncherItsExtensionAndTheJavaAnAgentHasToStart(@TempDir Path dir) throws Exception {
        Path folder = download(dir, true);
        Path bin = folder.resolve("runtime").resolve("bin");
        // The window's own process runs on the Java without a console. An agent talks through
        // input and output, and is told the one with a console.
        Setup.Self self = Setup.Self.at(bin.resolve("javaw.exe"), folder.resolve("tabgoblin.jar"), "Windows 11");
        assertEquals(bin.resolve("java.exe"), self.java());
        assertEquals(folder.resolve("tabgoblin.cmd"), self.launcher());
        assertEquals(folder.resolve("extension"), self.extension());
        // Every path in quotes: the folder has a space in its name.
        assertEquals("\"" + bin.resolve("java.exe") + "\" -jar \"" + folder.resolve("tabgoblin.jar") + "\"", self.command());
        assertEquals("\"" + folder.resolve("tabgoblin.cmd") + "\" --panel", self.forAPerson("--panel"));

        Path unix = download(dir.resolve("other"), false);
        Setup.Self there = Setup.Self.at(unix.resolve("runtime").resolve("bin").resolve("java"), unix.resolve("tabgoblin.jar"), "Linux");
        assertEquals(unix.resolve("runtime").resolve("bin").resolve("java"), there.java());
        assertEquals(unix.resolve("tabgoblin"), there.launcher());
    }

    @Test
    void aBuildFromSourceHasItsExtensionInTheCheckoutAndNoLauncher(@TempDir Path dir) throws Exception {
        Path target = dir.resolve("java-server").resolve("target");
        Files.createDirectories(target);
        Path jar = Files.writeString(target.resolve("tabgoblin.jar"), "jar");
        Path java = Files.writeString(dir.resolve("java"), "java");
        // Before the extension is built there is none to point to.
        Setup.Self without = Setup.Self.at(java, jar, "Linux");
        assertNull(without.extension());
        assertNull(without.launcher());
        // A person is given the whole command then.
        assertEquals("\"" + java + "\" -jar \"" + jar + "\" --panel", without.forAPerson("--panel"));

        Path dist = dir.resolve("chrome-extension").resolve("dist");
        Files.createDirectories(dist);
        Files.writeString(dist.resolve("manifest.json"), "{}");
        assertEquals(dist, Setup.Self.at(java, jar, "Linux").extension());
    }

    @Test
    void whatIsSaidHasTheFourStepsWithThisServersOwnPathsAndRegistersNothing(@TempDir Path dir) throws Exception {
        Path folder = download(dir, true);
        Setup.Self self = Setup.Self.at(folder.resolve("runtime").resolve("bin").resolve("java.exe"),
                folder.resolve("tabgoblin.jar"), "Windows 11");
        Path home = dir.resolve("home");
        Skills.Result skill = Skills.install(Skills.Agent.CODEX, home, false);
        String said = Setup.says(skill, self);
        assertTrue(said.startsWith("TabGoblin setup for Codex\n"), said);
        assertTrue(said.contains("1. The skill, which tells the agent how to run the commands: installed in "
                + home.resolve(".agents").resolve("skills").resolve("tabgoblin")), said);
        assertTrue(said.contains("2. The command. Nothing is registered: Codex runs the tools as commands in its\n"), said);
        // Each agent is named, so that it is the same agent at every command.
        assertTrue(said.contains("\n     \"" + folder.resolve("tabgoblin.cmd") + "\" status --agent codex\n"), said);
        assertTrue(said.contains("Put this folder on your PATH so that the agent finds it:\n\n     " + folder + "\n"), said);
        assertFalse(said.contains("mcp") || said.contains("MCP"), "nothing of MCP: " + said);
        assertTrue(said.contains("Load unpacked and choose this folder:\n\n     " + folder.resolve("extension") + "\n"), said);
        assertTrue(said.contains("4. Pair, once. Open the server's window:\n\n     \"" + folder.resolve("tabgoblin.cmd") + "\" --panel\n"), said);
        // The pairing token is not Setup's to know, and is in nothing it says.
        assertFalse(said.toLowerCase().matches("(?s).*[0-9a-f]{32}.*"), said);

        // Asked again, nothing is written, and it says so.
        assertTrue(Setup.says(Skills.install(Skills.Agent.CODEX, home, false), self).contains("commands: already in "), said);

        // A skill that is there and is not this one is left alone, and the first step says what to do.
        Path claude = Skills.Agent.CLAUDE_CODE.folder(home);
        Files.createDirectories(claude);
        Files.writeString(claude.resolve("SKILL.md"), "the user's own");
        Skills.Result left = Skills.install(Skills.Agent.CLAUDE_CODE, home, false);
        assertFalse(left.ok());
        String refused = Setup.says(left, self);
        assertTrue(refused.contains("NOT installed. There is a skill in " + claude + " that is not this one"), refused);
        assertTrue(refused.contains("run this command again with --replace"), refused);
        assertEquals("the user's own", Files.readString(claude.resolve("SKILL.md")));
        // The other steps are said all the same: they do not depend on the skill.
        assertTrue(refused.contains("\" status --agent claude-code\n"), refused);

        // A server that has no extension beside it says where one is to be had.
        Setup.Self bare = new Setup.Self(self.java(), self.jar(), null, null);
        String without = Setup.says(skill, bare);
        assertTrue(without.contains("(not found beside this server"), without);
        assertTrue(without.contains("     " + bare.command() + " --panel\n"), without);

        // A build from source has no command of its own: the agent is told the Java and the jar.
        Path checkout = dir.resolve("checkout");
        Path jar = Files.createDirectories(checkout.resolve("java-server").resolve("target")).resolve("tabgoblin.jar");
        Files.writeString(jar, "");
        Setup.Self source = Setup.Self.at(dir.resolve("java"), jar, "Linux");
        assertEquals("\"" + dir.resolve("java").toAbsolutePath() + "\" -jar \"" + jar.toAbsolutePath() + "\" status --agent copilot",
                Setup.commandLine(Skills.Agent.COPILOT, source, "status"));
        assertTrue(Setup.says(skill, source).contains("A build from source has no such command"));
    }
}
