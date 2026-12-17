// Starts the Zyn language server (`zyn lsp`) for .zyn files: errors as you type, completion with auto-imports,
// hover, navigation, rename, quick fixes and more. Highlighting comes from the grammar in syntaxes/ and, with a
// theme that supports it, from the server (semantic highlighting).
//
// "N references" above declarations opens VS Code's references view (zyn.showReferences).
//
// It also runs programs and tests: the server shows "Run" and "Run test" above main and test blocks (because this
// extension tells it it can run them), and the commands below run `zyn` in a terminal.
const vscode = require('vscode');
const { LanguageClient } = require('vscode-languageclient/node');

let client;

/** The zyn command, from the settings. */
function zynCommand() {
  return vscode.workspace.getConfiguration('zyn').get('path') || 'zyn';
}

/** Quotes [s] for the terminal's shell. */
function quote(s) {
  if (process.platform === 'win32') return `"${s.replace(/"/g, '`"')}"`;
  return `'${s.replace(/'/g, `'\\''`)}'`;
}

/** Runs `zyn <args>` in the "Zyn" terminal, after saving the file. */
async function runZyn(uri, args) {
  const target = uri ? vscode.Uri.parse(uri) : vscode.window.activeTextEditor && vscode.window.activeTextEditor.document.uri;
  if (!target || target.scheme !== 'file') {
    vscode.window.showWarningMessage('Zyn: save the file first, so it can run.');
    return;
  }
  const doc = vscode.workspace.textDocuments.find((d) => d.uri.toString() === target.toString());
  if (doc && doc.isDirty) await doc.save();
  let terminal = vscode.window.terminals.find((t) => t.name === 'Zyn');
  if (!terminal) terminal = vscode.window.createTerminal('Zyn');
  terminal.show(true);
  // PowerShell needs & to run a quoted command
  const command = (process.platform === 'win32' ? '& ' : '') + quote(zynCommand());
  terminal.sendText(`${command} ${args.map(quote).join(' ')} ${quote(target.fsPath)}`);
}

function activate(context) {
  const config = vscode.workspace.getConfiguration('zyn');
  const command = zynCommand();
  const serverOptions = {
    command,
    args: ['lsp'],
    // On Windows, through a shell, so a zyn.cmd or zyn.bat that starts it works too
    options: { shell: process.platform === 'win32' },
  };
  const clientOptions = {
    documentSelector: [
      { scheme: 'file', language: 'zyn' },
      { scheme: 'untitled', language: 'zyn' },
    ],
    initializationOptions: {
      classpath: config.get('classpath') || '',
      inlayHints: config.get('inlayHints'),
      organizeImportsOnSave: config.get('organizeImportsOnSave'),
      referencesLens: config.get('referencesLens'),
      // This extension has the zyn.run commands, so the server can offer "Run" and "Run test"
      runCommands: true,
    },
    synchronize: { configurationSection: 'zyn' },
  };
  context.subscriptions.push(
    vscode.commands.registerCommand('zyn.run', (uri) => runZyn(uri, ['run'])),
    vscode.commands.registerCommand('zyn.runTests', (uri) => runZyn(uri, ['test'])),
    vscode.commands.registerCommand('zyn.runTest', (uri, name) => runZyn(uri, ['test', '--only', name])),
    // The "N references" lens: VS Code's references view for the declaration at this place
    vscode.commands.registerCommand('zyn.showReferences', async (uri, line, character) => {
      const target = vscode.Uri.parse(uri);
      const position = new vscode.Position(line, character);
      const locations = await vscode.commands.executeCommand('vscode.executeReferenceProvider', target, position);
      await vscode.commands.executeCommand('editor.action.showReferences', target, position, locations || []);
    }),
  );
  client = new LanguageClient('zyn', 'Zyn', serverOptions, clientOptions);
  client.start().catch((err) => {
    vscode.window.showWarningMessage(
      `Zyn: couldn't start the language server with "${command} lsp". ` +
        'Set "zyn.path" in the settings to the zyn command (for example /path/to/zyn-lang/compiler/build/zyn). ' +
        err.message,
    );
  });
  context.subscriptions.push({ dispose: () => client && client.stop() });
}

function deactivate() {
  return client ? client.stop() : undefined;
}

module.exports = { activate, deactivate };
