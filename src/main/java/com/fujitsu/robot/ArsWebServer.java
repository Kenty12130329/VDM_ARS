package com.fujitsu.robot;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/**
 * VDM-PP ランダム探索ツール（Java_RandomSearch）用の軽量ローカル Web サーバー。
 * 外部ライブラリに依存せず、Java 標準の HttpServer のみで動作する。
 * 既存の ArsMain をサブプロセスとして実行するため、CLI 実行と完全に同一の探索挙動を保証する。
 */
public class ArsWebServer {

    private static final int DEFAULT_PORT = 8080;
    private static final Path WORK_DIR = Paths.get("").toAbsolutePath().normalize();
    private static final Path RESOURCES_DIR = WORK_DIR.resolve("resources").normalize();
    private static final Path WEB_DIR = WORK_DIR.resolve("web").normalize();

    /** ダウンロードを許可する出力ファイル名の一覧 */
    private static final Set<String> ALLOWED_OUTPUT_FILES = Set.of(
            "statistics_summary.txt",
            "found_trace.txt",
            "transition_log.csv",
            "variable_history.csv",
            "error_report.txt");

    /** CSV を JSON レスポンスに含める際の最大行数（ヘッダ除く） */
    private static final int MAX_PREVIEW_CSV_ROWS = 500;

    // 実行状態管理（同時実行は 1 件に制限）
    private static final Object LOCK = new Object();
    private static Process currentProcess = null;
    private static boolean running = false;
    private static Integer lastExitCode = null;
    private static long startedAtMs = 0L;
    private static long finishedAtMs = 0L;
    private static String currentModelLabel = "";
    private static StringBuilder consoleBuffer = new StringBuilder();
    private static Path tempModelFile = null;

    private static final ExecutorService RUNNER_EXECUTOR = Executors.newSingleThreadExecutor();

    public static void main(String[] args) throws IOException {
        int port = DEFAULT_PORT;
        if (args.length > 0) {
            try {
                port = Integer.parseInt(args[0]);
            } catch (NumberFormatException e) {
                System.err.println("[Warn] 無効なポート指定のためデフォルト(8080)を使用します: " + args[0]);
            }
        }

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", ArsWebServer::handleIndex);
        server.createContext("/api/models", ArsWebServer::handleListModels);
        server.createContext("/api/model", ArsWebServer::handleGetModel);
        server.createContext("/api/run", ArsWebServer::handleRun);
        server.createContext("/api/stop", ArsWebServer::handleStop);
        server.createContext("/api/status", ArsWebServer::handleStatus);
        server.createContext("/api/download", ArsWebServer::handleDownload);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();

        System.out.println("==========================================");
        System.out.println("  VDM-PP Random Search Web UI");
        System.out.println("  URL: http://localhost:" + port + "/");
        System.out.println("  終了するには Ctrl+C を押してください。");
        System.out.println("==========================================");
    }

