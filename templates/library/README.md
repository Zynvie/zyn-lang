# ${name}

A library written in [Zyn](https://github.com/Zynvie/zyn-lang), for Zyn, Java and Kotlin projects.

```bash
zyn test                     # runs the tests, and the examples in the doc comments
zyn doc                      # writes its API pages to build/doc
zyn build                    # builds build/${name}-0.1.0.jar
zyn publish --local          # puts it in ~/.m2/repository, as ${group}:${name}:0.1.0
```

`publishing` in `build.zyn` says where `zyn publish` uploads it. A Zyn project uses it with `implementation("${group}:${name}:0.1.0")`, and so do Gradle projects.
