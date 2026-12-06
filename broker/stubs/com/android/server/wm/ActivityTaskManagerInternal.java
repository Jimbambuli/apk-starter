package com.android.server.wm;
/** Compile-time stub of services.jar's ActivityTaskManagerInternal: the part the broker implements (AhlPackageConfigs). */
public abstract class ActivityTaskManagerInternal {
    public abstract PackageConfigurationUpdater createPackageConfigurationUpdater();
    public abstract PackageConfigurationUpdater createPackageConfigurationUpdater(String packageName, int userId);
    public abstract PackageConfig getApplicationConfig(String packageName, int userId);
    public abstract void registerCompatScaleProvider(int id, CompatScaleProvider provider);
    public abstract void unregisterCompatScaleProvider(int id);
    public abstract int getDisplayId(android.os.IBinder token);
    public abstract android.content.ComponentName getActivityName(android.os.IBinder activityToken);
    public abstract void registerActivityStartInterceptor(int id, ActivityInterceptorCallback callback);
    public static class PackageConfig {
        public final Integer mNightMode;
        public final android.os.LocaleList mLocales;
        public final Integer mGrammaticalGender;
        public PackageConfig(Integer nightMode, android.os.LocaleList locales, Integer grammaticalGender) {
            mNightMode = nightMode; mLocales = locales; mGrammaticalGender = grammaticalGender;
        }
    }
    public interface PackageConfigurationUpdater {
        PackageConfigurationUpdater setNightMode(int nightMode);
        PackageConfigurationUpdater setLocales(android.os.LocaleList locales);
        PackageConfigurationUpdater setGrammaticalGender(int gender);
        boolean commit();
    }
}
