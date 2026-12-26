package io.todu.spicture;

import android.content.SharedPreferences;
import java.util.Collections;
import org.json.JSONArray;
import org.json.JSONException;

/** 地址列表可变，保留首次编辑前的缓存目录和保险箱来源摘要，不额外保存地址或凭据。 */
final class AlbumSource {
    private static String cacheKey(String key) { return "cacheScope:" + key; }
    private static String vaultKey(String key) { return "vaultSource:" + key; }

    static String scope(Gallery g, String key) {
        String saved = g.prefs.getString(cacheKey(key), null);
        if (saved != null) return saved;
        String data = g.prefs.getString(key, "");
        return "net" + ThumbnailStore.hash(key + "\n" + AddressList.identity(data));
    }

    static String vault(Gallery g, String key, String data) throws JSONException {
        String saved = g.prefs.getString(vaultKey(key), null);
        if (saved != null) return saved;
        var config = new JSONArray(data);
        config.put(4, "");
        return ThumbnailStore.hash(AddressList.identity(config.toString()));
    }

    // 至少一个端点仍指向原服务，且协议、账号、登录域和目录都没变，才延续来源。
    static boolean update(Gallery g, SharedPreferences.Editor edit, SavedConnection original, String data) {
        String key = original.key();
        if (original.data().equals(data)) return false;
        try {
            var before = new JSONArray(original.data());
            var after = new JSONArray(data);
            var endpoints = AddressList.read(after);
            // 只改封面或目录时继续使用已选地址，调整地址顺序才需要重新选址。
            if (!original.endpoints().equals(endpoints)) AddressRoutes.reordered(g, original.endpoints(), endpoints);
            if (original.ssh() == after.getBoolean(0)
                    && original.user().equals(after.getString(2))
                    && original.literal() == after.optBoolean(5, false)
                    && before.getString(3).equals(after.getString(3))
                    && !Collections.disjoint(original.endpoints(), endpoints)) {
                edit.putString(vaultKey(key), vault(g, key, original.data()));
                if (before.optString(4).equals(after.optString(4))) {
                    edit.putString(cacheKey(key), scope(g, key));
                    return false;
                }
                edit.remove(cacheKey(key));
                return true;
            }
        } catch (JSONException | IllegalArgumentException invalid) {
            // 无法核对原配置时不复用旧来源。
        }
        forget(edit, key);
        return true;
    }

    static void forget(SharedPreferences.Editor edit, String key) {
        edit.remove(cacheKey(key)).remove(vaultKey(key));
    }
}
