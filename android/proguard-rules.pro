# R8 rules for the release and benchmark builds of the app.
#
# This file holds no keep rule, because nothing in the app needs one beyond what the libraries ship:
#   kotlinx.serialization  Its rules keep each @Serializable class's Companion.serializer() and $serializer class.
#                          The app and :client only call generated serializers (Event.serializer(), and so on),
#                          never serializer<T>() lookups by type, so no class is found by name at run time. The
#                          payload fallback reads kind names from the serializer's descriptor, which R8 leaves as
#                          plain strings.
#   OkHttp                 Ships its own rules.
#   Room                   Keeps the generated database class it creates by name.
#   termlib                Keeps its public API and its native methods. Its JNI code calls back only into that
#                          public API.
#   AndroidX, Compose, Glance, CameraX, WindowManager, profileinstaller and the UnifiedPush connector ship their own
#   rules, and aapt2 writes keep rules for every class the manifest names.
# scripts/perf/wire-check.sh proves the wire format on the minified build, and scripts/perf/README.md describes a
# smoke run. Run both after you change this file or a library version.
#
# Add a rule only with a comment that says what breaks without it.

# Crash reports keep their line numbers, so a stack trace maps back through mapping.txt. Every file shows as
# "SourceFile", which reveals nothing the mapping does not.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
