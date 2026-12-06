package com.android.server.pm;

import android.content.pm.UserInfo;
import android.os.Bundle;
import android.os.IUserManager;
import android.os.RemoteException;
import android.os.UserHandle;
import android.view.Display;
import java.util.List;
import java.util.Map;

/**
 * UserManagerInternal for the services of services.jar that run in the broker (ahl.SystemServices): the one desktop user 0,
 * always running, unlocked and visible on the default display, no profiles and no parent (UserManagerService then). Its
 * answers come from the broker's UserManager ("user"). There is no lifecycle or visibility event to tell listeners of;
 * creating, removing and assigning users and setting restrictions from inside the system are not built and throw.
 */
public final class AhlUsers extends UserManagerInternal {
    private final IUserManager users;

    public AhlUsers(IUserManager users) { this.users = users; }

    private static UnsupportedOperationException notBuilt(String what) {
        return new UnsupportedOperationException(what + ": one desktop user, not built");
    }
    private <T> T ask(java.util.concurrent.Callable<T> c) {
        try { return c.call(); } catch (RemoteException e) { throw e.rethrowAsRuntimeException(); } catch (Exception e) { throw new RuntimeException(e); }
    }

    @Override public boolean isUserUnlockingOrUnlocked(int u) { return u == 0; }
    @Override public boolean isUserUnlocked(int u) { return u == 0; }
    @Override public boolean isUserRunning(int u) { return u == 0; }
    @Override public boolean isUserInitialized(int u) { return u == 0; }
    @Override public boolean exists(int u) { return u == 0; }
    @Override public int[] getUserIds() { return new int[] {0}; }
    @Override public List<UserInfo> getUsers(boolean excludeDying) { return new java.util.ArrayList<>(List.of(getUserInfo(0))); }
    @Override public UserInfo getUserInfo(int u) { return ask(() -> users.getUserInfo(u)); }
    @Override public UserInfo[] getUserInfos() { return new UserInfo[] {getUserInfo(0)}; }
    @Override public int[] getProfileIds(int u, boolean enabledOnly) { return u == 0 ? new int[] {0} : new int[0]; }
    @Override public int[] getProfileIds(int u, boolean enabledOnly, boolean includeAlwaysVisible) { return getProfileIds(u, enabledOnly); }
    @Override public int[] getProfileIdsExcludingHidden(int u, boolean enabledOnly) { return getProfileIds(u, enabledOnly); }
    /** UserManagerService.getProfileParentId: a user without a parent is its own */
    @Override public int getProfileParentId(int u) { return u; }
    /** UserManagerService.isProfileAccessible: only the same user, there are no profiles */
    @Override public boolean isProfileAccessible(int calling, int target, String debugMsg, boolean throwSecurityException) {
        if (calling == target) return true;
        if (throwSecurityException) throw new SecurityException(debugMsg + " for unrelated profile " + target);
        return false;
    }
    @Override public boolean hasUserRestriction(String r, int u) { return ask(() -> users.hasUserRestriction(r, u)); }
    @Override public boolean getUserRestriction(int u, String key) { return hasUserRestriction(key, u); }
    @Override public boolean isSettingRestrictedForUser(String setting, int u, String value, int callingUid) { return false; }   // no restrictions on settings
    @Override public android.content.pm.LauncherUserInfo getLauncherUserInfo(int u) {
        UserInfo i = getUserInfo(u);
        return i == null ? null : new android.content.pm.LauncherUserInfo.Builder(i.userType, ask(() -> users.getUserSerialNumber(u))).build();
    }
    @Override public boolean shouldIgnorePrepareStorageErrors(int u) { return false; }
    @Override public android.content.pm.UserProperties getUserProperties(int u) { return u == 0 ? ask(() -> users.getUserPropertiesCopy(u)) : null; }
    @Override public boolean isUserVisible(int u) { return u == 0; }
    @Override public boolean isUserVisible(int u, int displayId) { return u == 0; }
    @Override public boolean isVisibleBackgroundFullUser(int u) { return false; }
    @Override public int getMainDisplayAssignedToUser(int u) { return u == 0 ? Display.DEFAULT_DISPLAY : Display.INVALID_DISPLAY; }
    @Override public int[] getDisplaysAssignedToUser(int u) { return u == 0 ? new int[] {Display.DEFAULT_DISPLAY} : null; }
    @Override public int getUserAssignedToDisplay(int displayId) { return 0; }
    @Override public int getMainUserId() { return 0; }
    @Override public boolean isMainUserPermanentAdmin() { return false; }   // config_isMainUserPermanentAdmin of AOSP
    @Override public int getBootUser(boolean waitUntilSet) { return 0; }
    @Override public int getCommunalProfileId() { return UserHandle.USER_NULL; }
    @Override public int getSupervisingProfileId() { return UserHandle.USER_NULL; }
    @Override public Map<String, Bundle> getApplicationRestrictionsForUser(int u) { return new java.util.HashMap<>(); }
    @Override public boolean isHeadlessSystemUserMode() { return false; }
    @Override public int[] getUserTypesForStatsd(int[] userIds) { throw notBuilt("getUserTypesForStatsd"); }

