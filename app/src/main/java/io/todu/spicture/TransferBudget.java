package io.todu.spicture;

import java.util.LinkedHashMap;
import java.util.List;

/** 同一组地址共用前台活动时间，后台只在打开新文件或扩容时让出带宽。 */
final class TransferBudget {
    private static final LinkedHashMap<List<Endpoint>, TransferBudget> recent =
            new LinkedHashMap<>(16, .75f, true);
    private volatile long foregroundUntil;

    static synchronized TransferBudget forAlbum(List<Endpoint> addresses) {
        var budget = recent.computeIfAbsent(List.copyOf(addresses), key -> new TransferBudget());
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
