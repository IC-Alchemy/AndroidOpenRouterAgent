# Webhook handler

Back to the [user guide](../USER_GUIDE.md) · [Which layer?](../WHICH_LAYER.md) · [Template](template.md) · [Ask](ask.md)

A webhook tool calls one fixed public HTTPS endpoint and returns the response to the agent. You write the address when you save the tool. The agent can only fill in the values you marked as placeholders. It cannot change the host, the scheme, the headers or the credentials.

Every call asks you for approval first. Nothing is sent until you allow it.

## When to use it

Use a webhook for a read-only lookup on a public JSON API, such as a catalog, a registry or a search. For a POST to a public API, a webhook also works. If the API needs a key or a login, or offers many endpoints, use an [MCP server](../WHICH_LAYER.md) instead.

## Set one up

Open **Settings → Tools → Save and open custom tools & skills**, add a tool, and set **Handler** to **Webhook**.

- **HTTPS endpoint**: the URL, with `{name}` wherever a value goes.
- **JSON input schema**: one property for each placeholder, plus any other fields the agent should send.
- **Request options** (collapsed, under the schema): the method (GET or POST), the timeout, the reply size, and **Save files and long replies to the workspace**.

If the URL has a `{name}` with no matching field in the schema, the editor shows **Add to schema**. It adds a string field for that name, and marks it required if it is in the path. A name that contains `doi` gets a DOI pattern. A preview line under the options shows the method and the URL, with each placeholder shown by name.

## URL templates

- The URL starts with `https://`, and the host is written out in full. No placeholder can appear in the host.
- `{name}` fills one path segment or one query value. It cannot contain `/`.
- `{name+}` fills a path value that may contain `/`. Each piece is encoded and the slashes are kept. Use it for values such as DOIs, which contain a slash.
- Query parameter names are fixed. A placeholder must be the whole value, as in `?rows={rows}`. Literal parameters such as `?format=json` are allowed.
- Placeholder names are letters, digits and underscores, starting with a letter. Each one must be a property in the schema.

Values have limits:

- Up to 512 characters.
- No control characters, no `..`, no `//`, no empty path segments, and no encoded slash (`%2F` or `%5C`).
- Query values cannot contain `&`, `#` or line breaks.

Refused when you save the tool:

- A fragment (`#`), user name or password in the URL, or an empty query (`?` or a trailing `&`).
- A host that is private or local (see below).

Refused on each call: any value that breaks the value rules above. The tool returns a message and sends nothing.

## GET or POST

- **GET** sends the values in the URL and no body. Schema fields that are not in the URL are ignored. Use GET for lookups.
- **POST** sends a JSON body with every schema field that is not used in the URL, as `Content-Type: application/json`. If every field is in the URL, the body is empty, and the save checks warn you to use GET.

## Hosts and addresses

- Public hosts only. Refused: `localhost`, names ending in `.localhost`, `.local`, `.internal`, `.lan` or `.home.arpa`, names with no dot, and private, loopback, link-local and carrier-NAT addresses, for IPv4 and IPv6.
- The app also checks the addresses a name resolves to. If any of them is private, the call is blocked.
- HTTPS on port 443 only. A URL with another port saves, but every call to it is blocked.
- No credentials anywhere. A tool sends only `Accept`, `Content-Type` and a fixed `User-Agent`. It sends no cookies and no `Authorization` header. A URL cannot carry a user name or password, and query names such as `key`, `api_key`, `token`, `secret`, `password`, `auth` or `sig` are refused. For a keyed API, use an MCP server, which keeps its key outside the tool definition.

## Approval, rate and time

- Each call asks for approval before anything is sent.
- A tool can make 30 calls a minute. More calls are refused until the minute passes.
- **Timeout**: 15 seconds by default, from 1 to 60 in Request options. The timeout applies to each attempt.
- **Retries**: a GET that gets a 429 or a 5xx is retried up to two more times. The wait is the server's `Retry-After` (seconds or a date) if it sent one, otherwise about 1 second and then 2 seconds. No single wait is longer than 10 seconds. A POST is never retried, so a write is not sent twice.
- **Redirects** are not followed. A 3xx response comes back as a `redirect` failure, and the message says to use the final URL as the endpoint.

## Reply size and response caps

- **Reply size**: 20,000 characters by default, from 1,000 to 100,000 in Request options.
- **JSON** is shortened by value. Long strings are cut, and long lists and objects keep their first entries, with a marker such as `…37 more items`. The note says the JSON was shortened.
- **HTML** has its scripts, styles and tags removed, and keeps the text.
- **Other text** is cut at the reply size, with a note.
- Every note ends with a hint to ask for less, such as using a narrowing parameter or a more specific value.
- The app reads at most **2 MB** of a response. With **Save files** on, it reads up to **10 MB**. Anything past the cap is cut, and the note says so.

