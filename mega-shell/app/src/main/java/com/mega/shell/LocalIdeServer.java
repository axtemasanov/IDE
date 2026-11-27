package com.mega.shell;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Встроенный HTTP-сервер MEGA-IDE.
 * Работает полностью автономно внутри Android-приложения на 127.0.0.1 без Termux.
 */
public class LocalIdeServer {

    private static final int[] PORTS = {8765, 8766, 8767, 8768, 8769, 8770, 8771, 8772, 8773, 8774};

    private final Context context;
    private final File workspaceRoot;
    private ServerSocket serverSocket;
    private ExecutorService pool;
    private volatile boolean running = false;
    private int port = 0;

    public LocalIdeServer(Context context) {
        this.context = context.getApplicationContext();
        this.workspaceRoot = new File(this.context.getFilesDir(), "projects");
        if (!this.workspaceRoot.exists()) {
            this.workspaceRoot.mkdirs();
        }
        ensureStarterProject();
    }

    public synchronized int start() throws IOException {
        if (running && port > 0) {
            return port;
        }
        IOException lastError = null;
        for (int candidate : PORTS) {
            try {
                serverSocket = new ServerSocket(candidate, 50, InetAddress.getByName("127.0.0.1"));
                port = candidate;
                running = true;
                break;
            } catch (IOException e) {
                lastError = e;
            }
        }
        if (!running) {
            throw lastError != null ? lastError : new IOException("No free port in 8765..8774");
        }

        pool = Executors.newCachedThreadPool();
        Thread acceptThread = new Thread(() -> {
            while (running && !serverSocket.isClosed()) {
                try {
                    Socket client = serverSocket.accept();
                    pool.execute(() -> handleClient(client));
                } catch (IOException ignored) {
                    if (!running) break;
                }
            }
        }, "mega-ide-server");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return port;
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
        }
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    public int getPort() {
        return port;
    }

