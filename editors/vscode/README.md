# Zyn for VS Code

Support for [Zyn](../../README.md) (`.zyn` files):

- **Syntax highlighting**: keywords, strings with `{interpolation}`, escapes, nested comments, numbers,
  annotations, types, function names, and operators like `|>`, `??` and `?.`
- **The Zyn language server** (`zyn lsp`): errors and warnings as you type (also from imported files),
  types and signatures on hover, go to definition, completion (with members after `.`, Java ones too),
  and an outline of the file
- comment toggling, bracket matching, auto-closing quotes and indentation

## Installing

The extension starts the language server with the `zyn` command, so build Zyn first (`./gradlew installDist`
in the Zyn folder). Then, in this folder, get the one library the extension uses and copy it into VS Code's
extensions folder:

```bash
cd editors/vscode && npm install
```

```bash
cp -r editors/vscode ~/.vscode/extensions/zyn-language-0.2.0
```

(on Windows: `%USERPROFILE%\.vscode\extensions\zyn-language-0.2.0`). Restart VS Code.

If `zyn` isn't on your PATH, set **Zyn: Path** (`zyn.path`) in the settings to it, for example
`/path/to/zyn-lang/build/install/zyn/bin/zyn`. Programs that import Java classes from jars need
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
