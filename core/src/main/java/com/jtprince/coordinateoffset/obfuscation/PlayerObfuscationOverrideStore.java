package com.jtprince.coordinateoffset.obfuscation;

import org.jspecify.annotations.NullMarked;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Staff/API override that forces coordinate obfuscation even when the player opted out.
 *
 * <p>Read from region threads and the Netty packet thread, written from the player's region and
 * cleared on disconnect. Only the forced flag is stored — never a {@code Player}.</p>
 */
@NullMarked
public final class PlayerObfuscationOverrideStore {
    private final ConcurrentHashMap<UUID, Boolean> forced = new ConcurrentHashMap<>();

    public boolean isForced(UUID playerUuid) {
        return forced.getOrDefault(playerUuid, Boolean.FALSE);
    }

    public void setForced(UUID playerUuid, boolean forced) {
        if (forced) {
            this.forced.put(playerUuid, Boolean.TRUE);
        } else {
            this.forced.remove(playerUuid);
        }
    }

    public void clear(UUID playerUuid) {
        forced.remove(playerUuid);
    }
}
