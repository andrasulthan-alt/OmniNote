# Keep class and method names readable in crash reports.
# Unused code is still removed, so the APK stays small.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

# Smaller code: let R8 inline and merge more freely (names stay readable, see above).
-allowaccessmodification
