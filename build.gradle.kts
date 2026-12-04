plugins {
    alias(libs.plugins.android.app) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.compose) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
}

tasks.register("checkArchitecture") {
    group = "verification"
    doLast {
        val edges = subprojects.associate { project ->
            project.path to project.configurations.flatMap { configuration ->
                configuration.dependencies.withType<org.gradle.api.artifacts.ProjectDependency>().map { it.path }
            }.filterNot { it == project.path }.toSet()
        }
        edges.forEach { (module, dependencies) ->
            val forbidden = when {
                module == ":domain" -> dependencies - setOf(":core:foundation")
                module == ":core:foundation" -> dependencies
                module == ":ui-kit" -> dependencies - setOf(":core:foundation")
                module.startsWith(":feature:") -> dependencies - setOf(":domain", ":ui-kit", ":core:foundation")
                else -> emptySet()
            }
            check(forbidden.isEmpty()) { "$module has forbidden dependencies: $forbidden" }
        }
        fun visit(node: String, stack: Set<String>, done: MutableSet<String>) {
            check(node !in stack) { "Module dependency cycle: ${stack.joinToString(" -> ")} -> $node" }
            if (!done.add(node)) return
            edges[node].orEmpty().forEach { visit(it, stack + node, done) }
        }
        val done = mutableSetOf<String>()
        edges.keys.forEach { visit(it, emptySet(), done) }
        // Derive implementation packages from source declarations: features use
        // com.example.architecture.<name>, not a common ".feature." prefix.
        val packages = subprojects.associate { project ->
            project.path to project.fileTree("src") { include("**/*.kt", "**/*.java"); exclude("**/test/**", "**/androidTest/**") }
                .flatMap { file ->
                    Regex("(?m)^\\s*package\\s+([A-Za-z_][A-Za-z0-9_.]*)\\s*;?\\s*$")
                        .findAll(file.readText()).map { it.groupValues[1] }.toList()
                }.toSet()
        }
        fun matchesPackage(imported: String, prefix: String) = imported == prefix || imported.startsWith("$prefix.")
        subprojects.forEach { project ->
            val forbiddenImports = when {
                project.path == ":domain" -> listOf("android", "androidx") + packages.filterKeys { it == ":data" || it == ":ui-kit" || it.startsWith(":feature:") || (it.startsWith(":core:") && it != ":core:foundation") }.values.flatten()
                project.path == ":ui-kit" -> packages.filterKeys { it == ":domain" || it == ":data" || it.startsWith(":feature:") || (it.startsWith(":core:") && it != ":core:foundation") }.values.flatten()
                project.path.startsWith(":feature:") -> packages.filterKeys { it == ":data" || (it.startsWith(":feature:") && it != project.path) || (it.startsWith(":core:") && it != ":core:foundation") }.values.flatten()
                else -> emptyList()
            }.toSet()
            project.fileTree("src") { include("**/*.kt", "**/*.java") }.forEach { file ->
                file.readLines().forEachIndexed { index, line ->
                    val imported = Regex("^\\s*import\\s+(?:static\\s+)?([A-Za-z_][A-Za-z0-9_.*]*)")
                        .find(line)?.groupValues?.get(1)
                    check(imported == null || forbiddenImports.none { matchesPackage(imported, it) }) {
                        "Forbidden import in $file:${index + 1}: $imported"
                    }
                }
            }
        }
    }
}
