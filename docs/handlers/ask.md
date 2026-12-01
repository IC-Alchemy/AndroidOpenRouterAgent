# Ask handler

Back to the [user guide](../USER_GUIDE.md) · [Which layer?](../WHICH_LAYER.md)

An ask tool pauses the run and asks you a question. Your typed answer goes back to the agent as the tool result. It is not a form: the app shows one text box for the answer.

## When to use it

Use an ask tool when the agent needs one piece of information only you can give, such as a name, a choice between two files, or a go-ahead for something it cannot undo. The agent asks the question at the moment it needs the answer, so you do not have to write the question in advance.

It works in **Agent** mode only. In **Chat** mode, tools are not sent.

## Set one up

Open **Settings → Tools → Save and open custom tools & skills**, add a tool, and set **Handler** to **Ask me**.

- There is no response template. An ask tool with a value is refused.
- The **JSON input schema** still matters. When the run pauses, the app shows the arguments the agent passed, so give each field a clear name and description. A field such as `question` (a string the agent fills in with the question text) works well.

The app does not offer a list of choices. If you want the agent to offer options, have it write them into the question text, or use a [template](template.md) for a fixed set of replies.

## What the agent gets back

The tool returns one field:

- `answer`: your text, or `null` when no answer comes back.

The agent then continues the run with your answer.

## Pausing and notifications

The run waits for you. Waiting does not count against the run's time limits. Questions from the agent open the app. If the run is in the background, see [Background runs](../USER_GUIDE.md#background-runs) for how the notification behaves.

## Tips

- Use it for a single question. For several answers, have the agent ask them one at a time.
- Describe the question in the tool's purpose, so the agent knows when to ask instead of guessing.
- Do not use it to collect passwords or keys. Your answer becomes part of the agent's conversation, which is sent to the model provider.
