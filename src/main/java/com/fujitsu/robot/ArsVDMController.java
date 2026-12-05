package com.fujitsu.robot;

import com.fujitsu.vdmj.values.Value;
import com.fujitsu.vdmj.values.IntegerValue;
import java.io.*;
import java.util.*;

public class ArsVDMController implements VDMController, AutoCloseable {
    private final String jarPath;
    private final String vdmPath;
    private final String className;
    private final List<String> variableNames;
    
    private Process process;
    private BufferedReader reader;
    private BufferedWriter writer;
    private boolean hasPendingExecution = false;
    
    public ArsVDMController(String jarPath, String vdmPath) {
        this.jarPath = jarPath;
        this.vdmPath = vdmPath;
        
        String detectedClass = extractClassNameFromVdmpp(vdmPath);
        this.className = detectedClass;
        
        List<String> vars = new ArrayList<>();
        if (detectedClass.toLowerCase().contains("convenipayment")) {
            vars.add("pending_invoices");
            vars.add("paid_invoices");
            if (contentHasField(vdmPath, "current_session")) {
                vars.add("current_session");
            }
        } else if (detectedClass.toLowerCase().contains("hemodialysis")) {
            // ABZ 2016 血液透析装置モデルの全状態変数
            vars.add("phase");
            vars.add("self_test_passed");
            vars.add("concentrate_ready");
            vars.add("tubing_rinsed");
            vars.add("params_configured");
            vars.add("patient_connected");
            vars.add("params");
            vars.add("sensors");
            vars.add("actuators");
            vars.add("registered_patients");
            vars.add("current_patient");
            vars.add("active_alarms");
            vars.add("accumulated_uf");
            vars.add("elapsed_time");
            vars.add("reinfused_volume");
        } else {
            vars.add("starting");
            vars.add("student_login_status");
            vars.add("borrowable_books");
            vars.add("borrowed_books");
            vars.add("guest_user_login_status");
            vars.add("continued_login_confirmation");
        }
        this.variableNames = vars;
    }

