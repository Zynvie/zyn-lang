# Zyn in IntelliJ IDEA

IntelliJ (Community or Ultimate, and the other JetBrains IDEs) gets Zyn support from two things it can
already load, so there's no plugin to build:

- **Highlighting** from Zyn's TextMate grammar (the one in [`../vscode`](../vscode))
- **Errors as you type, hover, go to definition, completion and the file structure** from Zyn's language
  server (`zyn lsp`), through [LSP4IJ](https://plugins.jetbrains.com/plugin/23257-lsp4ij), Red Hat's free
  plugin for language servers

## Setting it up

1. **Build Zyn** if you haven't: `./gradlew installDist` in the Zyn folder. The `zyn` command is then in
   `build/install/zyn/bin/`.

2. **Highlighting**: *Settings → Editor → TextMate Bundles → +*, and choose the `editors/vscode` folder.
   `.zyn` files are now colored.

3. **Install LSP4IJ**: *Settings → Plugins → Marketplace*, search for `LSP4IJ`, install it and restart.

4. **Add the language server**: *Settings → Languages & Frameworks → Language Servers → +*. In the dialog,
   click **Import template…** and choose the `editors/intellij/lsp4ij-template` folder. If `zyn` isn't on
   your PATH, change the **Command** to its full path, for example
   `/path/to/zyn-lang/build/install/zyn/bin/zyn lsp`. Click **OK**.

## Using it

Open a `.zyn` file:

| | |
|---|---|
| Errors and warnings | underlined as you type |
| Type of something | hover over it, or *View → Quick Documentation* (Ctrl+Q / F1 on macOS) |
| Go to definition | Ctrl+B / Cmd+B, or Ctrl/Cmd+click |
| Completion | Ctrl+Space, and after a `.` |
| File structure | *View → Tool Windows → Structure* (Alt+7 / Cmd+7) |

The *Language Servers* tool window (from LSP4IJ) shows whether the server is running, and its messages.

Programs that import Java classes from jars: in the language server's *Configuration* tab, set the
**Initialization Options** to `{ "classpath": "libs/*" }` (like zyn's `--classpath`).
