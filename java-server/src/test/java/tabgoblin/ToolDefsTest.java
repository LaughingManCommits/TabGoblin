package tabgoblin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** What the model is told: read from the jar's files, the same through both interfaces. */
class ToolDefsTest {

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
