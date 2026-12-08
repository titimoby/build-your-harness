///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 25
//DEPS dev.langchain4j:langchain4j-open-ai:1.22.0
//DEPS org.slf4j:slf4j-simple:2.0.17
//SOURCES ../common/TuiDisplay.java
//FILES simplelogger.properties=../common/simplelogger.properties
//DEPS com.fasterxml.jackson.core:jackson-databind:2.22.1
//DEPS dev.tamboui:tamboui-toolkit:0.6.0
//DEPS dev.tamboui:tamboui-jline3-backend:0.6.0

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.openai.OpenAiResponsesChatModel;

// Any endpoint implementing the OpenAI Responses API (/v1/responses).
final String BASE_URL = env("LLM_BASE_URL", "https://api.openai.com/v1");
final String API_KEY = env("LLM_API_KEY", "none");
final String MODEL = env("LLM_MODEL", "gpt-6-luna");

// Prices and window size are provider-specific: the API never tells us, we have to know them.
final double PRICE_INPUT = Double.parseDouble(env("LLM_PRICE_INPUT", "0.10"));   // $ per million tokens
final double PRICE_OUTPUT = Double.parseDouble(env("LLM_PRICE_OUTPUT", "0.50")); // $ per million tokens
final int CONTEXT_WINDOW = Integer.parseInt(env("LLM_CONTEXT_WINDOW", "1050000"));

final String SYSTEM_PROMPT = """
        You are a coding agent working in the current directory.
        Use bash to explore and run the project.
        To change files, use write_file and edit_file, never sed or shell redirections. Be concise.
        Some actions need the user's approval: if one is denied, do not retry it, ask the user instead.
        Prefer one simple command per bash call, without chaining, pipes or redirections.
        """;

// A tool = what we tell the model (spec) + what we actually run.
interface ToolFunction {
    String run(JsonNode arguments) throws Exception;
}

record Tool(ToolSpecification spec, ToolFunction function) {}

final ObjectMapper json = new ObjectMapper();

// bash for everything... except writing files, where dedicated tools are more reliable and reviewable.
final Map<String, Tool> TOOLS = Map.of(
        "bash", tool("bash", "Runs a bash command in the current directory and returns its output",
                args -> bash(args.path("command").asText()), "command"),
        "write_file", tool("write_file", "Creates or overwrites a file with the given content",
                args -> writeFile(args.path("path").asText(), args.path("content").asText()), "path", "content"),
        "edit_file", tool("edit_file", "Replaces old_text by new_text in a file. old_text must appear exactly once",
                args -> editFile(args.path("path").asText(), args.path("old_text").asText(), args.path("new_text").asText()),
                "path", "old_text", "new_text"));

// Guardrails: the harness, not the model, is the security boundary.
final int MAX_TOOL_ROUNDS = 25; // per user request: a runaway loop costs time and money
// Read-only programs run without asking. Any other command needs the user's approval.
final Set<String> READ_ONLY = Set.of("ls", "cat", "head", "tail", "wc", "grep", "pwd", "tree");
final Pattern HIDDEN_COMMANDS = Pattern.compile("[`$<>\\n]"); // substitutions, redirections, extra lines

// Every tool result stays in the history and is resent with every call: cap its size.
final int MAX_TOOL_OUTPUT = 10_000; // characters, roughly 2,500 tokens

// When the context fills up, the model summarizes the conversation and the summary replaces the history.
final double COMPACT_AT = 0.8; // share of CONTEXT_WINDOW
final String COMPACT_PROMPT = """
        Summarize our conversation so far, for yourself: it will replace the whole history.
        Keep the user's goal and requests, decisions made, files read or changed, and what remains to do.
        Be complete but brief. Answer with text only, do not call any tool.
        """;

long totalInput = 0;
long totalOutput = 0;
int contextSize = 0; // tokens of the last call: what the next call starts from

TuiDisplay display; // terminal UI (common/TuiDisplay.java), not part of the harness

void main(String[] args) {
    boolean inspect = List.of(args).contains("--inspect");
    display = new TuiDisplay(inspect);
    ChatModel model = OpenAiResponsesChatModel.builder()
            .baseUrl(BASE_URL).apiKey(API_KEY).modelName(MODEL)
            .store(false) // stay stateless: the server keeps nothing, we resend the history
            .include(List.of("reasoning.encrypted_content")) // ...including the model's reasoning between loop turns
            .logRequests(inspect).logResponses(inspect) // raw JSON on the wire, written to inspect.log
            .build();

    List<ChatMessage> history = new ArrayList<>();
    history.add(SystemMessage.from(SYSTEM_PROMPT));

    display.banner(MODEL, BASE_URL);
    while (true) {
        String input = display.readUserInput();
        if (input == null || input.equals("exit")) break;
        if (contextSize > COMPACT_AT * CONTEXT_WINDOW) compact(model, history); // between requests, never mid-loop
        history.add(UserMessage.from(input));
        AiMessage answer = send(model, history);

        // The agentic loop, now bounded: at most MAX_TOOL_ROUNDS rounds of tool calls per request.
        int rounds = 0;
        while (answer.hasToolExecutionRequests() && rounds++ < MAX_TOOL_ROUNDS) {
            for (var call : answer.toolExecutionRequests()) {
                display.toolCall(call);
                String result = truncate(execute(call));
                display.toolResult(result);
                history.add(ToolExecutionResultMessage.from(call, result));
            }
            answer = send(model, history);
        }
        if (answer.hasToolExecutionRequests()) {
            // Limit reached: every requested call still needs a result, or the next request is invalid.
            for (var call : answer.toolExecutionRequests()) {
                history.add(ToolExecutionResultMessage.from(call, "Not executed: tool round limit reached."));
            }
            display.answer("Stopped: more than " + MAX_TOOL_ROUNDS + " tool rounds for one request.");
        } else {
            display.answer(answer.text());
        }
    }
}

