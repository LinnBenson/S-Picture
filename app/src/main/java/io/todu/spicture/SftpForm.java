package io.todu.spicture;

import android.view.View;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 复用原有的密码输入框。切换服务器或认证方式时不携带已导入的私钥。 */
final class SftpForm {
    private final Network net;
    private final Gallery g;
    private final TextView mode, file, label;
    private final CheckBox remember;
    private boolean useKey;
    private SftpIdentity identity;
    private int revision;

    SftpForm(Network network, LinearLayout parent) {
        net = network;
        g = net.g;
        remember = new CheckBox(g);
        mode = net.link(parent, "认证方式", R.drawable.ic_chevron, () -> {
            if (!net.ssh) return;
            g.sortSheet("认证方式", new String[]{"密码", "私钥"},
                    index -> index == 0 ? R.drawable.ic_lock : R.drawable.ic_key, useKey ? 1 : 0, i -> {
                if (useKey != (i == 1)) {
                    reset(i == 1);
                    // 选择私钥时由用户决定是否在设备上保留副本。
                    remember.setChecked(!useKey);
                }
            });
        });
        file = net.link(parent, "选择私钥文件", R.drawable.ic_file, this::pick);
        label = g.label("密码", 14, true);
        net.password = net.field(parent, label);
        remember.setText("保存登录信息");
        remember.setTextColor(Screen.INK);
        remember.setChecked(true);
        remember.setSaveEnabled(false);
        parent.addView(remember, -1, g.dp(48));
        update();
    }

    void release() {
        revision++;
        identity = null;
        file.setText("选择私钥文件");
    }

    void protocol() {
        if (useKey) reset(false);
        remember.setChecked(true);
        update();
    }

    void addressChanged() {
        if (useKey) reset(true);
    }

    private void reset(boolean key) {
        release();
        useKey = key;
        net.password.setText("");
        update();
    }

    void fill(String key, NetworkLogin login) {
        reset(net.ssh && NetworkLogin.usesKey(g, key));
        remember.setChecked(NetworkLogin.remember(g, key));
        if (login != null) {
            identity = login.identity;
            if (identity != null) file.setText("已保存的私钥");
            net.password.setText(login.password);
        }
        update();
    }

    private void pick() {
        int token = ++revision;
        net.keys.choose(imported -> {
            if (!net.active || !net.ssh || net.auth != this || revision != token) return;
            identity = imported.identity();
            net.password.setText("");
            file.setText(imported.name());
            update();
        });
    }

    private void update() {
        int visible = net.ssh ? View.VISIBLE : View.GONE;
        ((View) mode.getParent()).setVisibility(visible);
        remember.setVisibility(visible);
        mode.setText(useKey ? "认证方式     私钥" : "认证方式     密码");
        ((View) file.getParent()).setVisibility(useKey ? View.VISIBLE : View.GONE);
        label.setText(useKey ? "私钥口令" : "密码");
        int input = !useKey || identity != null && identity.encrypted ? View.VISIBLE : View.GONE;
        label.setVisibility(input);
        net.password.setVisibility(input);
    }

    boolean hasIdentity() { return identity != null; }

    NetworkLogin login() {
        if (useKey && identity == null) {
            g.toast("请选择私钥文件");
            return null;
        }
        if (useKey && identity.encrypted && net.password.length() == 0) {
            net.password.setError("请输入私钥口令");
            net.password.requestFocus();
            return null;
        }
        return new NetworkLogin(net.password.getText().toString(), useKey ? identity : null,
                !net.ssh || remember.isChecked());
    }
}