    private void ensureStarterProject() {
        File demo = new File(workspaceRoot, "hello-world");
        if (!demo.exists()) {
            demo.mkdirs();
            writeString(new File(demo, "README.md"),
                    "# Hello MEGA-IDE\n\nАвтономный проект внутри Android-приложения (без Termux).\n");
            writeString(new File(demo, "main.sh"),
                    "#!/system/bin/sh\necho \"Привет из встроенного окружения MEGA-IDE!\"\nuname -a\n");
        }
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                return;
            }
            String method = parts[0];
            String fullTarget = parts[1];

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    headers.put(line.substring(0, idx).trim().toLowerCase(),
                            line.substring(idx + 1).trim());
                }
            }

            int contentLength = 0;
            if (headers.containsKey("content-length")) {
                try {
                    contentLength = Integer.parseInt(headers.get("content-length"));
                } catch (NumberFormatException ignored) {
                }
            }
            byte[] bodyBytes = new byte[0];
            if (contentLength > 0 && contentLength < 8 * 1024 * 1024) {
                bodyBytes = readExact(in, contentLength);
            }

            String path = fullTarget;
            String query = "";
            int qIdx = fullTarget.indexOf('?');
            if (qIdx >= 0) {
                path = fullTarget.substring(0, qIdx);
                query = fullTarget.substring(qIdx + 1);
            }
            Map<String, String> params = parseQuery(query);

            route(method, path, params, new String(bodyBytes, StandardCharsets.UTF_8), out);
        } catch (Exception ignored) {
        }
    }

    private void route(String method, String path, Map<String, String> params,
                       String body, OutputStream out) throws IOException {
        try {
            if ("OPTIONS".equals(method)) {
                sendJson(out, 200, "{}");
                return;
            }

            if ("GET".equals(method) && ("/".equals(path) || "/index.html".equals(path))) {
                byte[] html = readAsset("ide/index.html");
                sendResponse(out, 200, "text/html; charset=utf-8", html);
                return;
            }

            if ("GET".equals(method) && "/api/state".equals(path)) {
                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("mode", "standalone");
                res.put("port", port);
                res.put("workspace", workspaceRoot.getAbsolutePath());
                sendJson(out, 200, res.toString());
                return;
            }

            if ("GET".equals(method) && "/api/files".equals(path)) {
                String rel = params.getOrDefault("path", "");
                File dir = resolveSafe(rel);
                if (!dir.exists() || !dir.isDirectory()) {
                    sendJsonError(out, 404, "Directory not found");
                    return;
                }
                File[] children = dir.listFiles();
                JSONArray arr = new JSONArray();
                if (children != null) {
                    Arrays.sort(children, (a, b) -> {
                        if (a.isDirectory() != b.isDirectory()) {
                            return a.isDirectory() ? -1 : 1;
                        }
                        return a.getName().compareToIgnoreCase(b.getName());
                    });
                    for (File f : children) {
                        JSONObject item = new JSONObject();
                        item.put("name", f.getName());
                        item.put("path", rel.isEmpty() ? f.getName() : rel + "/" + f.getName());
                        item.put("isDir", f.isDirectory());
                        item.put("size", f.isDirectory() ? 0 : f.length());
                        arr.put(item);
                    }
                }
                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("path", rel);
                res.put("items", arr);
                sendJson(out, 200, res.toString());
                return;
            }

            if ("GET".equals(method) && "/api/file".equals(path)) {
                String rel = params.getOrDefault("path", "");
                File f = resolveSafe(rel);
                if (!f.exists() || f.isDirectory()) {
                    sendJsonError(out, 404, "File not found");
                    return;
                }
                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("path", rel);
                res.put("content", readString(f));
                sendJson(out, 200, res.toString());
                return;
            }

            if ("POST".equals(method) && "/api/save".equals(path)) {
                JSONObject req = new JSONObject(body);
                String rel = req.getString("path");
                String content = req.optString("content", "");
                File f = resolveSafe(rel);
                File parent = f.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                writeString(f, content);
                sendJson(out, 200, new JSONObject().put("ok", true).toString());
                return;
            }

            if ("POST".equals(method) && "/api/mkdir".equals(path)) {
                JSONObject req = new JSONObject(body);
                File d = resolveSafe(req.getString("path"));
                boolean created = d.exists() || d.mkdirs();
                sendJson(out, 200, new JSONObject().put("ok", created).toString());
                return;
            }

            if ("POST".equals(method) && "/api/delete".equals(path)) {
                JSONObject req = new JSONObject(body);
                File target = resolveSafe(req.getString("path"));
                deleteRecursive(target);
                sendJson(out, 200, new JSONObject().put("ok", true).toString());
                return;
            }

            if ("POST".equals(method) && "/api/run".equals(path)) {
                JSONObject req = new JSONObject(body);
                String cmd = req.optString("cmd", "");
                String cwdRel = req.optString("cwd", "");
                File cwd = cwdRel.isEmpty() ? workspaceRoot : resolveSafe(cwdRel);
                JSONObject res = runShell(cmd, cwd);
                sendJson(out, 200, res.toString());
                return;
            }

            if ("POST".equals(method) && "/api/build".equals(path)) {
                JSONObject req = new JSONObject(body);
                String projectRel = req.optString("project", "");
                File projectDir = projectRel.isEmpty() ? workspaceRoot : resolveSafe(projectRel);
                JSONObject res = new JSONObject();
                res.put("ok", projectDir.exists());
                res.put("output", "Проект проверен: " + projectDir.getAbsolutePath()
                        + "\nФайлов: " + countFiles(projectDir));
                sendJson(out, 200, res.toString());
                return;
            }

            sendJsonError(out, 404, "Not found: " + path);
        } catch (Exception e) {
            sendJsonError(out, 500, e.getMessage() != null ? e.getMessage() : "Server error");
        }
    }

    private JSONObject runShell(String cmd, File cwd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("sh", "-c", cmd);
        pb.directory(cwd.exists() && cwd.isDirectory() ? cwd : workspaceRoot);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (InputStream is = p.getInputStream()) {
            byte[] tmp = new byte[4096];
            int n;
            while ((n = is.read(tmp)) != -1) {
                buf.write(tmp, 0, n);
            }
        }
        int code = p.waitFor();
        JSONObject res = new JSONObject();
        res.put("ok", code == 0);
        res.put("code", code);
        res.put("output", new String(buf.toByteArray(), StandardCharsets.UTF_8));
        return res;
    }

    private File resolveSafe(String rel) throws IOException {
        String clean = rel == null ? "" : rel.replace('\\', '/');
        while (clean.startsWith("/")) {
            clean = clean.substring(1);
        }
        File target = clean.isEmpty() ? workspaceRoot : new File(workspaceRoot, clean);
        String rootCanon = workspaceRoot.getCanonicalPath();
        String targetCanon = target.getCanonicalPath();
        if (!targetCanon.equals(rootCanon) && !targetCanon.startsWith(rootCanon + File.separator)) {
            throw new IOException("Access denied");
        }
        return target;
    }

    private void deleteRecursive(File f) {
        if (!f.exists()) return;
        if (f.isDirectory()) {
            File[] list = f.listFiles();
            if (list != null) {
                for (File child : list) {
                    deleteRecursive(child);
                }
            }
        }
        f.delete();
    }

    private int countFiles(File f) {
        if (!f.exists()) return 0;
        if (!f.isDirectory()) return 1;
        int count = 0;
        File[] list = f.listFiles();
        if (list != null) {
            for (File child : list) {
                count += countFiles(child);
            }
        }
        return count;
    }

    private byte[] readAsset(String name) throws IOException {
        try (InputStream is = context.getAssets().open(name);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private String readString(File f) throws IOException {
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private void writeString(File f, String content) {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    private void sendJson(OutputStream out, int status, String json) throws IOException {
        sendResponse(out, status, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
    }

    private void sendJsonError(OutputStream out, int status, String msg) throws IOException {
        JSONObject err = new JSONObject();
        try {
            err.put("ok", false);
            err.put("error", msg);
        } catch (Exception ignored) {
        }
        sendJson(out, status, err.toString());
    }

    private void sendResponse(OutputStream out, int status, String contentType, byte[] body) throws IOException {
        String statusText = status == 200 ? "OK" : (status == 404 ? "Not Found" : "Error");
        String header = "HTTP/1.1 " + status + " " + statusText + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Content-Type\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
        }
        if (b == -1 && buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    private byte[] readExact(InputStream in, int len) throws IOException {
        byte[] data = new byte[len];
        int offset = 0;
        while (offset < len) {
            int n = in.read(data, offset, len - offset);
            if (n < 0) break;
            offset += n;
        }
        return data;
    }

    private Map<String, String> parseQuery(String query) {
        Map<String, String> map = new HashMap<>();
        if (query == null || query.isEmpty()) return map;
        for (String pair : query.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                try {
                    String k = URLDecoder.decode(pair.substring(0, idx), "UTF-8");
                    String v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8");
                    map.put(k, v);
                } catch (Exception ignored) {
                }
            }
        }
        return map;
    }
}
