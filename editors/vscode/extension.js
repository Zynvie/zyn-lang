// Starts the Zyn language server (`zyn lsp`) for .zyn files: errors as you type, completion with auto-imports,
// hover, navigation, rename, quick fixes and more. Highlighting comes from the grammar in syntaxes/ and, with a
// theme that supports it, from the server (semantic highlighting).
//
// "N references" above declarations opens VS Code's references view (zyn.showReferences), and "N implementations"
// the same view for implementations (zyn.showImplementations).
//
// It also runs programs and tests: the server shows "Run" and "Run test" above main and test blocks (because this
// extension tells it it can run them), and the commands below run `zyn` in a terminal.
//
// Debugging starts `zyn dap`, the debug adapter, for launch configurations of type "zyn". F5 with no launch.json
// debugs the open file.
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

/** Debugs [uri] (or the open file); with [test], its tests, or only the test named [testName]. */
async function debugZyn(uri, test, testName) {
  const target = uri ? vscode.Uri.parse(uri) : vscode.window.activeTextEditor && vscode.window.activeTextEditor.document.uri;
  if (!target || target.scheme !== 'file') {
    vscode.window.showWarningMessage('Zyn: save the file first, so it can be debugged.');
    return;
  }
  const doc = vscode.workspace.textDocuments.find((d) => d.uri.toString() === target.toString());
  if (doc && doc.isDirty) await doc.save();
  const folder = vscode.workspace.getWorkspaceFolder(target);
  const name = testName ? `Debug test ${testName}` : test ? 'Debug tests' : 'Debug file';
  const config = { type: 'zyn', request: 'launch', name, program: target.fsPath };
  if (test) config.test = true;
  if (testName) config.testName = testName;
  await vscode.debug.startDebugging(folder, config);
}

/** Starts `zyn dap` for each debug session, in the configuration's cwd. */
class AdapterFactory {
  createDebugAdapterDescriptor(session) {
    const config = session.configuration;
    const folder = session.workspaceFolder && session.workspaceFolder.uri.fsPath;
    const cwd = config.cwd || folder || undefined;
    return new vscode.DebugAdapterExecutable(zynCommand(), ['dap'], { cwd, shell: process.platform === 'win32' });
  }
}

/** Fills in a configuration: F5 with no launch.json debugs the open file. */
class ConfigurationProvider {
  resolveDebugConfiguration(folder, config) {
    if (!config.type && !config.request && !config.name) {
      const editor = vscode.window.activeTextEditor;
      if (editor && editor.document.languageId === 'zyn') {
        config.type = 'zyn';
        config.request = 'launch';
        config.name = 'Debug file';
        config.program = '${file}';
      }
    }
    if (!config.program && config.request !== 'attach') {
      return vscode.window.showInformationMessage('Zyn: open a .zyn file to debug, or set "program".').then(() => undefined);
    }
    return config;
  }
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
      // and "Debug" next to them, for the zyn.debug commands
      debugCommands: true,
    },
    synchronize: { configurationSection: 'zyn' },
  };
  context.subscriptions.push(
    vscode.commands.registerCommand('zyn.run', (uri) => runZyn(uri, ['run'])),
    vscode.commands.registerCommand('zyn.runTests', (uri) => runZyn(uri, ['test'])),
    vscode.commands.registerCommand('zyn.runTest', (uri, name) => runZyn(uri, ['test', '--only', name])),
    vscode.commands.registerCommand('zyn.debug', (uri) => debugZyn(uri, false)),
    vscode.commands.registerCommand('zyn.debugTests', (uri) => debugZyn(uri, true)),
    vscode.commands.registerCommand('zyn.debugTest', (uri, name) => debugZyn(uri, true, name)),
    vscode.debug.registerDebugAdapterDescriptorFactory('zyn', new AdapterFactory()),
    vscode.debug.registerDebugConfigurationProvider('zyn', new ConfigurationProvider()),
    // The "N references" lens: VS Code's references view for the declaration at this place
    vscode.commands.registerCommand('zyn.showReferences', async (uri, line, character) => {
      const target = vscode.Uri.parse(uri);
      const position = new vscode.Position(line, character);
      const locations = await vscode.commands.executeCommand('vscode.executeReferenceProvider', target, position);
      await vscode.commands.executeCommand('editor.action.showReferences', target, position, locations || []);
    }),
    // The "N implementations" lens: the same view, for the classes and methods that implement it
    vscode.commands.registerCommand('zyn.showImplementations', async (uri, line, character) => {
      const target = vscode.Uri.parse(uri);
      const position = new vscode.Position(line, character);
      const locations = await vscode.commands.executeCommand('vscode.executeImplementationProvider', target, position);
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
