// Adds the task shippedLibraries, which writes the third-party libraries of the app's jar to the file that
// -PshippedLibrariesFile names, one `group:name<tab>version` a line. scripts/shipped-changes.sh runs it in a copy of
// the last release too, whose own build knows nothing of it.
rootProject {
    tasks.register("shippedLibraries") {
        // What bootJar packs: the runtime classpath without what is there for development only. The modules of the
        // build are left out: they are the app itself.
        val libraries = configurations.named("productionRuntimeClasspath").flatMap { classpath ->
            classpath.incoming.artifactView {
                componentFilter { it is ModuleComponentIdentifier }
            }.artifacts.resolvedArtifacts
        }.map { artifacts ->
            artifacts.map { it.id.componentIdentifier as ModuleComponentIdentifier }
                .map { "${it.group}:${it.module}\t${it.version}\n" }.toSortedSet().joinToString("")
        }
        val list = providers.gradleProperty("shippedLibrariesFile").map { File(it) }
        doLast { list.get().writeText(libraries.get()) }
    }
}
