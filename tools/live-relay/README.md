# Herdr Pocket Live Voice preview

One visible, already-running Herdr TUI agent per call; one delegated request at a time. This is **GPT-Live**, not the Realtime API. Existing dictation does not use this feature.

## Run a private relay

Use a trusted machine; it does **not** need to run Herdr or have SSH access to your agent. You need Python 3.11+, a project with GPT-Live access, an OpenAI project key kept on that machine, and a TLS endpoint Pocket can reach. The example relay limits sessions to ten minutes and one concurrent call.

1. Set `OPENAI_API_KEY` and `POCKET_LIVE_OPERATOR_SECRET` in a private environment on the relay machine. Generate a random secret of at least 32 characters, such as via `python -c 'import secrets; print(secrets.token_urlsafe(32))'`. Do not put either secret into the app.
2. From this directory, create and activate a Python virtual environment, then run `pip install -r requirements.txt` and `python relay.py serve`. The relay listens only on `127.0.0.1:8765`.
3. Publish **only** `/live` over HTTPS with a trusted certificate. Restrict access to your private network if possible. Do not proxy the ticket-mint route or log Authorization headers or audio frames. Example Caddy configuration:

   ```caddy
   voice.example.com {
       handle /live {
           reverse_proxy 127.0.0.1:8765
       }
       handle {
           respond 404
       }
   }
   ```

4. In Pocket, choose **One-time relay ticket**, save `wss://voice.example.com/live` under **Settings → Live Voice preview**. Open a Lucid chat and tap the waveform. At the relay machine, with the same operator secret in the environment, run `python relay.py mint`. Paste the one-time ticket into Pocket within two minutes. The relay consumes it once; Pocket does not persist it. Each call needs a new ticket.

A live call sends microphone audio through the relay to OpenAI and may incur API charges. Hang up with the waveform icon. Leaving or losing the Lucid chat ends the call. Closing voice does not stop agent work that was already sent.

## Test one turn

Start with a quiet, disposable agent. Ask, “Ask the agent what seven plus eight is. Ask for a complete sentence and no changes.” Pocket sends the fresh request automatically, then reads back the reply once Lucid confirms it belongs to that request. Handle tool approvals directly in Lucid chat.

Pocket uses Lucid's structured conversation events, not terminal screen parsing. It matches the request and verified reply on the same active Lucid session. Handoff and readback decisions are available in diagnostics without raw requests or replies.

[GPT-Live WebSocket protocol](https://developers.openai.com/api/reference/resources/live/primary-websocket) · [GPT-Live client delegation](https://developers.openai.com/api/docs/guides/live-delegation?delegation-mode=client)
