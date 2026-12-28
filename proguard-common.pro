# Host-provided editor & markdown classes referenced transitively by compileOnly ide-api
-dontwarn org.cosmicide.core.editor.**
-dontwarn org.cosmicide.core.markdown.**

# Keep every plugin entrypoint class and its default constructor
-keep class * implements org.cosmicide.plugin.api.CosmicPlugin {
    public <init>();
}

# Keep native JNI entrypoints (e.g., Tree-sitter parsers)
-keepclassmembers class * {
    native <methods>;
}