AiMessage send(ChatModel model, List<ChatMessage> history) {
    var request = ChatRequest.builder().messages(history).toolSpecifications(TOOLS.values().stream().map(Tool::spec).toList()).build();
    var response = model.chat(request);
    history.add(response.aiMessage());

    // Every call pays again for the whole history, tool calls and results included.
    var usage = response.tokenUsage();
    if (usage != null) { // usage is optional in the API: some providers don't report it
        totalInput += usage.inputTokenCount();
        totalOutput += usage.outputTokenCount();
        double cost = (totalInput * PRICE_INPUT + totalOutput * PRICE_OUTPUT) / 1_000_000;
        contextSize = usage.inputTokenCount() + usage.outputTokenCount();
        display.usage(usage.inputTokenCount(), usage.outputTokenCount(), cost, 100.0 * contextSize / CONTEXT_WINDOW);
    }
    return response.aiMessage();
}

// The history is ours: replace it by a summary written by the model itself.
void compact(ChatModel model, List<ChatMessage> history) {
    display.compacting(history.size(), contextSize);
    history.add(UserMessage.from(COMPACT_PROMPT));
    String summary = send(model, history).text();
    history.clear();
    history.add(SystemMessage.from(SYSTEM_PROMPT));
    history.add(UserMessage.from("Summary of our conversation so far:\n" + summary));
}

// The harness, not the model, runs the code.
String execute(ToolExecutionRequest call) {
    Tool tool = TOOLS.get(call.name());
    if (tool == null) return "Error: unknown tool " + call.name();
    try {
        JsonNode arguments = json.readTree(call.arguments());
        if (!isReadOnly(call.name(), arguments) && !display.confirm(call)) {
            return "Denied: the user refused this action.";
        }
        return tool.function().run(arguments);
    } catch (Exception e) {
        return "Error: " + e; // the model sees the error and can try something else
    }
}

// Keeps the start and the end (errors and exit codes are usually at the end), and tells the model how to see the rest.
String truncate(String output) {
    if (output.length() <= MAX_TOOL_OUTPUT) return output;
    int cut = output.length() - MAX_TOOL_OUTPUT;
    return output.substring(0, MAX_TOOL_OUTPUT / 2)
            + "\n[... " + cut + " characters cut. Use head, tail or grep to see a specific part ...]\n"
            + output.substring(output.length() - MAX_TOOL_OUTPUT / 2);
}

// Auto-approved only if it can't change anything: nothing hidden ($(...), redirections...), and every
// chained or piped command is read-only. "ls && cat README.md | head" passes, "ls; rm -rf ~" does not.
boolean isReadOnly(String toolName, JsonNode arguments) {
    if (!toolName.equals("bash")) return false; // writing files always needs approval
    String command = arguments.path("command").asText();
    if (HIDDEN_COMMANDS.matcher(command).find()) return false;
    for (String segment : command.split("&&|\\|\\||[;|&]")) {
        String part = segment.strip();
        String program = part.split("\\s+")[0];
        if (!READ_ONLY.contains(program) && !part.matches("git (status|diff|log)( .*)?")) return false;
    }
    return true;
}

// Builds a tool whose parameters are all required strings.
Tool tool(String name, String description, ToolFunction function, String... parameters) {
    var schema = JsonObjectSchema.builder();
    for (String parameter : parameters) schema.addStringProperty(parameter);
    var spec = ToolSpecification.builder()
            .name(name).description(description)
            .parameters(schema.required(parameters).build())
            .build();
    return new Tool(spec, function);
}

// Runs any command: execute() decides first whether it needs the user's approval.
String bash(String command) throws Exception {
    Path output = Files.createTempFile("bash", ".log");
    try {
        Process process = new ProcessBuilder("bash", "-c", command)
                .redirectErrorStream(true).redirectOutput(output.toFile()) // stdout + stderr, like a terminal
                .start();
        process.getOutputStream().close(); // no stdin: a command waiting for input fails instead of hanging
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            return new String(Files.readAllBytes(output)) + "\n[killed: timeout after 30s]";
        }
        return new String(Files.readAllBytes(output)) + "\n[exit code " + process.exitValue() + "]";
    } finally {
        Files.deleteIfExists(output);
    }
}

String writeFile(String path, String content) throws IOException {
    Path file = Path.of(path);
    if (file.getParent() != null) Files.createDirectories(file.getParent());
    Files.writeString(file, content);
    return "Wrote " + path + " (" + content.lines().count() + " lines)";
}

// Exact text, no regex, and it must be unique: the edit lands exactly where the model meant it.
String editFile(String path, String oldText, String newText) throws IOException {
    String content = Files.readString(Path.of(path));
    int first = content.indexOf(oldText);
    if (first < 0) return "Error: old_text not found in " + path + ". Read the file again and copy the text exactly.";
    if (content.indexOf(oldText, first + 1) >= 0) return "Error: old_text appears several times in " + path + ". Include more surrounding lines.";
    Files.writeString(Path.of(path), content.substring(0, first) + newText + content.substring(first + oldText.length()));
    return "Edited " + path;
}

String env(String name, String fallback) {
    String value = System.getenv(name);
    return value == null || value.isBlank() ? fallback : value;
}
