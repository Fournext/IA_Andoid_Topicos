# --- SnakeYAML rules ---
-keep class org.yaml.snakeyaml.** { *; }
-dontwarn org.yaml.snakeyaml.**

# --- JNI / Native rules ---
# Keep all native methods and the classes that contain them
-keepclasseswithmembernames class * {
    native <methods>;
}

# Keep the InferenceEngine and its implementation
-keep class com.arm.aichat.** { *; }
-keep class com.example.llama.** { *; }

# --- JSON rules (for tool calls) ---
-keep class org.json.** { *; }
