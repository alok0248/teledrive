package com.teledrive.android.core;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * S3-compatible HTTP server (AWS Signature Version 4) backed by the Telegram drive (a {@link Vfs}).
 * Buckets are the top-level folders of the Telegram drive; objects are stored on Telegram.
 */
public class S3ServerCore {

    public interface Log { void log(String msg); }

    private static final String XMLNS = "http://s3.amazonaws.com/doc/2006-03-01/";
    private static final String EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final long MAX_XML_BODY = 16L * 1024 * 1024;

    private final int port;
    private final String bindHost;
    private final Vfs storage;
    private final String accessKey;
    private final String secretKey;
    private final File tempDir;
    private final Log log;

    private volatile boolean running;
    private volatile ServerSocket server;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final Map<String, Upload> uploads = new ConcurrentHashMap<>();

    private static class Part {
        int number;
        File file;
        long size;
        String md5;
    }

    private static class Upload {
        String id;
        String bucket;
        String key;
        File dir;
        final TreeMap<Integer, Part> parts = new TreeMap<>();
    }

    private static class Obj {
        String key;
        long size;
        long mtime;
    }

    private static class Item {
        String key;
        boolean prefix;
        Obj obj;
    }

    private static class S3Exception extends Exception {
        final int status;
        final String code;
        final String resource;

        S3Exception(int status, String code, String message, String resource) {
            super(message == null ? code : message);
            this.status = status;
            this.code = code;
            this.resource = resource;
        }
    }

    public S3ServerCore(int port, String bindHost, Vfs storage, String accessKey, String secretKey, File tempDir, Log log) {
        this.port = port;
        this.bindHost = bindHost == null || bindHost.isEmpty() ? "0.0.0.0" : bindHost;
        this.storage = storage;
        this.accessKey = accessKey == null ? "" : accessKey;
        this.secretKey = secretKey == null ? "" : secretKey;
        this.tempDir = tempDir;
        this.log = log != null ? log : m -> { };
    }

