# Zyn language server

Runs `zyn lsp`, Zyn's language server: errors as you type, types on hover, go to definition,
completion and the file structure, for `.zyn` files.

- If `zyn` isn't on your PATH, put its full path in the **Command** field, for example
  `/path/to/zyn-lang/build/install/zyn/bin/zyn lsp` (on Windows:
  `cmd /C C:\path\to\zyn-lang\build\install\zyn\bin\zyn.bat lsp`).
- Programs that import Java classes from jars: set `classpath` in the **Initialization Options**
  (Configuration tab), like zyn's `--classpath`, for example `{ "classpath": "libs/*" }`.
