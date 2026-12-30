# AndroidX and Google Play services supply consumer rules.

# NewPipe Extractor builds these by name.
-keep class org.schabi.newpipe.extractor.timeago.patterns.** { *; }
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite { <fields>; }

# Rhino is not packaged. YouTubeFetch.kt reports a video that would need it as unavailable.
-dontwarn org.mozilla.javascript.**
