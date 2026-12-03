# R8 rules for wmshell.dex (components/java.sh): the views of WMShell's app header (desktop_mode_app_header, W2) as built,
# with the R classes of WMShell's resources (wmshell-res.apk) and what they need of kotlin and androidx core. Unchanged
# classes: no optimization, no renaming; the rest of WMShell is shaken out.
-keep class com.android.wm.shell.windowdecor.MaximizeButtonView { *; }
-keep class com.android.wm.shell.windowdecor.WindowDecorLinearLayout { *; }
-keep class com.android.wm.shell.R { *; }
-keep class com.android.wm.shell.R$* { *; }
-dontoptimize
-dontobfuscate
-ignorewarnings
