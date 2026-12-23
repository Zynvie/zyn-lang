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
//
// The Testing view lists each file's `test "..."` blocks; running them runs `zyn test` and reads which passed.
const vscode = require('vscode');
const { LanguageClient } = require('vscode-languageclient/node');
const { spawn } = require('child_process');
const path = require('path');
const fs = require('fs');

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

// ---- Hot reload ----

/** The programs being debugged. */
const sessions = new Set();
/** The reload that's about to start: "Save All" saves several files, and one reload takes them all. */
let reloadTimer;
let reloadAsked = false;

/** Reloads the programs being debugged in a moment; [asked]: with the ⚡ button, not because a file was saved. */
function reloadSoon(asked) {
  reloadAsked = reloadAsked || asked;
  clearTimeout(reloadTimer);
  reloadTimer = setTimeout(() => {
    const said = reloadAsked;
    reloadAsked = false;
    for (const session of sessions) hotReload(session, said);
  }, 100);
}

/**
 * Puts the saved files' code into a running program: `zyn dap` checks it, and answers with what changed, or with why
 * that takes a restart. (It says so in the debug console too.) Without [asked], it's quiet about what isn't news.
 */
async function hotReload(session, asked) {
  let answer;
  try {
    answer = await session.customRequest('hotReload');
  } catch (e) {
    // The program has ended, say
    if (asked) vscode.window.showWarningMessage(`Zyn: ${e.message}`);
    return;
  }
  // The first line: the console has the others
  const message = answer.message.split('\n')[0];
  if (answer.reloaded) {
    if (message || asked) vscode.window.setStatusBarMessage(`$(zap) ${message || 'Nothing to reload'}`, 5000);
  } else if (answer.broken) {
    // Code that isn't finished gets saved too, and the editor shows its errors
    vscode.window.setStatusBarMessage('$(zap) Not reloaded: the code has errors', 5000);
  } else {
    const restart = 'Restart';
    const buttons = session.configuration.request === 'attach' ? [] : [restart];
    const picked = await vscode.window.showWarningMessage(answer.message, ...buttons);
    if (picked === restart && sessions.has(session)) {
      await vscode.commands.executeCommand('workbench.action.debug.restart', undefined, { sessionId: session.id });
    }
  }
}

function watchForReloads(context) {
  context.subscriptions.push(
    vscode.debug.onDidStartDebugSession((session) => {
      if (session.type === 'zyn') sessions.add(session);
    }),
    vscode.debug.onDidTerminateDebugSession((session) => sessions.delete(session)),
    vscode.workspace.onDidSaveTextDocument((doc) => {
      if (doc.languageId !== 'zyn' || sessions.size === 0) return;
      if (vscode.workspace.getConfiguration('zyn').get('hotReloadOnSave')) reloadSoon(false);
    }),
    vscode.commands.registerCommand('zyn.hotReload', async () => {
      for (const doc of vscode.workspace.textDocuments) {
        if (doc.languageId === 'zyn' && doc.isDirty && !doc.isUntitled) await doc.save();
      }
      reloadSoon(true);
    })
  );
}

// ---- Testing view ----

/** The `test "name" {` blocks in [text]: their names and lines. */
function findTests(text) {
  const found = [];
  const lines = text.split(/\r?\n/);
  // Lines inside /* */ comments don't count
  let inComment = 0;
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (inComment === 0) {
      const m = /^\s*test\s+"((?:[^"\\]|\\.)*)"\s*\{/.exec(line);
      if (m) found.push({ name: m[1].replace(/\\(.)/g, '$1'), line: i, column: line.indexOf('test') });
    }
    inComment += (line.match(/\/\*/g) || []).length - (line.match(/\*\//g) || []).length;
    if (inComment < 0) inComment = 0;
  }
  return found;
}

/** Keeps the Testing view's items for [uri]'s tests up to date with [text]. */
function updateTests(controller, uri, text) {
  const tests = findTests(text);
  const id = uri.toString();
  if (tests.length === 0) {
    controller.items.delete(id);
    return;
  }
  let file = controller.items.get(id);
  if (!file) {
    file = controller.createTestItem(id, path.basename(uri.fsPath), uri);
    controller.items.add(file);
  }
  const children = tests.map((t) => {
    const item = controller.createTestItem(`${id}#${t.name}`, t.name, uri);
    item.range = new vscode.Range(t.line, t.column, t.line, t.column + 4);
    return item;
  });
  file.children.replace(children);
}

