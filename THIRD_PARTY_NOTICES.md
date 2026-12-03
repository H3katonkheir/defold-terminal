# Third-party software

`editor_terminal/lib` bundles these unmodified jars from Maven Central. Each
keeps its own license. `tools/fetch-libs.ps1` pins their SHA-256 hashes.

| Jar | Version | License | Source |
|---|---|---|---|
| GhosttyFX (`ghosttyfx-core`, `ghosttyfx-<platform>`) | 0.1.237 | MIT | https://github.com/vlaaad/ghosttyfx |
| Ghostty terminal emulator (native library inside the GhosttyFX platform jars) | | MIT | https://github.com/ghostty-org/ghostty |
| pty4j | 0.14.0 | Eclipse Public License 1.0 | https://github.com/JetBrains/pty4j |
| Kotlin standard library (`kotlin-stdlib`, required by pty4j) | 2.4.20 | Apache License 2.0 | https://github.com/JetBrains/kotlin |

The pty4j source code is available from the repository above, as the Eclipse
Public License 1.0 requires.
