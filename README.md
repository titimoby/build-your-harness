# Build your own agent harness

A model only completes text. What turns it into an agent is the **harness** around it: the conversation history, the loop,
the tools, the guardrails, the context management. This repository builds a small **coding agent in Java**, one concept at
a time, writing every part of the harness ourselves.

Each step is a single runnable file, and each new step comes with an article. The difference between two consecutive steps
is exactly what that article explains:

```bash
diff 08-truncation/Agent.java 09-compaction/Agent.java
```

## The steps

| Step | What it adds |
|---|---|
| [01 — Minimal chat](01-chat/) | The model is stateless: the conversation is a list we keep and resend every turn |
| [02 — Tokens and cost](02-tokens/) | A system prompt, and a counter for tokens, cost and context-window usage |
| [03 — A first tool](03-first-tool/) | The model asks for a tool, the harness runs it and sends the result back |
| [04 — The agentic loop](04-agentic-loop/) | `if` becomes `while`: the model chains tool calls on its own |
| [05 — Bash](05-bash/) | One generic tool replaces all the specific ones, plus a terminal UI |
| [06 — Guardrails](06-guardrails/) | Read-only allowlist, human approval, and a limit on tool rounds |
| [07 — File tools](07-file-tools/) | Dedicated write and edit tools, so each tool gets its own permission |
| [08 — Truncating tool output](08-truncation/) | Long tool results are cut, keeping the start and the end |
| [09 — Compacting the history](09-compaction/) | Past a threshold, the model summarizes the conversation and the summary replaces the history |

More steps will be added here, one per article.

## Requirements

- **Java 25** and **[JBang](https://www.jbang.dev/)**: each step runs with `jbang <step>/Agent.java`, no build project needed.
- An endpoint implementing the **OpenAI Responses API** (`/v1/responses`) and its API key.

## Configuration

| Variable | Default | Used from |
|---|---|---|
| `LLM_BASE_URL` | `https://api.openai.com/v1` | step 01 |
| `LLM_API_KEY` | — | step 01 |
| `LLM_MODEL` | `gpt-6-luna` | step 01 |
| `LLM_PRICE_INPUT` / `LLM_PRICE_OUTPUT` | `0.10` / `0.50` ($ per million tokens) | step 02 |
| `LLM_CONTEXT_WINDOW` | `1050000` tokens | step 02 (and the compaction threshold from step 09) |

Prices and window size depend on your model: the API never reports them, so set them to get a meaningful counter.

## Running a step

```bash
export LLM_API_KEY=...
```

```bash
jbang 01-chat/Agent.java
```

Type `exit` to quit. Add `--inspect` to see the raw JSON exchanged with the API: it is written to `inspect.log` in the current
directory. Steps 01 to 04 print to the console, so watch it from a second terminal:

```bash
tail -F inspect.log
```

From step 04 on, the agent works on files: it reads them relative to the directory you run it from. Run it from the project
you want it to explore, giving the path to the step file: `jbang /path/to/this/repo/04-agentic-loop/Agent.java`.

From step 05 on, the agent runs in a **terminal UI** with an **Inspector** panel that shows the same JSON live. It needs a
real terminal, not the "Run" console of an IDE.

> ⚠️ **From step 05 on, the agent runs shell commands on your machine.** Step 05 has no safeguard at all; from step 06 on,
> any command that could change something asks for your approval. Either way, run it from a throwaway directory, for
> instance a copy of a project you don't mind losing:
> `cp -R /path/to/some/project /tmp/sandbox && cd /tmp/sandbox && jbang /path/to/this/repo/05-bash/Agent.java`.

## What is (and is not) the harness

- `Agent.java` in each step **is** the harness. Nothing is hidden in a framework.
- [LangChain4j](https://docs.langchain4j.dev/) is used through its **low-level API** only (`ChatModel`, `ChatMessage`,
  `ToolSpecification`…): it handles HTTP and JSON. Deciding to run a tool, running it, and looping until the
  model is done, stays in our code.
- `common/` holds the display code, kept out of the harness on purpose, so the step code stays focused on the harness
  itself: `Display.java` (console, steps 01–04) and `TuiDisplay.java` (terminal UI with [TamboUI](https://tamboui.dev/),
  from step 05). Both expose the same methods, so switching interfaces doesn't change the agent.

## License

[Apache License 2.0](LICENSE)
