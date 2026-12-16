package zyn

// What each built-in does, in a sentence or two (lib/docs.json): shown when hovering in editors, and on the docs
// site's standard library page (which fails to build if a built-in has no description). Keys are "name" for
// functions and "Receiver.name" for methods, with the receiver as STDLIB_SIGNATURES writes it (Iterable, List, Map,
// String, ...).

private val docsJson: Map<*, *> by lazy { Json.parse(libText("docs.json")) as Map<*, *> }

/** Built-in properties: (docs group, "Type.name", (signature, description)). */
val STDLIB_PROPERTY_DOCS: List<Triple<String, String, Pair<String, String>>> by lazy {
    (docsJson["properties"] as List<*>).map {
        val p = it as Map<*, *>
        Triple(p["group"] as String, p["name"] as String, (p["signature"] as String) to (p["doc"] as String))
    }
}

/** What each built-in function and method does. */
val STDLIB_DOCS: Map<String, String> by lazy {
    (docsJson["functions"] as Map<*, *>).entries.associate { (k, v) -> k as String to v as String }
}

/** The prelude's StringBuilder class, on the docs' standard library page. */
val STRING_BUILDER_DOC: String get() = (docsJson["types"] as Map<*, *>)["StringBuilder"] as String

/** The prelude's CommandResult, on the docs' standard library page. */
val COMMAND_RESULT_DOC: String get() = (docsJson["types"] as Map<*, *>)["CommandResult"] as String
