package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;

import android.util.Xml;
import org.xmlpull.v1.XmlPullParser;
import okhttp3.*;
import okio.BufferedSink;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 每次连接独立管理认证和取消，不向重定向地址转发凭据。 */
final class WebDav {
    private final OkHttpClient client = new OkHttpClient.Builder()
            .followRedirects(false).retryOnConnectionFailure(false)
            .readTimeout(25, TimeUnit.SECONDS).build();
    // 只有只读请求可以在连接失效后自动重试，避免重复执行写入或删除。
    private final OkHttpClient reader = client.newBuilder().retryOnConnectionFailure(true).build();
    private final HttpUrl base;
    private final String auth;
    private volatile boolean closed;

    WebDav(HttpUrl base, String user, String password) {
        this.base = base;
        auth = user.isEmpty() ? null : Credentials.basic(user, password, StandardCharsets.UTF_8);
    }

    static final class Failure extends IOException {
        final int status;

        Failure(int code) {
            super(switch (code) {
                case 401 -> tr(R.string.ui_check_webdav_username_and_password);
                case 408, 504 -> tr(R.string.ui_webdav_connection_timed_out);
                case 409 -> tr(R.string.ui_destination_missing_or_conflicting);
                case 412 -> tr(R.string.ui_file_changed_refresh_the_album);
                case 416 -> tr(R.string.ui_file_size_changed_refresh_the_album);
                case 423 -> tr(R.string.ui_server_file_locked);
                case 507 -> tr(R.string.ui_server_storage_full);
                case 403 -> tr(R.string.ui_no_access);
                case 404, 405 -> tr(R.string.ui_check_the_webdav_folder_address);
                case 301, 302, 307, 308 -> tr(R.string.ui_enter_the_full_redirect_address);
                default -> tr(R.string.ui_webdav_request_failed, code);
            });
            status = code;
        }
    }

    private HttpUrl url(String path) throws IOException {
        if (!path.startsWith("/") || path.contains("\\")
                || Arrays.asList(path.split("/")).contains("..")) throw new IOException();
        return path.equals("/") ? base : base.newBuilder().addPathSegments(path.substring(1)).build();
    }

    private Request.Builder request(String path) throws IOException {
        var builder = new Request.Builder().url(url(path)).header("Accept-Encoding", "identity");
        if (auth != null) builder.header("Authorization", auth);
        return builder;
    }

    private Response send(Request.Builder builder) throws IOException {
        return send(builder, null);
    }

    private Response send(Request.Builder builder, ReadCancellation signal) throws IOException {
        return send(builder, signal, false);
    }

