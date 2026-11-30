# A Minecraft plugin in Zyn

`hello.zyn` is a plugin for [Paper](https://papermc.io) servers (Minecraft 1.21.11). It greets players
when they join, counts their visits, and adds a `/hello` command. Nothing in Zyn is specific to Minecraft:
the plugin uses Zyn's general Java interop (Java classes, extending them, annotations, lambdas as Java
interfaces).

## Building it

The plugin is compiled against the Paper API. The easiest place to get it is a Paper server: after it has
started once, its `libraries` and `versions` folders hold the API and everything it needs.

```bash
zyn build --classpath "path/to/server/libraries/**:path/to/server/versions/**" hello.zyn -o HelloZyn.jar
```

`**` means every jar in the folder and its subfolders (on Windows, separate the two with `;`). If a jar is
missing, Zyn says which class it couldn't find.

Without a server, download `paper-api` and its dependencies from PaperMC's repository
(`https://repo.papermc.io/repository/maven-public/`, for example with Gradle or Maven), put them in a
`libs` folder, and use `--classpath "libs/*"`.

`resources/plugin.yml` goes into the jar, because files in a `resources` folder next to the program
always do. It tells Paper which class to start: Zyn names classes after their file, so `HelloPlugin` in
`hello.zyn` is `HelloZyn$HelloPlugin`.

## Running it

Put `HelloZyn.jar` in the server's `plugins` folder and start the server. Then:

- the console shows `Hello from Zyn! Running on ...` and, once the world is loaded, `The server is ready (STARTUP)`
- players who join get a golden welcome message
- `/hello` (or `hello` in the console) answers with how long the server has been up

## Tested

On a Paper 1.21.11 server (build 132): the plugin loads and enables, logs when the server is ready, answers
`hello` and `hello Zyn fans` in the console with the scheduler's running count, and says goodbye on `stop`.
The join greeting needs a player, so it hasn't been tried on that server yet.
