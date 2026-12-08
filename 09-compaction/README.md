# Step 09 — Compacting the history

Step 08 caps each tool result, but the conversation still grows with every request: files read, commands run, answers
given. Sooner or later it fills the context window. This step lets the harness **compact** the history: when the context
gets too full, the model summarizes the conversation, and the summary replaces the whole history.

## What's in the code

- `contextSize` keeps the size of the last call (input + output tokens), already measured since step 02.
- Before each new request, if `contextSize` is above `COMPACT_AT` (80 %) of `CONTEXT_WINDOW`, `compact()` runs.
- `compact()` asks the model, with `COMPACT_PROMPT`, to summarize the conversation for itself (goal, decisions, files,
  what remains to do), then **replaces the history** with the system prompt and that summary. Since step 01 the history is
  just our list: we can rewrite it.
- Compaction only happens **between two requests**, never inside the agentic loop: cutting between a tool call and its
  result would make the next request invalid (the API expects a result for every call, as in step 06).
- The summary call goes through `send()`: its cost is counted like any other call, and it shows in the Inspector.
- The display announces it: `⟳ compacting the context: N messages (T tokens) replaced by a summary…`.

## Run

In a real terminal, from a throwaway directory (see [step 05](../05-bash/) for the keys). To see a compaction without
filling a million tokens, tell the harness the window is much smaller than it really is:

```bash
LLM_CONTEXT_WINDOW=5000 jbang /path/to/this/repo/09-compaction/Agent.java --inspect
```

## Try it

With `LLM_CONTEXT_WINDOW=5000`, type each prompt separately (how many tokens an exploration takes varies a lot from one
run to the next, so a small window makes the demo reliable):

| Prompt | What you should see |
|---|---|
| "Explore this project and summarize it." | The context percentage ends far above 100 %, with no compaction: it is only checked **between** requests, and this one request did many tool rounds |
| "What did I ask you first?" | `⟳ compacting the context…`, one extra call (the summary), then the answer, taken from the summary. In the Inspector, the request holds only the system prompt, the summary and your message |
| "Quote the first line of <a file read before the compaction> exactly." | The exact content is gone with the old history: the model reads the file again |

Things to watch: the summary itself in the Inspector (what survived, what didn't), and the context percentage right after
the compaction.

## Limits

- **A summary loses details.** The compaction prompt decides what survives; the model may need to read files again.
- Compaction costs one more model call, and it resends the whole long history one last time.
- After compaction, the provider's prompt cache no longer matches the start of the conversation: the next calls pay full price.
- The model's encrypted reasoning (step 04) is dropped with the old history.
- Compaction only happens between requests: a single request with many tool rounds can still overflow the window.
- 80 % is arbitrary: too low and the agent forgets too often, too high and one request can overflow before the next check.
