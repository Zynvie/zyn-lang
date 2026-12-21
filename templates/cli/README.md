# ${name}

A command-line program written in [Zyn](https://github.com/Zynvie/zyn-lang).

```bash
zyn run -- Ada --loud        # runs it with options
zyn run -- --help            # shows what it takes
zyn test                     # runs the tests in src/
zyn build --native           # builds build/${name}, a program that needs nothing else
```

Its options are the fields of `Options` in `src/main.zyn`: add a field, and it's an option, in `--help` too.

Each push to GitHub runs the tests, and builds the program for Linux, macOS and Windows (see `.github/workflows/ci.yml`): the programs are in the run's artifacts.
