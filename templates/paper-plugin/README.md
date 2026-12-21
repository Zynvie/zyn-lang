# ${name}

A plugin for [Paper](https://papermc.io) Minecraft servers, written in [Zyn](https://github.com/Zynvie/zyn-lang). It needs Java 25 or newer.

```bash
zyn build                    # builds build/${name}-0.1.0.jar
zyn test                     # runs the tests in src/
```

Put the jar in the server's `plugins` folder, and start the server. The plugin welcomes players, and adds a `/hello` command.

| File | What's in it |
|---|---|
| `src/plugin.zyn` | The plugin |
| `resources/plugin.yml` | What Paper reads to load it: its name, its main class and its commands |
| `build.zyn` | The Paper version it's built against |
| `.github/workflows/ci.yml` | Builds the jar on GitHub for each push |
