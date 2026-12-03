# Keep app entrypoints explicitly alongside manifest-generated rules.
-keep class com.example.flacromaji.MainActivity { *; }
-keep class com.example.flacromaji.audio.PlaybackService { *; }

# Preserve source file names and line numbers for readable stack traces.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
