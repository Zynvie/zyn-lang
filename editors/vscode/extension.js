// Starts the Zyn language server (`zyn lsp`) for .zyn files: errors as you type, types on hover,
// go to definition, completion and an outline. Highlighting comes from the grammar in syntaxes/.
const vscode = require('vscode');
const { LanguageClient } = require('vscode-languageclient/node');

let client;

function activate(context) {
  const config = vscode.workspace.getConfiguration('zyn');
  const command = config.get('path') || 'zyn';
  const serverOptions = {
    command,
    args: ['lsp'],
    // zyn is a .bat script on Windows, which needs a shell to run
    options: { shell: process.platform === 'win32' },
  };
  const clientOptions = {
    documentSelector: [
      { scheme: 'file', language: 'zyn' },
      { scheme: 'untitled', language: 'zyn' },
    ],
    initializationOptions: { classpath: config.get('classpath') || '' },
    synchronize: { configurationSection: 'zyn' },
  };
  client = new LanguageClient('zyn', 'Zyn', serverOptions, clientOptions);
  client.start().catch((err) => {
    vscode.window.showWarningMessage(
      `Zyn: couldn't start the language server with "${command} lsp". ` +
        'Set "zyn.path" in the settings to the zyn command (for example build/install/zyn/bin/zyn). ' +
        err.message,
    );
  });
  context.subscriptions.push({ dispose: () => client && client.stop() });
}

function deactivate() {
  return client ? client.stop() : undefined;
}

module.exports = { activate, deactivate };
