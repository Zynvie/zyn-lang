# A Minecraft plugin in Zyn

`src/hello.zyn` is a plugin for [Paper](https://papermc.io) servers (Minecraft 1.21.11). It greets players
when they join, counts their visits, and adds a `/hello` command. Nothing in Zyn is specific to Minecraft:
the plugin uses Zyn's general Java interop (Java classes, extending them, annotations, lambdas as Java
interfaces).

## Building it

The folder is a Zyn project: `build.zyn` says the plugin compiles against Paper's API, from PaperMC's
Maven repository. In this folder:

```bash
zyn build
```

The first build downloads `paper-api` and what it needs (into `~/.zyn/maven`, once). The result is
`build/hello-zyn-1.0.0.jar`. Paper's API isn't inside it, since it's a `compileOnly` dependency: the
server provides it. `zyn.lock` pins the exact versions, including the exact build of the API snapshot,
so the plugin builds the same everywhere; `zyn deps --update` moves to the newest.

`resources/plugin.yml` goes into the jar, because a project's `resources` folder always does. It tells
Paper which class to start. A project's classes are in the package `zynproject.<project name>` (with `-`
turned into `_`), so `class HelloPlugin` in the project `hello-zyn` is `zynproject.hello_zyn.HelloPlugin`.
`group = "dev.you"` in `project { }` would make it `dev.you.hello_zyn.HelloPlugin`.

Editors with Zyn's language server (VS Code, IntelliJ) know Paper's classes too, so completion and
errors work for `org.bukkit...` as you type.

## Running it

Put `build/hello-zyn-1.0.0.jar` in the server's `plugins` folder and start the server. Then:

- the console shows `Hello from Zyn! Running on ...` and, once the world is loaded, `The server is ready (STARTUP)`
- players who join get a golden welcome message
- `/hello` (or `hello` in the console) answers with how long the server has been up

## Tested

On a Paper 1.21.11 server (build 132): the plugin loads and enables, logs when the server is ready, answers
`hello` and `hello Zyn fans` in the console with the scheduler's running count, and says goodbye on `stop`.
The join greeting needs a player, so it hasn't been tried on that server yet.
