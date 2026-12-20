package org.vaylorm.mattikagent.security;

import java.util.List;

/** Единая политика доступа к запросам и системным командам Discord. */
public final class DiscordAccessPolicy {
    private DiscordAccessPolicy() {
    }

    public static boolean isAllowed(boolean allowAll, String userId, List<String> userRoles,
                                    List<String> allowedUsers, List<String> allowedRoles) {
        if (allowAll || allowedUsers.contains(userId)) {
            return true;
        }
        if (userRoles != null) {
            for (String role : userRoles) {
                if (allowedRoles.contains(role)) {
                    return true;
                }
            }
        }
        return false;
    }
}
