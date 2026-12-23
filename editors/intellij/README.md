# Zyn in IntelliJ IDEA

There are two ways to get Zyn support in IntelliJ. Use one, not both, or you'll get every error twice.

## The Zyn plugin (recommended)

[`plugin`](plugin) is an IntelliJ plugin for Zyn. It needs **IntelliJ IDEA 2026.1.4 or newer** (any edition, or
another JetBrains IDE such as WebStorm or PyCharm), because it uses IntelliJ's built-in language server support.
It's checked against 2026.3.

It gives `.zyn` files:

- their own file type and icon, highlighting (colors adjustable in *Settings → Editor → Color Scheme → Zyn*),
  comment toggling (Ctrl+/ / Cmd+/) and brace matching
- indentation like Java and Kotlin: 4 spaces that Tab and Backspace treat as one step, Enter inside `()`, `[]`
  and `{}` indents the new line, and a closing bracket on a line of its own goes back to its opening line
- ▶ next to `fn main` and each `test`, and a Zyn run configuration for any zyn command: run, test, build,
  check, bench, profile, deps, publish, clean, a project's task, ... (pick it under *Command*, or type another)
- debugging (IntelliJ 2026.3 and newer, which has a Debug Adapter Protocol client): Debug on a run
  configuration that runs a program or its tests starts `zyn dap`, with line breakpoints (with conditions, hit
  counts and log messages) and function breakpoints, stepping, the call stack and variables, evaluating, the
  threads and Set Value. Saving a file puts its new code into the running program (hot reload); *Reload Changed
  Zyn Code* in the debugger's toolbar does it on request. In older versions everything else works, without Debug
- from Zyn's language server (`zyn lsp`):
  - errors and warnings as you type, with quick fixes (Alt+Enter); unused and unreachable code grayed out,
    deprecated Java APIs struck out
  - intentions (Alt+Enter): add or remove a type, convert to string interpolation, invert an `if`, replace
    `if` with `match` and back, override a method, create a function or class from a call
  - refactorings (Alt+Enter): extract a variable or function from a selection, inline a variable or a call,
    move or remove a parameter (every call changes too), delete an unused declaration
  - completion (also after a `.`) that adds the imports it needs, puts what fits first, shows docs, writes
    out methods to override and offers postfix templates like `.if`, `.for` and `.nn`
  - quick documentation (Ctrl+Q / F1 on macOS, or hover) and parameter info (Ctrl+P / Cmd+P)
  - go to declaration (Ctrl+B / Cmd+B), also into Java sources, type declaration and implementation, and
    gutter icons for overrides
  - find usages (Alt+F7), with the "N references" lenses above declarations opening them
  - rename (Shift+F6) across the project, and optimize imports (Ctrl+Alt+O)
  - the structure view (Alt+7 / Cmd+7), breadcrumbs and sticky lines
  - call hierarchy (Ctrl+Alt+H) and type hierarchy (Ctrl+H)
  - inlay hints for types and parameter names, extend selection (Ctrl+W / Alt+↑), and folding
  - Reformat Code (Ctrl+Alt+L / Cmd+Opt+L), for the whole file or a selection

  Formatting as you type (after `}` and Enter) is off: turn it on in *Settings → Languages & Frameworks → Zyn*.

### Installing it

1. Build Zyn (`compiler/bootstrap/build.sh` in the Zyn folder, which makes `compiler/build/zyn`).
2. Build the plugin:

   ```bash
   cd editors/intellij/plugin && ./gradlew buildPlugin
   ```

   It needs a JDK 25 (what IntelliJ 2026.3 is built with). It downloads IntelliJ to compile against the first
   time (about 1.5 GB), and makes `build/distributions/zyn-intellij-0.4.0.zip`.
3. In IntelliJ: *Settings → Plugins → ⚙ → Install Plugin from Disk…*, choose that zip, and restart.
4. If `zyn` isn't on your PATH: *Settings → Languages & Frameworks → Zyn*, and set the **Zyn command** to it,
   for example `/path/to/zyn-lang/compiler/build/zyn` (on Windows, `zyn.exe`). Programs that import
   Java classes from jars also need the **Java classpath** there, like zyn's `--classpath`.

If you set up the LSP4IJ way below before, remove the Zyn language server from LSP4IJ, and the TextMate bundle.

## Without a plugin: LSP4IJ and TextMate

This works in every IntelliJ edition, including the free Community one.

1. **Highlighting**: *Settings → Editor → TextMate Bundles → +*, and choose the `editors/vscode` folder.
2. **Install LSP4IJ** (Red Hat's free plugin for language servers): *Settings → Plugins → Marketplace*,
   search for `LSP4IJ`.
3. **Add the language server**: *Settings → Languages & Frameworks → Language Servers → +*, click
   **Import template…** and choose the `editors/intellij/lsp4ij-template` folder. If `zyn` isn't on your PATH,
   change the **Command** to its full path, for example `/path/to/zyn-lang/compiler/build/zyn lsp`.

Programs that import Java classes from jars: in the language server's *Configuration* tab, set the
**Initialization Options** to `{ "classpath": "libs/*" }`.