    /**
     * トップページ（web/index.html）を配信する。
     */
    private static void handleIndex(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendText(exchange, 405, "text/plain; charset=UTF-8", "Method Not Allowed");
            return;
        }
        String path = exchange.getRequestURI().getPath();
        if (!"/".equals(path) && !"/index.html".equals(path)) {
            sendText(exchange, 404, "text/plain; charset=UTF-8", "Not Found");
            return;
        }
        Path indexPath = WEB_DIR.resolve("index.html");
        if (!Files.exists(indexPath)) {
            sendText(exchange, 500, "text/plain; charset=UTF-8", "web/index.html が見つかりません。");
            return;
        }
        byte[] bytes = Files.readAllBytes(indexPath);
        sendBytes(exchange, 200, "text/html; charset=UTF-8", bytes);
    }

    /**
     * resources/ 配下の .vdmpp ファイル一覧を JSON 配列で返す。
     */
    private static void handleListModels(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
            return;
        }
        List<String> models = new ArrayList<>();
        if (Files.isDirectory(RESOURCES_DIR)) {
            try (Stream<Path> stream = Files.walk(RESOURCES_DIR)) {
                stream.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".vdmpp"))
                        .filter(p -> !p.getFileName().toString().startsWith("_web_tmp_"))
                        .forEach(p -> {
                            String rel = WORK_DIR.relativize(p).toString().replace('\\', '/');
                            models.add(rel);
                        });
            }
        }
        Collections.sort(models);

        StringBuilder sb = new StringBuilder();
        sb.append("{\"models\":[");
        for (int i = 0; i < models.size(); i++) {
            if (i > 0)
                sb.append(',');
            sb.append('"').append(escapeJson(models.get(i))).append('"');
        }
        sb.append("]}");
        sendJson(exchange, 200, sb.toString());
    }

    /**
     * 指定された .vdmpp モデルファイルの内容を返す。
     */
    private static void handleGetModel(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
            return;
        }
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        String relPath = query.get("path");
        if (relPath == null || relPath.isBlank()) {
            sendJson(exchange, 400, "{\"error\":\"path パラメータが必要です\"}");
            return;
        }
        Path target = WORK_DIR.resolve(relPath).normalize();
        if (!target.startsWith(RESOURCES_DIR) || !Files.isRegularFile(target)) {
            sendJson(exchange, 404, "{\"error\":\"指定されたモデルファイルが見つかりません\"}");
            return;
        }
        String content = Files.readString(target, StandardCharsets.UTF_8);
        String json = "{\"path\":\"" + escapeJson(relPath) + "\",\"content\":\"" + escapeJson(content) + "\"}";
        sendJson(exchange, 200, json);
    }

    /**
     * ランダム探索をバックグラウンドのサブプロセスとして開始する。
     */
    private static void handleRun(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
            return;
        }
        String body = readBody(exchange.getRequestBody());
        Map<String, String> params = parseQuery(body);

        String modelPath = params.getOrDefault("modelPath", "resources/book.vdmpp").trim();
        String maxDepth = sanitizeInt(params.get("maxDepth"), "10");
        String maxRuns = sanitizeInt(params.get("maxRuns"), "1000");
        String stagnantThreshold = sanitizeInt(params.get("stagnantThreshold"), "200");
        String timeoutSec = sanitizeInt(params.get("timeoutSec"), "0");
        String customCode = params.get("customCode");
        boolean useCustom = "true".equalsIgnoreCase(params.get("useCustom"));

        Path resolvedModel = WORK_DIR.resolve(modelPath).normalize();
        if (!resolvedModel.startsWith(RESOURCES_DIR) || !Files.isRegularFile(resolvedModel)) {
            sendJson(exchange, 400, "{\"error\":\"有効なモデルファイルを指定してください\"}");
            return;
        }

        synchronized (LOCK) {
            if (running) {
                sendJson(exchange, 409, "{\"error\":\"現在別の探索が実行中です\"}");
                return;
            }

            // 前回の一時ファイルを削除
            cleanupTempFile();

            // エディタで編集されたコードを使う場合、元のファイル名を含む一時ファイルに保存する
            // （ArsMain の transition.csv 自動判定を維持するため）
            String execModelPath = modelPath;
            if (useCustom && customCode != null && !customCode.isBlank()) {
                String origName = resolvedModel.getFileName().toString();
                Path tmp = RESOURCES_DIR.resolve("_web_tmp_" + origName);
                Files.writeString(tmp, customCode, StandardCharsets.UTF_8);
                tempModelFile = tmp;
                execModelPath = WORK_DIR.relativize(tmp).toString().replace('\\', '/');
            }

            // 前回の出力ファイルをクリアして古い結果が混ざらないようにする
            clearOutputFiles();

            running = true;
            lastExitCode = null;
            startedAtMs = System.currentTimeMillis();
            finishedAtMs = 0L;
            currentModelLabel = useCustom ? modelPath + " (edited)" : modelPath;
            consoleBuffer = new StringBuilder();

            final String finalExecPath = execModelPath;
            RUNNER_EXECUTOR
                    .submit(() -> executeArsMain(finalExecPath, maxDepth, maxRuns, stagnantThreshold, timeoutSec));
        }

        sendJson(exchange, 200, "{\"status\":\"started\"}");
    }

    /**
     * 実行中の探索プロセスを中断する。
     */
    private static void handleStop(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
            return;
        }
        synchronized (LOCK) {
            if (currentProcess != null && currentProcess.isAlive()) {
                // 子プロセス（VDMJ）も含めて停止する
                currentProcess.descendants().forEach(ProcessHandle::destroyForcibly);
                currentProcess.destroyForcibly();
                consoleBuffer.append("\n[WebUI] ユーザー操作により探索を中断しました。\n");
            }
        }
        sendJson(exchange, 200, "{\"status\":\"stopping\"}");
    }

    /**
     * 現在の実行状態・コンソールログ・出力ファイル内容を JSON で返す。
     */
    private static void handleStatus(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
            return;
        }

        boolean isRunning;
        Integer exitCode;
        long elapsedMs;
        String modelLabel;
        String consoleLog;

        synchronized (LOCK) {
            isRunning = running;
            exitCode = lastExitCode;
            if (startedAtMs == 0L) {
                elapsedMs = 0L;
            } else if (isRunning) {
                elapsedMs = System.currentTimeMillis() - startedAtMs;
            } else {
                elapsedMs = Math.max(0L, finishedAtMs - startedAtMs);
            }
            modelLabel = currentModelLabel;
            consoleLog = consoleBuffer.toString();
        }

        // 実行完了時（または初回読み込み時）に出力ファイルを読み込む
        String summary = isRunning ? "" : readFileSafe(WORK_DIR.resolve("statistics_summary.txt"));
        String foundTrace = isRunning ? "" : readFileSafe(WORK_DIR.resolve("found_trace.txt"));
        String errorReport = isRunning ? "" : readFileSafe(WORK_DIR.resolve("error_report.txt"));
        CsvPreview transitionPreview = isRunning ? CsvPreview.empty()
                : readCsvPreview(WORK_DIR.resolve("transition_log.csv"));
        CsvPreview variablePreview = isRunning ? CsvPreview.empty()
                : readCsvPreview(WORK_DIR.resolve("variable_history.csv"));

        StringBuilder sb = new StringBuilder();
        sb.append('{');
        sb.append("\"running\":").append(isRunning).append(',');
        sb.append("\"exitCode\":").append(exitCode == null ? "null" : exitCode).append(',');
        sb.append("\"elapsedMs\":").append(elapsedMs).append(',');
        sb.append("\"modelLabel\":\"").append(escapeJson(modelLabel)).append("\",");
        sb.append("\"consoleLog\":\"").append(escapeJson(consoleLog)).append("\",");
        sb.append("\"summary\":\"").append(escapeJson(summary)).append("\",");
        sb.append("\"foundTrace\":\"").append(escapeJson(foundTrace)).append("\",");
        sb.append("\"errorReport\":\"").append(escapeJson(errorReport)).append("\",");
        sb.append("\"transitionLog\":").append(transitionPreview.toJson()).append(',');
        sb.append("\"variableHistory\":").append(variablePreview.toJson());
        sb.append('}');

        sendJson(exchange, 200, sb.toString());
    }

    /**
     * 出力ファイルをそのままダウンロードさせる。
     */
    private static void handleDownload(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendText(exchange, 405, "text/plain; charset=UTF-8", "Method Not Allowed");
            return;
        }
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        String fileName = query.get("file");
        if (fileName == null || !ALLOWED_OUTPUT_FILES.contains(fileName)) {
            sendText(exchange, 400, "text/plain; charset=UTF-8", "許可されていないファイル名です");
            return;
        }
        Path target = WORK_DIR.resolve(fileName).normalize();
        if (!Files.isRegularFile(target)) {
            sendText(exchange, 404, "text/plain; charset=UTF-8", "ファイルが存在しません");
            return;
        }
        byte[] bytes = Files.readAllBytes(target);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Disposition", "attachment; filename=\"" + fileName + "\"");
        String contentType = fileName.endsWith(".csv") ? "text/csv; charset=UTF-8" : "text/plain; charset=UTF-8";
        sendBytes(exchange, 200, contentType, bytes);
    }

    /**
     * サブプロセスとして ArsMain を実行し、標準出力・標準エラーをバッファへ蓄積する。
     */
    private static void executeArsMain(String vdmPath, String maxDepth, String maxRuns,
            String stagnantThreshold, String timeoutSec) {
        String javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        String cp = "bin" + File.pathSeparator + "jar" + File.separator + "vdmj-4.6.0.jar";

        ProcessBuilder pb = new ProcessBuilder(
                javaBin,
                "-Dfile.encoding=UTF-8",
                "-cp", cp,
                "com.fujitsu.robot.ArsMain",
                vdmPath,
                maxDepth,
                maxRuns,
                stagnantThreshold,
                timeoutSec);
        pb.directory(WORK_DIR.toFile());
        pb.redirectErrorStream(true);

        int exitCode = -1;
        try {
            Process proc = pb.start();
            synchronized (LOCK) {
                currentProcess = proc;
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    synchronized (LOCK) {
                        consoleBuffer.append(line).append('\n');
                    }
                }
            }
            exitCode = proc.waitFor();
        } catch (Exception e) {
            synchronized (LOCK) {
                consoleBuffer.append("[WebUI Error] ").append(e.getMessage()).append('\n');
            }
        } finally {
            synchronized (LOCK) {
                currentProcess = null;
                running = false;
                lastExitCode = exitCode;
                finishedAtMs = System.currentTimeMillis();
                cleanupTempFile();
            }
        }
    }

    private static void cleanupTempFile() {
        if (tempModelFile != null) {
            try {
                Files.deleteIfExists(tempModelFile);
            } catch (IOException ignored) {
            }
            tempModelFile = null;
        }
    }

    private static void clearOutputFiles() {
        for (String name : ALLOWED_OUTPUT_FILES) {
            try {
                Files.deleteIfExists(WORK_DIR.resolve(name));
            } catch (IOException ignored) {
            }
        }
    }

    private static String sanitizeInt(String val, String fallback) {
        if (val == null || val.isBlank())
            return fallback;
        try {
            int parsed = Integer.parseInt(val.trim());
            return String.valueOf(Math.max(0, parsed));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String readFileSafe(Path path) {
        if (!Files.isRegularFile(path))
            return "";
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * CSV ファイルをプレビュー用に最大 MAX_PREVIEW_CSV_ROWS 行まで読み込む。
     */
    private static CsvPreview readCsvPreview(Path path) {
        if (!Files.isRegularFile(path))
            return CsvPreview.empty();
        List<String> lines = new ArrayList<>();
        int totalRows = 0;
        try (BufferedReader br = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String header = br.readLine();
            if (header == null)
                return CsvPreview.empty();
            lines.add(header);
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty())
                    continue;
                totalRows++;
                if (totalRows <= MAX_PREVIEW_CSV_ROWS) {
                    lines.add(line);
                }
            }
        } catch (IOException e) {
            return CsvPreview.empty();
        }
        return new CsvPreview(String.join("\n", lines), totalRows, totalRows > MAX_PREVIEW_CSV_ROWS);
    }

    private static class CsvPreview {
        final String csv;
        final int totalRows;
        final boolean truncated;

        CsvPreview(String csv, int totalRows, boolean truncated) {
            this.csv = csv;
            this.totalRows = totalRows;
            this.truncated = truncated;
        }

        static CsvPreview empty() {
            return new CsvPreview("", 0, false);
        }

        String toJson() {
            return "{\"csv\":\"" + escapeJson(csv) + "\",\"totalRows\":" + totalRows + ",\"truncated\":" + truncated
                    + "}";
        }
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new HashMap<>();
        if (raw == null || raw.isEmpty())
            return map;
        String[] pairs = raw.split("&");
        for (String pair : pairs) {
            int idx = pair.indexOf('=');
            if (idx >= 0) {
                String key = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8);
                String val = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
                map.put(key, val);
            }
        }
        return map;
    }

    private static String readBody(InputStream is) throws IOException {
        return new String(is.readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        sendText(exchange, status, "application/json; charset=UTF-8", json);
    }

    private static void sendText(HttpExchange exchange, int status, String contentType, String text)
            throws IOException {
        sendBytes(exchange, status, contentType, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendBytes(HttpExchange exchange, int status, String contentType, byte[] bytes)
            throws IOException {
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", contentType);
        headers.set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    /**
     * JSON 文字列リテラル用に特殊文字をエスケープする。
     */
    private static String escapeJson(String s) {
        if (s == null)
            return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }
}
