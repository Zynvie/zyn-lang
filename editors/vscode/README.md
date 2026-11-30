# Zyn for VS Code

Syntax highlighting for [Zyn](../../README.md) (`.zyn` files): keywords, strings with `{interpolation}`,
escapes, nested comments, numbers, annotations, types, function names, and operators like `|>`, `??` and `?.`.
It also sets up comment toggling, bracket matching, auto-closing quotes and indentation.

## Installing

Either copy this folder into VS Code's extensions folder and restart VS Code:

```bash
cp -r editors/vscode ~/.vscode/extensions/zyn-language-0.1.0
```

(on Windows: `%USERPROFILE%\.vscode\extensions\zyn-language-0.1.0`). To share it as a single file instead,
package it with VS Code's `vsce` tool (`npx @vscode/vsce package --skip-license --allow-missing-repository`)
and install the `.vsix` with `code --install-extension`.
