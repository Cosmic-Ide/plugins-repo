-keep class org.cosmicide.plugins.ai.AIAgentPlugin {
    public <init>();
    public *;
}
-keep class org.cosmicide.plugins.ai.model.** { *; }
-keepclassmembers class org.cosmicide.plugins.ai.model.** { *; }
