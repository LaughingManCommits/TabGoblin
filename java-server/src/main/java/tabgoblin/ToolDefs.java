package tabgoblin;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The one definition of the tools, in no protocol's terms: what each is called, what it does, what
 * it takes, whether it only reads, and whether it returns an object. The MCP server builds its tool
 * specifications from it ({@link McpMain#toolSpecs}), and the command line reads its commands and
 * their arguments from it ({@link Cli}); nothing of a tool is written a second time, and neither
 * adapter has a tool of its own.
 *
 * <p>What a tool does is in {@link BrowserService}; this is only how it is described.
 *
 * <p>What an agent is told is in two files of the jar beside this class, so that it is read and
 * reviewed as the agent gets it: {@code tools.json} describes each tool, and {@code instructions.md}
 * the tools as a whole. This class reads both once, holds them to their form, and gives both
 * interfaces the same records. A file that is not as it has to be stops the server at its start,
 * with what is wrong: a build that broke one does not pass its tests.
 */
final class ToolDefs {

    /**
     * One tool.
     *
     * @param name        its name, as both interfaces know it (browser_click)
     * @param title       what it is called where a person reads it: in a client's list of tools, when it asks for approval, in the commands' list
     * @param readOnly    it changes nothing in the page
     * @param structured  its result is an object, given next to its text, and it says so with {@link #OUTPUT_SCHEMA}
     * @param description what an agent is told it does
     * @param inputSchema its arguments, as a JSON schema
     */
    record Tool(String name, String title, boolean readOnly, boolean structured, String description, String inputSchema) {

        /** Its arguments, as the schema's tree. */
        JsonNode schema() {
            return TREE.readTree(inputSchema);
        }
    }

    private static final ObjectMapper TREE = new ObjectMapper();
    /** The keys the file and each of its tools may have. They come before the file is read: Java sets fields in order. */
    private static final Set<String> FILE_KEYS = Set.of("$comment", "sessionArgument", "outputSchema", "tools");
    private static final Set<String> TOOL_KEYS = Set.of("name", "title", "readOnly", "structured", "takesSession", "description",
            "required", "arguments");

    /** What every agent is told about the tools before its first call, by either interface. */
    static final String INSTRUCTIONS = paragraphs(resource("instructions.md"));

    private static final JsonNode FILE = TREE.readTree(resource("tools.json"));

    /**
     * What a structured result is. It says no more than "an object": the fields come from the page
     * and the extension and differ from case to case, and the SDK refuses a result that does not
     * fit the schema a tool declared. The fields are described in the tool reference.
     */
    static final String OUTPUT_SCHEMA = TREE.writeValueAsString(object(FILE, "outputSchema", "the file"));

    /** Every tool, in the order the server lists them. */
    static final List<Tool> ALL = List.copyOf(tools(FILE));

    private ToolDefs() {
    }

    /** The tool of this name, or null. */
    static Tool named(String name) {
        return ALL.stream().filter(tool -> tool.name().equals(name)).findFirst().orElse(null);
    }

    /** What a client that asked for progress is told while a call runs. */
    static String stillRunning(String tool, JsonNode arguments) {
        boolean submission = tool.equals("browser_submit")
                || (arguments != null && "submit".equals(arguments.path("intent").asString("")));
        return submission
                ? "Still running. If the user is asked to allow this in the TabGoblin popup, it waits for their answer."
                : "Still running in the browser.";
    }

    // ---- Reading the files

    /**
     * The tools of the file, each with its schema as an agent gets it: an object whose properties
     * are the shared session argument first, where the tool takes one, and then its own arguments.
     */
    static List<Tool> tools(JsonNode file) {
        onlyKeys(file, FILE_KEYS, "the file");
        ObjectNode session = object(file, "sessionArgument", "the file");
        JsonNode list = file.path("tools");
        if (!list.isArray() || list.isEmpty()) {
            throw fault("the file", "has no list of tools");
        }
        List<Tool> tools = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (JsonNode one : list) {
            String name = one.path("name").asString("");
            String where = name.isEmpty() ? "a tool without a name" : name;
            if (!name.matches("browser_[a-z]+(_[a-z]+)*") || !names.add(name)) {
                throw fault(where, "needs a name of its own of the form browser_<words>");
            }
            onlyKeys(one, TOOL_KEYS, where);
            ObjectNode arguments = object(one, "arguments", where);
            for (Map.Entry<String, JsonNode> argument : arguments.properties()) {
                JsonNode about = argument.getValue();
                if (argument.getKey().equals("session") || !about.path("type").isString() || !about.path("description").isString()
                        || about.path("description").asString().isBlank()) {
                    throw fault(where, "has an argument \"" + argument.getKey() + "\" without a type and a description, or one named session");
                }
            }
            ObjectNode schema = TREE.createObjectNode().put("type", "object");
            if (one.has("required")) {
                ArrayNode required = schema.putArray("required");
                for (JsonNode wanted : one.path("required")) {
                    if (!arguments.has(wanted.asString(""))) {
                        throw fault(where, "requires an argument it does not have: " + wanted);
                    }
                    required.add(wanted.asString());
                }
            }
            ObjectNode properties = schema.putObject("properties");
            if (flag(one, "takesSession", where)) {
                properties.set("session", session);
            }
            properties.setAll(arguments);
            tools.add(new Tool(name, text(one, "title", where), flag(one, "readOnly", where), flag(one, "structured", where),
                    text(one, "description", where), TREE.writeValueAsString(schema)));
        }
        return tools;
    }

    /**
     * The text of a Markdown file as an agent is given it: comments are left out, the lines of a
     * paragraph are joined with a space, and each paragraph is one line. A file can so be wrapped
     * like any page, and what is sent does not depend on where its lines end, or on how the
     * system that checked it out ends a line.
     */
    static String paragraphs(String markdown) {
        String text = markdown.replace("\r\n", "\n").replaceAll("(?s)<!--.*?-->", "").strip();
        return Arrays.stream(text.split("\n(?:[ \t]*\n)+"))
                .map(paragraph -> Arrays.stream(paragraph.split("\n")).map(String::strip).collect(Collectors.joining(" ")))
                .collect(Collectors.joining("\n"));
    }

    /** A file of the jar beside this class, as text. A missing file is a broken build: the server does not start without it. */
    private static String resource(String name) {
        try (InputStream in = ToolDefs.class.getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException("The jar has no " + name + " beside ToolDefs: it was built without its resources.");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void onlyKeys(JsonNode node, Set<String> allowed, String where) {
        if (!node.isObject()) {
            throw fault(where, "is not an object");
        }
        for (String key : node.propertyNames()) {
            if (!allowed.contains(key)) {
                throw fault(where, "has \"" + key + "\", which tools.json does not know; it knows " + allowed.stream().sorted().toList());
            }
        }
    }

    private static ObjectNode object(JsonNode node, String key, String where) {
        if (!(node.path(key) instanceof ObjectNode found)) {
            throw fault(where, "needs \"" + key + "\" as an object");
        }
        return found;
    }

    private static String text(JsonNode node, String key, String where) {
        JsonNode found = node.path(key);
        if (!found.isString() || found.asString().isBlank()) {
            throw fault(where, "needs \"" + key + "\" as a text");
        }
        return found.asString();
    }

    private static boolean flag(JsonNode node, String key, String where) {
        JsonNode found = node.path(key);
        if (!found.isBoolean()) {
            throw fault(where, "needs \"" + key + "\" as true or false");
        }
        return found.asBoolean();
    }

    private static IllegalStateException fault(String where, String what) {
        return new IllegalStateException("tools.json: " + where + " " + what + ".");
    }
}
