package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;
import static android.view.Gravity.*;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.view.*;
import android.widget.*;

import com.jcraft.jsch.*;

import jcifs.config.PropertyConfiguration;
import jcifs.context.BaseContext;
import jcifs.smb.*;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

final class Server implements AutoCloseable {
    record Entry(String name, boolean directory, long time, long size, String tag) {
        Entry(String name, boolean directory, long time, long size) {
            this(name, directory, time, size, null);
        }

        String mime() {
            return directory ? null : MediaFormats.resolve(name, null);
        }
    }

    // 缓存只属于这次连接，最多保留四个近期视频，不跨服务器或文件版本复用。
    private final LinkedHashMap<String, VideoRanges> recent = new LinkedHashMap<>(4, .75f, true);

    VideoRanges ranges(Media item) {
        if (item == null) return new VideoRanges();
        synchronized (recent) {
            var blocks = recent.computeIfAbsent(item.contentKey(), key -> new VideoRanges(item.size));
            if (recent.size() > 4) recent.remove(recent.keySet().iterator().next());
            return blocks;
        }
    }

    final SmbVideoHandle videoHandle = new SmbVideoHandle();
    private volatile int readMicros;
    final PreviewRate previewRate = new PreviewRate();

    SmbStartup startVideo(Media item, VideoRanges ranges, VideoReadPolicy policy, boolean prime) {
        if (smb == null || policy.smbLimit() == 1 || item.size < (1L << 20)) return null;
        return new SmbStartup(this, item, ranges, policy, prime);
    }

    int playbackRequests() {
        return readMicros > 450000 ? 8 : readMicros > 160000 ? 16 : 24;
    }

    // 将短读折算到 64 KiB，平滑单次连接和定位造成的波动。
    void sampleRead(int bytes, long started) {
        long nanos = System.nanoTime() - started;
        int sample = (int) Math.min(2000000, nanos / 1000L * 65536 / Math.max(8192, bytes));
        int old = readMicros;
        readMicros = old == 0 ? sample : (7 * old + sample) / 8;
        previewRate.sample(bytes, started);
    }

    private volatile Session session;
    private ChannelSftp channel;
    private volatile jcifs.CIFSContext smb;
    volatile WebDav dav;
    private final List<Endpoint> endpoints;
    private volatile Endpoint endpoint;
    static final int OPEN_CONNECT_MS = 3000;
    static final int OPEN_RESPONSE_MS = 5000;
    private volatile boolean openingAlbum;
    private boolean backup;
    private volatile boolean closed;
    private final boolean literal;
    private String account;

    // 只有协议、地址、虚拟根和账号都一致，才允许目标会话直接操作源路径。
    boolean sameAccount(Server other) {
        return other != null && endpoint.equals(other.endpoint) && literal == other.literal
                && sftp() == other.sftp() && account != null && account.equals(other.account);
    }

    boolean sameVolume(Media item, String directory) {
        if (dav != null || sftp()) return true;
        int end = item.path.indexOf('/', 1);
        return end > 1 && directory.startsWith(item.path.substring(0, end + 1));
    }

    Server(List<Endpoint> endpoints, boolean literal) {
        this.literal = literal;
        this.endpoints = endpoints;
        endpoint = endpoints.get(0);
    }

    String host() { return endpoint.host(); }

    Session sshSession(JSch client, String user) throws JSchException {
        return client.getSession(user, endpoint.host(), endpoint.port());
    }

    SmbFile smbFile(String path) throws IOException {
        return new SmbFile("smb://" + endpoint.address(false) + path, smb);
    }

    void connect(Gallery g, boolean ssh, String user, NetworkLogin login) throws Exception {
        if (endpoints.size() > 1) endpoint = g.net.routes.preferred(endpoints);
        open(g, g.getFilesDir(), ssh, user, login);
    }

    // SMB 和 WebDAV 直到首次列目录才真正访问服务器。成功后不再更换本会话的地址。
    List<Entry> openAlbum(Gallery g, boolean ssh, String user, NetworkLogin login, String root)
            throws Exception {
        return openRoot(g, g, ssh, user, login, root);
    }

