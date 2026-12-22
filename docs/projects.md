# Projects and dependencies

A program that grows past one file, or uses libraries, becomes a *project*: a folder with a `build.zyn` that names the program and lists the libraries it uses. Zyn downloads those libraries from Maven repositories, the same ones Java, Kotlin and Gradle use, so every Java library is available.

## Making a project

```bash
zyn init hello
cd hello
zyn run
```

`zyn init` makes this:

```text
hello/
├── build.zyn          ← the project and its dependencies
├── src/
│   └── main.zyn       ← the program
└── .gitignore         ← ignores build/ and .zyn/
```

Inside a project, the commands need no file name:

| Command | What it does |
|---|---|
| `zyn run [args...]` | Runs the project's main file, with its libraries |
| `zyn test` | Runs the tests of every file in `src/`, and writes [test reports](#test-reports) |
| `zyn check` | Checks every file in `src/` for errors and warnings, without running anything |
| `zyn build` | Builds `build/<name>-<version>.jar`, with the libraries inside |
| `zyn build --native` | Builds `build/<name>`, an executable (if the project uses no Java libraries) |
| `zyn deps` | Shows the dependencies as a tree |
| `zyn clean` | Deletes `build/` |
| `zyn prepare` | Runs the [prepare blocks](#preparing-files) that haven't run |
| `zyn task <name>` | Runs one of the project's [tasks](#tasks) |
| `zyn tasks` | Lists the tasks, with what they do |
| `zyn doc` | Writes the project's [API pages](#api-pages) to `build/doc` |

`zyn check` checks each source file of the project, and shows each problem once, with the file's path in the sources folder.

It remembers the files it found nothing to say about, and what each one imports, in `.zyn/check-cache`: the next `zyn check` skips those that haven't changed, and whose imports haven't either, so checking a big project again only checks what a change can affect. (A file whose code runs while compiling, with `comptime`, is checked every time.) Files with errors or warnings are checked every time, so their messages are always shown. A new `zyn`, or a change to `build.zyn`, `zyn.lock` or the project's Java files, starts it afresh. An editor using `zyn lsp` adds the files it checks and finds clean, so `zyn check` after editing is quick too.

`zyn build`, `zyn run`, `zyn test` and `zyn check` take `--strict`, which makes warnings errors for that run (see [strict mode](#strict-mode)).

They work from any folder inside the project. Naming a file still works too: `zyn run src/tool.zyn` runs another program of the project with the project's libraries, and `zyn build src/tool.zyn` builds `build/tool.jar`. Outside a project, Zyn works on single files as always.

### Starting from a template

Zyn has templates for the usual kinds of project, ready to run, with tests and a GitHub Actions workflow:

```bash
zyn init --from server my-api
```

| Template | What it makes |
|---|---|
| `server` | A web server: a [Router](http.md#routing) in `src/routes.zyn` with [tests](http.md#testing-handlers) that need no network, settings [loaded](serialization.md#loading-settings) from `config.toml`, the environment or flags, and a clean stop on Ctrl+C. Its workflow tests it and builds it native |
| `cli` | A command-line program whose options are [a data type](command-line.md#options-as-a-data-type), with `--help` made from it. Its workflow builds it for Linux, macOS and Windows |
| `library` | A [library](#publishing-a-library) with a [publishing](#publishing) block, and examples in its doc comments that `zyn test` runs |
| `paper-plugin` | A plugin for Paper Minecraft servers: `resources/plugin.yml`, Paper's API as a `compileOnly` library, and a class Paper starts. `zyn build` makes the jar for the server's `plugins` folder |

`zyn init` asks for what the template needs (the server's port, the library's group), or takes it with `-Pkey=value`. A folder named like one of Zyn's templates wins over it: `zyn init --from server` in a folder that has a `server` folder copies that folder.

Any project can be a template: a folder, or a git repository, whose `build.zyn` has a `template` block. `zyn init --from` copies it, filling in its placeholders:

```bash
zyn init --from https://github.com/someone/server-template myserver
zyn init --from ../my-template tool -Ppackage=dev.emir.tool
zyn init --from https://github.com/someone/server-template --ref v2 myserver
```

The template block lists the placeholders, with their defaults:

```zyn ignore
template {
    description = "A web server, with its code in src/${package}"
    placeholder("package", "server")    // asked for, or -Ppackage=...; "server" if left empty
    placeholder("author")               // no default: a value is needed
}

project {
    name = "${name}"
    version = "0.1.0"
}
```

`zyn init` shows the description and asks for each placeholder that wasn't given with `-Pkey=value`. Then, in every file and file name of the template, `${key}` becomes its value, and `${name}` the new project's name: `src/${package}/routes.zyn` becomes `src/server/routes.zyn`. Files that aren't text (images, jars) are copied as they are, and so are placeholders that the template doesn't list. The copy's `build.zyn` has no template block (with the comment above it): the new project isn't a template.

A template's `.git` and `build/` folders aren't copied. `--ref` picks a tag, branch or commit of a git template; without it, it's the repository's default branch.

## The build file

`build.zyn` is written in Zyn, in the style of Gradle's Kotlin build files:

```zyn build
project {
    name = "weather"
    version = "1.0.0"
}

let gsonVersion = "2.11.0"

repositories {
    mavenCentral()
}

dependencies {
    implementation("com.google.code.gson:gson:{gsonVersion}")
    testImplementation(files("test-libs/fixtures.jar"))
}
```

A build file only *describes* the project: it can set properties, list repositories and dependencies, and use `let`s of plain values (strings, numbers, booleans and lists, with `{interpolation}`) and [properties](#properties). It can't run code, so building a project never runs anything you didn't write in `src/`.

Besides `project`, `repositories` and `dependencies`, a build file can have the blocks [`java`](#java), [`native`](#native), [`inspections`](#inspections), [`resources`](#resources), [`buildInfo`](#buildinfo), [`jar`](#jar), [`publishing`](#publishing), [`prepare`](#preparing-files) and [`task`](#tasks), a [`modules(...)`](#modules) line, and a template's [`template`](#starting-from-a-template) block. All of them are optional.

Mistakes are found like in any Zyn file:

```zyn build-error
project {
    name = "weather"
}

dependencies {
    implemntation("com.google.code.gson:gson:2.11.0")
}
```

### project

| Property | Default | What it is |
|---|---|---|
| `name` | The folder's name | The project's name, used for the jar's name |
| `version` | `"0.1.0"` | Its version, also in the jar's name |
| `main` | `"src/main.zyn"` | The program's entry point. Imports start from its folder: `import util.text` is `src/util/text.zyn` |
| `group` | `"zynproject"` | The start of the [package](#class-names-on-the-jvm) of the project's classes, like `"dev.emir"` |
| `strict` | `false` | `true`: warnings are errors, so the project doesn't build, run or pass its tests with any (see [strict mode](#strict-mode)) |

#### Strict mode

Warnings (an unused variable, a `var` that never changes, code that's never reached) don't stop a program. In a strict project they do: `zyn build`, `zyn run`, `zyn test` and `zyn check` show them, and stop with exit code 65. Editors show them as errors too.

```zyn build
project {
    name = "careful"
    strict = true
}
```

`--strict` does the same for one run, in any project or for a single file: `zyn build --strict` in CI keeps warnings out of the main branch without getting in your way as you work. In a project with [modules](#modules), the modules are strict when the root project is.

### repositories

Where libraries are downloaded from. Without a `repositories` block, it's Maven Central.

| Function | Repository |
|---|---|
| `mavenCentral()` | [Maven Central](https://central.sonatype.com), where most Java libraries are |
| `maven("https://...")` | Any Maven repository, like PaperMC's or a company's own |
| `mavenLocal()` | `~/.m2/repository`, where Maven installs what you build locally |

Only these repositories are used: repositories that libraries list in their own POM files are ignored, as in Gradle. What your program runs is decided by your build file alone.

#### Private repositories

A repository that needs a login takes a block with a username and password, or a token (sent as `Authorization: Bearer`, as GitHub Packages and GitLab want):

```zyn build
repositories {
    mavenCentral()
    maven("https://repo.example.com/private/") {
        username = property("repoUser")
        password = property("repoPassword")
    }
    maven("https://maven.pkg.github.com/me/my-library") {
        token = property("githubToken")
    }
}
```

Credentials always come from [properties](#properties), so they stay out of the repository: put them in `~/.zyn/zyn.properties`, or in `ZYN_PROP_REPOUSER`-style environment variables on a CI server. A property that isn't set is only a mistake once the repository is needed: while [zyn.lock](#zyn-lock) is up to date and its libraries are downloaded, nothing asks for it. They're sent only to the repository's own server (not to another server it redirects to), never written to `zyn.lock`, and `zyn project` shows them as hidden.

### dependencies

A dependency is a Maven library, written `"group:artifact:version"` (as on [Maven Central](https://central.sonatype.com)'s pages, in the Gradle tab), or local jars with `files(...)`:

```zyn build
dependencies {
    implementation("com.google.guava:guava:33.4.0-jre")
    compileOnly("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")
    implementation(files("libs/legacy.jar", "vendor/*"))
}
```

A version ending in `+` means the newest version that starts with what comes before it, as in Gradle: `"io.papermc.paper:paper-api:26.3.build.+"` finds the newest `26.3.build.…` version in the repositories, and a lone `+` means the newest of all. The version found is kept in [zyn.lock](#zyn-lock), so it only moves on with `zyn deps --update`. Maven's version ranges work too: `"[2.0,3.0)"`.

Each kind of dependency is used in different places:

| Kind | Compiled against | Used by `zyn run` | Used by `zyn test` | Inside the jar |
|---|---|---|---|---|
| `implementation` | yes | yes | yes | yes |
| `compileOnly` | yes | no | yes | no |
| `runtimeOnly` | no | yes | yes | yes |
| `testImplementation` | no | no | yes | no |

`compileOnly` is for libraries that whatever runs your program already has: a server's API for a server plugin, for example. `runtimeOnly` is the other way round: libraries the program needs when it runs but never names in its code, like a database driver that Java finds by itself.

The libraries a dependency needs come along by themselves, following Maven's rules: when two libraries want different versions of a third, the one nearest to your build file wins. `zyn deps` shows what came from where:

```text
$ zyn deps
implementation: compiled against, used when running, and bundled in the jar
\--- com.google.guava:guava:33.4.0-jre
     +--- com.google.guava:failureaccess:1.0.2
     +--- com.google.code.findbugs:jsr305:3.0.2
     +--- org.checkerframework:checker-qual:3.43.0
     +--- com.google.errorprone:error_prone_annotations:2.36.0
     \--- com.google.j2objc:j2objc-annotations:3.0.0
```

Libraries are downloaded once, into `~/.zyn/maven` (or `$ZYN_HOME/maven`), and shared by all projects.

`zyn deps --why gson` (or `--why com.google.code.gson:gson`) shows each way a library comes into the project, and which version is used when several are asked for. `zyn deps --outdated` shows the Maven libraries of build.zyn that have newer versions (releases only, unless yours isn't one), and the git libraries whose repository has a newer version tag:

```text
$ zyn deps --outdated
com.google.guava:guava 33.3.0-jre -> 33.4.0-jre
https://github.com/example/colors.git v1.2.0 -> v1.3.0
```

#### Leaving libraries out

A library's libraries can be left out with `exclude("group:artifact")` in a block after it, and a library left out wherever it is with `exclude` in the dependencies block itself. Either part can be `*`:

```zyn build
dependencies {
    implementation("org.apache.httpcomponents:httpclient:4.5.14") {
        exclude("commons-logging:commons-logging")
    }
    exclude("org.checkerframework:*")
}
```

#### BOMs

A BOM (a "bill of materials") is a list of versions that work together, published by a group of libraries. `platform(...)` uses one: libraries without a version get theirs from it, and so do the libraries of libraries, which keeps them all in step:

```zyn build
dependencies {
    implementation(platform("com.fasterxml.jackson:jackson-bom:2.18.2"))
    implementation("com.fasterxml.jackson.core:jackson-databind")
    implementation("com.fasterxml.jackson.core:jackson-annotations")
}
```

A version written in build.zyn wins over the BOM's.

### java

The Java the project needs:

```zyn build
java {
    version = 21
}
```

When the program runs on the JVM, or is built into a jar, Zyn checks the JDK it uses (`JAVA_HOME`'s, or else the one on the `PATH`). An older JDK stops it with an error that names the version needed; Zyn never downloads a JDK itself. The program and Zyn's runtime are compiled for that version (`javac --release`), so the jar runs on Java 21 even when it's built with Java 25. The oldest version is 17. The language server warns about it too, on the build file's `version`.

Without a `java` block, the jar is compiled for the JDK that builds it.

### native

C libraries for programs that use [`cimport`](native.md#c-libraries):

```zyn build
native {
    library("sqlite3")
    includeDir("include")
    libraryDir("lib")
}
```

`library` links a C library by name (`-lsqlite3`), `includeDir` is a folder with headers, and `libraryDir` a folder with library files. Folders are relative to the project's folder.

### inspections

The level of [inspections](editors.md#inspections) in this project, by id: `off`, `hint`, `warning` or `error`. `zyn check` and editors use them; an `error` stops the program like any error.

```zyn build
inspections {
    off("string-concatenation", "naming-convention")
    error("unused-parameter")
    warning("redundant-parentheses")
}
```

A module has its root project's levels, and can change them in its own `inspections` block.

### resources

The files in `resources/` go into the jar as they are, except that `${key}` in a text file is replaced by the key's value. The keys are `name`, `version` and `group` (the project's), `package` (the Java package of its classes, as in [Class names on the JVM](#class-names-on-the-jvm)), and the ones `placeholder` adds:

```zyn build
resources {
    placeholder("apiVersion", "1.21")
}
```

With that, a `resources/plugin.yml` of

```yaml
name: ${name}
version: ${version}
main: ${package}.MyPlugin
api-version: '${apiVersion}'
```

goes into the jar of version 1.0.0 as `version: 1.0.0` (and `${package}` as the package of the classes in the files directly in `src/`), and so on. Only these keys are replaced: any other `${...}` stays as it is, and so do binary files. `placeholders = false` in the block turns this off.

`zyn run` and `zyn test` put the resources on the classpath too when the program runs on the JVM, with their keys replaced the same way.

### buildInfo

A project's program can import the module `buildinfo`, which Zyn makes from the build file:

```zyn ignore
import buildinfo.{NAME, VERSION, GROUP, COMMIT}

fn main() {
    println("{NAME} {VERSION}, built from {COMMIT ?? "no commit"}")
}
```

| Name | What it is |
|---|---|
| `NAME`, `VERSION`, `GROUP` | The project's, from the `project` block |
| `COMMIT` | The git commit checked out when the program was built, or `null` outside a git repository |

The `buildInfo` block adds values of your own (strings, numbers or booleans):

```zyn build
buildInfo {
    let API_URL = "https://api.example.com"
    let MAX_RETRIES = 3
}
```

`buildinfo` doesn't include the time the program was built, so building the same code twice makes the same jar. A project that has a `buildinfo.zyn` of its own in `src/` imports that file instead.

### jar

```zyn build
jar {
    exclude("**/*.md", "assets/raw/**")
    manifest("Implementation-Title", "Weather")
    relocate("com.google.gson", "dev.emir.weather.libs.gson")
    sourcesJar = true
}
```

| Setting | What it does |
|---|---|
| `exclude(...)` | Leaves paths out of the jar: `*` is any part of a name, `**` any number of folders, `?` one character. They apply to everything in the jar, libraries included |
| `manifest(name, value)` | Adds an entry to the jar's `META-INF/MANIFEST.MF` |
| `relocate(from, to)` | Moves a package (and the packages in it) to another, in the jar only |
| `sourcesJar = true` | Also builds `build/<name>-<version>-sources.jar`, with the files of `src/` |

`relocate` is for a library bundled in a jar that runs next to other jars, like a server plugin: if two plugins bundle different versions of the same library, the server may load the wrong one, unless each has its copy in a package of its own. The library's files are moved, and the class names in every class of the jar (yours and the libraries') and in its service files (`META-INF/services`) are changed to match. Class names written in strings, as for `Class.forName("com.google.gson.Gson")`, stay as they are. `zyn run` uses the libraries as they are; only the jar is relocated.

### publishing

What [`zyn publish`](#publishing-a-library) uploads, and where. A project without a `publishing` block isn't published.

```zyn build
project {
    group = "dev.emir"
    version = "1.0.0"
}

publishing {
    artifactId = "text-tools"
    description = "Small helpers for text"
    url = "https://github.com/emir/text-tools"
    license("MIT", "https://opensource.org/licenses/MIT")
    developer("Emir", "emir@example.com")
    repository("https://repo.example.com/releases/") {
        username = property("repoUser")
        password = property("repoPassword")
    }
    snapshotRepository("https://repo.example.com/snapshots/") {
        username = property("repoUser")
        password = property("repoPassword")
    }
}
```

| Setting | What it does |
|---|---|
| `artifactId` | The library's Maven name. By default, the project's name |
| `description`, `url` | What the library is and its web page, for its POM |
| `license(name, url)` | A license, for its POM |
| `developer(name, email)` | An author, for its POM |
| `repository(url)` | A repository to publish to. It takes credentials like a [private repository](#private-repositories) |
| `snapshotRepository(url)` | Where `-SNAPSHOT` versions go instead (without one, they go to `repository`) |
| `mavenLocal()` | Also publish to `~/.m2/repository` |

A published library needs a `group` in the `project` block: its coordinates are `group:artifactId:version`.

## Properties

`property("key")` is a value that comes from outside the build file: a version you change often, a setting that differs between computers, or a token that must never be in the repository. `property("key", "default")` gives a default for when it isn't set:

```zyn build
let paperVersion = property("paperVersion", "1.21.11-R0.1-SNAPSHOT")

dependencies {
    compileOnly("io.papermc.paper:paper-api:{paperVersion}")
}
```

A property is looked for in these places, and the first that has it wins:

| Where | Example |
|---|---|
| The command line | `zyn build -PpaperVersion=1.21.10-R0.1-SNAPSHOT` |
| An environment variable: `ZYN_PROP_` and the key in capitals, with `_` for `.` and `-` | `ZYN_PROP_PAPERVERSION=...` |
| `zyn.properties` in the project's folder | `paperVersion=1.21.10-R0.1-SNAPSHOT` |
| For a [module](#modules), `zyn.properties` in its root project's folder | `paperVersion=...` |
| `~/.zyn/zyn.properties` (or `$ZYN_HOME/zyn.properties`), for all your projects | `paperVersion=...` |

A `zyn.properties` file has one `key=value` per line, and lines starting with `#` are comments. Commit the project's `zyn.properties` with the code; secrets go in the one in your home folder. A property without a default that isn't set anywhere is an error, which says where it can be set.

## Java files

A project can have Java files in `src/` too, beside its Zyn files, in folders that match their packages as usual. They're compiled with javac before the Zyn code, against the same libraries, and the Zyn code uses them like any [Java class](java-interop.md):

```text
src/
├── main.zyn
└── com/example/Greeter.java
```

```zyn ignore
jimport com.example.Greeter

fn main() {
    println(Greeter("Zyn").greet())
}
```

They're compiled again only when they change, into `build/java`, and their classes go in the jar with the rest. The Java code can't use the Zyn code, since it's compiled first. A program that uses Java classes runs on the JVM, so it can't be built with `--native`.

## Preparing files

Some builds need files that aren't in a Maven repository: a game server's jars, say, that its own tool makes from a download. A `prepare` block makes them, once:

```zyn build
prepare("server") {
    download("https://example.com/server-1.0.jar", "server.jar")
    run("java", "-Dpatch.only=true", "-jar", "server.jar")
}

dependencies {
    compileOnly(prepared("server", "versions/1.0/server-1.0.jar", "libraries/**"))
}
```

Its steps run in a folder of its own, in `~/.zyn/prepared` (or `$ZYN_HOME/prepared`), shared by all your projects. `prepared("server", ...)` is files of that folder, for `dependencies` or a task: as with `files(...)`, `dir/*` is the jars in `dir`, and `dir/**` those in it and the folders below.

| Step | What it does |
|---|---|
| `download(url, file)` | Downloads a file (`https://`, `http://` or `file:`) |
| `unzip(file)` or `unzip(file, folder)` | Extracts a zip or jar |
| `run(program, args...)` | Runs a program in the folder, and stops if it fails. `java`, `javac` and `jar` are the JDK's (see [java](#java)) |

`zyn run`, `test` and `build` run a prepare block the first time it's needed, and `zyn prepare` runs them all now (`--again` runs them again). After that, nothing runs until the block's steps change: the folder's name comes from them, so a new version in a URL prepares it again. If a step fails, the folder is deleted and the next build starts over. A block's files can only be in its folder, and `prepared(...)` comes after the block it names.

What `download` gets is checked like a library: [zyn.lock](#zyn-lock) keeps each file's SHA-256, so a file that changes on the server is refused. If it really changed, take its `download` line out of `zyn.lock`.

## Tasks

A task is steps you run by name: deploying to a test server, making a release, cleaning up. `zyn task deploy` runs this one:

```zyn build
task("deploy", "Copies the plugin to the test server") {
    dependsOn("check")
    zyn("build")
    copy("build/hello-zyn-1.0.0.jar", "../server/plugins/")
}

task("check", "Runs the tests") {
    zyn("test")
}
```

| Step | What it does |
|---|---|
| `run(program, args...)` | Runs a program, and stops the task if it fails |
| `zyn(args...)` | Runs `zyn` with these arguments (and the command line's `-P` properties) |
| `copy(from, to)` | Copies a file or folder. If `to` ends with `/` or is a folder, it's copied into it |
| `delete(paths...)` | Deletes files or folders |
| `dependsOn(tasks...)` | Runs these tasks first. Each task runs once, however many tasks depend on it |

A task's steps run in the project's folder, and paths are from there. The second part of `task(...)` says what it does, for `zyn tasks`. A task that uses `prepared(...)` files runs those prepare blocks first. A property a task's steps need only has to be set when that task runs.

## Class names on the JVM

A project's classes are in a package of their own, `zynproject.<project name>`, followed by the folders under `src/`. A class keeps its name:

| Code in the project `hello-zyn` | JVM class |
|---|---|
| `class HelloPlugin` in `src/hello.zyn` | `zynproject.hello_zyn.HelloPlugin` |
| `class Dog` in `src/pets/dogs.zyn` | `zynproject.hello_zyn.pets.Dog` |
| The functions and `let`s of `src/pets/dogs.zyn` | `zynproject.hello_zyn.pets.DogsZyn` |

These are the names to use wherever something outside Zyn loads a class by name, like a plugin's `plugin.yml` or a framework's configuration. A project name that isn't a valid Java name is made into one: `-` becomes `_`, so `hello-zyn` is `hello_zyn`.

To use your own package instead of `zynproject`, set `group`, as in Maven and Gradle:

```zyn build
project {
    name = "hello-zyn"
    group = "dev.emir"
}
```

Then `HelloPlugin` is `dev.emir.hello_zyn.HelloPlugin`. Single files outside a project have no package: `class Dog` in `app.zyn` is just `Dog`.

## Using a library

Once a library is in `build.zyn`, its classes are imported like any [Java class](java-interop.md), and editors with Zyn's language server know them as you type:

```zyn ignore
jimport com.google.gson.{Gson, JsonParser}

fn main() {
    let json = JsonParser.parseString("""\{"name": "Zyn", "tags": ["fun", "fast"]\}""").asJsonObject
    println(json.get("name").asString)
    println(Gson().toJson(listOf("a", "b")))
}
```

## Zyn libraries

A library written in Zyn is used as source: its files are compiled with your program, so it works with `--native` too. It's a Zyn project of its own, in another folder or in a git repository:

```zyn build
dependencies {
    implementation(project("../text-utils"))
    implementation(git("https://github.com/example/colors.git", "v1.2.0"))
}
```

Its files are imported by its project's name, written as a package name (`text-utils` is `text_utils`):

```zyn ignore
import text_utils.strings.{shout}

fn main() {
    println(shout("hello"))
}
```

Inside the library, its files import each other as they do in its own project. A library's `implementation` dependencies, Maven libraries and Zyn libraries alike, are your program's too.

| Dependency | What it is |
|---|---|
| `project("../lib")` | The Zyn project in that folder (from the project's folder) |
| `git(url)` | The project in a git repository, at its default branch |
| `git(url, ref)` | At a tag, branch or commit |

A git library is cloned into `~/.zyn/git` (or `$ZYN_HOME/git`), and [zyn.lock](#zyn-lock) keeps the commit its tag or branch was at. So a branch doesn't move on by itself: `zyn deps --update` looks it up again. Git libraries need `git` installed, with your usual login for private repositories. Zyn libraries can't be `compileOnly`, since they're compiled with the program.

## Using your own copy of a library

`substitute(...)` in the dependencies block uses something else in place of a library, wherever it's used: by your build file, or by a library of a library. It's for trying a fix to a library before it's released, or for working on a library and a program together:

```zyn build
dependencies {
    implementation("com.google.guava:guava:33.4.0-jre")
    substitute("com.google.guava:failureaccess", files("../failureaccess/build/failureaccess.jar"))
    substitute("org.checkerframework:checker-qual", "org.checkerframework:checker-qual:3.49.0")
    substitute("https://github.com/example/colors.git", project("../colors"))
}
```

| Substitution | What's used instead |
|---|---|
| `substitute("group:artifact", files(...))` | Local jars or folders, with the library's scope. The library's own dependencies are left out, since the files are all of it |
| `substitute("group:artifact", "group:artifact:version")` | Another Maven library, or another version of the same one |
| `substitute(gitUrl, project("../folder"))` | A Zyn library in a folder (your checkout of it), instead of the git library at that URL |
| `substitute(gitUrl, git(otherUrl, ref))` | Another git library, like your fork |

`zyn deps` shows what was substituted (`org.example:lib -> files(../lib.jar)`). A [module](#modules)'s project has its root project's substitutions too.

## Modules

A bigger project can be split into modules: folders with a build file each, listed by the build file at the top with `modules(...)`. (These are parts of a project, not the [files that `import` loads](modules.md).)

```text
shop/
    build.zyn          project { name = "shop" } and modules("core", "app")
    zyn.lock           one lock for all the modules
    core/
        build.zyn
        src/money.zyn
    app/
        build.zyn
        src/main.zyn
```

```zyn ignore
project {
    name = "shop"
    version = "2.0.0"
    group = "dev.example"
}

modules("core", "app")
```

A module uses another with `project(":name")`, and imports its files by the module's name, as with any [Zyn library](#zyn-libraries):

```zyn ignore
dependencies {
    implementation(project(":core"))
}
```

```zyn ignore
import core.money.{price}
```

A module's name is its project's name (which is its folder's name, unless its build file says otherwise). Modules that don't set them have the root project's `version`, `group` and `repositories`, and its [zyn.properties](#properties) is read after their own. Modules can't have modules of their own. A module that other modules use doesn't need a main file: `zyn build` only checks its code.

| Command | What it does |
|---|---|
| `zyn build`, `zyn test` (at the root) | Builds or tests every module, in the order of `modules(...)`, and stops at the first that fails |
| `zyn build :app` | Builds one module, from the root or another module's folder; this works for every command, like `zyn run :app` or `zyn test :core --jvm` |
| `zyn run` (in a module's folder) | Commands in a module's folder work on that module |
| `zyn -C app run` | Any command, as if started in another folder |

## zyn.lock

The first time a project's dependencies are resolved, Zyn writes `zyn.lock`: every library the project uses, at its exact version, with its size and SHA-256 checksum. Commit it with your code.

While `zyn.lock` matches `build.zyn`, nothing is resolved again: the program starts at once, works offline, and uses exactly the same libraries on every computer, even for snapshot versions that change on the server. A library whose download doesn't match its checksum is refused. When `build.zyn`'s dependencies or repositories change, they're resolved again and the lock is rewritten.

It also keeps the SHA-256 of each file a [prepare block](#preparing-files) downloads, and the commit of each [git library](#zyn-libraries). A project with [modules](#modules) has one `zyn.lock`, at the root, with a part for each module.

| Command | What it does |
|---|---|
| `zyn deps` | Resolves the dependencies, rewrites `zyn.lock`, and shows the tree |
| `zyn deps --update` | Also checks the repositories for newer snapshots |
| `--offline` | With `run`, `test`, `build` or `deps`: uses only what's already downloaded |

## Building the jar

`zyn build` makes one jar with everything the program needs: your code, Zyn's runtime, the `resources/` folder, and every `implementation` library unpacked inside it. It runs with the Java it was compiled for (see [java](#java)) or any newer one:

```bash
zyn build
java -jar build/weather-1.0.0.jar
```

Libraries' service files (`META-INF/services`) are merged, and their signature files left out, since a signature only fits its original jar. `compileOnly` libraries stay out: the program's host provides them.

The jar is *reproducible*: building the same code again makes exactly the same bytes, on any computer. Its files are always in the same order and all have the same date (February 1, 1980, as in Gradle's and Paper's jars), so a jar shows as changed only when something in it changed, and anyone can check that a released jar was built from its source.

`zyn clean` deletes `build/`.

## Publishing a library

`zyn publish` builds the project and uploads it to the repositories of its [publishing](#publishing) block, as Maven and Gradle do, so any Maven or Gradle project (or another Zyn project) can use it:

```bash
zyn publish                       # to the publishing block's repositories
zyn publish --local               # only to ~/.m2/repository
zyn publish -PrepoPassword=...    # with a property for the credentials
```

It uploads three files, each with its `.md5`, `.sha1`, `.sha256` and `.sha512` checksums, and updates the `maven-metadata.xml` that lists the library's versions:

| File | What's in it |
|---|---|
| `<artifactId>-<version>.jar` | Your code, Zyn's runtime and `resources/`. Unlike `zyn build`'s jar, the Maven libraries stay out: the POM lists them, and whoever uses the library gets them from their own repositories |
| `<artifactId>-<version>-sources.jar` | The files of `src/` |
| `<artifactId>-<version>.pom` | The library's coordinates, the settings of the `publishing` block, and its dependencies: `implementation` ones as `compile`, `runtimeOnly` ones as `runtime`, `compileOnly` ones as `provided`, with their exclusions; BOMs as imports. `testImplementation` ones are left out |

A project without `src/main.zyn` is a library: all its files are compiled but those with `test` blocks (examples in doc comments don't count), which test it, and its jar has no `Main-Class`. Each file is a class that Java and Kotlin can call: the functions of `src/text/words.zyn` in a project of the group `dev.emir` named `text-tools` are static methods of `dev.emir.text_tools.text.WordsZyn` (see [Class names on the JVM](#class-names-on-the-jvm)).

A `-SNAPSHOT` version is uploaded as Maven does it: its files are named by the time and a build number (`1.1.0-20261218.093000-3`), and its own `maven-metadata.xml` names the newest. In `~/.m2`, its files keep the name `-SNAPSHOT`.

`files(...)` libraries aren't in any repository, so they go inside the published jar, with a warning. [Zyn libraries](#zyn-libraries) used with `project(...)` or `git(...)` are compiled into it, and their Maven libraries are in its POM.

At the root of a project with [modules](#modules), `zyn publish` publishes each module that has a `publishing` block; `zyn publish :core` publishes one. Signing the files (which Maven Central needs, with GPG) isn't done by Zyn: sign them yourself, or publish to a repository that doesn't need it.

## Test reports

`zyn test` in a project also writes a report for each file with tests to `build/test-results`, in the JUnit XML that CI services (GitHub Actions, GitLab, Jenkins) and IDEs read, the same as Gradle's: `TEST-util.text.xml` for `src/util/text.zyn`. Each test is a test case, with its failure's message and where it happened; what the tests printed is in the report too. A file that doesn't compile is reported as an error, with the compiler's messages. The reports of the last run replace the earlier ones.

## API pages

`zyn doc` writes the project's API as web pages to `build/doc` (`-o folder` for another place), in the look of this site: a page for each file of `src/`, with its functions, types and `let`s, their signatures as written, and the comments right above them. Open `build/doc/index.html`; the search box (or <kbd>/</kbd>) finds any declaration.

```zyn ignore
// Words and the things done to them.
//
// Start with [words].

// The words of [text], split at spaces. `words("a b")` is `["a", "b"]`.
fn words(text: String): List<String> = text.split(" ").filter({ w -> w.isNotEmpty() })
```

A comment at the top of a file, with a blank line after it, describes the file. In comments, `` `code` `` is code, a block between ```` ``` ```` lines is a code example (`zyn test` runs the ```` ```zyn ```` ones in `///` comments: see [Examples in doc comments](testing.md#examples-in-doc-comments)), and `[name]` links to the declaration with that name (`[Rect.area]` to a member). Tests and imports aren't documented. At the root of a project with [modules](#modules), `zyn doc` writes each module's pages to its own `build/doc`.

## An example: a server plugin

The repository's `examples/minecraft-plugin` is a plugin for Paper servers, built as a project:

```zyn build
project {
    name = "hello-zyn"
    version = "1.0.0"
    main = "src/hello.zyn"
}

let paperVersion = "1.21.11-R0.1-SNAPSHOT"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:{paperVersion}")
}
```

`zyn build` makes `build/hello-zyn-1.0.0.jar`, with the plugin, Zyn's runtime and `plugin.yml`, but not Paper's API, which the server provides. Its `plugin.yml` names the plugin's class as `main: zynproject.hello_zyn.HelloPlugin`.