    // listeners: the one user never starts, stops or changes visibility; its restrictions are not changed from inside
    // the system (setUserRestriction, setDevicePolicyUserRestrictions below), so a restrictions listener is never called
    @Override public void addUserLifecycleListener(UserLifecycleListener l) { }
    @Override public void removeUserLifecycleListener(UserLifecycleListener l) { }
    @Override public void addUserVisibilityListener(UserVisibilityListener l) { }
    @Override public void removeUserVisibilityListener(UserVisibilityListener l) { }
    @Override public void addUserRestrictionsListener(UserRestrictionsListener l) { }
    @Override public void removeUserRestrictionsListener(UserRestrictionsListener l) { }

    @Override public void setDevicePolicyUserRestrictions(int u, Bundle global, RestrictionsSet local, boolean isDeviceOwner) { throw notBuilt("setDevicePolicyUserRestrictions"); }
    @Override public void setUserRestriction(int u, String key, boolean value) { throw notBuilt("setUserRestriction"); }
    @Override public void setUserIcon(int u, android.graphics.Bitmap b) { throw notBuilt("setUserIcon"); }
    @Override public void setForceEphemeralUsers(boolean force) { throw notBuilt("setForceEphemeralUsers"); }
    @Override public void onEphemeralUserStop(int u) { throw notBuilt("onEphemeralUserStop"); }
    @Override public UserInfo createUserEvenWhenDisallowed(String name, String type, int flags, String[] disallowed, Object token) { throw notBuilt("createUserEvenWhenDisallowed"); }
    @Override public boolean removeUserEvenWhenDisallowed(int u) { throw notBuilt("removeUserEvenWhenDisallowed"); }
    @Override public void setUserState(int u, int state) { throw notBuilt("setUserState"); }
    @Override public void removeUserState(int u) { throw notBuilt("removeUserState"); }
    @Override public void setDefaultCrossProfileIntentFilters(int parent, int profile) { throw notBuilt("setDefaultCrossProfileIntentFilters"); }
    @Override public int assignUserToDisplayOnStart(int u, int group, int mode, int displayId) { throw notBuilt("assignUserToDisplayOnStart"); }
    @Override public boolean assignUserToExtraDisplay(int u, int displayId) { throw notBuilt("assignUserToExtraDisplay"); }
    @Override public void unassignUserFromDisplayOnStop(int u) { throw notBuilt("unassignUserFromDisplayOnStop"); }
    @Override public boolean unassignUserFromExtraDisplay(int u, int displayId) { throw notBuilt("unassignUserFromExtraDisplay"); }
    @Override public void onSystemUserVisibilityChanged(boolean visible) { throw notBuilt("onSystemUserVisibilityChanged"); }
    @Override public void logLaunchedHsuActivity(android.content.ComponentName a) { throw notBuilt("logLaunchedHsuActivity"); }
    @Override public void setDeviceOwnerUserId(int u) { throw notBuilt("setDeviceOwnerUserId"); }
}
