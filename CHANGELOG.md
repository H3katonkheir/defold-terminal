# Changelog

## v0.2.0 (2026-12-04)

- Multiple terminals, each in an inner tab with a close button. **+** opens a
  terminal with the default shell; its arrow opens one with any installed
  shell. A terminal's tab closes when its shell exits.
- Shell choice: the installed shells are listed (Windows PowerShell,
  PowerShell 7, Command Prompt, Git Bash and WSL on Windows; `$SHELL` and
  `/etc/shells` elsewhere). The default is saved as `:shell-profile`.
- The startup command runs only in the first terminal, not in every new one.
- A terminal's tab shows the title its program sets, such as Claude Code's,
  and falls back to the shell name. **Show Program Titles** in the Terminal
  tab's right-click menu turns this off (`:dynamic-titles false`).
- Fix: after a plugin reload (for example Fetch Libraries), a selected
  Terminal tab stays selected.
- Fix: the startup command now also runs when `:shell` is set in
  `editor-terminal.edn`.

## v0.1.0 (2026-12-03)

First release.

- **Terminal** tab in the editor's bottom pane, running the user's shell in the
  project folder (GhosttyFX 0.1.237, pty4j 0.14.0).
- Clicking a project path opens it in the editor at the given line. Ctrl+click
  (Cmd+click on macOS) works inside programs that capture the mouse.
- Per-user startup command, set from the tab's right-click menu.
- Tested with Defold 1.14.1 on Windows x86_64.
