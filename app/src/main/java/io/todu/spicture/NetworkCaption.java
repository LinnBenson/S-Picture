package io.todu.spicture;

import android.text.TextUtils;
import android.view.View;
import android.widget.TextView;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;

/** 网络相册只显示本轮已选中的地址，不在卡片绑定时发起探测。 */
final class NetworkCaption implements View.OnAttachStateChangeListener {
    private final TextView label;
    private volatile List<Endpoint> endpoints = List.of();

    NetworkCaption(TextView label) {
        this.label = label;
        label.addOnAttachStateChangeListener(this);
        label.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (r - l != oldR - oldL) refresh();
        });
    }

    // 复用到其他卡片时保留调用方刚写入的普通副标题。
    void bind(String config) {
        AddressRoutes.captions.remove(this);
        endpoints = List.of();
        if (!config.endsWith("]]")) return;
        try {
            var list = AddressList.read(new JSONArray(config));
            if (list.size() < 2) return;
            endpoints = list;
        } catch (JSONException | IllegalArgumentException ignored) {
            return;
        }
        if (label.isAttachedToWindow()) onViewAttachedToWindow(label);
        else refresh();
    }

    @Override public void onViewAttachedToWindow(View view) {
        if (endpoints.isEmpty()) return;
        AddressRoutes.captions.add(this);
        refresh();
    }

    @Override public void onViewDetachedFromWindow(View view) {
        AddressRoutes.captions.remove(this);
    }

    void changed(List<Endpoint> list) {
        if (endpoints.equals(list)) label.post(this::refresh);
    }

    private void refresh() {
        if (endpoints.isEmpty()) return;
        Endpoint current = AddressRoutes.cached(endpoints);
        String text = current == null ? AppLanguage.tr(R.string.ui_network_album) : fit(current);
        if (!text.contentEquals(label.getText())) label.setText(text);
    }

    // 副标题已扣除卡片内边距。先为端口和 IPv6 方括号留出空间，再缩短主机名。
    private String fit(Endpoint address) {
        View lines = (View) label.getParent();
        int width = Math.min(label.getWidth(), lines.getWidth() * 4 / 5);
        String full = AddressList.hostPort(address);
        var paint = label.getPaint();
        if (width <= 0 || paint.measureText(full) <= width) return full;
        String host = address.host();
        int start = full.indexOf(host);
        String prefix = full.substring(0, start);
        String suffix = full.substring(start + host.length());
        float available = width - paint.measureText(prefix + suffix);
        if (available <= paint.measureText("…"))
            return TextUtils.ellipsize(full, paint, width, TextUtils.TruncateAt.MIDDLE).toString();
        return prefix + TextUtils.ellipsize(host, paint, available, TextUtils.TruncateAt.MIDDLE) + suffix;
    }
}