    // 后台共用选址和故障切换逻辑，仍只接受已信任的主机，不弹出认证界面。
    List<Entry> openBackup(Context context, boolean ssh, String user, NetworkLogin login, String root)
            throws Exception {
        backup = true;
        return openRoot(context, null, ssh, user, login, root);
    }

    private List<Entry> openRoot(Context context, Gallery g, boolean ssh, String user,
            NetworkLogin login, String root) throws Exception {
        openingAlbum = endpoints.size() > 1;
        try {
            var routes = AddressRoutes.shared(context);
            endpoint = routes.preferred(endpoints);
            return tryAddresses(routes, context.getFilesDir(), g, ssh, user, login, root);
        } finally {
            // 只在首次连接和读取根目录时缩短等待，后续浏览与传输沿用正常超时。
            openingAlbum = false;
        }
    }

    private List<Entry> tryAddresses(AddressRoutes routes, File files, Gallery g, boolean ssh,
            String user, NetworkLogin login, String root)
            throws Exception {
        try {
            open(g, files, ssh, user, login);
            return readRoot(routes, root);
        } catch (Exception first) {
            if (closed || endpoints.size() == 1 || !AddressRoutes.unreachable(first)) throw first;
            var alternatives = routes.alternatives(endpoints, endpoint);
            Exception last = first;
            for (int i = 0; i < alternatives.size(); i++) {
                var next = alternatives.candidate(i);
                if (next == null) continue;
                if (closed || Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                disconnect();
                endpoint = next;
                try {
                    open(g, files, ssh, user, login);
                    return readRoot(routes, root);
                } catch (Exception failure) {
                    if (!AddressRoutes.unreachable(failure)) throw failure;
                    last = failure;
                }
            }
            throw last;
        }
    }

    private List<Entry> readRoot(AddressRoutes routes, String root) throws Exception {
        if (closed) throw new InterruptedIOException();
        var entries = list(root);
        if (!closed) routes.remember(endpoints, endpoint);
        return entries;
    }

    private void open(Gallery g, File files, boolean ssh, String user, NetworkLogin login) throws Exception {
        if (closed || Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        if (login.identity != null && (!ssh || endpoint.base() != null))
            throw new IOException("私钥仅用于 SFTP");
        account = user;
        String password = login.password;
        if (endpoint.base() != null) {
            dav = new WebDav(endpoint.base(), user, password);
        } else if (ssh) {
            JSch client = new JSch();
            File hosts = new File(files, "known_hosts");
            hosts.createNewFile();
            client.setKnownHosts(hosts.getPath());
            session = sshSession(client, user);
            session.setConfig("StrictHostKeyChecking", g == null ? "yes" : "ask");
            if (login.identity == null) {
                session.setConfig("PreferredAuthentications", "password");
                session.setPassword(password);
            } else {
                session.setConfig("PreferredAuthentications", "publickey");
            }
            session.setUserInfo(
                    new UserInfo() {
                        public String getPassword() {
                            return null;
                        }

                        public String getPassphrase() {
                            return null;
                        }

                        public boolean promptPassword(String s) {
                            return false;
                        }

                        public boolean promptPassphrase(String s) {
                            return false;
                        }

                        public void showMessage(String s) {}

                        public boolean promptYesNo(String s) {
                            if (g == null) return false;
                            CompletableFuture<Boolean> reply = new CompletableFuture<>();
                            g.runOnUiThread(
                                    () -> {
                                        if (g.isDestroyed()
                                                || (g.net.server != Server.this && g.net.uploadServer != Server.this
                                                        && !g.generating.owns(Server.this))
                                                || reply.isDone()) {
                                            reply.complete(false);
                                            return;
                                        }
                                        var fingerprint = g.label(s, 16, false);
                                        fingerprint.setTextIsSelectable(true);
                                        g.prompt(
                                                tr(R.string.ui_confirm_server_fingerprint),
                                                fingerprint,
                                                tr(R.string.ui_trust),
                                                () -> {
                                                    reply.complete(true);
                                                    return true;
                                                },
                                                () -> reply.complete(false));
                                    });
                            try {
                                return reply.get(60, TimeUnit.SECONDS);
                            } catch (Exception e) {
                                reply.complete(false);
                                return false;
                            }
                        }
                    });
            try {
                if (login.identity != null) login.identity.install(client, password);
                session.connect(openingAlbum ? OPEN_CONNECT_MS : 12000);
                // 空闲连接允许保活，网络中断后不让目录请求一直占用共享通道。
                session.setServerAliveCountMax(2);
                session.setServerAliveInterval(15000);
            } finally {
                if (login.identity != null) client.removeAllIdentity();
            }
            channel = (ChannelSftp) session.openChannel("sftp");
            channel.connect(openingAlbum ? OPEN_RESPONSE_MS : 12000);
        } else {
            Properties p = new Properties();
            // 直接发送 SMB2 协商，避免只接受 SMB2/3 的共享拒绝旧式多协议报头。
            p.setProperty("jcifs.smb.client.useSMB2Negotiation", "true");
            p.setProperty("jcifs.smb.client.ignoreCopyToException", "false");
            p.setProperty("jcifs.smb.client.minVersion", "SMB202");
            p.setProperty("jcifs.smb.client.maxVersion", "SMB311");
            p.setProperty("jcifs.smb.client.disablePlainTextPasswords", "true");
            p.setProperty("jcifs.smb.client.connTimeout", "12000");
            p.setProperty("jcifs.smb.client.responseTimeout", "20000");
            // jcifs 按请求读取超时，同一会话完成首屏加载后即可恢复原配置。
            jcifs.Configuration config = new PropertyConfiguration(p);
            if (openingAlbum) config = new jcifs.config.DelegatingConfiguration(config) {
                @Override public int getConnTimeout() {
                    return openingAlbum ? OPEN_CONNECT_MS : super.getConnTimeout();
                }

                @Override public int getResponseTimeout() {
                    return openingAlbum ? OPEN_RESPONSE_MS : super.getResponseTimeout();
                }
            };
            // 空账号和空密码表示匿名共享，不在认证失败后降级为匿名访问。
            var context = new BaseContext(config);
            smb = user.isEmpty() && password.isEmpty() ? context.withAnonymousCredentials()
                    : context.withCredentials(SmbLogin.credentials(user, password, literal));
        }
    }

    boolean sftp() { return channel != null; }

    boolean canDescend(String name) {
        if (!backup && VaultBackup.FOLDER.equalsIgnoreCase(name)) return false;
        if (name.isEmpty() || name.contains("\\") || name.contains("/") || name.startsWith("."))
            return false;
        return dav != null || sftp() || (!name.contains("#") && !name.contains("%") && !name.contains("?"));
    }

    // 单个 SFTP 通道有共享游标。SMB 和 WebDAV 的独立目录请求可并行。
    boolean parallelDirectories() {
        return channel == null;
    }

    List<Entry> list(String path) throws Exception {
        if (channel == null) return readEntries(path);
        synchronized (this) {
            return readEntries(path);
        }
    }

    private List<Entry> readEntries(String path) throws Exception {
        if (dav != null) return dav.list(path, openingAlbum, backup);
        ArrayList<Entry> result = new ArrayList<>();
        if (channel != null) {
            for (ChannelSftp.LsEntry item : channel.ls(SftpFiles.literal(path))) {
                var attr = item.getAttrs();
                if (attr.isLink()) continue;
                result.add(
                        new Entry(
                                item.getFilename(),
                                attr.isDir(),
                                Integer.toUnsignedLong(attr.getMTime()) * 1000L,
                                backup && !attr.isDir() && (attr.getFlags() & com.jcraft.jsch.SftpATTRS.SSH_FILEXFER_ATTR_SIZE) == 0
                                        ? -1 : attr.getSize()));
            }
        } else if ("/".equals(path)) {
            return SmbShares.list(endpoint, smb);
        } else
            try (SmbFile dir = smbFile(path)) {
                readDirectory(dir, result);
            }
        result.removeIf(
                e -> e.name.startsWith(".") || e.name.contains("/") || (!sftp() && e.name.endsWith("$")));
        return result;
    }

    static void readDirectory(SmbFile dir, List<Entry> result) throws IOException {
        for (SmbFile f : dir.listFiles())
            try (f) {
                // SMB 重解析点可能指向祖先目录或其他共享。
                if ((f.getAttributes() & 0x400) != 0) continue;
                boolean folder = f.isDirectory();
                result.add(
                        new Entry(
                                f.getName().replaceFirst("/$", ""),
                                folder,
                                f.lastModified(),
                                folder ? 0 : f.length()));
            }
    }

    // 先核对相册根路径，再检查每一级子目录，防止扫描后被替换成链接。
    synchronized void checkPath(Media item, String root) throws Exception {
        String directory = item.path;
        if (!root.endsWith("/") || !directory.startsWith(root)) throw new RemoteActions.Changed();
        String name = item.name;
        if (!directory.startsWith("/")
                || !directory.endsWith("/")
                || !(directory + name).equals(item.remote)
                || name.isEmpty()
                || item.remote.contains("/../")
                || item.remote.contains("/./")
                || name.equals("..")
                || name.equals(".")
                || name.contains("/")
                || item.remote.contains("\\")
                || (dav == null && !sftp() && (item.remote.contains("*")
                        || item.remote.contains("?") || item.remote.contains("#")))) throw new RemoteActions.Changed();
        checkDirectory(directory, root);
    }

    void checkDirectory(String directory, String root) throws Exception {
        if (!root.startsWith("/") || !root.endsWith("/") || !directory.startsWith(root)
                || !directory.endsWith("/") || directory.contains("/../") || directory.contains("/./")
                || directory.contains("\\") || directory.contains("//")) throw new RemoteActions.Changed();
        if (dav != null) return;
        String parent = root;
        if (!root.equals(directory)) {
            for (String segment : directory.substring(root.length()).split("/")) {
                if (!canDescend(segment)) throw new RemoteActions.Changed();
                parent += segment;
                if (channel != null) {
                    var attrs = channel.lstat(SftpFiles.literal(parent));
                    if (attrs.isLink() || !attrs.isDir()) throw new RemoteActions.Changed();
                } else {
                    try (var folder = smbFile(parent + "/")) {
                        if (!folder.isDirectory() || (folder.getAttributes() & 0x400) != 0)
                            throw new RemoteActions.Changed();
                    }
                }
                parent += "/";
            }
        }
        if (channel == null && directory.equals("/")) throw new RemoteActions.Changed();
    }

    // 刷新时只复查已有预览的少量文件，单项读取失败不丢弃整目录。
    synchronized byte[] changedHeader(Media item) {
        try {
            byte[] header = SftpFiles.header(channel, item);
            return Arrays.equals(header, item.sftpHeader) ? null : header;
        } catch (Exception unreadable) {
            return null;
        }
    }

    // 使用文件属性和已有的文件头样本识别替换，不为删除操作重新下载整个文件。
    private void checkSftp(Media item, ChannelSftp channel) throws Exception {
        checkAttributes(item, channel);
        if (item.sftpHeader != null) {
            if (!Arrays.equals(SftpFiles.header(channel, item), item.sftpHeader))
                throw new RemoteActions.Changed();
        } else return;
        checkAttributes(item, channel);
    }

    private void checkAttributes(Media item, ChannelSftp channel) throws Exception {
        var stat = channel.lstat(SftpFiles.literal(item.remote));
        if (!stat.isReg() || stat.getSize() != item.size
                || Integer.toUnsignedLong(stat.getMTime()) * 1000L != item.time) throw new RemoteActions.Changed();
    }

    private static void checkSmb(SmbFile file, Media item) throws IOException {
        if ((file.getAttributes() & jcifs.SmbConstants.ATTR_READONLY) != 0)
            throw new SmbException(NtStatus.NT_STATUS_ACCESS_DENIED, false);
        if (!file.isFile() || (file.getAttributes() & 0x400) != 0
                || file.length() != item.size || file.lastModified() != item.time)
            throw new RemoteActions.Changed();
    }

    // 浏览校验不占用相册会话锁，也不能在翻页时断开目录扫描和传输共用的连接。
    void checkVersion(Media item, ReadCancellation signal) throws Exception {
        if (signal.getAsBoolean()) throw new InterruptedIOException();
        if (item.removed || item.size <= 0 || (item.time <= 0 && !WebDav.strong(item.remoteTag)))
            throw new RemoteActions.Changed();
        var web = dav;
        if (web != null) {
            verifyEntry(item, web.fileEntry(item.path + item.name, item.size, signal));
        } else if (sftp()) {
            var probe = (ChannelSftp) session.openChannel("sftp");
            signal.opened(probe);
            try {
                if (signal.getAsBoolean()) throw new InterruptedIOException();
                probe.connect(12000);
                if (signal.getAsBoolean()) throw new InterruptedIOException();
                checkSftp(item, probe);
            } finally {
                signal.released();
                probe.disconnect();
            }
        } else {
            signal.checkMetadata(() -> {
                try (var file = smbFile(item.path + item.name)) {
                    if (!file.isFile() || (file.getAttributes() & 0x400) != 0
                            || file.length() != item.size || file.lastModified() != item.time
                            || item.remoteTag != null) throw new RemoteActions.Changed();
                }
                return null;
            });
        }
        if (signal.getAsBoolean()) throw new InterruptedIOException();
    }

    synchronized void checkVersion(Media item) throws Exception {
        if (item.removed || item.size <= 0 || (item.time <= 0 && !WebDav.strong(item.remoteTag)))
            throw new RemoteActions.Changed();
        if (channel != null) {
            checkSftp(item, channel);
            return;
        }
        verifyEntry(item, fileEntry(item.path, item.name, item.size));
    }

    private static void verifyEntry(Media item, Entry entry) throws RemoteActions.Changed {
        if (entry.time() != item.time || !Objects.equals(entry.tag(), item.remoteTag))
            throw new RemoteActions.Changed();
    }

    // 临时文件和改名后的备份需要重新取得版本号，避免依赖改名前的时间或 ETag。
    synchronized Entry fileEntry(String directory, String name, long size) throws Exception {
        String path = directory + name;
        if (dav != null) return dav.fileEntry(path, size);
        if (channel != null) {
            var stat = channel.lstat(SftpFiles.literal(path));
            if (!stat.isReg() || stat.getSize() != size) throw new RemoteActions.Changed();
            return new Entry(name, false, Integer.toUnsignedLong(stat.getMTime()) * 1000L, size);
        }
        try (var file = smbFile(path)) {
            if (!file.isFile() || (file.getAttributes() & 0x400) != 0 || file.length() != size)
                throw new RemoteActions.Changed();
            return new Entry(name, false, file.lastModified(), size);
        }
    }

    void deleteFile(Media item, String root) throws Exception {
        deleteFile(item, root, false, false);
    }

    synchronized void deleteFile(Media item, String root, boolean afterMove, boolean encrypted) throws Exception {
        checkPath(item, root);
        if ((afterMove || encrypted) && dav == null && item.time <= 0) throw new RemoteActions.Changed();
        if (dav != null) dav.delete(item, afterMove || encrypted);
        else if (channel != null) {
            // 普通移动不再下载原件，仍核对文件类型、大小和修改时间。
            if (afterMove) checkAttributes(item, channel);
            else checkSftp(item, channel);
            channel.rm(SftpFiles.literal(item.remote));
        } else {
            try (var file = smbFile(item.remote)) {
                checkSmb(file, item);
                file.delete();
            }
        }
    }

    // 目标只接受单个文件名，不允许借重命名跨目录移动文件。
    synchronized Entry renameFile(Media item, String root, String name) throws Exception {
        checkPath(item, root);
        if (!canDescend(name) || (!sftp() && name.endsWith("$")) || (dav == null && !sftp() && name.contains("#"))
                || (dav == null && channel == null && (item.remote.contains("%")
                        || name.contains(":") || name.contains("*") || name.endsWith("."))))
            throw new IllegalArgumentException();
        String target = item.path + name;
        if (dav != null) return dav.rename(item, target);
        if (channel != null) {
            checkSftp(item, channel);
            renameSftp(item.remote, target);
        } else {
            try (var source = smbFile(item.remote); var dest = smbFile(target)) {
                checkSmb(source, item);
                if (dest.exists()) throw new java.nio.file.FileAlreadyExistsException(target);
                source.renameTo(dest, false);
            }
        }
        return new Entry(name, false, item.time, item.size);
    }

    private void renameSftp(String source, String target) throws Exception {
        try {
            channel.lstat(SftpFiles.literal(target));
            throw new java.nio.file.FileAlreadyExistsException(target);
        } catch (SftpException error) {
            if (error.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw error;
        }
        SftpFiles.rename(channel, source, target);
    }

    // 只改最后一级名称。共享根、符号链接和相册根本身不能作为改名对象。
    synchronized String renameFolder(String root, String path, String name) throws Exception {
        if (path.equals(root) || !path.startsWith(root) || !path.endsWith("/")
                || !canDescend(name) || (!sftp() && name.endsWith("$"))) throw new IllegalArgumentException();
        int split = path.lastIndexOf('/', path.length() - 2) + 1;
        String parent = path.substring(0, split);
        String target = parent + name + "/";
        if (dav == null && !sftp() && (path.contains("*") || path.contains("?") || path.contains("#")
                || name.contains("#") || name.contains("*")
                || parent.equals("/") || path.contains("%") || path.contains(":")
                        || name.contains(":") || name.endsWith("."))) throw new IllegalArgumentException();
        checkDirectory(path, root);
        if (dav != null) dav.renameFolder(parent, path, target);
        else if (channel != null) {
            renameSftp(path.substring(0, path.length() - 1), parent + name);
        } else {
            try (var source = smbFile(path); var dest = smbFile(target)) {
                if (dest.exists()) throw new java.nio.file.FileAlreadyExistsException(target);
                source.renameTo(dest, false);
            }
        }
        return target;
    }

    boolean validFolderName(String name) {
        if (!canDescend(name) || name.chars().anyMatch(Character::isISOControl)) return false;
        return dav != null || sftp() || (!name.endsWith("$") && !name.endsWith(".")
                && !name.contains(":") && !name.contains("*") && !name.contains("|")
                && !name.contains("<") && !name.contains(">") && !name.contains("\""));
    }

    // 仅在已选父目录下创建一级，不递归创建，也不复用同名目录。
    synchronized void createFolder(String parent, String name) throws Exception {
        if (!validFolderName(name)) throw new IllegalArgumentException();
        checkDirectory(parent, parent);
        String path = parent + name;
        if (dav != null) dav.createFolder(path + "/");
        else if (channel != null) channel.mkdir(path);
        else try (var folder = smbFile(path + "/")) {
            folder.mkdir();
        }
    }

    ServerUpload uploader(String directory) throws IOException {
        return new ServerUpload(this, channel, directory);
    }

    RemoteSource source(String path, long length, BooleanSupplier cancelled) {
        return new RemoteSource(this, session, path, length, cancelled);
    }

    void discard(Media item) {
        VideoRanges ranges;
        synchronized (recent) {
            ranges = recent.remove(item.contentKey());
        }
        // 网络句柄关闭可能阻塞，不占用播放器读取缓存的锁。
        if (ranges != null) {
            var idle = videoHandle.take(ranges);
            if (idle != null) idle.close();
        }
    }

    void releaseBuffers() {
        synchronized (recent) {
            for (var blocks : recent.values()) blocks.trim(true);
            recent.clear();
        }
    }

    // 仅用于独立的后台扫描连接。普通浏览不会中断共享会话。
    void cancelListing() {
        if (dav != null) dav.close();
        if (session != null) session.disconnect();
    }

    // 浏览抢占时禁止备份继续尝试备用地址。
    void abortBackup() {
        closed = true;
        abortTransfer();
    }

    // 只用于独占连接，关闭传输不占用主线程。
    void abortTransfer() {
        ReadCancellation.closeAsync(() -> {
            cancelListing();
            try {
                if (smb != null) smb.getTransportPool().close();
            } catch (IOException ignored) {
                // 任务退出时仍会释放上下文。
            }
        });
    }

    public void close() {
        closed = true;
        videoHandle.close();
        releaseBuffers();
        disconnect();
    }

    private void disconnect() {
        if (dav != null) dav.close();
        if (session != null) session.disconnect();
        try {
            if (smb != null) smb.close();
        } catch (Exception ignored) {
        }
    }
}