    private Response send(Request.Builder builder, ReadCancellation signal, boolean openingAlbum) throws IOException {
        if (closed) throw new InterruptedIOException();
        var request = builder.build();
        boolean read = request.method().equals("PROPFIND") || request.method().equals("HEAD")
                || request.method().equals("GET");
        // 首次列目录由相册负责切换地址，避免客户端在同一地址重复等待。
        var transport = openingAlbum ? client.newBuilder()
                .connectTimeout(Server.OPEN_CONNECT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(Server.OPEN_RESPONSE_MS, TimeUnit.MILLISECONDS)
                .build() : (read ? reader : client);
        var call = transport.newCall(request);
        if (signal != null) signal.opened(call);
        return call.execute();
    }

    private static final RequestBody PROPERTIES = RequestBody.create(
            "<propfind xmlns='DAV:'><prop><resourcetype/><getcontentlength/>"
                    + "<getlastmodified/><getetag/></prop></propfind>",
            MediaType.get("application/xml; charset=utf-8"));

    private record Resource(Server.Entry entry, String tag) {}

    List<Server.Entry> list(String path, boolean openingAlbum, boolean backup) throws Exception {
        var entries = new ArrayList<Server.Entry>();
        for (var resource : properties(path, true, null, openingAlbum, backup)) entries.add(resource.entry);
        return entries;
    }

    // 只取目录本身的响应，允许仅有写权限的目标继续按原有流程上传。
    void probeFolder(String path) throws Exception {
        try (var response = send(request(path).header("Depth", "0")
                .method("PROPFIND", PROPERTIES), null, true)) {
            int code = response.code();
            if (code != 207 && code != 403 && code != 405) throw new Failure(code);
        }
    }

    private List<Resource> properties(String path, boolean children, ReadCancellation signal,
            boolean openingAlbum, boolean backup) throws Exception {
        var target = url(path);
        var result = new ArrayList<Resource>();
        try (var response = send(request(path).header("Depth", children ? "1" : "0")
                .method("PROPFIND", PROPERTIES), signal, openingAlbum)) {
            if (response.code() != 207) throw new Failure(response.code());
            var parser = Xml.newPullParser();
            parser.setInput(response.body().byteStream(), null);
            boolean received = false;
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.getEventType() != XmlPullParser.START_TAG
                        || !DavProperties.dav(parser) || !"response".equals(parser.getName())) continue;
                received = true;
                var resource = parse(parser, target, children, backup);
                if (resource != null) result.add(resource);
            }
            if (backup && !received) throw new IOException("服务器未返回目录状态");
        }
        // 备份保留未知长度的目录项，避免误判为缺失文件，也不为每一项追加 HEAD。
        if (backup) return result;
        // 普通目录没有缺失项。只在确实需要补查时才安排请求。
        int pending = -1;
        boolean parallel = false;
        boolean checked = false;
        boolean missing = false;
        for (int i = 0; i < result.size(); i++) {
            var entry = result.get(i).entry;
            if (entry.size() >= 0) continue;
            missing = true;
            if (children && entry.mime() == null) {
                result.set(i, null);
                continue;
            }
            if (!checked) {
                long start = System.nanoTime();
                Resource first = supplement(children ? path + entry.name() : path, entry, signal);
                result.set(i, first);
                parallel = children && signal == null && first != null && System.nanoTime() - start >= 20_000_000L;
                checked = true;
            } else if (!parallel) {
                result.set(i, supplement(children ? path + entry.name() : path, entry, signal));
            } else if (pending < 0) {
                pending = i;
            } else {
                parallel = supplementPair(path, result, pending, i);
                pending = -1;
            }
        }
        if (pending >= 0) {
            var entry = result.get(pending).entry;
            result.set(pending, supplement(path + entry.name(), entry, signal));
        }
        if (missing) result.removeIf(Objects::isNull);
        return result;
    }

    // 只给慢目录增加一路补查。目录线程退出等待时，同时撤销排队任务和已发出的请求。
    private boolean supplementPair(String path, ArrayList<Resource> result, int a, int b) throws Exception {
        var left = result.get(a).entry;
        var right = result.get(b).entry;
        var signal = new ReadCancellation(() -> closed);
        var task = new java.util.concurrent.FutureTask<>(() -> supplement(path + left.name(), left, signal, true));
        client.dispatcher().executorService().execute(task);
        Resource first;
        Resource second;
        try {
            second = supplement(path + right.name(), right, null, true);
            first = task.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        } finally {
            if (task.cancel(true)) signal.abort();
        }
        // 只有临时故障才串行补查一次，权限、路径和方法错误沿用原有过滤规则。
        boolean retryLeft = first != null && first.entry.size() < 0;
        boolean retryRight = second != null && second.entry.size() < 0;
        result.set(a, retryLeft ? supplement(path + left.name(), left, null) : first);
        result.set(b, retryRight ? supplement(path + right.name(), right, null) : second);
        return !retryLeft && !retryRight && first != null && second != null;
    }

    private Resource supplement(String path, Server.Entry entry, ReadCancellation signal) throws IOException {
        return supplement(path, entry, signal, false);
    }

    private Resource supplement(String path, Server.Entry entry, ReadCancellation signal, boolean parallel)
            throws IOException {
        if (closed || Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        try (var head = send(request(path).head(), signal)) {
            long size = DavProperties.length(head.header("Content-Length"));
            if (head.code() == 200 && size >= 0)
                return new Resource(new Server.Entry(entry.name(), false, entry.time(), size, entry.tag()), entry.tag());
            // 保留未知长度作为串行回退标记，不交给相册。
            if (parallel && head.code() == 503 && head.header("Retry-After") == null)
                return new Resource(entry, entry.tag());
        } catch (IOException failure) {
            if (closed || Thread.currentThread().isInterrupted()) throw failure;
            if (parallel) return new Resource(entry, entry.tag());
        }
        return null;
    }

    // 只采纳当前目录的直接子项。所有请求都从原连接地址重建，绝不直接访问返回的链接。
    private Resource parse(XmlPullParser xml, HttpUrl target, boolean children, boolean backup) throws Exception {
        var props = DavProperties.read(xml, backup);
        if (props == null) return null;
        String href = props.href;
        var link = href == null ? null : target.resolve(href);
        if (link == null) {
            if (backup) throw new IOException("目录响应缺少有效路径");
            return null;
        }
        var parts = link.pathSegments();
        int count = parts.size();
        if (parts.get(count - 1).isEmpty()) count--;
        var expected = target.pathSegments();
        if (backup && children && count == expected.size() - 1
                && parts.subList(0, count).equals(expected.subList(0, count))) {
            if (!props.accepted) throw new IOException("无法确认目录状态");
            return null;
        }
        if (backup && children && (count != expected.size()
                || !parts.subList(0, count - 1).equals(expected.subList(0, count - 1))))
            throw new IOException("目录响应范围不一致");
        if (count == 0 || count != expected.size()) return null;
        int prefix = children ? count - 1 : count;
        for (int i = 0; i < prefix; i++)
            if (!parts.get(i).equals(expected.get(i))) return null;
        String name = parts.get(count - 1);
        if (name.isEmpty() || name.contains("/") || name.contains("\\")
                || (children && !(backup && name.startsWith(".spicture-")) && name.startsWith("."))) return null;
        return new Resource(new Server.Entry(name, props.folder, props.time,
                props.folder ? 0 : props.size, props.tag), props.tag);
    }

    InputStream read(String path, long position, long length, ReadCancellation signal) throws IOException {
        return read(path, position, length, signal, null);
    }

    InputStream read(String path, long position, long length, ReadCancellation signal, String tag)
            throws IOException {
        return read(path, position, length, signal, tag, -1);
    }

    // 请求区间为 [position, endExclusive)。原件传输和视频预读均需核对分段版本。
    InputStream read(String path, long position, long length, ReadCancellation signal, String tag, long endExclusive)
            throws IOException {
        var builder = request(path);
        if (tag != null) builder.header("If-Match", tag);
        if (endExclusive > 0) builder.header("Range", "bytes=" + position + "-" + (endExclusive - 1));
        else if (position > 0) builder.header("Range", "bytes=" + position + "-");
        if (closed) throw new InterruptedIOException();
        var call = reader.newCall(builder.build());
        if (signal != null) signal.opened(call);
        var response = call.execute();
        try {
            // 续传绝不能把完整的 200 响应或其他版本拼到已经写入的内容后面。
            if (tag != null) {
                String actual = response.header("ETag");
                if ((position > 0 && response.code() == 200) || response.code() == 412
                        || (actual != null && !tag.equals(actual))) throw new RemoteActions.Changed();
            }
            var stream = response.body().byteStream();
            if (response.code() == 200) {
                long size = response.body().contentLength();
                if (size >= 0 && size != length) throw new IOException("文件长度已变化");
                if (position == 0) return stream;
                // 不支持 Range 的服务器仅允许小幅前跳，避免拖动视频时重新下载整个文件。
                if (position > 1048576) throw new IOException("服务器不支持远距离跳转");
                long left = position;
                while (left > 0) {
                    long skipped = stream.skip(left);
                    if (skipped <= 0) throw new EOFException();
                    left -= skipped;
                }
                return stream;
            }
            if (response.code() != 206) throw new Failure(response.code());
            if (endExclusive > 0 && !Objects.equals(tag, response.header("ETag")))
                throw new IOException("无法确认分段版本");
            var range = RANGE.matcher(response.header("Content-Range", "").trim());
            if (!range.matches() || DavProperties.length(range.group(1)) != position
                    || DavProperties.length(range.group(3)) != length)
                throw new IOException("服务器返回的文件范围不符");
            long end = DavProperties.length(range.group(2));
            long count = response.body().contentLength();
            if (end < position || end >= length || (count >= 0 && count != end - position + 1))
                throw new IOException("服务器返回的分段长度不符");
            return new DavSegment(stream, end - position + 1);
        } catch (IOException failure) {
            response.close();
            throw failure;
        }
    }

    private static final java.util.regex.Pattern RANGE =
            java.util.regex.Pattern.compile("(?i)bytes +([0-9]+)-([0-9]+)/([0-9]+)");

    // 只查询目标文件。权限不足、响应缺项都不能当成文件不存在。
    Server.Entry backupEntry(String path) throws Exception {
        try {
            var entries = properties(path, false, null, false, false);
            if (entries.size() != 1) throw new IOException();
            return entries.get(0).entry;
        } catch (Failure error) {
            if (error.status == 404) return null;
            throw error;
        }
    }

    private Resource stat(String path, long size) throws Exception {
        return stat(path, size, null);
    }

    private Resource stat(String path, long size, ReadCancellation signal) throws Exception {
        var entries = properties(path, false, signal, false, false);
        if (entries.size() != 1 || entries.get(0).entry.directory()
                || entries.get(0).entry.size() != size) throw new RemoteActions.Changed();
        return entries.get(0);
    }

    Server.Entry fileEntry(String path, long size, ReadCancellation signal) throws Exception {
        try {
            return stat(path, size, signal).entry;
        } finally {
            signal.released();
        }
    }

    Server.Entry fileEntry(String path, long size) throws Exception {
        return stat(path, size).entry;
    }

    static boolean strong(String tag) {
        return tag != null && tag.length() >= 2 && tag.startsWith("\"")
                && tag.endsWith("\"") && tag.indexOf('"', 1) == tag.length() - 1;
    }

    private static String date(long time) {
        return DateTimeFormatter.RFC_1123_DATE_TIME.format(
                java.time.Instant.ofEpochMilli(time).atZone(java.time.ZoneOffset.UTC));
    }

    // 不覆盖已有资源。只有确认冲突来自目标重名才换名重试。
    boolean transfer(Media item, String directory, boolean move, TransferBytes bytes) throws Exception {
        for (int i = 0; i < 10000; i++) {
            bytes.check();
            String path = directory + ServerUpload.candidate(item.name, i);
            if (path.equals(item.remote)) continue;
            var operation = request(item.remote).header("Destination", url(path).toString())
                    .header("Overwrite", "F").method(move ? "MOVE" : "COPY", null);
            if (strong(item.remoteTag)) operation.header("If-Match", item.remoteTag);
            else if (item.time > 0) operation.header("If-Unmodified-Since", date(item.time));
            else return false;
            try (var response = send(operation)) {
                int code = response.code();
                if (code == 405 || code == 501) return false;
                if (code == 201 || code == 204) return true;
                if (code != 412) throw new Failure(code);
            }
            var current = stat(item.remote, item.size);
            if (current.entry.time() != item.time || !Objects.equals(current.tag, item.remoteTag))
                throw new RemoteActions.Changed();
            try (var head = send(request(path).head())) {
                if (!head.isSuccessful()) throw new RemoteActions.Changed();
            }
        }
        throw new IOException("同名文件过多");
    }

    void delete(Media item, boolean afterMove) throws Exception {
        var current = stat(item.remote, item.size);
        if (current.entry.time() != item.time || !Objects.equals(current.tag, item.remoteTag))
            throw new RemoteActions.Changed();
        var delete = request(item.remote).delete();
        if (strong(current.tag)) {
            delete.header("If-Match", current.tag);
        } else if (afterMove) {
            // 与改名一样，缺少强版本标识时使用修改时间作为请求条件。
            if (item.time <= 0) throw new MissingVersion();
            delete.header("If-Unmodified-Since", date(item.time));
        } else {
            // 弱标识不能用于 If-Match。核对完整副本后再使用 GET 返回的版本条件。
            if (item.transferredDigest == null) throw new MissingVersion();
            try (var response = send(request(item.remote).get())) {
                if (response.code() != 200) throw new Failure(response.code());
                String tag = response.header("ETag");
                if (strong(tag)) delete.header("If-Match", tag);
                else if (item.time > 0 && DavProperties.date(response.header("Last-Modified")) == item.time)
                    delete.header("If-Unmodified-Since", date(item.time));
                else throw new MissingVersion();
                TransferBytes.verifySource(item, response.body().byteStream());
            }
        }
        try (var response = send(delete)) {
            if (response.code() == 412) throw new RemoteActions.Changed();
            if (response.code() != 204 && response.code() != 200) throw new Failure(response.code());
        }
    }

    static final class MissingVersion extends IOException {}

    // MOVE 的 412 也可能表示源文件版本已失效，只有确认目标存在才提示重名。
    private void conflict(String target) throws Exception {
        try (var head = send(request(target).head())) {
            if (head.code() == 200) throw new java.nio.file.FileAlreadyExistsException(target);
        }
        throw new RemoteActions.Changed();
    }

    // MOVE 由服务器在原目录执行，覆盖保护与源文件版本检查分别生效。
    Server.Entry rename(Media item, String target) throws Exception {
        var current = stat(item.remote, item.size);
        if (current.entry.time() != item.time || !Objects.equals(item.remoteTag, current.tag))
            throw new RemoteActions.Changed();
        var move = request(item.remote).header("Destination", url(target).toString())
                .header("Overwrite", "F").method("MOVE", null);
        if (strong(current.tag))
            move.header("If-Match", current.tag);
        else if (item.time > 0)
            move.header("If-Unmodified-Since", date(item.time));
        else throw new RemoteActions.Changed();
        try (var response = send(move)) {
            if (response.code() == 412) conflict(target);
            if (response.code() != 201 && response.code() != 204) throw new Failure(response.code());
        }
        // 部分服务端改名后重新生成 ETag，回读失败时仍保留已成功的新名称。
        try {
            return stat(target, item.size).entry;
        } catch (Exception unavailable) {
            return new Server.Entry(target.substring(target.lastIndexOf('/') + 1), false, item.time, item.size);
        }
    }

    void createFolder(String path) throws IOException {
        try (var response = send(request(path).method("MKCOL", RequestBody.create(new byte[0], null)))) {
            if (response.code() != 201) throw new Failure(response.code());
        }
    }

    void renameFolder(String parent, String path, String target) throws Exception {
        Server.Entry old = null;
        for (var entry : list(parent, false, false)) {
            if ((parent + entry.name() + "/").equals(target))
                throw new java.nio.file.FileAlreadyExistsException(target);
            if (entry.directory() && (parent + entry.name() + "/").equals(path)) old = entry;
        }
        if (old == null) throw new RemoteActions.Changed();
        var move = request(path).header("Destination", url(target).toString())
                .header("Overwrite", "F").method("MOVE", null);
        if (strong(old.tag())) move.header("If-Match", old.tag());
        try (var response = send(move)) {
            if (response.code() == 412) conflict(target);
            if (response.code() != 201 && response.code() != 204) throw new Failure(response.code());
        }
    }

    void upload(Media item, InputStream input, boolean verifyTarget, TransferBytes bytes,
                String temp, String directory, long modified, ServerUpload writer, boolean replace) throws Exception {
        var body = new RequestBody() {
            public MediaType contentType() { return MediaType.get("application/octet-stream"); }
            public long contentLength() { return item.size; }
            public boolean isOneShot() { return true; }
            public void writeTo(BufferedSink sink) throws IOException {
                bytes.copy(input, sink.outputStream());
            }
        };
        var upload = request(temp).header("If-None-Match", "*").put(body);
        // Nextcloud 等服务可随 PUT 接受修改时间，其他服务器仍以实际返回时间为准。
        if (modified >= 1000) upload.header("X-OC-MTime", Long.toString(modified / 1000));
        boolean published = false;
        String tag = null;
        boolean created = false;
        try {
            try (var response = send(upload)) {
                if (response.code() != 201 && response.code() != 200 && response.code() != 204)
                    throw new Failure(response.code());
                created = true;
                tag = response.header("ETag");
            }
            var stored = stat(temp, item.size);
            if (strong(tag) && strong(stored.tag) && !tag.equals(stored.tag))
                throw new RemoteActions.Changed();
            if (!strong(tag)) tag = stored.tag;
            if (verifyTarget) {
                try (var in = read(temp, 0, item.size, null)) { bytes.verify(in); }
            }
            for (int i = writer.firstCandidate(item.name); i < 10000; i++) {
                bytes.check();
                String name = ServerUpload.candidate(item.name, i);
                var publish = request(temp).header("Overwrite", replace ? "T" : "F")
                        .header("Destination", url(directory + name).toString()).method("MOVE", null);
                if (strong(tag)) publish.header("If-Match", tag);
                try (var response = send(publish)) {
                    if (response.code() == 412) {
                        if (writer.fixedName()) throw new Failure(412);
                        if (strong(tag) && !tag.equals(stat(temp, item.size).tag))
                            throw new RemoteActions.Changed();
                        writer.conflict(item.name, i);
                        continue;
                    }
                    if (response.code() != 201 && response.code() != 204)
                        throw new Failure(response.code());
                    published = true;
                    return;
                }
            }
            throw new IOException();
        } finally {
            if (created && !published) {
                try {
                    var cleanup = request(temp).delete();
                    if (strong(tag)) cleanup.header("If-Match", tag);
                    send(cleanup).close();
                } catch (IOException ignored) {
                    // 保留原始传输错误。未收到 PUT 成功响应时不猜测文件归属。
                }
            }
        }
    }

    void close() {
        closed = true;
        client.dispatcher().cancelAll();
        client.connectionPool().evictAll();
    }
}
