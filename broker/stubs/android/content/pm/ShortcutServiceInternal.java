package android.content.pm;
/** Compile-time stub of framework.jar's ShortcutServiceInternal: the part the broker implements (ahl.AppWidgets). */
public abstract class ShortcutServiceInternal {
    public abstract boolean requestPinAppWidget(String callingPackage, android.appwidget.AppWidgetProviderInfo appWidget,
            android.os.Bundle extras, android.content.IntentSender resultIntent, int userId);
    public abstract boolean isRequestPinItemSupported(int callingUserId, int requestType);
}