    public int start() throws IOException {
        if (storage == null) throw new IOException("No Telegram drive is linked");
        if (!tempDir.exists() && !tempDir.mkdirs()) throw new IOException("Cannot create the temp folder");
        cleanDir(tempDir);
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(bindHost, port), 32);
        running = true;
        Thread t = new Thread(this::acceptLoop, "s3-accept");
        t.setDaemon(true);
        t.start();
        return server.getLocalPort();
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignored) { }
        for (Socket s : new ArrayList<>(sockets)) {
            try { s.close(); } catch (Exception ignored) { }
        }
        sockets.clear();
        for (Upload u : uploads.values()) deleteRecursive(u.dir);
        uploads.clear();
    }

    public int port() { return server != null ? server.getLocalPort() : port; }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = server.accept();
                sockets.add(s);
                Client c = new Client(s);
                Thread t = new Thread(c, "s3-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (!running) break;
            }
        }
    }

    // ---------------------------------------------------------------- request/response plumbing

    private static class Req {
        String method = "";
        String target = "";
        String rawPath = "/";
        String rawQuery = "";
        String bucket = "";
        String key = "";
        final Map<String, List<String>> headers = new LinkedHashMap<>();
        final Map<String, String> query = new LinkedHashMap<>();
        boolean keepAlive = true;
        boolean head;
        byte[] body;
        File bodyFile;
        long bodyLen;
        String bodySha256;
        String bodyMd5;
        boolean claimed;
        String region = "us-east-1";

        String header(String name) {
            List<String> v = headers.get(name.toLowerCase(Locale.ROOT));
            return v == null || v.isEmpty() ? null : v.get(0);
        }
    }

    private class Client implements Runnable {
        final Socket sock;
        final String ip;
        final BufferedInputStream in;
        final OutputStream out;
        boolean started;

        Client(Socket s) throws IOException {
            sock = s;
            ip = s.getInetAddress() != null ? s.getInetAddress().getHostAddress() : "";
            in = new BufferedInputStream(s.getInputStream(), 64 * 1024);
            out = new BufferedOutputStream(s.getOutputStream(), 64 * 1024);
        }

        @Override
        public void run() {
            try {
                sock.setSoTimeout(30 * 60 * 1000);
                sock.setTcpNoDelay(true);
                while (true) {
                    Req r = readRequest();
                    if (r == null) break;
                    started = false;
                    try {
                        maybeContinue(this, r);
                        readBodyAfterContinue(this, r);
                        authenticate(r);
                        serve(this, r);
                    } catch (S3Exception e) {
                        if (!started) sendError(this, r, e);
                        else break;
                    } catch (Exception e) {
                        log.log("[s3 " + ip + "] " + r.method + " " + r.rawPath + " failed: " + e);
                        if (!started) {
                            try { sendError(this, r, new S3Exception(500, "InternalError", String.valueOf(e.getMessage()), r.rawPath)); }
                            catch (Exception ignored) { break; }
                        } else break;
                    } finally {
                        if (r.bodyFile != null && !r.claimed) {
                            try { r.bodyFile.delete(); } catch (Exception ignored) { }
                        }
                    }
                    try { out.flush(); } catch (IOException e) { break; }
                    if (!r.keepAlive) break;
                }
            } catch (Exception ignored) {
            } finally {
                sockets.remove(sock);
                try { sock.close(); } catch (Exception ignored) { }
            }
        }

        Req readRequest() throws IOException {
            String line;
            int skipped = 0;
            do {
                line = readLine(in);
                if (line == null) return null;
            } while (line.isEmpty() && ++skipped < 8);
            while (line.isEmpty()) {
                line = readLine(in);
                if (line == null) return null;
            }
            String[] parts = line.split(" ");
            if (parts.length < 2) return null;
            Req r = new Req();
            r.method = parts[0].toUpperCase(Locale.ROOT);
            r.target = parts[1];
            String version = parts.length >= 3 ? parts[2] : "HTTP/1.1";
            String h;
            while ((h = readLine(in)) != null && !h.isEmpty()) {
                int idx = h.indexOf(':');
                if (idx <= 0) continue;
                String name = h.substring(0, idx).trim().toLowerCase(Locale.ROOT);
                String value = h.substring(idx + 1).trim();
                r.headers.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
            }
            int q = r.target.indexOf('?');
            r.rawPath = q < 0 ? r.target : r.target.substring(0, q);
            r.rawQuery = q < 0 ? "" : r.target.substring(q + 1);
            if (r.rawPath.isEmpty()) r.rawPath = "/";
            parseQuery(r);
            String decoded = urlDecode(r.rawPath, false);
            decoded = Vfs.norm(decoded);
            if (!decoded.equals("/")) {
                String[] segs = decoded.substring(1).split("/", 2);
                r.bucket = segs[0];
                r.key = segs.length > 1 ? segs[1] : "";
            }
            r.head = "HEAD".equals(r.method);
            String conn = r.header("connection");
            if (conn != null && conn.toLowerCase(Locale.ROOT).contains("close")) r.keepAlive = false;
            if (version.equalsIgnoreCase("HTTP/1.0")) r.keepAlive = conn != null && conn.toLowerCase(Locale.ROOT).contains("keep-alive");
            return r;
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') {
                byte[] a = b.toByteArray();
                int len = a.length;
                if (len > 0 && a[len - 1] == '\r') len--;
                return new String(a, 0, len, StandardCharsets.ISO_8859_1);
            }
            b.write(c);
            if (b.size() > 65536) throw new IOException("Header line too long");
        }
        return b.size() == 0 ? null : new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static void parseQuery(Req r) {
        if (r.rawQuery == null || r.rawQuery.isEmpty()) return;
        for (String pair : r.rawQuery.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            String v = eq < 0 ? "" : pair.substring(eq + 1);
            String dk = urlDecode(k, true);
            String dv = urlDecode(v, true);
            r.query.putIfAbsent(dk, dv);
        }
    }

    private void maybeContinue(Client c, Req r) throws IOException {
        String expect = r.header("expect");
        if (expect != null && expect.toLowerCase(Locale.ROOT).contains("100-continue")) {
            c.out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            c.out.flush();
        }
    }

    private void readBodyAfterContinue(Client c, Req r) throws IOException, S3Exception {
        InputStream raw = c.in;
        String te = r.header("transfer-encoding");
        String cl = r.header("content-length");
        boolean chunked = te != null && te.toLowerCase(Locale.ROOT).contains("chunked");
        if (chunked) raw = new ChunkedInputStream(c.in);
        else if (cl != null) {
            long len;
            try { len = Long.parseLong(cl.trim()); } catch (Exception e) { throw new S3Exception(400, "InvalidArgument", "Bad Content-Length", r.rawPath); }
            if (len < 0) throw new S3Exception(400, "InvalidArgument", "Bad Content-Length", r.rawPath);
            raw = new LimitedInputStream(c.in, len);
        } else raw = new ByteArrayInputStream(new byte[0]);
        String ce = r.header("content-encoding");
        if (ce != null && ce.toLowerCase(Locale.ROOT).contains("aws-chunked")) raw = new ChunkedInputStream(raw);

        boolean streamToFile = "PUT".equals(r.method) && !r.bucket.isEmpty() && !r.key.isEmpty()
                && r.header("x-amz-copy-source") == null;
        MessageDigest sha = sha256();
        MessageDigest md5 = md5();
        if (streamToFile) {
            File f = File.createTempFile("put-", ".tmp", tempDir);
            long total = 0;
            try (OutputStream fos = new BufferedOutputStream(new FileOutputStream(f), 64 * 1024)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = raw.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    sha.update(buf, 0, n);
                    md5.update(buf, 0, n);
                    total += n;
                }
            } catch (IOException e) {
                try { f.delete(); } catch (Exception ignored) { }
                throw e;
            }
            r.bodyFile = f;
            r.bodyLen = f.length();
            r.bodySha256 = hex(sha.digest());
            r.bodyMd5 = hex(md5.digest());
        } else {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            long total = 0;
            while ((n = raw.read(buf)) > 0) {
                total += n;
                if (total > MAX_XML_BODY) throw new S3Exception(400, "InvalidRequest", "Request body is too large", r.rawPath);
                bos.write(buf, 0, n);
                sha.update(buf, 0, n);
                md5.update(buf, 0, n);
            }
            r.body = bos.toByteArray();
            r.bodyLen = r.body.length;
            r.bodySha256 = hex(sha.digest());
            r.bodyMd5 = hex(md5.digest());
        }
    }

    // ---------------------------------------------------------------- SigV4 authentication

    private void authenticate(Req r) throws S3Exception {
        String auth = r.header("authorization");
        if (auth == null || !auth.startsWith("AWS4-HMAC-SHA256 ")) {
            throw new S3Exception(403, "AccessDenied", "Access Denied", r.rawPath);
        }
        String rest = auth.substring("AWS4-HMAC-SHA256 ".length());
        Map<String, String> params = new LinkedHashMap<>();
        for (String p : rest.split(",")) {
            int eq = p.indexOf('=');
            if (eq > 0) params.put(p.substring(0, eq).trim(), p.substring(eq + 1).trim());
        }
        String credential = params.get("Credential");
        String signedHeaders = params.get("SignedHeaders");
        String signature = params.get("Signature");
        if (credential == null || signedHeaders == null || signature == null) {
            throw new S3Exception(400, "AuthorizationHeaderMalformed", "The authorization header is malformed", r.rawPath);
        }
        String[] cred = credential.split("/");
        if (cred.length != 5 || !cred[4].equals("aws4_request")) {
            throw new S3Exception(400, "AuthorizationHeaderMalformed", "The authorization header is malformed", r.rawPath);
        }
        String ak = cred[0];
        String date = cred[1];
        String region = cred[2];
        if (!ak.equals(accessKey)) {
            throw new S3Exception(403, "InvalidAccessKeyId", "The AWS Access Key Id you provided does not exist in our records.", r.rawPath);
        }
        r.region = region;
        String amzDate = r.header("x-amz-date");
        if (amzDate == null) throw new S3Exception(403, "AccessDenied", "Missing x-amz-date", r.rawPath);
        String payloadHash = r.header("x-amz-content-sha256");
        if (payloadHash == null) payloadHash = r.bodySha256 != null ? r.bodySha256 : EMPTY_SHA256;

        String[] sh = signedHeaders.split(";");
        StringBuilder ch = new StringBuilder();
        for (String h : sh) {
            ch.append(h).append(':').append(canonicalHeaderValue(r, h)).append('\n');
        }
        String canonicalQuery = canonicalQuery(r.rawQuery);
        String canonicalRequest = r.method + "\n" + r.rawPath + "\n" + canonicalQuery + "\n"
                + ch + "\n" + signedHeaders + "\n" + payloadHash;
        String scope = date + "/" + region + "/s3/aws4_request";
        String stringToSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + scope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));
        byte[] k = hmac(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), date);
        k = hmac(k, region);
        k = hmac(k, "s3");
        k = hmac(k, "aws4_request");
        String expected = hex(hmac(k, stringToSign));
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                signature.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII))) {
            throw new S3Exception(403, "SignatureDoesNotMatch",
                    "The request signature we calculated does not match the signature you provided.", r.rawPath);
        }
    }

    private static String canonicalHeaderValue(Req r, String name) {
        List<String> vals = r.headers.get(name.toLowerCase(Locale.ROOT));
        if (vals == null || vals.isEmpty()) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < vals.size(); i++) {
            if (i > 0) b.append(',');
            String v = vals.get(i).trim().replaceAll("[\\s]+", " ");
            b.append(v);
        }
        return b.toString();
    }

    private static String canonicalQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) return "";
        List<String[]> pairs = new ArrayList<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            String v = eq < 0 ? "" : pair.substring(eq + 1);
            pairs.add(new String[]{k, v});
        }
        pairs.sort((a, b) -> {
            int c = a[0].compareTo(b[0]);
            return c != 0 ? c : a[1].compareTo(b[1]);
        });
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < pairs.size(); i++) {
            if (i > 0) b.append('&');
            b.append(pairs.get(i)[0]).append('=').append(pairs.get(i)[1]);
        }
        return b.toString();
    }

    // ---------------------------------------------------------------- routing

    private void serve(Client c, Req r) throws Exception {
        if (r.bucket.isEmpty()) {
            if ("GET".equals(r.method) || "HEAD".equals(r.method)) { listBuckets(c, r); return; }
            throw new S3Exception(405, "MethodNotAllowed", "Method not allowed", r.rawPath);
        }
        String bucketPath = "/" + r.bucket;
        if (r.key.isEmpty()) {
            if (r.query.containsKey("location") && ("GET".equals(r.method) || r.head)) { getBucketLocation(c, r); return; }
            if (r.query.containsKey("uploads") && "GET".equals(r.method)) { listMultipartUploads(c, r); return; }
            if (r.query.containsKey("delete") && "POST".equals(r.method)) { deleteObjects(c, r); return; }
            switch (r.method) {
                case "HEAD": headBucket(c, r, bucketPath); return;
                case "GET": listObjects(c, r, bucketPath); return;
                case "PUT": createBucket(c, r, bucketPath); return;
                case "DELETE": deleteBucket(c, r, bucketPath); return;
                default: throw new S3Exception(405, "MethodNotAllowed", "Method not allowed", r.rawPath);
            }
        }
        String path = objPath(r);
        if (r.query.containsKey("uploads") && "POST".equals(r.method)) { createMultipart(c, r); return; }
        if (r.query.containsKey("uploadId")) { multipart(c, r, path); return; }
        if ("PUT".equals(r.method)) {
            if (r.header("x-amz-copy-source") != null) { copyObject(c, r, path); return; }
            putObject(c, r, path);
            return;
        }
        if ("GET".equals(r.method) || "HEAD".equals(r.method)) { getObject(c, r, path); return; }
        if ("DELETE".equals(r.method)) { deleteObject(c, r, path); return; }
        throw new S3Exception(405, "MethodNotAllowed", "Method not allowed", r.rawPath);
    }

    private String objPath(Req r) throws S3Exception {
        String p = Vfs.norm("/" + r.bucket + "/" + r.key);
        if (!p.equals("/" + r.bucket) && !p.startsWith("/" + r.bucket + "/")) {
            throw new S3Exception(400, "InvalidArgument", "Invalid object key", r.rawPath);
        }
        return p;
    }

    private void requireBucket(Req r) throws S3Exception {
        try {
            Vfs.Entry e = storage.stat("/" + r.bucket);
            if (!e.dir) throw new S3Exception(404, "NoSuchBucket", "The specified bucket does not exist", "/" + r.bucket);
        } catch (Vfs.NotFound nf) {
            throw new S3Exception(404, "NoSuchBucket", "The specified bucket does not exist", "/" + r.bucket);
        } catch (IOException e) {
            throw new S3Exception(500, "InternalError", String.valueOf(e.getMessage()), "/" + r.bucket);
        }
    }

    private void ensureDirPath(String path) throws IOException {
        if (path == null || path.isEmpty() || "/".equals(path)) return;
        try {
            Vfs.Entry e = storage.stat(path);
            if (!e.dir) throw new IOException("A file exists where a folder is needed: " + path);
            return;
        } catch (Vfs.NotFound nf) {
            // create below
        }
        ensureDirPath(Vfs.parent(path));
        try { storage.mkdir(path); } catch (IOException ex) {
            // another upload may have created it at the same time
            try {
                Vfs.Entry e2 = storage.stat(path);
                if (e2.dir) return;
            } catch (IOException ignored) { }
            throw ex;
        }
    }

    // ---------------------------------------------------------------- buckets

    private void listBuckets(Client c, Req r) throws IOException {
        StringBuilder x = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><ListAllMyBucketsResult xmlns=\"")
                .append(XMLNS).append("\"><Owner><ID>teledrive</ID><DisplayName>TeleDrive</DisplayName></Owner><Buckets>");
        try {
            for (Vfs.Entry e : storage.list("/")) {
                if (!e.dir) continue;
                x.append("<Bucket><Name>").append(xml(e.name)).append("</Name><CreationDate>")
                        .append(iso(e.mtime > 0 ? e.mtime : System.currentTimeMillis()))
                        .append("</CreationDate></Bucket>");
            }
        } catch (IOException ignored) { }
        x.append("</Buckets></ListAllMyBucketsResult>");
        sendXml(c, r, 200, x.toString());
    }

    private void getBucketLocation(Client c, Req r) throws S3Exception, IOException {
        requireBucket(r);
        String loc = r.region == null || r.region.equals("us-east-1") ? "" : r.region;
        sendXml(c, r, 200, "<?xml version=\"1.0\" encoding=\"UTF-8\"?><LocationConstraint xmlns=\"" + XMLNS + "\">"
                + xml(loc) + "</LocationConstraint>");
    }

    private void headBucket(Client c, Req r, String bucketPath) throws S3Exception, IOException {
        try {
            Vfs.Entry e = storage.stat(bucketPath);
            if (!e.dir) throw new S3Exception(404, "NoSuchBucket", "The specified bucket does not exist", bucketPath);
        } catch (Vfs.NotFound nf) {
            throw new S3Exception(404, "NoSuchBucket", "The specified bucket does not exist", bucketPath);
        } catch (IOException e) {
            throw new S3Exception(500, "InternalError", String.valueOf(e.getMessage()), bucketPath);
        }
        sendEmpty(c, r, 200, null);
    }

    private void createBucket(Client c, Req r, String bucketPath) throws S3Exception, IOException {
        try {
            Vfs.Entry e = storage.stat(bucketPath);
            if (e.dir) { sendEmpty(c, r, 200, null); return; }
            throw new S3Exception(409, "BucketAlreadyExists", "A file with the bucket name exists", bucketPath);
        } catch (Vfs.NotFound nf) {
            // create it
        } catch (S3Exception e) {
            throw e;
        } catch (IOException e) {
            throw new S3Exception(500, "InternalError", String.valueOf(e.getMessage()), bucketPath);
        }
        try {
            storage.mkdir(bucketPath);
        } catch (IOException e) {
            throw new S3Exception(500, "InternalError", String.valueOf(e.getMessage()), bucketPath);
        }
        log.log("[s3] bucket created: " + r.bucket);
        sendEmpty(c, r, 200, null);
    }

    private void deleteBucket(Client c, Req r, String bucketPath) throws S3Exception, IOException {
        try {
            Vfs.Entry e = storage.stat(bucketPath);
            if (!e.dir) { sendEmpty(c, r, 204, null); return; }
            if (!storage.list(bucketPath).isEmpty()) {
                throw new S3Exception(409, "BucketNotEmpty", "The bucket you tried to delete is not empty", bucketPath);
            }
            storage.delete(bucketPath);
        } catch (Vfs.NotFound nf) {
            // already gone
        } catch (IOException e) {
            throw new S3Exception(500, "InternalError", String.valueOf(e.getMessage()), bucketPath);
        }
        sendEmpty(c, r, 204, null);
    }

    // ---------------------------------------------------------------- listing

    private void collect(String bucket, String dirRel, String prefix, String delimiter, List<Obj> files, TreeSet<String> prefixes) {
        String vpath = dirRel.isEmpty() ? "/" + bucket : "/" + bucket + "/" + dirRel;
        List<Vfs.Entry> entries;
        try { entries = storage.list(vpath); } catch (IOException e) { return; }
        for (Vfs.Entry e : entries) {
            String relKey = dirRel.isEmpty() ? e.name : dirRel + "/" + e.name;
            if (e.dir) {
                String cand = relKey + "/";
                if (delimiter != null && !delimiter.isEmpty()) {
                    if (cand.startsWith(prefix)) prefixes.add(cand);
                    else if (prefix.startsWith(cand)) collect(bucket, relKey, prefix, delimiter, files, prefixes);
                } else {
                    if (prefix.isEmpty() || cand.startsWith(prefix) || prefix.startsWith(cand)) {
                        collect(bucket, relKey, prefix, delimiter, files, prefixes);
                    }
                }
            } else if (relKey.startsWith(prefix)) {
                Obj o = new Obj();
                o.key = relKey;
                o.size = e.size;
                o.mtime = e.mtime;
                files.add(o);
            }
        }
    }

    private void listObjects(Client c, Req r, String bucketPath) throws S3Exception, IOException {
        requireBucket(r);
        boolean v2 = "2".equals(r.query.get("list-type"));
        String prefix = r.query.containsKey("prefix") ? r.query.get("prefix") : "";
        if (prefix.startsWith("/")) prefix = prefix.substring(1);
        String delimiter = r.query.get("delimiter");
        int maxKeys = 1000;
        try { if (r.query.containsKey("max-keys")) maxKeys = Math.max(0, Integer.parseInt(r.query.get("max-keys"))); } catch (Exception ignored) { }
        boolean urlEnc = "url".equals(r.query.get("encoding-type"));
        String continuation = r.query.get("continuation-token");
        String startAfter = r.query.get("start-after");
        String marker = r.query.get("marker");
        String skip = v2 ? (continuation != null ? continuation : startAfter) : marker;

        List<Obj> files = new ArrayList<>();
        TreeSet<String> prefixes = new TreeSet<>();
        int lastSlash = prefix.lastIndexOf('/');
        String dirRel = lastSlash >= 0 ? prefix.substring(0, lastSlash) : "";
        String vdir = dirRel.isEmpty() ? "/" + r.bucket : "/" + r.bucket + "/" + dirRel;
        boolean dirOk = true;
        try {
            Vfs.Entry de = storage.stat(vdir);
            if (!de.dir) dirOk = false;
        } catch (IOException e) {
            dirOk = false;
        }
        if (dirOk) collect(r.bucket, dirRel, prefix, delimiter, files, prefixes);

        List<Item> items = new ArrayList<>();
        for (Obj o : files) {
            Item it = new Item();
            it.key = o.key;
            it.obj = o;
            items.add(it);
        }
        if (delimiter != null && !delimiter.isEmpty()) {
            for (String p : prefixes) {
                Item it = new Item();
                it.key = p;
                it.prefix = true;
                items.add(it);
            }
        }
        items.sort(Comparator.comparing(a -> a.key));
        int start = 0;
        if (skip != null && !skip.isEmpty()) {
            while (start < items.size() && items.get(start).key.compareTo(skip) <= 0) start++;
        }
        int end = Math.min(items.size(), start + maxKeys);
        boolean truncated = end < items.size();
        String nextToken = truncated && end > start ? items.get(end - 1).key : null;

        StringBuilder x = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><ListBucketResult xmlns=\"").append(XMLNS).append("\">");
        x.append("<Name>").append(xml(r.bucket)).append("</Name>");
        x.append("<Prefix>").append(xml(enc(prefix, urlEnc))).append("</Prefix>");
        if (v2) {
            if (continuation != null) x.append("<ContinuationToken>").append(xml(continuation)).append("</ContinuationToken>");
            if (startAfter != null && !startAfter.isEmpty()) x.append("<StartAfter>").append(xml(startAfter)).append("</StartAfter>");
            x.append("<KeyCount>").append(Math.max(0, end - start)).append("</KeyCount>");
        } else {
            if (marker != null) x.append("<Marker>").append(xml(enc(marker, urlEnc))).append("</Marker>");
            if (truncated && nextToken != null) x.append("<NextMarker>").append(xml(enc(nextToken, urlEnc))).append("</NextMarker>");
        }
        x.append("<MaxKeys>").append(maxKeys).append("</MaxKeys>");
        if (delimiter != null) x.append("<Delimiter>").append(xml(enc(delimiter, urlEnc))).append("</Delimiter>");
        if (urlEnc) x.append("<EncodingType>url</EncodingType>");
        x.append("<IsTruncated>").append(truncated).append("</IsTruncated>");
        if (v2 && truncated && nextToken != null) {
            x.append("<NextContinuationToken>").append(xml(nextToken)).append("</NextContinuationToken>");
        }
        for (int i = start; i < end; i++) {
            Item it = items.get(i);
            if (it.prefix) {
                x.append("<CommonPrefixes><Prefix>").append(xml(enc(it.key, urlEnc))).append("</Prefix></CommonPrefixes>");
            } else {
                x.append("<Contents><Key>").append(xml(enc(it.key, urlEnc))).append("</Key><LastModified>")
                        .append(iso(it.obj.mtime > 0 ? it.obj.mtime : System.currentTimeMillis()))
                        .append("</LastModified><ETag>&quot;")
                        .append(Long.toHexString(it.obj.size)).append('-').append(Long.toHexString(it.obj.mtime))
                        .append("&quot;</ETag><Size>").append(it.obj.size).append("</Size><StorageClass>STANDARD</StorageClass></Contents>");
            }
        }
        x.append("</ListBucketResult>");
        sendXml(c, r, 200, x.toString());
    }

    private static String enc(String s, boolean urlEnc) {
        return urlEnc ? urlEncode(s) : s;
    }

    // ---------------------------------------------------------------- objects

    private void putObject(Client c, Req r, String path) throws S3Exception, IOException {
        requireBucket(r);
        ensureDirPath(Vfs.parent(path));
        try {
            storage.put(path, r.bodyFile);
        } catch (IOException e) {
            String msg = String.valueOf(e.getMessage());
            if (msg.contains("Empty files")) throw new S3Exception(501, "NotImplemented", msg, r.rawPath);
            throw new S3Exception(500, "InternalError", msg, r.rawPath);
        }
        String etag = "\"" + r.bodyMd5 + "\"";
        Map<String, String> extra = new LinkedHashMap<>();
        extra.put("ETag", etag);
        sendEmpty(c, r, 200, extra);
    }

    private void copyObject(Client c, Req r, String path) throws S3Exception, IOException {
        requireBucket(r);
        String srcHeader = r.header("x-amz-copy-source");
        String src;
        try { src = urlDecode(srcHeader, false); } catch (Exception e) { src = srcHeader; }
        int qs = src.indexOf('?');
        if (qs >= 0) src = src.substring(0, qs);
        if (src.startsWith("/")) src = src.substring(1);
        src = Vfs.norm("/" + src);
        Vfs.Entry se;
        try { se = storage.stat(src); } catch (IOException e) { throw new S3Exception(404, "NoSuchKey", "The specified key does not exist.", src); }
        if (se.dir) throw new S3Exception(404, "NoSuchKey", "The specified key does not exist.", src);
        ensureDirPath(Vfs.parent(path));
        File tmp = File.createTempFile("copy-", ".tmp", tempDir);
        MessageDigest md5 = md5();
        try {
            try (InputStream is = storage.openRead(src, 0); OutputStream os = new BufferedOutputStream(new FileOutputStream(tmp), 64 * 1024)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = is.read(buf)) > 0) { os.write(buf, 0, n); md5.update(buf, 0, n); }
            }
            storage.put(path, tmp);
        } catch (IOException e) {
            throw new S3Exception(500, "InternalError", String.valueOf(e.getMessage()), r.rawPath);
        } finally {
            try { tmp.delete(); } catch (Exception ignored) { }
        }
        String etag = "\"" + hex(md5.digest()) + "\"";
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><CopyObjectResult xmlns=\"" + XMLNS + "\"><LastModified>"
                + iso(System.currentTimeMillis()) + "</LastModified><ETag>" + xml(etag) + "</ETag></CopyObjectResult>";
        sendXml(c, r, 200, xml);
    }

    private void getObject(Client c, Req r, String path) throws S3Exception, IOException {
        requireBucket(r);
        Vfs.Entry e;
        try { e = storage.stat(path); } catch (IOException ex) { throw new S3Exception(404, "NoSuchKey", "The specified key does not exist.", path); }
        if (e.dir) throw new S3Exception(404, "NoSuchKey", "The specified key does not exist.", path);
        long size = e.size;
        long start = 0, end = size - 1;
        int status = 200;
        String range = r.header("range");
        if (range != null && size > 0) {
            Matcher m = Pattern.compile("bytes=(\\d*)-(\\d*)").matcher(range.trim());
            if (m.find()) {
                String a = m.group(1), b = m.group(2);
                if (a.isEmpty() && !b.isEmpty()) { start = Math.max(size - Long.parseLong(b), 0); end = size - 1; }
                else if (!a.isEmpty()) {
                    start = Long.parseLong(a);
                    end = b.isEmpty() ? size - 1 : Math.min(Long.parseLong(b), size - 1);
                }
                if (start >= size || start > end) {
                    throw new S3Exception(416, "InvalidRange", "The requested range is not satisfiable", path);
                }
                status = 206;
            }
        }
        long len = size == 0 ? 0 : end - start + 1;
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/octet-stream");
        headers.put("Accept-Ranges", "bytes");
        headers.put("Last-Modified", httpDate(e.mtime > 0 ? e.mtime : System.currentTimeMillis()));
        headers.put("ETag", "\"" + Long.toHexString(size) + "-" + Long.toHexString(e.mtime) + "\"");
        if (status == 206) headers.put("Content-Range", "bytes " + start + "-" + end + "/" + size);
        writeHead(c, r, status, len, headers);
        if (r.head || len == 0) return;
        try (InputStream is = storage.openRead(path, start)) {
            long left = len;
            byte[] buf = new byte[64 * 1024];
            while (left > 0) {
                int want = (int) Math.min(buf.length, left);
                int n = is.read(buf, 0, want);
                if (n <= 0) break;
                c.out.write(buf, 0, n);
                left -= n;
            }
        } catch (IOException ex) {
            // connection is already committed; abort
            throw ex;
        }
    }

    private void deleteObject(Client c, Req r, String path) throws S3Exception, IOException {
        requireBucket(r);
        try {
            Vfs.Entry e = storage.stat(path);
            if (!e.dir) storage.delete(path);
        } catch (Vfs.NotFound nf) {
            // S3 returns 204 for missing keys
        } catch (IOException e) {
            // folder key markers ("dir/") are not removable as objects; ignore missing/folder errors
            log.log("[s3] delete " + path + ": " + e.getMessage());
        }
        sendEmpty(c, r, 204, null);
    }

    private void deleteObjects(Client c, Req r) throws S3Exception, IOException {
        requireBucket(r);
        String body = r.body == null ? "" : new String(r.body, StandardCharsets.UTF_8);
        List<String> keys = new ArrayList<>();
        Matcher m = Pattern.compile("<Key>([\\s\\S]*?)</Key>").matcher(body);
        while (m.find()) keys.add(xmlUnescape(m.group(1)));
        StringBuilder x = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><DeleteResult xmlns=\"" + XMLNS + "\">");
        for (String k : keys) {
            try {
                String path = objPathKey(r.bucket, k);
                Vfs.Entry e = storage.stat(path);
                if (!e.dir) storage.delete(path);
            } catch (Exception ignored) { }
            x.append("<Deleted><Key>").append(xml(k)).append("</Key></Deleted>");
        }
        x.append("</DeleteResult>");
        sendXml(c, r, 200, x.toString());
    }

    private String objPathKey(String bucket, String key) throws S3Exception {
        String p = Vfs.norm("/" + bucket + "/" + key);
        if (!p.equals("/" + bucket) && !p.startsWith("/" + bucket + "/")) throw new S3Exception(400, "InvalidArgument", "Invalid key", key);
        return p;
    }

    // ---------------------------------------------------------------- multipart

    private void listMultipartUploads(Client c, Req r) throws S3Exception, IOException {
        requireBucket(r);
        sendXml(c, r, 200, "<?xml version=\"1.0\" encoding=\"UTF-8\"?><ListMultipartUploadsResult xmlns=\"" + XMLNS
                + "\"><Bucket>" + xml(r.bucket) + "</Bucket><IsTruncated>false</IsTruncated></ListMultipartUploadsResult>");
    }

    private void createMultipart(Client c, Req r) throws S3Exception, IOException {
        requireBucket(r);
        Upload u = new Upload();
        u.id = UUID.randomUUID().toString().replace("-", "");
        u.bucket = r.bucket;
        u.key = r.key;
        u.dir = new File(tempDir, "mp-" + u.id);
        if (!u.dir.mkdirs()) throw new S3Exception(500, "InternalError", "Cannot create a temp folder", r.rawPath);
        uploads.put(u.id, u);
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><InitiateMultipartUploadResult xmlns=\"" + XMLNS
                + "\"><Bucket>" + xml(u.bucket) + "</Bucket><Key>" + xml(u.key) + "</Key><UploadId>" + u.id
                + "</UploadId></InitiateMultipartUploadResult>";
        sendXml(c, r, 200, xml);
    }

    private void multipart(Client c, Req r, String path) throws S3Exception, IOException {
        requireBucket(r);
        String id = r.query.get("uploadId");
        Upload u = id == null ? null : uploads.get(id);
        if (u == null) throw new S3Exception(404, "NoSuchUpload", "The specified upload does not exist.", r.rawPath);
        String partNoStr = r.query.get("partNumber");
        if ("PUT".equals(r.method) && partNoStr != null) {
            int partNo;
            try { partNo = Integer.parseInt(partNoStr); } catch (Exception e) { throw new S3Exception(400, "InvalidArgument", "Bad partNumber", r.rawPath); }
            if (partNo < 1 || partNo > 10000) throw new S3Exception(400, "InvalidArgument", "Bad partNumber", r.rawPath);
            File pf = new File(u.dir, "part-" + partNo);
            if (r.bodyFile != null) {
                if (pf.exists()) pf.delete();
                if (!r.bodyFile.renameTo(pf)) {
                    try (InputStream is = new FileInputStream(r.bodyFile); OutputStream os = new FileOutputStream(pf)) {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                    }
                    r.bodyFile.delete();
                }
                r.claimed = true;
            } else {
                try (FileOutputStream fos = new FileOutputStream(pf)) { if (r.body != null) fos.write(r.body); }
            }
            Part p = new Part();
            p.number = partNo;
            p.file = pf;
            p.size = pf.length();
            p.md5 = r.bodyMd5;
            u.parts.put(partNo, p);
            Map<String, String> extra = new LinkedHashMap<>();
            extra.put("ETag", "\"" + p.md5 + "\"");
            sendEmpty(c, r, 200, extra);
            return;
        }
        if ("POST".equals(r.method)) {
            String body = r.body == null ? "" : new String(r.body, StandardCharsets.UTF_8);
            List<Integer> order = new ArrayList<>();
            Matcher pm = Pattern.compile("<Part>([\\s\\S]*?)</Part>").matcher(body);
            while (pm.find()) {
                Matcher nm = Pattern.compile("<PartNumber>\\s*(\\d+)\\s*</PartNumber>").matcher(pm.group(1));
                if (nm.find()) order.add(Integer.parseInt(nm.group(1)));
            }
            if (order.isEmpty()) order.addAll(u.parts.keySet());
            File combined = File.createTempFile("mp-combine-", ".tmp", tempDir);
            MessageDigest md5 = md5();
            long total = 0;
            try {
                try (OutputStream os = new BufferedOutputStream(new FileOutputStream(combined), 64 * 1024)) {
                    for (int pn : order) {
                        Part p = u.parts.get(pn);
                        if (p == null || !p.file.exists()) continue;
                        try (InputStream is = new FileInputStream(p.file)) {
                            byte[] buf = new byte[64 * 1024];
                            int n;
                            while ((n = is.read(buf)) > 0) { os.write(buf, 0, n); md5.update(buf, 0, n); total += n; }
                        }
                    }
                }
                String full = objPathKey(u.bucket, u.key);
                ensureDirPath(Vfs.parent(full));
                try {
                    storage.put(full, combined);
                } catch (IOException e) {
                    String msg = String.valueOf(e.getMessage());
                    if (msg.contains("Empty files")) throw new S3Exception(501, "NotImplemented", msg, r.rawPath);
                    throw new S3Exception(500, "InternalError", msg, r.rawPath);
                }
            } finally {
                try { combined.delete(); } catch (Exception ignored) { }
            }
            deleteRecursive(u.dir);
            uploads.remove(u.id);
            String etag = "\"" + hex(md5.digest()) + "-" + order.size() + "\"";
            String loc = "http://" + (r.header("host") != null ? r.header("host") : "127.0.0.1") + "/" + u.bucket + "/" + urlEncode(u.key);
            String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><CompleteMultipartUploadResult xmlns=\"" + XMLNS
                    + "\"><Location>" + xml(loc) + "</Location><Bucket>" + xml(u.bucket) + "</Bucket><Key>" + xml(u.key)
                    + "</Key><ETag>" + xml(etag) + "</ETag></CompleteMultipartUploadResult>";
            sendXml(c, r, 200, xml);
            return;
        }
        if ("DELETE".equals(r.method)) {
            deleteRecursive(u.dir);
            uploads.remove(u.id);
            sendEmpty(c, r, 204, null);
            return;
        }
        if ("GET".equals(r.method)) {
            StringBuilder x = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><ListPartsResult xmlns=\"" + XMLNS + "\"><Bucket>")
                    .append(xml(u.bucket)).append("</Bucket><Key>").append(xml(u.key)).append("</Key><UploadId>").append(u.id)
                    .append("</UploadId><IsTruncated>false</IsTruncated>");
            for (Part p : u.parts.values()) {
                x.append("<Part><PartNumber>").append(p.number).append("</PartNumber><LastModified>")
                        .append(iso(System.currentTimeMillis())).append("</LastModified><ETag>\"")
                        .append(p.md5 == null ? "" : p.md5).append("\"</ETag><Size>").append(p.size).append("</Size></Part>");
            }
            x.append("</ListPartsResult>");
            sendXml(c, r, 200, x.toString());
            return;
        }
        throw new S3Exception(405, "MethodNotAllowed", "Method not allowed", r.rawPath);
    }

    // ---------------------------------------------------------------- HTTP responses

    private void sendXml(Client c, Req r, int status, String xml) throws IOException {
        byte[] b = xml.getBytes(StandardCharsets.UTF_8);
        Map<String, String> extra = new LinkedHashMap<>();
        writeHead(c, r, status, b.length, "application/xml", extra);
        if (!r.head) c.out.write(b);
    }

    private void sendEmpty(Client c, Req r, int status, Map<String, String> extra) throws IOException {
        writeHead(c, r, status, 0, null, extra == null ? new LinkedHashMap<>() : extra);
    }

    private void sendError(Client c, Req r, S3Exception e) throws IOException {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>" + xml(e.code) + "</Code><Message>"
                + xml(e.getMessage()) + "</Message><Resource>" + xml(e.resource == null ? r.rawPath : e.resource)
                + "</Resource><RequestId>req</RequestId></Error>";
        if (r.head) {
            writeHead(c, r, e.status, 0, "application/xml", new LinkedHashMap<>());
            return;
        }
        sendXml(c, r, e.status, xml);
    }

    private void writeHead(Client c, Req r, int status, long contentLength, Map<String, String> headers) throws IOException {
        writeHead(c, r, status, contentLength, null, headers);
    }

    private void writeHead(Client c, Req r, int status, long contentLength, String contentType, Map<String, String> headers) throws IOException {
        if (c.started) return;
        c.started = true;
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");
        h.append("Date: ").append(httpDate(System.currentTimeMillis())).append("\r\n");
        h.append("Server: TeleDrive-S3\r\n");
        h.append("x-amz-request-id: ").append(UUID.randomUUID().toString().replace("-", "").substring(0, 16)).append("\r\n");
        if (contentType != null) h.append("Content-Type: ").append(contentType).append("\r\n");
        h.append("Content-Length: ").append(contentLength).append("\r\n");
        h.append("Connection: ").append(r.keepAlive ? "keep-alive" : "close").append("\r\n");
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey().equalsIgnoreCase("Content-Type")) continue;
                if (e.getValue() == null) continue;
                h.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        h.append("\r\n");
        c.out.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
        c.out.flush();
    }

    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 201: return "Created";
            case 204: return "No Content";
            case 206: return "Partial Content";
            case 400: return "Bad Request";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 409: return "Conflict";
            case 416: return "Requested Range Not Satisfiable";
            case 501: return "Not Implemented";
            default: return "Internal Server Error";
        }
    }

    // ---------------------------------------------------------------- stream helpers

    private static class LimitedInputStream extends InputStream {
        private final InputStream src;
        private long remaining;

        LimitedInputStream(InputStream src, long len) { this.src = src; this.remaining = len; }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int c = src.read();
            if (c >= 0) remaining--;
            return c;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int n = src.read(b, off, (int) Math.min(len, remaining));
            if (n > 0) remaining -= n;
            return n;
        }
    }

    /** Decodes HTTP chunked bodies and AWS chunked (aws-chunked) bodies: both use size-prefixed chunks. */
    private static class ChunkedInputStream extends InputStream {
        private final InputStream src;
        private long remaining;
        private boolean eof;
        private boolean needCrlf;

        ChunkedInputStream(InputStream src) { this.src = src; }

        private void nextChunk() throws IOException {
            if (needCrlf) {
                String crlf = readLine(src);
                needCrlf = false;
            }
            String line = readLine(src);
            if (line == null) { eof = true; return; }
            int semi = line.indexOf(';');
            if (semi >= 0) line = line.substring(0, semi);
            line = line.trim();
            if (line.isEmpty()) { eof = true; return; }
            long sz;
            try { sz = Long.parseLong(line, 16); } catch (Exception e) { throw new IOException("Bad chunk size: " + line); }
            if (sz == 0) {
                // consume optional trailers until the blank line
                String t;
                while ((t = readLine(src)) != null && !t.isEmpty()) { /* skip */ }
                eof = true;
                return;
            }
            remaining = sz;
            needCrlf = true;
        }

        @Override
        public int read() throws IOException {
            if (eof) return -1;
            if (remaining <= 0) nextChunk();
            if (eof) return -1;
            int c = src.read();
            if (c < 0) throw new EOFException("Unexpected end of chunked body");
            remaining--;
            return c;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (eof) return -1;
            if (remaining <= 0) nextChunk();
            if (eof) return -1;
            int n = src.read(b, off, (int) Math.min(len, remaining));
            if (n < 0) throw new EOFException("Unexpected end of chunked body");
            remaining -= n;
            return n;
        }
    }

    // ---------------------------------------------------------------- crypto / encoding helpers

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) s.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        return s.toString();
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); } catch (Exception e) { throw new RuntimeException(e); }
    }

    private static MessageDigest md5() {
        try { return MessageDigest.getInstance("MD5"); } catch (Exception e) { throw new RuntimeException(e); }
    }

    private static String sha256Hex(byte[] data) {
        return hex(sha256().digest(data));
    }

    private static byte[] hmac(byte[] key, String data) {
        return hmac(key, data.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String xml(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': b.append("&amp;"); break;
                case '<': b.append("&lt;"); break;
                case '>': b.append("&gt;"); break;
                case '"': b.append("&quot;"); break;
                case '\'': b.append("&apos;"); break;
                default: b.append(c);
            }
        }
        return b.toString();
    }

    private static String xmlUnescape(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'").replace("&amp;", "&");
    }

    private static String urlDecode(String s, boolean plusAsSpace) {
        if (s == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            if (c == '+' && plusAsSpace) { out.write(' '); continue; }
            byte[] bytes = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            out.write(bytes, 0, bytes.length);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String urlEncode(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder();
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        for (byte x : bytes) {
            int c = x & 0xFF;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~' || c == '/') {
                b.append((char) c);
            } else {
                b.append('%');
                b.append(Character.toUpperCase(Character.forDigit((c >> 4) & 0xF, 16)));
                b.append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
            }
        }
        return b.toString();
    }

    private static String iso(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("GMT"));
        return f.format(new Date(ms));
    }

    private static String httpDate(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("GMT"));
        return f.format(new Date(ms));
    }

    private static void cleanDir(File dir) {
        File[] kids = dir.listFiles();
        if (kids != null) for (File k : kids) deleteRecursive(k);
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        try { f.delete(); } catch (Exception ignored) { }
    }
}
