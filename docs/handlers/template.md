# Template handler

Back to the [user guide](../USER_GUIDE.md) · [Which layer?](../WHICH_LAYER.md)

A template tool returns fixed text with the values from the call filled in. It calls nothing on the network and does not use a model. The text goes back to the agent as the tool result, and the agent decides what to say with it.

## When to use it

Use a template when the same shape of text should come back every time, such as a status line, a checklist, or a message with a few blanks. If the text has to come from a website, use a [webhook](webhook.md). If it has to be worked out (sums, dates, conversions), use a mini app.

## Set one up

Open **Settings → Tools → Save and open custom tools & skills**, add a tool, and set **Handler** to **Template**. Fill in:

- **JSON input schema**: the fields the agent passes in. It must be an object.
- **Response template**: the text to return, with `{{field}}` wherever a value goes.

For example, with this schema:

```json
{"type":"object","properties":{"name":{"type":"string"},"items":{"type":"array","items":{"type":"string"}}},"required":["name"]}
```

and this template:

```
Hi {{name}}, here is your list:
{{items}}
```

a call with `name` set to `Ana` and `items` set to `["milk","eggs"]` returns:

```
Hi Ana, here is your list:
["milk","eggs"]
```

Text values are inserted as they are. Anything else (numbers, lists, objects) is inserted as JSON. Spaces inside the braces are allowed: `{{ name }}` works too.

If a call leaves out a field, its `{{field}}` stays in the output as written. Mark fields you need as `required` in the schema.

Saving fails if the template uses a `{{field}}` that the schema does not define.

## Schema rules

- The schema is a JSON object with `"type":"object"`.
- It can be up to 8,192 characters.
- It can have up to 24 properties. Each name starts with a letter, then letters, digits or underscores, up to 64 characters.
- Field types are `string`, `integer`, `number`, `boolean`, `array` (with `items`) and `object`. Objects can nest up to five levels.
- Every name in `required` must be a property.
- Tools saved from chat are checked strictly. Keywords outside the common set, such as `enum` or `default`, stop the tool from saving.

## Limits

| Item | Limit |
| --- | --- |
| Tool name | Lowercase letters, digits and underscores, up to 63 characters |
| Purpose (description) | 1 to 1,024 characters |
| Response template | Up to 12,000 characters |
| Output | 32,000 characters. Longer output is cut at that point, with no note |

## What it cannot do

- No conditions, loops, math or dates. Use a mini app for those.
- No calls to websites or apps. Use a [webhook](webhook.md).
- No reading files or saved data.
- No questions to you. Use an [ask](ask.md) tool.
- No formatting. The output is the text you wrote, filled in.
- Nothing secret. The template is saved in the app settings and the text it returns is part of the agent's conversation.
