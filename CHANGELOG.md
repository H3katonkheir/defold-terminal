# Changelog

## Unreleased

- **Shell** submenu in the tab's right-click menu. It lists the installed
  shells (Windows PowerShell, PowerShell 7, Command Prompt, Git Bash and WSL
  on Windows; `$SHELL` and `/etc/shells` elsewhere) and saves the pick as
  `:shell-profile`.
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
