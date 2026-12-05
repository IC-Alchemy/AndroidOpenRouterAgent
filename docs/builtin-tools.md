# Built-in agent tools: implementation and verification

These tools are SDK client tools, not saved custom tools. They respect tools-off mode and the existing approval bridge. No agent-loop replacement.

| Tool | Supported behavior |
| --- | --- |
| ask_user | Pauses an active SDK run, uses existing approval dialog/notification, resumes with answer or explicit skipped result. |
| view_image | Device project image or stored chat image on a vision-capable selected model; bounded JPEG stored in the chat; image part attached after complete newest tool-call group. |
| read_document | PDF text on Android 15+ and common UTF-8 documents in the active device file area. Page offsets for PDF, character offsets for text. No OCR or DOCX yet. |
| http_request | Explicit one-call approval, public HTTPS 443. GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS; query parameters; any request header except connection-level ones (Host, Content-Length, Transfer-Encoding, Proxy-*, ...); bearer or basic auth and cookies; text, JSON, form or base64 binary body up to 32 KB. Returns status, status text, final URL, redirect chain, every response header (set-cookie as a list plus parsed cookies), HTTP version, timing, and the body as parsed JSON, text or base64, cut at 16 KB with a Range hint. Optional same-host redirects (at most 5; another host is returned, not followed). Timeout up to 60 seconds, no retries, no stored cookies. Shaping and the approval preview live in agent-runtime/src/http-request.mjs (shared with the Windows app); NativeHttpRequest.kt repeats the checks and sends it. Tokens, cookies and key-like headers or query values are redacted in the approval preview, but raw tool-call arguments may exist in the conversation history; use test credentials only until secret references are added. |
| memory_write / memory_search | User-approved upsert, project or global scope, app-private storage, case-insensitive substring search, bounded per scope. |
| notify | Explicitly approved local notification, reports permission/channel failure. |
| share_out | Android chooser for one local file, grants read access to an exported cache copy; does not claim delivery. |
| calendar | Approved read of up to 31 days/100 visible instances, Android runtime permission; creation opens the system editor for manual saving. No calendar deletion/update or write permission. |

Remaining scope: scheduled runs with durable worker execution, exact headless Chromium screenshots, hosted-file retrieval for vision/document tools, OCR and additional document formats, credential references, memory management and scheduled-task management. Do not advertise unfinished functions.

## Validation before merging

- Rebuild the checked-in runtime: `cd agent-runtime && npm ci && npm test && npm run build`. Commit the generated assets. Android CI independently builds fresh assets before packaging the APK.
- Run `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`.
- Ask a question halfway through a multi-step run; answer, skip, cancel, switch to background and return. Verify every call gets exactly one result and the run continues.
- Try a known image with a vision model and a text-only model. Check actual input_image on the wire, complete parallel tool batches, a missing image, and a custom provider. Inspect provider usage and context meter.
- Read PDF pages including a scanned page and a UTF-8 file. Deny an HTTP call, then approve a POST using a disposable credential. Verify the body, response headers, host checks, blocked private IP, a same-host redirect with followRedirects, a cross-host redirect returned unfollowed, a Range read past 16 KB, and no retry.
- Save and search memory across process restart, separate projects and global scope. Deny notification and calendar permission; verify errors. Share a file with an external app; create a calendar event but cancel the external editor and ensure the agent does not claim it was saved.
