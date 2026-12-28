package io.todu.spicture;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/** 同一组地址共用前台活动时间，优选顺序变化不影响后台让速。 */
final class TransferBudget {
    private static final LinkedHashMap<Set<Endpoint>, TransferBudget> recent =
            new LinkedHashMap<>(16, .75f, true);
    private volatile long foregroundUntil;

    static synchronized TransferBudget forAlbum(List<Endpoint> addresses) {
        var budget = recent.computeIfAbsent(Set.copyOf(addresses), key -> new TransferBudget());
        if (recent.size() > 64) recent.remove(recent.keySet().iterator().next());
        return budget;
    }

    void foreground() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (foregroundUntil - now < 2000) foregroundUntil = now + 3000;
    }

    boolean busy() {
        return android.os.SystemClock.elapsedRealtime() < foregroundUntil;
    }
}