/** Runs `zyn test` on [file] (only the test named [only], if given; with --coverage if [coverage]): its output, as it comes, its exit code, and the folder it ran in. */
function runTests(file, only, onOutput, token, coverage) {
  return new Promise((resolve) => {
    const args = coverage ? ['test', '--coverage'] : ['test'];
    if (only !== undefined) args.push('--only', only);
    args.push(file);
    const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.file(file));
    const shell = process.platform === 'win32';
    const options = { cwd: folder ? folder.uri.fsPath : path.dirname(file), shell };
    const child = spawn(zynCommand(), shell ? args.map(quote) : args, options);
    let output = '';
    const take = (data) => {
      const text = data.toString();
      output += text;
      onOutput(text);
    };
    child.stdout.on('data', take);
    child.stderr.on('data', take);
    const cancel = token.onCancellationRequested(() => child.kill());
    child.on('error', (err) => {
      cancel.dispose();
      resolve({ output: output + err.message, code: -1, cwd: options.cwd });
    });
    child.on('close', (code) => {
      cancel.dispose();
      resolve({ output, code, cwd: options.cwd });
    });
  });
}

/** The test files a change to [file] affects (by `zyn test --affected-by FILE --list`), as normalized paths. */
function affectedFiles(file) {
  return new Promise((resolve) => {
    // From the file's project folder (the nearest with a build.zyn), or else its workspace folder
    let cwd = null;
    for (let dir = path.dirname(file); ; dir = path.dirname(dir)) {
      if (fs.existsSync(path.join(dir, 'build.zyn'))) {
        cwd = dir;
        break;
      }
      if (path.dirname(dir) === dir) break;
    }
    if (cwd === null) {
      const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.file(file));
      cwd = folder ? folder.uri.fsPath : path.dirname(file);
    }
    const args = ['test', '--affected-by', file, '--list'];
    const shell = process.platform === 'win32';
    const child = spawn(zynCommand(), shell ? args.map(quote) : args, { cwd, shell });
    let output = '';
    child.stdout.on('data', (data) => (output += data.toString()));
    child.on('error', () => resolve(new Set()));
    child.on('close', () => {
      const files = output.split(/\r?\n/).filter((line) => line.trim() !== '').map((line) => path.normalize(path.resolve(cwd, line.trim())));
      resolve(new Set(files));
    });
  });
}

/** Adds the lines of the LCOV file that zyn test --coverage named ("LCOV: path") to [lines]: by file, each line's run count. */
function readLcov(output, cwd, lines) {
  const m = /^LCOV: (.*)$/m.exec(output);
  if (!m) return;
  let text;
  try {
    text = fs.readFileSync(path.resolve(cwd, m[1].trim()), 'utf8');
  } catch (e) {
    return;
  }
  let ran = null;
  for (const line of text.split(/\r?\n/)) {
    if (line.startsWith('SF:')) {
      const file = path.normalize(line.substring(3));
      if (!lines.has(file)) lines.set(file, new Map());
      ran = lines.get(file);
    } else if (line.startsWith('DA:') && ran) {
      const [n, count] = line.substring(3).split(',').map(Number);
      ran.set(n, Math.max(ran.get(n) || 0, count));
    }
  }
}

/** What `zyn test` printed of each test: `✓ name` or `✗ name` and the lines under it. */
function readResults(output) {
  const results = new Map();
  let current = null;
  for (const line of output.split(/\r?\n/)) {
    const m = /^  ([✓✗]) (.*)$/.exec(line);
    if (m) {
      current = { passed: m[1] === '✓', details: [] };
      results.set(m[2], current);
    } else if (current && line.startsWith('      ')) {
      current.details.push(line.substring(6));
    } else if (current && line.trim() === '') {
      current = null;
    }
  }
  return results;
}

