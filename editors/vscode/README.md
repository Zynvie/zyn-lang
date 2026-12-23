# Zyn for VS Code

Support for [Zyn](../../README.md) (`.zyn` files):

- **Syntax highlighting**: keywords, strings with `{interpolation}`, escapes, nested comments, numbers,
  annotations, types, function names, and operators like `|>`, `??` and `?.`
- **The Zyn language server** (`zyn lsp`): errors and warnings as you type (also from imported files),
  completion with auto-imports (what fits first, docs, `override fn`, postfix templates like `.if` and `.for`),
  hover with docs, signature help, go to definition (also into Java sources), type definition and
  implementations, find references, rename, quick fixes (imports, missing `match` branches, missing methods,
  creating a function or class from a call, ...), intentions (add or remove a type, string interpolation,
  invert `if`, `if` ↔ `match`, override a method), refactorings (extract a variable or function, inline,
  move or remove a parameter, delete what's unused, imports kept right when files move), inlay hints, semantic highlighting, call and type hierarchies, links from imports to their files,
  folding, and an outline of the file.
  The [docs' editor page](../../docs/editors.md) lists everything.
- **Run and Run test** above `fn main` (or a script's first line) and each `test` block, and the commands
  *Zyn: Run file* and *Zyn: Run the file's tests*: they run `zyn run` and `zyn test --only "..."` in a terminal.
  *Zyn: Profile file* shows which functions take the time (`zyn profile`)
- **The Testing view**: every file's `test` blocks, to run or debug one, a file's or all of them, with failures
  shown at their lines. With watch on (continuous run), saving a `.zyn` file runs the tests it affects again,
  and "Run with Coverage" marks the lines the tests ran (`zyn test --coverage`)
- **A debugger** (`zyn dap`): "Debug" and "Debug test" next to them, F5 in a `.zyn` file, or a `launch.json`
  configuration of type `zyn`. Breakpoints (with conditions, hit counts and logpoints), function breakpoints,
  stepping, pausing, the call stack and variables (with Set Value), a thread for each task, the debug console, and
  stopping on errors. Saving a file puts its new code into the running program (hot reload), and so does ⚡ in the
  debug toolbar. Programs that use Java are debugged on
  the JVM, and an `attach` configuration debugs a JVM that's already running (a server with a Zyn plugin). See the
  [docs' debugging section](../../docs/editors.md#debugging)
- **Format Document** and **Format Selection** in `zyn fmt`'s style; add
  `"[zyn]": { "editor.formatOnSave": true }` to your settings to format on every save, and
  `"editor.formatOnType": true` to format after `}` and Enter (both off unless you turn them on)
- **"N references"** above functions, methods and types; click it to see them
- Settings: `zyn.path` (the zyn command), `zyn.classpath` (jars for Java classes, outside projects),
  `zyn.inlayHints` (`types`, `parameterNames`), `zyn.referencesLens` and `zyn.hotReloadOnSave` (on unless turned
  off) and `zyn.organizeImportsOnSave` (off unless turned on)
- comment toggling, bracket matching, auto-closing quotes, and indentation like Java and Kotlin: 4 spaces that Tab and Backspace treat as one step, indented after Enter inside `()`, `[]` and `{}`

## Installing

The extension starts the language server with the `zyn` command, so build Zyn first
(`compiler/bootstrap/build.sh` in the Zyn folder, which makes `compiler/build/zyn`; see the main README). Then, in this folder, get the one library the extension uses and copy it into VS Code's
extensions folder:

```bash
cd editors/vscode && npm install
```

```bash
cp -r editors/vscode ~/.vscode/extensions/zyn-language-0.5.0
```

(on Windows: `%USERPROFILE%\.vscode\extensions\zyn-language-0.5.0`). Restart VS Code.

If `zyn` isn't on your PATH, set **Zyn: Path** (`zyn.path`) in the settings to it, for example
`/path/to/zyn-lang/compiler/build/zyn`. Programs that import Java classes from jars need
**Zyn: Classpath** (`zyn.classpath`), like zyn's `--classpath` (for example `libs/*`).

To share the extension as a single file, package it with VS Code's `vsce` tool
(`npx @vscode/vsce package --skip-license --allow-missing-repository`) and install the `.vsix`
with `code --install-extension`.

## Other editors

Any editor that speaks the Language Server Protocol can use Zyn's: run `zyn lsp` for `.zyn` files
(it talks over stdin and stdout). For example, in Neovim:

```lua
vim.filetype.add({ extension = { zyn = "zyn" } })
vim.api.nvim_create_autocmd("FileType", {
  pattern = "zyn",
  callback = function()
    vim.lsp.start({ name = "zyn", cmd = { "zyn", "lsp" }, root_dir = vim.fn.getcwd() })
  end,
})
```

Settings go in `initializationOptions` (`{ "classpath": "libs/*" }`).
