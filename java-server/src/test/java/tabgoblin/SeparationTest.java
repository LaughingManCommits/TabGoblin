package tabgoblin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The command line is the one way in, and nothing of MCP is left in the server: no class imports
 * the protocol's SDK, and the build does not carry it. This is what a user shows to an organisation
 * that forbids MCP, so it is held here, by the sources.
 */
class SeparationTest {

    private static final Path SOURCES = Path.of("src", "main", "java", "tabgoblin");

    @Test
    void noSourceOfTheServerImportsMcp() throws IOException {
        try (Stream<Path> files = Files.list(SOURCES)) {
            List<String> speaking = files.map(Path::getFileName).map(Path::toString).filter(file -> file.endsWith(".java"))
                    .filter(file -> {
                        try {
                            return Files.readString(SOURCES.resolve(file), StandardCharsets.UTF_8).contains("io.modelcontextprotocol");
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }).sorted().toList();
            assertEquals(List.of(), speaking);
        }
    }

    @Test
    void theBuildDoesNotCarryTheMcpSdk() throws IOException {
        String pom = Files.readString(Path.of("pom.xml"), StandardCharsets.UTF_8);
        assertFalse(pom.contains("io.modelcontextprotocol"), "pom.xml names the MCP SDK");
        assertFalse(classAvailable("io.modelcontextprotocol.spec.McpSchema"), "the MCP SDK is on the class path");
    }

    private static boolean classAvailable(String name) {
        try {
            Class.forName(name, false, SeparationTest.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    @Test
    void theCommandsAreBuiltFromTheOneDefinitionOfTheTools() {
        List<String> defined = ToolDefs.ALL.stream().map(ToolDefs.Tool::name).toList();
        List<String> commands = Cli.tools().stream().map(ToolDefs.Tool::name).toList();
        assertEquals(defined, commands);
        assertEquals(15, defined.size());
        for (ToolDefs.Tool tool : ToolDefs.ALL) {
            assertTrue(tool.title() != null && !tool.title().isBlank(), tool.name() + " has a title");
            assertTrue(tool.schema().path("properties").has("session")
                    || List.of("browser_status", "browser_show_panel").contains(tool.name()), tool.name() + " takes a session");
        }
    }

    @Test
    void aToolsErrorHasItsCodeAsAFieldAndInFrontOfItsText() {
        BrowserService.ToolResult error = BrowserService.ToolResult.error("SITE_BLOCKED", "example.org is on the list.");
        assertTrue(error.isError());
        assertEquals("SITE_BLOCKED", error.code());
        assertEquals("Error [SITE_BLOCKED]: example.org is on the list.", error.text());
        BrowserService.ToolResult ok = BrowserService.ToolResult.ok("fine");
        assertFalse(ok.isError());
        assertEquals(null, ok.code());
    }
}
