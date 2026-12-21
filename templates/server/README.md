# ${name}

A web server written in [Zyn](https://github.com/Zynvie/zyn-lang).

```bash
zyn run                      # starts it on the port in config.toml
zyn run -- --port 9000       # or another one
zyn test                     # runs the tests in src/
zyn build --native           # builds build/${name}, a program that needs nothing else
```

| File | What's in it |
|---|---|
| `src/main.zyn` | Reads the settings and starts the server |
| `src/routes.zyn` | What the server answers, with its tests |
| `config.toml` | The settings. `APP_PORT=9000` in the environment, or `--port 9000`, wins over them |
| `.github/workflows/ci.yml` | Runs the tests on GitHub for each push |
