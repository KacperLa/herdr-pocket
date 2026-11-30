# Live Voice (beta)

In Pocket, open **Settings → Live Voice preview** and choose a
trusted service:

- **GPT Live compatible:** enter your proxy's HTTPS/WSS URL and client API key.
  Pocket speaks the GPT Live primary WebSocket protocol, not the Realtime
  protocol. Leave an OpenAI project key on the proxy, not in Pocket.
- **FOSS-Live:** enter its HTTPS/WSS URL and project bearer key. Pocket uses
  `local-live` and lets the server choose the voice. A base URL gets
  `/v1/live/sessions` appended; a complete custom path is used as supplied.
- **One-time relay ticket:** use the [optional relay](../tools/live-relay)
  and paste a fresh ticket at call start.

Connection changes save when you finish editing a field.
A different service or URL needs its own API key.

**Lucid:** Tap the waveform to start the call immediately. Android may ask for
microphone permission the first time; the relay-ticket profile still needs its
one-time ticket. Pocket reads the reply
from the same session as the chat. Tool approvals stay in Lucid chat.

Live calls are available only in Lucid chat. Voice requests go to the same
conversation, and Pocket reads back only the verified reply to that request.
FOSS-Live can speak progress for tasks started in the call, including when
Lucid is waiting for approval. Tool approvals remain manual in Lucid chat.
To stop a task, use **Stop agent** in the Lucid chat composer. Pocket does not
interpret speech or delegated text as a stop or replace command. If you need to
change a running task, stop it in chat, then send the corrected request after
Lucid confirms it stopped. Stopping does not undo work already done.

During a call, tap the speaker icon to choose from Android's available call
outputs. A check marks the current output. The phone earpiece uses the device's
proximity sensor, when supported, to turn the screen off near your ear and back
on when you move away. The mic button mutes what Pocket sends to the Live Voice
service without interrupting playback. Mute applies only to the current call.

Pocket sends fresh, valid caller requests and shares verified replies without
per-request dialogs. Uncertain input is not sent. Handoff and readback outcomes
are recorded in diagnostics without copying the request or reply text.

Stored replies are not silently cropped or summarized. FOSS-Live receives up to
2,000 Unicode scalars and 8,000 UTF-8 bytes per append, with 16,000 UTF-8 bytes
per delegation counting separators. Pocket splits at paragraph or complete
sentence boundaries, sends each passage after the previous acknowledgement, and
stops if the route changes or speech is interrupted. If a passage won’t fit, the
full reply stays in Lucid chat. The service may reject a full speech queue or remove Markdown
formatting and fenced code before synthesis. GPT-Live accepts one append up to
its own 500-token limit and may paraphrase. A reply outside the transport limit
stays in Lucid chat; ask the agent for a shorter reply. An unknown
acknowledgement does not cause a retry.
The prompt limit is separate: 4,000 UTF-16 units of single-line text.

After a failed call, open **Live Voice preview → View diagnostics →
Copy diagnostics**. The recent log exists only in memory and contains
allowlisted event names and counts, not URLs, keys, terminal text, transcripts
or raw service responses.