    private String extractClassNameFromVdmpp(String vdmPath) {
        try {
            String content = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(vdmPath)), "UTF-8");
            java.util.regex.Pattern p = java.util.regex.Pattern.compile("class\\s+([A-Za-z0-9_]+)");
            java.util.regex.Matcher m = p.matcher(content);
            if (m.find()) {
                return m.group(1);
            }
        } catch (Exception e) {
            // ignore
        }
        return "ConveniPayment44";
    }

    private boolean contentHasField(String vdmPath, String fieldName) {
        try {
            String content = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(vdmPath)), "UTF-8");
            return content.contains(fieldName);
        } catch (Exception e) {
            return false;
        }
    }
    
    @Override
    public void init() throws Exception {
        if (process != null) {
            close();
        }
        
        ProcessBuilder pb = new ProcessBuilder("java", "-jar", jarPath, "-vdmpp", "-i", vdmPath);
        pb.redirectErrorStream(true);
        process = pb.start();
        
        reader = new BufferedReader(new InputStreamReader(process.getInputStream(), "UTF-8"));
        writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), "UTF-8"));
        
        // Wait until Interpreter started
        readUntilReady();
        
        // Initialize instance
        sendAndReceive("create test := new " + className + "()");
        hasPendingExecution = false;
    }
    
    private void readUntilReady() throws Exception {
        StringBuilder sb = new StringBuilder();
        long limit = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < limit) {
            if (reader.ready()) {
                int c = reader.read();
                if (c == -1) break;
                sb.append((char) c);
                String current = sb.toString();
                if (current.contains("Interpreter started")) {
                    break;
                }
            } else {
                Thread.sleep(50);
            }
        }
        readUntilPrompt();
    }
    
    private void readUntilPrompt() throws Exception {
        StringBuilder sb = new StringBuilder();
        long limit = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < limit) {
            if (reader.ready()) {
                int c = reader.read();
                if (c == -1) break;
                sb.append((char) c);
                if (endsWithPrompt(sb)) {
                    return;
                }
            } else {
                Thread.sleep(2);
            }
        }
        throw new Exception("Timeout waiting for interpreter prompt. Output so far: " + sb.toString());
    }

    /**
     * 受信バッファ末尾がVDMJのプロンプト（"> " または "MainThread> "）に到達したか判定する。
     */
    private boolean endsWithPrompt(StringBuilder sb) {
        int len = sb.length();
        if (len >= 2 && sb.charAt(len - 2) == '>' && sb.charAt(len - 1) == ' ') {
            // 先頭直後・改行直後・MainThread> のいずれかのプロンプトのみ一致とみなす
            if (len == 2) return true;
            char before = sb.charAt(len - 3);
            if (before == '\n' || before == '\r') return true;
            if (len >= 12 && sb.substring(len - 12).equals("MainThread> ")) return true;
        }
        return false;
    }

    /**
     * 送信前に残存バッファを短い安定化待機（5ms）付きで確実に破棄する。
     */
    private void clearBuffer() throws Exception {
        long lastCharTime = System.currentTimeMillis();
        while (System.currentTimeMillis() - lastCharTime < 5) {
            if (reader.ready()) {
                if (reader.read() == -1) break;
                lastCharTime = System.currentTimeMillis();
            } else {
                Thread.sleep(1);
            }
        }
    }
    
    private String sendAndReceive(String cmd) throws Exception {
        // 送信前に残っている出力を即座にクリア
        clearBuffer();
        
        writer.write(cmd);
        writer.newLine();
        writer.flush();
        
        StringBuilder sb = new StringBuilder();
        long limit = System.currentTimeMillis() + 5000;
        long lastReadTime = System.currentTimeMillis();
        
        while (System.currentTimeMillis() < limit) {
            if (reader.ready()) {
                int c = reader.read();
                if (c == -1) break;
                sb.append((char) c);
                lastReadTime = System.currentTimeMillis();
                // プロンプト（"> " / "MainThread> "）を検知したら待機せず即座に終了
                if (endsWithPrompt(sb)) {
                    break;
                }
            } else {
                // スペースなしの ">" で止まった場合のフォールバック（15ms無応答で確定）
                if (sb.length() > 0 && System.currentTimeMillis() - lastReadTime > 15) {
                    String current = sb.toString().trim();
                    if (current.equals(">") || current.endsWith("\n>") || current.endsWith("MainThread>")) {
                        break;
                    }
                }
                Thread.sleep(10);
            }
        }
        
        String output = sb.toString().trim();
        boolean stoppedInDebugger = false;
        if (output.endsWith("MainThread>")) {
            stoppedInDebugger = true;
            output = output.substring(0, output.length() - "MainThread>".length()).trim();
        } else if (output.endsWith(">")) {
            output = output.substring(0, output.length() - 1).trim();
        }

        // Precondition失敗等でVDMJデバッガ(MainThread>)に入った場合は、'c'を送ってトップレベルプロンプト(>)へ復帰させる
        if (stoppedInDebugger && !"c".equals(cmd)) {
            sendAndReceive("c");
        }
        
        if (output.startsWith("=")) {
            output = output.substring(1).trim();
        }
        
        return output;
    }
    
    @Override
    public void executeCommand(String cmd) throws Exception {
        if (hasPendingExecution) {
            // すでに checkPrecondition 内で実行されているのでスキップ
            hasPendingExecution = false;
        } else {
            sendAndReceive("print test." + cmd);
        }
    }
    
    @Override
    public boolean checkPrecondition(String cmd) throws Exception {
        // 実際に実行を試みる。事前条件を満たさない場合はErrorが発生する。
        String res = sendAndReceive("print test." + cmd);
        
        String trimmedRes = res.trim();
        if (trimmedRes.startsWith("Runtime: Error") || trimmedRes.startsWith("Error ") || 
            trimmedRes.startsWith("Error:") || trimmedRes.startsWith("FATAL:") || 
            trimmedRes.startsWith("syntax error") ||
            trimmedRes.contains("Error 4055:") || trimmedRes.contains("Error 4071:") ||
            trimmedRes.contains("Precondition failure") || trimmedRes.contains("Runtime: Error")) {
            return false;
        }
        
        // 成功した場合、実行済みフラグを立てる
        hasPendingExecution = true;
        return true;
    }


    
    @Override
    public Map<String, Value> getVariables() throws Exception {
        Map<String, Value> map = new HashMap<>();
        String res = sendAndReceive("print test");
        
        // オブジェクトダンプ行を探す (例: test = alla{#1, ...} または = ConveniPayment44{#1, ...})
        String dump = null;
        for (String line : res.split("\n")) {
            line = line.trim();
            if (line.contains("{#")) {
                dump = line;
                break;
            }
        }
        
        if (dump == null) {
            throw new Exception("Failed to find object dump in VDMJ output: " + res);
        }
        
        int braceStart = dump.indexOf('{');
        if (braceStart == -1) {
            throw new Exception("Invalid object dump format: " + dump);
        }
        
        String content = dump.substring(braceStart + 1, dump.length() - 1).trim();
        
        // オブジェクトID（例：#1）を取り除く
        int firstComma = content.indexOf(',');
        if (firstComma != -1) {
            content = content.substring(firstComma + 1).trim();
        }
        
        // カンマ区切りで各フィールドをパースする（括弧のネストを考慮）
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int bracketDepth = 0;
        int parenDepth = 0;
        boolean inQuote = false;
        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            if (c == '"' && (i == 0 || content.charAt(i-1) != '\\')) {
                inQuote = !inQuote;
            }
            if (!inQuote) {
                if (c == '{' || c == '[') bracketDepth++;
                else if (c == '}' || c == ']') bracketDepth--;
                else if (c == '(') parenDepth++;
                else if (c == ')') parenDepth--;
            }
            if (c == ',' && bracketDepth == 0 && parenDepth == 0 && !inQuote) {
                parts.add(current.toString().trim());
                current = new StringBuilder();
            } else {
                current.append(c);
            }
        }
        if (current.length() > 0) {
            parts.add(current.toString().trim());
        }
        
        for (String part : parts) {
            int colonIdx = part.indexOf(':');
            if (colonIdx != -1) {
                String name = part.substring(0, colonIdx).trim();
                String valStr = part.substring(colonIdx + 1).trim();
                if (valStr.startsWith("=")) {
                    valStr = valStr.substring(1).trim();
                }
                
                if (variableNames.contains(name)) {
                    try {
                        long val = Long.parseLong(valStr);
                        map.put(name, new IntegerValue(val));
                    } catch (NumberFormatException e) {
                        map.put(name, new StringValue(valStr));
                    }
                }
            }
        }
        
        return map;
    }
    
    @Override
    public void restoreState(Map<String, Value> state) throws Exception {
        // ランダム探索ではバックトラックを行わないため、何もしない
    }

    
    @Override
    public void close() {
        if (process != null) {
            try {
                if (process.isAlive()) {
                    writer.write("quit");
                    writer.newLine();
                    writer.flush();
                }
            } catch (Exception e) {
                // Ignore
            }
            process.destroy();
            process = null;
        }
    }
}
