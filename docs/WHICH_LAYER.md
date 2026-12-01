# Which layer?

Back to the [user guide](USER_GUIDE.md). Customize your agent under **Settings → Tools → Save and open custom tools & skills**, or ask the agent in chat to make one.

Pick the lightest layer that does the job.

| If you need | Use | Notes |
| --- | --- | --- |
| The same text back every time, with a few values filled in | [Custom tool: template](handlers/template.md) | Calls nothing and does no math |
| One line of text from you, at the moment the agent needs it | [Custom tool: ask](handlers/ask.md) | Pauses the run; your answer is text. Agent mode only |
| A read-only lookup on a public JSON API, with values in the path or query | [Custom tool: webhook](handlers/webhook.md) (GET) | Fixed public HTTPS host, approval on every call |
| A POST of JSON to a public API with no key | [Custom tool: webhook](handlers/webhook.md) (POST) | Never retried; body is the schema fields not in the URL |
| An API that needs a key or a login | MCP server | Tool definitions cannot hold secrets. The app supports one remote MCP server |
| Many endpoints from one service | MCP server | One server offers many tools, so each endpoint is not a separate webhook |
| Arithmetic, unit conversion, or data kept between uses | Mini app | Its own sandboxed page; keeps its data on the phone; can call public HTTPS APIs |
| A repeatable procedure or a house style | Skill | Text instructions the agent loads when needed, or pinned to every run |
| A bounded sub-task handed to another model | Subagent | Its own model and instructions; you can see its activity |

Rule of thumb:

1. Fixed text comes back as a template. A question for you is an ask tool.
2. One public endpoint with no key is a webhook. A key, a login or several endpoints means an MCP server.
3. Math, unit conversion or saved state means a mini app.
4. A procedure or a house style is a skill. A separate worker for part of the task is a subagent.
5. If two layers fit, choose the one with fewer moving parts, and change it later if it falls short.
