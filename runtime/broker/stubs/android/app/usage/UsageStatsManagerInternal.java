package android.app.usage;
/** Compile-time stub of services.jar's UsageStatsManagerInternal: the part the broker implements (ahl.AppWidgets, ahl.Shortcuts). */
public abstract class UsageStatsManagerInternal {
    public abstract void reportUserInteractionEvent(String pkgName, int userId, android.os.PersistableBundle extras);
    public abstract UsageEvents queryEventsForUser(int userId, long beginTime, long endTime, int flags);
    public abstract void reportShortcutUsage(String packageName, String shortcutId, int userId);
}
