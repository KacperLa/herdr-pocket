# Herdr Pocket

**Your Herdr workspaces on Android.** Check which agents need you, pick up an existing terminal, or move a file without going back to your desk.

Pocket is an independent client for [Herdr](https://herdr.dev/). Your agents run on your Linux or macOS host; Pocket connects to it over SSH. No Pocket account is required.

[Get started](#connect-to-your-host) · [Build from source](#build-from-source) · [Compatibility](#compatibility)

<p>
  <a href="docs/screenshots/agents.webp"><img src="docs/screenshots/agents.webp" width="520" alt="Herdr Pocket Agents view showing two demo agents, with blocked and done status icons"></a>
</p>

*Agents view, captured on Android with demo data.*

## What you can do

- **Find the right session.** See agents in attention order or switch to **Spaces** for agents and shells grouped by workspace. Search, filter by status, and pin the agents you reach for most.
- **Use a real terminal.** Open a running pane, pinch to resize the text, and use the shortcut bar for Tab, Escape, Ctrl, Alt, paste, and a D-pad with Enter and paging keys. Start a terminal in an existing workspace or create a new workspace from **+**.
- **Browse and transfer files.** Open **⋮ → Files** from an agent or shell. Preview images and syntax-highlighted text, toggle wrapping and line numbers, copy paths, upload or download files, and create folders. Deletions ask for confirmation.
- **Dictate or get notified.** Record a prompt using a compatible on-device Android speech service, with optional Enter after transcription. Enable agent alerts for done and blocked events without a push provider or a host-side script.

## Install

Get the signed ARM64 APK from [GitHub Releases](https://github.com/KacperLa/herdr-pocket/releases). If you track Pocket with Obtainium, add this repository and allow pre-releases to follow beta builds.

## Connect to your host

1. On your host, install and run [Herdr TUI](https://herdr.dev/tui/). Leave the Herdr server running with the sessions you want to reach.
2. In Pocket, open **SSH connections** and select **Add connection**. Enter the SSH host and username, choose your private key, and save. The SSH account must be able to reach the Herdr session. For a named session, open the connection’s **Settings** and enter its name under **Advanced options**.
3. Tap **Connect** from the list, or **Connect to Herdr TUI** in settings. On first connection, compare the displayed SHA-256 host fingerprint with one obtained through a trusted route before saving it. Then open an agent or switch to **Spaces** to find a shell.

<a href="docs/screenshots/ssh-verification.webp"><img src="docs/screenshots/ssh-verification.webp" width="420" alt="Connection settings checking the demo server’s SSH host key before authentication"></a>

## Compatibility

| Feature | What you need |
| --- | --- |
| Android app | Android 14 or later, on an ARM64 device |
| Herdr TUI | Linux or macOS over SSH. Herdr TUI 0.9.5 or later; Pocket checks the version before each direct attach and does not fall back to older attach or creation paths. |
| Remote machines | Herdr's saved SSH machines (`herdr machine list`). Pocket shows each saved machine, including ones that are offline, disabled, or waiting for authentication. A machine Herdr can reach contributes its agents and panes. Opening one forwards SSH through the first host and runs a native one-pane attach on the destination. Hosts without `machine list` keep the local roster. |
| Files | SFTP on the SSH account. Pocket opens the folder Herdr reports for that terminal, or its start folder when no live path is available. |
| Agent alerts | Herdr's event stream, SSH Unix-socket forwarding, and Android notification permission. Reopen Pocket after reboot to reconnect; offline events aren't replayed. |
| Dictation | An Android on-device speech recognizer that accepts recorded audio. |
| Herdr Core | A separate connection mode using [`hc`](https://github.com/herdrdev/herdr-core). It does not share the TUI roster or offer TUI file browsing and alerts. |

Direct TUI attach does not forward Kitty images. If a direct terminal already has an attached client, Pocket does not take it over. For hosts without compatible direct attach, you can run the full TUI with an attach-only custom command under **Advanced options**.

Pocket runs `herdr --version` in the attach command and refuses a host older than 0.9.5 before Herdr starts, so your current terminal keeps running and Pocket shows an upgrade message. Listing has no version gate; an unsupported host reports its own list and attach errors.

Saved machines are part of the Herdr client on the SSH host, not of the local session snapshot. Pocket shows the local snapshot as soon as `api snapshot` returns. `herdr machine list --json` runs afterward and is cancelled when you open a terminal or leave the roster, so a slow catalog does not block the local agents. The snapshot read is cancelled the same way, so a slow refresh does not block the terminal you tap. It then checks enabled machines in the background, four at a time, with one `herdr --machine <id> api snapshot` SSH command per machine. Each check has a 12-second deadline and a 1 MiB output limit applied by the SSH layer; a larger snapshot stays unchecked. Batching, timeouts, result classification, and framing happen in the app, not in a shell script on the host. Machines on screen are checked before the rest of the catalog. There is no fixed catalog cap. Disabled machines are listed and not contacted. A failed or missing `machine list` leaves the local roster unchanged, so older Herdr builds keep working. A host whose CLI reports that `api snapshot` is an unknown command falls back to `agent list`, `pane list`, `tab list`, and `workspace list` for the roster, refresh, Files, Diff, and a local agent profile. A timeout or an oversized reply is not retried. Agent Details for a remote session read that machine with `herdr --machine <id> api snapshot` instead of the local roster. Herdr’s CLI does not report the TUI’s live connecting or reconnecting state. Pocket labels a machine connecting on its first check and reconnecting when a later check is in flight. The last snapshot stays on screen, marked stale with its age, until a new one arrives. Last-known snapshots survive closing and reopening the roster on the same SSH connection. In Spaces, Local stays first and each saved machine follows in Herdr’s catalog order, with a connection mark. Agents mixes remote sessions into the same list and marks them with the machine name and host. Opening a remote row uses the first host as an SSH jump. Pocket verifies the destination’s fingerprint separately, uses the same selected private key for both hosts, and runs `herdr terminal attach` for the selected pane on the destination. No key is sent to the first host and no credentials from that host are used for destination login. The first host must permit TCP forwarding, and the destination must accept that key. Use a real hostname or IP reachable from the first host, with `user@host` or `ssh://user@host:port` for an explicit user or port. A bare hostname defaults to the first host’s SSH username and port 22; Pocket does not expand its SSH aliases. The current terminal stays open until the destination pane paints. If the jump connection drops, reconnect to the first host and reopen the remote row. Pocket does not browse files on the remote machine, and it does not rename or create panes there. Those paths stay on the SSH host you connected to.

### Saved SSH connections

From a Herdr terminal, go **Back** to that host’s Agents view, then **Back** again to **SSH connections**. Open **Settings** from the host’s row and use **Back** to return to the list. Use **Add connection** to enter another host, username, port, and optional display name, and select its private key. Saving or editing a host does not switch away from your current connection.

Tap the highlighted **Connected** host to reopen its Agents view (or its terminal for a custom attachment). Use **Connect** to switch to another host. Pocket connects to one host at a time and can reconnect to the last selected host at startup once it has been set up and verified. **Remove** asks for confirmation and clears the profile from Pocket without deleting your key file or changing the server. Removing the current host leaves Pocket disconnected until you choose another one.

Open **App settings** on the **SSH connections** screen for app-wide agent alerts, dictation, and Live Voice (including API endpoints and keys). A host’s own **Settings** contains its SSH keys, fingerprint, and connection options.

### SSH trust

Pocket uses SSH public-key authentication and remembers the selected key file through Android's document picker. A changed server key is rejected before authentication. If you deliberately changed the host's key, use **Review changed host key**, verify the new fingerprint independently, and reconnect. Saving a key passphrase is optional and uses Android Keystore-backed encryption.

## Live Voice (beta)

Start a call from Lucid chat using a compatible voice endpoint. Tool approvals stay in Lucid chat. [Live Voice setup](docs/live-voice.md) explains verified Lucid replies and what Pocket sends to your voice provider.

## Build from source

Install JDK 21, Gradle 9.9.1, Android SDK Platform 37.0, and Android Build Tools 36.0.0. Set `JAVA_HOME` for JDK 21. Set `ANDROID_HOME` for the SDK, or point `sdk.dir` in your local `local.properties` at it.

```sh
gradle :app:assembleRelease :app:testDebugUnitTest :termlib:testDebugUnitTest :app:lintRelease
```

The unsigned APK is at `app/build/outputs/apk/release/app-release-unsigned.apk`. For a local-only install, build a debug APK instead with `gradle :app:assembleDebug`. A debug-signed APK cannot update an install signed with a different key.

The [Build unsigned APK workflow](https://github.com/KacperLa/herdr-pocket/actions/workflows/android.yml) also produces an unsigned APK and a checksum. See the [validation notes](VALIDATION.md) and [SSH test fixture](VALIDATION-SSH.md) for test coverage and limitations.

## Credits

Herdr Pocket is not an official Herdr app. It uses [ConnectBot Termlib](https://github.com/connectbot/termlib), libvterm, [mwiede JSch](https://github.com/mwiede/jsch), and Bouncy Castle. See the [Termlib notes and bundled notices](third_party/termlib/README.md).
