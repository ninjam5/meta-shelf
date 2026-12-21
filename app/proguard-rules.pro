# The release build is shrunk by R8. These are the places where something is looked up by its class
# NAME at runtime, where shrinking is not a saving but a break. Everything else is left to R8, on
# purpose: the debug APK is 42.8 MB and the shrunk one is 3.2 MB, so the shrinking is the reason a
# friend can be asked to download this at all.

# OkHttp chooses its platform integration with Class.forName("okhttp3.internal.platform.…"). Left
# alone, R8 renames those classes to two letters (measured: Android10Platform -> f4), the lookup fails,
# and OkHttp falls back without Android's TLS and ALPN integration. For this app that is not cosmetic:
# the Rookie mirror answers 403 to HTTP/1.1 (docs/plan-vrp-catalog.md), so a quiet fall back would
# look exactly like a dead mirror - on the one path the whole app is for. OkHttp's own shipped rules
# only silence the warnings; keeping the names is on us. Kept whole and small.
-keep class okhttp3.internal.platform.** { *; }

# kotlinx-serialization (the catalog cache, the ledger, the install and archive records) ships its own
# R8 rules and they are applied; nothing here is needed for it. Checked on the built mapping file
# rather than assumed - see docs/plan-vrp-catalog.md section 17.
