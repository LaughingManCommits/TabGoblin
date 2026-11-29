package tabgoblin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/** What the model is told: read from the jar's files, the same through both interfaces. */
class ToolDefsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** A file of one tool, with what is given put in place of the tool's own entries. */
    private static List<ToolDefs.Tool> read(String tool) {
        return ToolDefs.tools(JSON.readTree("""
                {"sessionArgument":{"type":"string","description":"Which tab."},"outputSchema":{"type":"object"},
                 "tools":[%s]}""".formatted(tool)));
    }

    private static final String GOOD = """
            {"name":"browser_look","title":"Look","readOnly":true,"structured":false,"takesSession":true,
             "description":"Looks.","required":["at"],"arguments":{"at":{"type":"integer","description":"Where."}}}""";

    @Test
    void aToolsSchemaIsItsArgumentsAfterTheSharedSessionArgument() {
        ToolDefs.Tool tool = read(GOOD).get(0);
        assertEquals("Look", tool.title());
        assertEquals("""
                {"type":"object","required":["at"],"properties":{"session":{"type":"string","description":"Which tab."},\
                "at":{"type":"integer","description":"Where."}}}""", tool.inputSchema());
    }

    @Test
    void aFileThatIsNotAsItHasToBeIsRefusedWithWhatIsWrong() {
        String[][] faults = {
            {GOOD.replace("\"readOnly\"", "\"readonly\""), "browser_look has \"readonly\""},
            {GOOD.replace("\"description\":\"Where.\"", "\"description\":\"\""), "argument \"at\""},
            {GOOD.replace("[\"at\"]", "[\"where\"]"), "requires an argument it does not have"},
            {GOOD.replace("\"at\":{", "\"session\":{"), "named session"},
            {GOOD.replace("browser_look", "look"), "needs a name of its own"},
            {GOOD + "," + GOOD, "needs a name of its own"},
            {GOOD.replace("\"structured\":false", "\"structured\":\"no\""), "\"structured\" as true or false"},
        };
        for (String[] fault : faults) {
            IllegalStateException refused = assertThrows(IllegalStateException.class, () -> read(fault[0]), fault[1]);
            assertTrue(refused.getMessage().startsWith("tools.json: ") && refused.getMessage().contains(fault[1]), refused.getMessage());
        }
    }

    @Test
    void theJarsFileHasTheFifteenToolsEachWithItsTitle() {
        assertEquals(15, ToolDefs.ALL.size());
        assertFalse(ToolDefs.named("browser_status").schema().path("properties").has("session"), "status is of no session");
        assertFalse(ToolDefs.named("browser_show_panel").schema().path("properties").has("session"), "the window is the server's, of no session");
        assertEquals("session", ToolDefs.named("browser_click").schema().path("properties").propertyNames().iterator().next());
    }

    @Test
    void aMarkdownFileIsSentAsItsParagraphsOneToALine() {
        String file = "<!-- for whoever edits this -->\r\n\r\nFirst paragraph,\r\nwrapped  \r\nhere.\r\n\r\n\r\nSecond one.\n";
        assertEquals("First paragraph, wrapped here.\nSecond one.", ToolDefs.paragraphs(file));
    }

    @Test
    void theInstructionsAreReadFromTheJarWithoutTheirComment() {
        assertTrue(ToolDefs.INSTRUCTIONS.startsWith("Generic tools for the user's own Chrome tabs."), ToolDefs.INSTRUCTIONS);
        assertFalse(ToolDefs.INSTRUCTIONS.contains("<!--"));
        assertFalse(ToolDefs.INSTRUCTIONS.contains("\r"));
    }

    @Test
    void theInstructionsNameOnlyToolsThereAre() {
        List<String> tools = ToolDefs.ALL.stream().map(ToolDefs.Tool::name).toList();
        Matcher named = Pattern.compile("\\bbrowser_[a-z_]+").matcher(ToolDefs.INSTRUCTIONS);
        int seen = 0;
        while (named.find()) {
            assertTrue(tools.contains(named.group()), named.group() + " is named in the instructions and is no tool");
            seen++;
        }
        assertTrue(seen > 0, "the instructions name the tools");
    }

    @Test
    void theCommandLineGivesTheSameInstructionsAsTheMcpServer() {
        assertEquals(ToolDefs.INSTRUCTIONS, Cli.catalogue().path("instructions").asString());
    }
}
