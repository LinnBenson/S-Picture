package io.todu.spicture;

import jcifs.CIFSContext;
import jcifs.dcerpc.DcerpcHandle;
import jcifs.dcerpc.msrpc.MsrpcShareEnum;
import jcifs.dcerpc.msrpc.srvsvc;
import jcifs.smb.SmbException;

import java.io.IOException;
import java.util.*;

/** 用服务器服务直接列出磁盘共享，不逐个打开共享检查权限。 */
final class SmbShares {
    // 区分 IPC 管道建立失败与共享列表请求失败，保留原异常供脱敏诊断。
    static final class PipeFailure extends IOException {
        PipeFailure(Exception cause) {
            super("IPC", cause);
        }
    }

    interface Exchange {
        void send(MsrpcShareEnum request) throws IOException;
    }

    static List<Server.Entry> list(Endpoint endpoint, CIFSContext context) throws IOException {
        // jcifs 默认枚举按主机名重建管道，非默认端口会丢失。管道保留端口，RPC 参数只传主机。
        String binding = "ncacn_np:" + endpoint.address(false) + "[\\PIPE\\srvsvc]";
        try (var pipe = DcerpcHandle.getHandle(binding, context)) {
            try {
                pipe.bind();
            } catch (IOException | RuntimeException failure) {
                throw new PipeFailure(failure);
            }
            return read(endpoint.host(), pipe::sendrecv);
        }
    }

    static List<Server.Entry> read(String host, Exchange exchange) throws IOException {
        var result = new ArrayList<Server.Entry>();
        Set<Integer> seen = new HashSet<>();
        int resume = 0;
        while (seen.add(resume)) {
            var request = new MsrpcShareEnum(host);
            request.resume_handle = resume;
            exchange.send(request);
            if (request.retval != 0 && request.retval != 234)
                throw new SmbException(request.retval, true);
            var info = (srvsvc.ShareInfoCtr1) request.info;
            if (info == null
                    || info.count < 0
                    || (info.count > 0 && (info.array == null || info.count > info.array.length)))
                throw new java.net.ProtocolException();
            for (int i = 0; i < info.count; i++) {
                var entry = info.array[i];
                if (entry == null || (entry.type & 0xffff) != 0) continue;
                String name = entry.netname;
                if (name == null
                        || name.isEmpty()
                        || name.endsWith("$")
                        || name.equals(".")
                        || name.equals("..")
                        || name.contains("/")
                        || name.contains("\\")
                        || name.contains("?")) continue;
                result.add(new Server.Entry(name, true, 0, 0));
            }
            if (request.retval == 0) return result;
            resume = request.resume_handle;
        }
        throw new java.net.ProtocolException();
    }
}
