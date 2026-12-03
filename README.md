# Defold Terminal

A real terminal inside the Defold editor: a **Terminal** tab in the bottom
pane, next to Console, running your shell in the project folder.

![The Terminal tab in the Defold editor, showing a truecolor gradient and bold, italic, underline and strikethrough text](docs/screenshot.png)

- Built on [GhosttyFX](https://github.com/vlaaad/ghosttyfx) (Ghostty's terminal
  emulator as a JavaFX control) and [pty4j](https://github.com/JetBrains/pty4j).
- Click a project path such as `main/player.script:42` to open it in the
  editor at that line. Inside programs that capture the mouse (Claude Code,
  vim, ...), use **Ctrl+click** (Cmd+click on macOS).
- Optional startup command (for example `claude`), set per user.
- Editor-only: nothing is added to your game builds or bundles, and it does
  not trigger the native extension build server.

## Install

Add the library to `game.project` under **Project > Dependencies**, pinned to a
[release](https://github.com/H3katonkheir/defold-terminal/releases):

```
https://github.com/H3katonkheir/defold-terminal/archive/refs/tags/v0.1.0.zip
```

Or track the latest commit with
`https://github.com/H3katonkheir/defold-terminal/archive/refs/heads/main.zip`.

Then **Project > Fetch Libraries**. The **Terminal** tab appears in the bottom
pane; selecting it starts the shell.

Requires Defold 1.14.1 or later (Java 25). Tested on Windows x86_64. macOS and
Linux native libraries are bundled but untested.

## Settings

Right-click the **Terminal** tab:

- **Terminal Settings...** sets the startup command. It runs inside the shell
  when the terminal starts, and the shell stays open after it exits. Leave it
  empty for a plain shell.
- **Restart Terminal** starts a fresh shell.
- **Shell** picks the shell: Windows PowerShell (the default), PowerShell 7,
  Command Prompt, Git Bash or WSL on Windows; `$SHELL` (the default) or another
  shell from `/etc/shells` on macOS and Linux. Only installed shells are listed.

Settings are stored per user, for all projects, in `editor-terminal.edn` next
to Defold's preferences:

| OS | File |
|---|---|
| Windows | `%APPDATA%\Defold\editor-terminal.edn` |
| macOS | `~/Library/Preferences/Defold/editor-terminal.edn` |
| Linux | `$XDG_CONFIG_HOME/Defold/editor-terminal.edn` (default `~/.config`) |

```clojure
{:startup-command "claude"
 ;; Set by the Shell menu: "powershell", "pwsh", "cmd", "git-bash", "wsl",
 ;; a shell path on macOS and Linux, or "custom" for :shell below.
 :shell-profile "git-bash"
 ;; Optional: any other shell, as a command line. Used when :shell-profile is
 ;; absent or "custom"; the Shell menu lists it as Custom.
 ;; :shell ["C:/msys64/usr/bin/zsh.exe" "-l"]
 }
```

## How it works

The Defold editor loads every `.clj` file in a project and its dependencies as
an editor plugin. `editor_terminal/editor_terminal.clj` copies the bundled
jars from `editor_terminal/lib` into `build/plugins`, adds them to the editor's
class loader, and adds the tab to the editor window.

The plugin uses undocumented editor internals. It was written against Defold
1.14.1; a later editor release may break it. When that happens the editor
shows a plugin-load error and there is no tab; the rest of the editor keeps
working.

## Security

An editor plugin runs with full access to your machine, like any program you
start. Read `editor_terminal/editor_terminal.clj` before adding this
dependency. The jars in `editor_terminal/lib` are unmodified Maven Central
artifacts; `tools/fetch-libs.ps1` re-downloads them and checks them against
pinned SHA-256 hashes.

## License

MIT, see [LICENSE](LICENSE). Bundled third-party jars keep their own licenses,
see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