/** A failure's message, at the place its `-->` line points to. */
function failureMessage(details, uri) {
  const message = new vscode.TestMessage(details.join('\n') || 'Failed');
  for (const line of details) {
    const m = /-->\s*(.*):(\d+):(\d+)\s*$/.exec(line);
    if (m && uri.fsPath.endsWith(m[1].replace(/\//g, path.sep))) {
      const at = new vscode.Position(Number(m[2]) - 1, Number(m[3]) - 1);
      message.location = new vscode.Location(uri, at);
      break;
    }
  }
  return message;
}

function createTests(context) {
  const controller = vscode.tests.createTestController('zynTests', 'Zyn');
  context.subscriptions.push(controller);

  const readFile = async (uri) => {
    try {
      const open = vscode.workspace.textDocuments.find((d) => d.uri.toString() === uri.toString());
      const text = open ? open.getText() : Buffer.from(await vscode.workspace.fs.readFile(uri)).toString('utf8');
      updateTests(controller, uri, text);
    } catch (e) {
      controller.items.delete(uri.toString());
    }
  };
  controller.resolveHandler = async (item) => {
    if (item) return;
    const files = await vscode.workspace.findFiles('**/*.zyn', '**/{node_modules,build,.zyn}/**');
    await Promise.all(files.map(readFile));
  };
  const watcher = vscode.workspace.createFileSystemWatcher('**/*.zyn');
  watcher.onDidCreate(readFile);
  watcher.onDidChange(readFile);
  watcher.onDidDelete((uri) => controller.items.delete(uri.toString()));
  context.subscriptions.push(
    watcher,
    vscode.workspace.onDidChangeTextDocument((e) => {
      if (e.document.languageId === 'zyn' && e.document.uri.scheme === 'file') updateTests(controller, e.document.uri, e.document.getText());
    }),
    vscode.workspace.onDidOpenTextDocument((d) => {
      if (d.languageId === 'zyn' && d.uri.scheme === 'file') updateTests(controller, d.uri, d.getText());
    }),
  );

  // The tests a request asks for, by file: null for all of a file's tests
  const wantedByFile = (request) => {
    const byFile = new Map();
    const add = (item) => {
      const fileItem = item.parent || item;
      if (request.exclude && request.exclude.includes(item)) return;
      if (!item.parent) {
        byFile.set(fileItem, null);
      } else if (byFile.get(fileItem) !== null) {
        const list = byFile.get(fileItem) || [];
        list.push(item);
        byFile.set(fileItem, list);
      }
    };
    if (request.include) request.include.forEach(add);
    else controller.items.forEach(add);
    return byFile;
  };

  const runOnce = async (request, token, coverage) => {
    const testRun = controller.createTestRun(request);
    // With coverage: the lines that ran (or not) of each file, from the LCOV each zyn test --coverage writes
    const lines = new Map();
    for (const [fileItem, wanted] of wantedByFile(request)) {
      if (token.isCancellationRequested) break;
      const doc = vscode.workspace.textDocuments.find((d) => d.uri.toString() === fileItem.uri.toString());
      if (doc && doc.isDirty) await doc.save();
      const all = [];
      fileItem.children.forEach((c) => all.push(c));
      const items = (wanted || all).filter((c) => !(request.exclude && request.exclude.includes(c)));
      // The whole file at once, or each test on its own
      const batches = wanted === null && items.length === all.length ? [{ only: undefined, items }] : items.map((c) => ({ only: c.label, items: [c] }));
      for (const batch of batches) {
        if (token.isCancellationRequested) break;
        batch.items.forEach((c) => testRun.started(c));
        const started = Date.now();
        const { output, code, cwd } = await runTests(fileItem.uri.fsPath, batch.only, (text) => testRun.appendOutput(text.replace(/\r?\n/g, '\r\n')), token, coverage);
        if (coverage) readLcov(output, cwd, lines);
        const results = readResults(output);
        const took = Date.now() - started;
        for (const c of batch.items) {
          const r = results.get(c.label);
          if (r && r.passed) testRun.passed(c, took);
          else if (r) testRun.failed(c, failureMessage(r.details, fileItem.uri), took);
          else if (token.isCancellationRequested) testRun.skipped(c);
          // Not run: the file has errors, or zyn couldn't start
          else testRun.errored(c, new vscode.TestMessage(code === 0 ? 'Not run' : output.trim() || `zyn test exited with ${code}`));
        }
      }
    }
    for (const [file, ran] of lines) {
      const details = [...ran].sort((a, b) => a[0] - b[0]).map(([line, count]) => new vscode.StatementCoverage(count, new vscode.Position(line - 1, 0)));
      const covered = details.filter((d) => d.executed > 0).length;
      const fileCoverage = new vscode.FileCoverage(vscode.Uri.file(file), new vscode.TestCoverageCount(covered, details.length));
      fileCoverage.details = details;
      testRun.addCoverage(fileCoverage);
    }
    testRun.end();
  };
  // Run with "watch" on (continuous run): each time a .zyn file is saved, the tests it affects run again (those in
  // the file itself and in the files that import it, as zyn test --affected-by says), of the ones the request has
  const run = async (request, token) => {
    if (!request.continuous) return runOnce(request, token);
    const listener = vscode.workspace.onDidSaveTextDocument(async (doc) => {
      if (doc.languageId !== 'zyn' || doc.uri.scheme !== 'file') return;
      const files = await affectedFiles(doc.uri.fsPath);
      const include = [];
      for (const [fileItem, wanted] of wantedByFile(request)) {
        if (files.has(path.normalize(fileItem.uri.fsPath))) include.push(...(wanted || [fileItem]));
      }
      if (include.length > 0 && !token.isCancellationRequested) {
        await runOnce(new vscode.TestRunRequest(include, request.exclude, request.profile), token);
      }
    });
    token.onCancellationRequested(() => listener.dispose());
  };
  const profile = controller.createRunProfile('Run', vscode.TestRunProfileKind.Run, run, true);
  profile.supportsContinuousRun = true;
  // "Run with Coverage" (on VS Code versions that have it): the lines the tests ran are shown in the editor
  if (vscode.TestRunProfileKind.Coverage !== undefined) {
    const coverageProfile = controller.createRunProfile('Coverage', vscode.TestRunProfileKind.Coverage, (request, token) => runOnce(request, token, true), true);
    coverageProfile.loadDetailedCoverage = async (testRun, fileCoverage) => fileCoverage.details || [];
  }
  controller.createRunProfile('Debug', vscode.TestRunProfileKind.Debug, async (request) => {
    // One test (or one file's tests) in the debugger
    for (const [fileItem, wanted] of wantedByFile(request)) {
      if (wanted && wanted.length === 1) await debugZyn(fileItem.uri.toString(), true, wanted[0].label);
      else await debugZyn(fileItem.uri.toString(), true);
      break;
    }
  }, true);
}

function activate(context) {
  createTests(context);
  watchForReloads(context);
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
      // and "Change signature…", which asks for the new parameters with zyn.changeSignature
      changeSignatureCommand: true,
      // and "Move to another file…", which asks for the file with zyn.moveDeclaration
      moveDeclarationCommand: true,
    },
    synchronize: { configurationSection: 'zyn' },
  };
  context.subscriptions.push(
    vscode.commands.registerCommand('zyn.run', (uri) => runZyn(uri, ['run'])),
    vscode.commands.registerCommand('zyn.runTests', (uri) => runZyn(uri, ['test'])),
    vscode.commands.registerCommand('zyn.runTest', (uri, name) => runZyn(uri, ['test', '--only', name])),
    vscode.commands.registerCommand('zyn.profile', (uri) => runZyn(uri, ['profile'])),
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
    // "Change signature…": asks for the new parameters (and return type), then the server works out the edits to the
    // function and every call of it
    vscode.commands.registerCommand('zyn.changeSignature', async (uri, line, character, current) => {
      const typed = await vscode.window.showInputBox({
        title: 'Change signature',
        prompt: 'The new parameters (by name, in their new order), and the return type after them if it changes. New parameters need a default value.',
        value: current,
        valueSelection: [1, Math.max(1, current.indexOf(')'))],
      });
      if (typed === undefined || typed === current) {
        return;
      }
      const result = await client.sendRequest('workspace/executeCommand', {
        command: 'zyn.applyChangeSignature',
        arguments: [uri, line, character, typed],
      });
      if (result && result.error) {
        vscode.window.showErrorMessage(`Zyn: ${result.error}`);
      } else if (result && result.edit) {
        await vscode.workspace.applyEdit(await client.protocol2CodeConverter.asWorkspaceEdit(result.edit));
      }
    }),
    // "Move to another file…": asks for the file (made if it's missing), then the server works out the edits, with
    // the imports in every file fixed
    vscode.commands.registerCommand('zyn.moveDeclaration', async (uri, line, character, suggested) => {
      const typed = await vscode.window.showInputBox({
        title: 'Move to another file',
        prompt: "The file to move it to, from the project's source folder (util/shapes.zyn, or the module util.shapes). It's made if it's missing.",
        value: suggested,
        valueSelection: [Math.max(0, suggested.lastIndexOf('/') + 1), Math.max(0, suggested.length - 4)],
      });
      if (!typed) {
        return;
      }
      const result = await client.sendRequest('workspace/executeCommand', {
        command: 'zyn.applyMoveDeclaration',
        arguments: [uri, line, character, typed],
      });
      if (result && result.error) {
        vscode.window.showErrorMessage(`Zyn: ${result.error}`);
      } else if (result && result.edit) {
        await vscode.workspace.applyEdit(await client.protocol2CodeConverter.asWorkspaceEdit(result.edit));
      }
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