## What the agent gets back

| Field | Meaning |
| --- | --- |
| `ok` | `true` when the response had a status below 400 |
| `status` | The HTTP status. `0` when no response arrived |
| `contentType` | The response type, without parameters |
| `url` | The URL called. Path values are shown. Query values appear as `<name>`, so secrets are not logged |
| `elapsedMs` | Time taken, in milliseconds |
| `body` | The reply, shortened if needed |
| `note` | Why the reply was shortened, and how to ask for less |
| `message` | A plain reason when `ok` is `false`, or the saved-file message |
| `retryAfter` | Seconds from `Retry-After`, on a final 4xx or 5xx response that sent one |
| `failure` | The failure class, when no usable response arrived (see below) |

With **Save files** on, a successful call can also return `saved`, `path`, `bytes`, `mimeType`, `sha256`, `preview` and `readWith` (see [Saved files](#saved-files)).

Argument problems, such as a value with `..`, come back as `ok: false`, `status: 0` and a message, with no `failure` field.

HTTP errors (`ok: false` with a `status`) have a message for common cases: 429 says to wait, 5xx says the server failed, 404 says to check the value, and 401 or 403 says the tool sends no credentials and the API may need a key.

### Failure classes

| `failure` | Meaning | What to do |
| --- | --- | --- |
| `dns` | The host name did not resolve | Check the host |
| `timeout` | No answer within the timeout | Narrow the request or try later |
| `blocked` | Refused before sending: not HTTPS, a port other than 443, a private address, or a method other than GET or POST | Fix the URL |
| `network` | Another connection failure | Try again later |
| `redirect` | A redirect, which is not followed | Use the final URL as the endpoint |
| `cors` | The request fell back to the WebView and was blocked, usually because the server sends no CORS headers | Calls normally use the app's own HTTP client, which does not need CORS. If this appears, use an MCP server |

## Saved files

Turn on **Save files and long replies to the workspace** to keep large or binary responses out of the reply.

- Binary responses (anything that is not text, JSON or XML) and text longer than the reply size are saved to a workspace file instead of the reply. Text files also return a preview of up to 400 characters.
- Each save asks for a **second approval** that names the file before it is written.
- The path is `outputs/<tool>/<name>-<hash8>.<ext>`. `<name>` is the last part of the URL, `<hash8>` is the first eight characters of the file's SHA-256 hash, and the extension comes from the content type. Only letters, digits, dots, dashes and underscores are kept.
- Programs and scripts are never saved. This covers executable content types, extensions such as `.exe`, `.apk`, `.sh`, `.js` and `.py`, and files whose first bytes look like a program.
- Files over 10 MB are cut, and the message says so.
- Text files can be read with `read_project_file` using the returned path. For other types, the agent can only tell you where the file is.
- The chat needs a file area. Without one, the file is not saved.

## Worked example: Crossref

This tool looks up a published work by its DOI on the public Crossref API.

- **Name**: `crossref_work`
- **Purpose**: Look up a published work by DOI on Crossref. Read-only. Use it when the user gives a DOI.
- **Handler**: Webhook
- **HTTPS endpoint**: `https://api.crossref.org/works/{doi+}`
- **Request options**: method GET. Leave the others at their defaults.

The `{doi+}` placeholder is used instead of `{doi}` because a DOI such as `10.1000/xyz123` contains a slash, and `{name}` does not allow one.

Schema:

```json
{"type":"object","properties":{"doi":{"type":"string","maxLength":512,"pattern":"^10\\.\\d{4,9}/\\S+$","description":"A DOI such as 10.1000/xyz123."}},"required":["doi"]}
```

The pattern is `^10\.\d{4,9}/\S+$`, written here with escaped backslashes so it is valid JSON. A value that does not match is refused before the call. The `doi` field is required because it is in the path.

A call with `doi` set to `10.1000/xyz123` asks for approval, then sends a GET to `https://api.crossref.org/works/10.1000/xyz123`. There is no body. The reply is JSON, and if it is longer than the reply size it is shortened and the note says so.

## Limits at a glance

| Setting | Default | Range or cap |
| --- | --- | --- |
| Timeout | 15 s | 1 to 60 s |
| Reply size | 20,000 characters | 1,000 to 100,000 characters |
| Response read | 2 MB | 10 MB with Save files on |
| Saved file | none | 10 MB |
| Retries | GET only, 2 | 429 and 5xx only |
| Calls | 30 a minute per tool | Fixed |
| Schema | 8,192 characters | 24 properties |
