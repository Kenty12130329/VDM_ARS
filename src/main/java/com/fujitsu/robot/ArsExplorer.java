package com.fujitsu.robot;

import com.fujitsu.vdmj.values.Value;
import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * ソルバーを一切使用せず、VDMJインタプリタを直接制御してランダム探索を行うクラス。
 * 各ステップで状態変数を取得し、モデルに合わせた引数生成と不変条件チェックをJava側で行う。
 */
public class ArsExplorer implements AutoCloseable {

    private final VDMController controller;
    private final List<String> targetOperations;
    private final String modelName;
    private final String vdmPath;

    /**
     * 遷移ログと変数履歴を統一管理するためのエントリ（IDDFS側と同一形式での出力用）。
     */
    private static class TransitionEntry {
        final int step;
        final String operationName;
        final String result;
        final Map<String, String> stateAfter;

        TransitionEntry(int step, String operationName, String result, Map<String, String> stateAfter) {
            this.step = step;
            this.operationName = operationName;
            this.result = result;
            this.stateAfter = stateAfter;
        }
    }

    // ログ記録用のデータ
    private final List<TransitionEntry> transitionEntries = new ArrayList<>();
    private final Map<String, Integer> operationExecutionCounts = new LinkedHashMap<>();
    private int totalSteps = 0;
    private boolean violationDetected = false;
    private String violationMessage = "";
    private boolean convergenceReached = false;
    private boolean timeoutReached = false;

    public ArsExplorer(String jarPath, String vdmPath, String transitionCsvPath) throws Exception {
        this.vdmPath = vdmPath;
        this.controller = new ArsVDMController(jarPath, vdmPath);
        this.targetOperations = loadOperations(vdmPath, transitionCsvPath);
        for (String op : this.targetOperations) {
            this.operationExecutionCounts.put(op, 0);
        }

        // モデル名の判定（book / convenipayment / hemodialysis）
        String lowerVdm = vdmPath.toLowerCase();
        if (lowerVdm.contains("book")) {
            this.modelName = "book";
        } else if (lowerVdm.contains("convenipayment")) {
            this.modelName = "convenipayment";
        } else if (lowerVdm.contains("hemodialysis")) {
            this.modelName = "hemodialysis";
        } else {
            this.modelName = "unknown";
        }

        System.out.println("[ARS] Loaded " + targetOperations.size() + " operations: " + targetOperations);
        System.out.println("[ARS] Target model: " + modelName);
    }

    private List<String> loadOperations(String vdmPath, String csvPath) {
        if (csvPath != null && new File(csvPath).exists()) {
            List<String> ops = loadOperationsFromCsv(csvPath);
            if (!ops.isEmpty()) {
                System.out.println("[ARS] Operations loaded from CSV: " + csvPath);
                return ops;
            }
        }

        System.out.println("[ARS] CSV not found or empty. Extracting operations directly from " + vdmPath + "...");
        List<String> extracted = extractOperationsFromVdmpp(vdmPath);
        System.out.println("[ARS] Dynamically extracted operations: " + extracted);
        return extracted;
    }

    private List<String> extractOperationsFromVdmpp(String vdmPath) {
        List<String> ops = new ArrayList<>();
        try {
            String content = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(vdmPath)), "UTF-8");
            int opIdx = content.indexOf("operations");
            if (opIdx != -1) {
                String opSection = content.substring(opIdx);
                int endIdx = -1;
                for (String sec : new String[] { "functions", "values", "types", "end " }) {
                    int idx = opSection.indexOf(sec);
                    if (idx != -1 && (endIdx == -1 || idx < endIdx)) {
                        endIdx = idx;
                    }
                }
                if (endIdx != -1) {
                    opSection = opSection.substring(0, endIdx);
                }

                java.util.regex.Pattern p = java.util.regex.Pattern.compile("public\\s+([A-Za-z0-9_]+)\\s*:");
                java.util.regex.Matcher m = p.matcher(opSection);
                while (m.find()) {
                    String name = m.group(1);
                    if (!ops.contains(name)) {
                        ops.add(name);
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("[ARS] Failed to extract operations from VDM-PP: " + e.getMessage());
        }
        return ops;
    }

    /**
     * transition.csvから操作名を読み込む。
     */
    private List<String> loadOperationsFromCsv(String csvPath) {
        List<String> ops = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new FileReader(csvPath))) {
            String line;
            boolean isHeader = true;
            while ((line = br.readLine()) != null) {
                if (isHeader) {
                    isHeader = false;
                    continue;
                }
                String[] parts = line.split(",");
                if (parts.length > 0 && !parts[0].trim().isEmpty()) {
                    ops.add(parts[0].trim());
                }
            }
        } catch (IOException e) {
            System.err.println("[ARS] Failed to load transition CSV: " + e.getMessage());
        }
        return ops;
    }

    /**
     * ランダム探索を実行する（デフォルトの収束閾値 200 ステップを使用）。
     * 
     * @param maxDepth 各パスでの最大深さ
     * @param maxRuns  最大試行回数
     */
    public void explore(int maxDepth, int maxRuns) {
        explore(maxDepth, maxRuns, 200);
    }

    /**
     * 収束判定閾値を指定してランダム探索を実行する（時間上限なし）。
     *
     * @param maxDepth          各パスでの最大深さ
     * @param maxRuns           最大試行回数
     * @param stagnantThreshold 収束判定とする連続未増加ステップ数
     */
    public void explore(int maxDepth, int maxRuns, int stagnantThreshold) {
        explore(maxDepth, maxRuns, stagnantThreshold, 0);
    }

    /**
     * 収束判定閾値および時間上限（秒）を指定してランダム探索を実行する。
     * 時間上限に達した場合は安全に探索を終了し、統計・ログ・未実行操作レポートを出力する。
     *
     * @param maxDepth          各パスでの最大深さ
     * @param maxRuns           最大試行回数
     * @param stagnantThreshold 収束判定とする連続未増加ステップ数
     * @param timeoutSec        時間上限（秒）。0以下の場合は無制限
     */
    public void explore(int maxDepth, int maxRuns, int stagnantThreshold, int timeoutSec) {
        long startTime = System.currentTimeMillis();
        long deadlineMs = (timeoutSec > 0) ? (startTime + timeoutSec * 1000L) : Long.MAX_VALUE;
        Random rand = new Random();
        ConvergenceChecker convergenceChecker = new ConvergenceChecker(stagnantThreshold);

        System.out.println("[ARS] Starting Random Search... Max Runs: " + maxRuns
                + ", Max Depth: " + maxDepth
                + ", Stagnant Threshold: " + stagnantThreshold
                + ", Timeout: " + (timeoutSec > 0 ? timeoutSec + "s" : "Unlimited"));

        // ログファイルのクリア
        clearLogFiles();

        String prevMarking = "-";
        String prevOp = "-";

        for (int run = 1; run <= maxRuns; run++) {
            if (violationDetected || convergenceReached || timeoutReached) {
                break;
            }
            if (System.currentTimeMillis() >= deadlineMs) {
                timeoutReached = true;
                System.out.println("[ARS] Time budget (" + timeoutSec + "s) reached before run " + run + ". Stopping cleanly.");
                break;
            }

            System.out.println(String.format("[ARS Progress] Run %d/%d | Total Steps: %d | Check Objects: %d | Stagnant: %d / %d",
                    run, maxRuns, totalSteps, convergenceChecker.getVisitedCount(), convergenceChecker.getStagnantSteps(), stagnantThreshold));
            try {
                // VDMJプロセスの（再）初期化
                controller.init();
            } catch (Exception e) {
                System.err.println("[ARS] Failed to initialize VDMJ: " + e.getMessage());
                e.printStackTrace();
                break;
            }

            List<String> runPath = new ArrayList<>();
            runPath.add("[Initial State]");

            // 初期状態の変数取得と不変条件チェック
            Map<String, Value> variables;
            try {
                variables = controller.getVariables();
            } catch (Exception e) {
                System.err.println("[ARS] Failed to get initial variables: " + e.getMessage());
                continue;
            }

            if (checkInvariants(variables)) {
                violationDetected = true;
                System.out.println("[ARS] Invariant violation detected at run " + run + ", initial state!");
                System.out.println("[ARS] Reason: " + violationMessage);
                saveFoundTrace("InitialState", 0, runPath, variables);
                break;
            }

            for (int step = 1; step <= maxDepth; step++) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    timeoutReached = true;
                    System.out.println("[ARS] Time budget (" + timeoutSec + "s) reached at run " + run + ", step " + step + ". Stopping cleanly.");
                    break;
                }
                String currentMarking = formatMarking(variables);

                // 1. ランダムな操作を選択して実行を試みる
                boolean actionTaken = false;
                List<String> shuffledOps = new ArrayList<>(targetOperations);
                Collections.shuffle(shuffledOps, rand);

                for (String opName : shuffledOps) {
                    // 2. 引数のランダム生成
                    String args = generateRandomArgs(opName, variables, rand);
                    String command = opName + (args.isEmpty() ? "()" : "(" + args + ")");

                    // 3. 事前条件チェック
                    try {
                        boolean isPreOK = controller.checkPrecondition(command);
                        if (isPreOK) {
                            // チェック対象（Check Object）の構築と収束判定
                            CheckObject currentObj = new CheckObject(prevMarking, prevOp, currentMarking, opName);
                            convergenceChecker.registerCheckObject(currentObj);

                            if (convergenceChecker.isConverged()) {
                                convergenceReached = true;
                                System.out.println("[ARS] Convergence criterion met at run " + run + ", step " + step + ".");
                                System.out.println("[ARS] No new Check Objects discovered in consecutive " + stagnantThreshold + " steps.");
                                break;
                            }

                            // 4. 操作の実行と実行後の状態変数取得
                            controller.executeCommand(command);
                            Map<String, Value> nextVariables = controller.getVariables();
                            Map<String, String> stateAfterMap = toStringMap(nextVariables);

                            // 5. 状態取得まで正常完了した場合のみステップ数・実行回数を加算
                            totalSteps++;
                            operationExecutionCounts.put(opName, operationExecutionCounts.getOrDefault(opName, 0) + 1);
                            runPath.add(command);
                            actionTaken = true;

                            // 6. 不変条件（Invariant）のチェック（最優先の即時停止）
                            if (checkInvariants(nextVariables)) {
                                violationDetected = true;
                                int depth0Indexed = step - 1;
                                transitionEntries.add(new TransitionEntry(totalSteps, command, "Violation", stateAfterMap));
                                System.out.println("[ARS] Invariant violation detected at run " + run + ", step " + step + " (depth " + depth0Indexed + ")!");
                                System.out.println("[ARS] Reason: " + violationMessage);

                                // トレース出力（IDDFSと統一形式）
                                saveFoundTrace(opName, depth0Indexed, runPath, nextVariables);
                            } else {
                                transitionEntries.add(new TransitionEntry(totalSteps, command, "Success", stateAfterMap));
                            }

                            variables = nextVariables;
                            prevMarking = currentMarking;
                            prevOp = opName;
                            break; // 実行に成功したら次のステップへ進む
                        }
                    } catch (Exception e) {
                        // VDMJ実行中に不変条件違反(Error 4130)が直接発生した場合は違反として即時捕捉
                        String msg = e.getMessage();
                        if (msg != null && (msg.contains("Error 4130") || msg.contains("Instance invariant violated"))) {
                            violationDetected = true;
                            totalSteps++;
                            operationExecutionCounts.put(opName, operationExecutionCounts.getOrDefault(opName, 0) + 1);
                            runPath.add(command);
                            int depth0Indexed = step - 1;
                            violationMessage = "VDMJ Invariant Violation: " + msg;
                            Map<String, String> stateMap = toStringMap(variables);
                            transitionEntries.add(new TransitionEntry(totalSteps, command, "Violation", stateMap));
                            System.out.println("[ARS] Invariant violation detected by VDMJ at run " + run + ", step " + step + " (depth " + depth0Indexed + ")!");
                            System.out.println("[ARS] Reason: " + violationMessage);
                            saveFoundTrace(opName, depth0Indexed, runPath, variables);
                            actionTaken = true;
                            break;
                        }
                        // 事前条件不一致やその他実行時エラー時は次の操作候補を試行
                    }
                }

                if (violationDetected || convergenceReached || timeoutReached) {
                    break;
                }

                if (!actionTaken) {
                    // すべての操作が実行不可能（デッドエンド）
                    totalSteps++;
                    transitionEntries.add(new TransitionEntry(totalSteps, "Dead End", "Dead End", toStringMap(variables)));
                    break;
                }
            }
        }

        long elapsedTime = System.currentTimeMillis() - startTime;
        List<String> deadOperations = getDeadOperations();
        exportStatistics(elapsedTime, maxDepth, convergenceChecker);
        exportTransitionLog();
        exportVariableHistory();
        exportErrorReport(deadOperations);

        System.out.println("[ARS] Search finished in " + elapsedTime + " ms.");
        System.out.println("[ARS] Total Steps Executed: " + totalSteps);
        System.out.println("[ARS] Visited Unique Check Objects: " + convergenceChecker.getVisitedCount());
        System.out.println("[ARS] Violation Detected: " + violationDetected);
        System.out.println("[ARS] Convergence Reached: " + convergenceReached);
        if (!deadOperations.isEmpty()) {
            System.out.println("[ARS] Dead Operations (Never Executed): " + deadOperations);
        }
    }

    /**
     * 不変条件の評価
     */
    private boolean checkInvariants(Map<String, Value> variables) {
        if ("book".equals(modelName)) {
            // inv forall s in set student_login_status & card(s.borrowing_books) <= 1;
            Value studentLoginStatusVal = variables.get("student_login_status");
            if (studentLoginStatusVal != null) {
                String studentLoginStatus = studentLoginStatusVal.toString();
                // System.out.println("  [Debug] student_login_status: " + studentLoginStatus);

                // ネストされた括弧を考慮して mk_student(...) を正しく切り出す
                List<String> students = new ArrayList<>();
                int idx = 0;
                while ((idx = studentLoginStatus.indexOf("mk_student(", idx)) != -1) {
                    int start = idx;
                    int parenDepth = 1;
                    int end = -1;
                    for (int i = idx + 11; i < studentLoginStatus.length(); i++) {
                        char c = studentLoginStatus.charAt(i);
                        if (c == '(')
                            parenDepth++;
                        else if (c == ')') {
                            parenDepth--;
                            if (parenDepth == 0) {
                                end = i + 1;
                                break;
                            }
                        }
                    }
                    if (end != -1) {
                        students.add(studentLoginStatus.substring(start, end));
                        idx = end;
                    } else {
                        break;
                    }
                }

                for (String studentStr : students) {
                    // System.out.println("    [Debug] parsed student record: " + studentStr);
                    // studentStr 内の mk_token の出現回数をカウント
                    int tokenCount = 0;
                    int tokenIdx = 0;
                    while ((tokenIdx = studentStr.indexOf("mk_token", tokenIdx)) != -1) {
                        tokenCount++;
                        tokenIdx += 8;
                    }
                    // human_name に mk_token が使われているのでそれを除いた分が borrowing_books。
                    // 従って、card(borrowing_books) = tokenCount - 1
                    int borrowingCount = tokenCount - 1;
                    // System.out.println("    [Debug] borrowingCount: " + borrowingCount);
                    if (borrowingCount > 1) {
                        violationMessage = "Student has borrowed " + borrowingCount
                                + " books (Limit: 1). Student record: " + studentStr;
                        return true;
                    }
                }
            }
        } else if ("convenipayment".equals(modelName)) {
            // pending_invoices と paid_invoices の重複チェック
            Value pendingVal = variables.get("pending_invoices");
            Value paidVal = variables.get("paid_invoices");
            if (pendingVal != null && paidVal != null) {
                String pendingStr = pendingVal.toString();
                String paidStr = paidVal.toString();

                List<Invoice> pendingList = parseInvoices(pendingStr);
                List<Invoice> paidList = parseInvoices(paidStr);

                for (Invoice pinv : pendingList) {
                    for (Invoice qinv : paidList) {
                        // 重複チェック
                        boolean isDuplicate = false;
                        if (pinv.dueDateOrCompCode == null) {
                            // ConveniPayment.vdmpp (2引数) の場合: IDのみで比較
                            isDuplicate = pinv.custId.equals(qinv.custId);
                        } else {
                            // ConveniPayment44 (3引数) の場合: company_code と customer_id で比較
                            isDuplicate = pinv.custId.equals(qinv.custId)
                                    && pinv.dueDateOrCompCode.equals(qinv.dueDateOrCompCode);
                        }
                        if (isDuplicate) {
                            violationMessage = "Duplicate invoice found in both pending and paid: ID=" + pinv.custId;
                            return true;
                        }
                    }
                }
            }
        } else if ("hemodialysis".equals(modelName)) {
            return checkHemodialysisInvariants(variables);
        }
        return false;
    }

    /**
     * ABZ 2016 血液透析装置モデルの7つの安全不変条件（INV-1 〜 INV-7）を評価する。
     */
    private boolean checkHemodialysisInvariants(Map<String, Value> variables) {
        try {
            boolean selfTestPassed = parseBoolVar(variables, "self_test_passed");
            boolean concentrateReady = parseBoolVar(variables, "concentrate_ready");
            boolean tubingRinsed = parseBoolVar(variables, "tubing_rinsed");
            boolean patientConnected = parseBoolVar(variables, "patient_connected");
            long accumulatedUf = parseLongVar(variables, "accumulated_uf");

            String[] act = parseRecordFields(variables, "actuators", "mk_ActuatorState");
            String[] sen = parseRecordFields(variables, "sensors", "mk_SensorReading");
            String[] par = parseRecordFields(variables, "params", "mk_TreatmentParams");
            String[] pat = parseRecordFields(variables, "current_patient", "mk_PatientProfile");

            if (act == null || sen == null || par == null || pat == null) {
                return false;
            }

            boolean bloodPump = Boolean.parseBoolean(act[0]);
            boolean ufPump = Boolean.parseBoolean(act[1]);
            boolean bypass = Boolean.parseBoolean(act[2]);
            boolean venousClamp = Boolean.parseBoolean(act[3]);
            boolean heparinPump = Boolean.parseBoolean(act[4]);

            long actualTemp = Long.parseLong(sen[2]);
            boolean airDetected = Boolean.parseBoolean(sen[3]);
            boolean bloodLeak = Boolean.parseBoolean(sen[4]);

            long paramUfVol = Long.parseLong(par[2]);
            long maxUfVol = Long.parseLong(pat[1]);
            boolean heparinAllowed = Boolean.parseBoolean(pat[3]);

            // INV-1: 準備未完了での血液ポンプ稼働禁止
            if (bloodPump && !(selfTestPassed && concentrateReady && tubingRinsed && patientConnected)) {
                violationMessage = "INV-1 violated: blood_pump_running=true before preparation/connection complete";
                return true;
            }
            // INV-2: 気泡検知時の即時停止および静脈クランプ閉鎖
            if (airDetected && (bloodPump || !venousClamp)) {
                violationMessage = "INV-2 violated: air_detected=true without blood pump stop and venous clamp closed";
                return true;
            }
            // INV-3: 漏血検知時のUF停止およびバイパス強制
            if (bloodLeak && (ufPump || !bypass)) {
                violationMessage = "INV-3 violated: blood_leak_detected=true without UF stop and dialysate bypass";
                return true;
            }
            // INV-4: 温度異常時のバイパス強制
            if ((actualTemp < 330 || actualTemp > 400) && !bypass) {
                violationMessage = "INV-4 violated: abnormal actual_temp=" + actualTemp + " without dialysate bypass";
                return true;
            }
            // INV-5: ヘパリン禁忌患者への投与禁止
            if (heparinPump && !heparinAllowed) {
                violationMessage = "INV-5 violated: heparin_pump_running=true for heparin-contraindicated patient";
                return true;
            }
            // INV-6: 累積除水量の上限保護
            if (accumulatedUf > paramUfVol || accumulatedUf > maxUfVol) {
                violationMessage = "INV-6 violated: accumulated_uf=" + accumulatedUf
                        + " exceeds limit (param=" + paramUfVol + ", patient_max=" + maxUfVol + ")";
                return true;
            }
            // INV-7: 重大アラーム(severity=2)発生中の治療ポンプ停止保証
            Value alarmsVal = variables.get("active_alarms");
            if (alarmsVal != null) {
                String alarmsStr = alarmsVal.toString();
                java.util.regex.Matcher am = java.util.regex.Pattern
                        .compile("mk_AlarmRecord\\(\\s*\\d+\\s*,\\s*2\\s*,")
                        .matcher(alarmsStr);
                if (am.find() && (bloodPump || ufPump)) {
                    violationMessage = "INV-7 violated: critical alarm (severity=2) active while pump running";
                    return true;
                }
            }
        } catch (Exception e) {
            // パース不能な中間状態は無視
        }
        return false;
    }

    private boolean parseBoolVar(Map<String, Value> variables, String name) {
        Value v = variables.get(name);
        return v != null && "true".equalsIgnoreCase(v.toString().trim());
    }

    private long parseLongVar(Map<String, Value> variables, String name) {
        Value v = variables.get(name);
        if (v == null) return 0L;
        return Long.parseLong(v.toString().trim());
    }

    private String[] parseRecordFields(Map<String, Value> variables, String varName, String ctorName) {
        Value v = variables.get(varName);
        if (v == null) return null;
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(ctorName + "\\(([^\\)]+)\\)");
        java.util.regex.Matcher m = p.matcher(v.toString());
        if (!m.find()) return null;
        String[] parts = m.group(1).split(",");
        for (int i = 0; i < parts.length; i++) {
            parts[i] = parts[i].trim();
        }
        return parts;
    }

    private static class Invoice {
        String custId;
        String dueDateOrCompCode;

        Invoice(String c, String d) {
            this.custId = c;
            this.dueDateOrCompCode = d;
        }
    }

    private List<Invoice> parseInvoices(String str) {
        List<Invoice> list = new ArrayList<>();
        // 2つまたは3つの引数を持つ mk_invoice を探す
        // 例: mk_invoice(123456, 3000)
        // 例: mk_invoice(123456, 100001, 3000)
        java.util.regex.Pattern p = java.util.regex.Pattern
                .compile("mk_invoice\\(\\s*(\\d+)\\s*,\\s*(?:(\\d+)\\s*,\\s*)?(\\d+)\\s*\\)");
        java.util.regex.Matcher m = p.matcher(str);
        while (m.find()) {
            if (m.group(2) != null) {
                // 3つの引数の場合
                list.add(new Invoice(m.group(1), m.group(2)));
            } else {
                // 2つの引数の場合
                list.add(new Invoice(m.group(1), null));
            }
        }
        return list;
    }

    /**
     * ランダムな引数を生成する
     */
    private String generateRandomArgs(String opName, Map<String, Value> variables, Random rand) {
        if ("book".equals(modelName)) {
            if ("borrow_book".equals(opName)) {
                // borrowable_books からランダムに選択
                Value borrowableBooksVal = variables.get("borrowable_books");
                if (borrowableBooksVal != null) {
                    String borrowable = borrowableBooksVal.toString();
                    List<String> tokens = new ArrayList<>();
                    java.util.regex.Pattern p = java.util.regex.Pattern.compile("mk_token\\(\"[^\"]+\"\\)");
                    java.util.regex.Matcher m = p.matcher(borrowable);
                    while (m.find()) {
                        tokens.add(m.group());
                    }
                    if (!tokens.isEmpty()) {
                        return tokens.get(rand.nextInt(tokens.size()));
                    }
                }
                return "mk_token(\"book_A\")";
            } else if ("return_book".equals(opName)) {
                // borrowed_books からランダムに選択
                Value borrowedBooksVal = variables.get("borrowed_books");
                if (borrowedBooksVal != null) {
                    String borrowed = borrowedBooksVal.toString();
                    List<String> tokens = new ArrayList<>();
                    java.util.regex.Pattern p = java.util.regex.Pattern.compile("mk_token\\(\"[^\"]+\"\\)");
                    java.util.regex.Matcher m = p.matcher(borrowed);
                    while (m.find()) {
                        tokens.add(m.group());
                    }
                    if (!tokens.isEmpty()) {
                        return tokens.get(rand.nextInt(tokens.size()));
                    }
                }
                return "mk_token(\"book_A\")";
            }
        } else if ("convenipayment".equals(modelName)) {
            if ("Scan".equals(opName)) {
                // ConveniPayment44_ext の Scan(comp_code, cust_id, amt, check_digit)
                long compCode = rand.nextInt(1000000);
                long custId = rand.nextInt(1000000);
                long amt = rand.nextInt(20000);
                long checkDigit = rand.nextInt(10);
                return String.format("%d, %d, %d, %d", compCode, custId, amt, checkDigit);
            } else if ("pay".equals(opName)) {
                // ConveniPayment.vdmpp (3つの引数: target_id, target_amount, check_digit)
                long targetId = rand.nextInt(1000000);
                long targetAmount = rand.nextInt(20000);
                long checkDigit = rand.nextInt(10);
                return String.format("%d, %d, %d", targetId, targetAmount, checkDigit);
            } else if ("Pay".equals(opName)) {
                Value currentSessionVal = variables.get("current_session");
                if (currentSessionVal != null) {
                    String sessionStr = currentSessionVal.toString();
                    java.util.regex.Pattern p = java.util.regex.Pattern.compile("mk_Session\\(([^\\)]+)\\)");
                    java.util.regex.Matcher m = p.matcher(sessionStr);
                    if (m.find()) {
                        String[] parts = m.group(1).split(",\\s*");
                        String amtStr = null;
                        if (parts.length == 7) {
                            amtStr = parts[4]; // ConveniPayment44
                        } else if (parts.length == 6) {
                            amtStr = parts[3]; // ConveniPayment
                        }
                        if (amtStr != null) {
                            try {
                                long amount = Long.parseLong(amtStr.trim());
                                if (amount > 0) {
                                    if (rand.nextBoolean()) {
                                        return String.valueOf(amount);
                                    } else {
                                        return String.valueOf(amount + 1000);
                                    }
                                }
                            } catch (NumberFormatException e) {
                                // Ignore
                            }
                        }
                    }
                }
                return "3000";
            }
        } else if ("hemodialysis".equals(modelName)) {
            // ABZ 2016 血液透析装置モデル向けのランダム引数生成（ソルバ不使用）
            if ("RinseAndPrime".equals(opName)) {
                int rinseVol = rand.nextInt(2001); // 0..2000 mL
                return String.valueOf(rinseVol);
            } else if ("SelectPatient".equals(opName)) {
                // 登録患者ID近傍または6桁範囲からランダム生成
                int pid = 100000 + rand.nextInt(10); // 100000..100009
                return String.valueOf(pid);
            } else if ("ConfigureTreatment".equals(opName)) {
                // 6変数の処方パラメータをランダム生成（物理整合性制約 uf_vol*60 <= uf_r*t_time を含む）
                int temp = 250 + rand.nextInt(201);     // 250..450 (25.0..45.0℃)
                int bFlow = 50 + rand.nextInt(501);     // 50..550 mL/min
                int ufVol = 50 + rand.nextInt(4451);    // 50..4500 mL
                int ufRate = 50 + rand.nextInt(2151);   // 50..2200 mL/h
                int bicarb = 15 + rand.nextInt(31);     // 15..45 mmol/L
                int tTime = 30 + rand.nextInt(371);     // 30..400 min
                return String.format("%d, %d, %d, %d, %d, %d", temp, bFlow, ufVol, ufRate, bicarb, tTime);
            } else if ("StartTherapy".equals(opName)) {
                return rand.nextBoolean() ? "true" : "false";
            } else if ("StepTreatment".equals(opName)) {
                int deltaMin = 1 + rand.nextInt(90);    // 1..90 min
                int deltaUf = 10 + rand.nextInt(691);   // 10..700 mL
                return String.format("%d, %d", deltaMin, deltaUf);
            } else if ("AdjustBloodFlow".equals(opName)) {
                int newFlow = 50 + rand.nextInt(501);   // 50..550 mL/min
                return String.valueOf(newFlow);
            } else if ("TriggerTempAlarm".equals(opName)) {
                int abnormalTemp = 200 + rand.nextInt(301); // 200..500
                return String.valueOf(abnormalTemp);
            } else if ("TriggerPressureAlarm".equals(opName)) {
                int artP = -400 + rand.nextInt(801);    // -400..400
                int venP = -100 + rand.nextInt(601);    // -100..500
                return String.format("%d, %d", artP, venP);
            } else if ("AcknowledgeAndClearAlarm".equals(opName)) {
                int code = 1 + rand.nextInt(5);         // 1..5
                return String.valueOf(code);
            } else if ("CompleteTreatment".equals(opName)) {
                int reinfuseVol = 100 + rand.nextInt(401); // 100..500 mL
                return String.valueOf(reinfuseVol);
            }
        }
        return "";
    }

    private void clearLogFiles() {
        try {
            new FileWriter("found_trace.txt", false).close();
            new FileWriter("transition_log.csv", false).close();
            new FileWriter("variable_history.csv", false).close();
            new FileWriter("statistics_summary.txt", false).close();
            new FileWriter("error_report.txt", false).close();
        } catch (IOException e) {
            System.err.println("[ARS] Failed to clear log files: " + e.getMessage());
        }
    }

    /**
     * 状態変数マップを文字列表現のマップへ変換する。
     */
    private Map<String, String> toStringMap(Map<String, Value> variables) {
        Map<String, String> map = new LinkedHashMap<>();
        if (variables != null) {
            for (Map.Entry<String, Value> entry : variables.entrySet()) {
                map.put(entry.getKey(), entry.getValue() != null ? entry.getValue().toString() : "");
            }
        }
        return map;
    }

    /**
     * CSVフィールド用のエスケープ処理（IDDFSのGraphExporterと同一仕様）。
     */
    private String escapeCSV(String value) {
        if (value == null) {
            return "";
        }
        if (value.contains(",") || value.contains("\"") || value.contains("\n") || value.contains("\r")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }

    /**
     * 不変条件違反検出時のトレースをIDDFSと同一形式で出力する。
     */
    private void saveFoundTrace(String opName, int depth0Indexed, List<String> path, Map<String, Value> finalState) {
        try (PrintWriter pw = new PrintWriter(new OutputStreamWriter(
                new FileOutputStream("found_trace.txt", true), StandardCharsets.UTF_8))) {
            pw.println("[SAFETY VIOLATION DETECTED]");
            pw.println("  Step: " + opName + " at depth " + depth0Indexed);
            pw.println("  Violations: INVARIANT_VIOLATION: " + violationMessage);
            pw.println("  State: " + toStringMap(finalState));
            pw.println("  Path:");
            for (int i = 0; i < path.size(); i++) {
                pw.println("    Step " + i + ": " + path.get(i));
            }
            pw.println();
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    /**
     * 変数状態のマップからマスキングされたマーキング文字列（トークン数・状態件数）を生成する。
     */
    private String formatMarking(Map<String, Value> variables) {
        if (variables == null || variables.isEmpty()) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Value> entry : variables.entrySet()) {
            if (sb.length() > 0) sb.append(";");
            String valStr = entry.getValue() != null ? entry.getValue().toString() : "";
            int count = countElements(valStr);
            sb.append(entry.getKey()).append("=#").append(count);
        }
        return sb.toString();
    }

    /**
     * 変数値文字列から集合・構造体のトークン数（要素数）を算出する。
     */
    private int countElements(String valStr) {
        if (valStr == null || valStr.trim().isEmpty() || valStr.equals("{}") || valStr.equals("[]")) {
            return 0;
        }
        String trimmed = valStr.trim();
        if ((trimmed.startsWith("{") && trimmed.endsWith("}")) || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            String inner = trimmed.substring(1, trimmed.length() - 1).trim();
            if (inner.isEmpty()) {
                return 0;
            }
            int depth = 0;
            int count = 1;
            for (int i = 0; i < inner.length(); i++) {
                char c = inner.charAt(i);
                if (c == '{' || c == '(' || c == '[') {
                    depth++;
                } else if (c == '}' || c == ')' || c == ']') {
                    depth--;
                } else if (c == ',' && depth == 0) {
                    count++;
                }
            }
            return count;
        }
        return 1;
    }

    /**
     * 統計サマリをIDDFSのGraphExporterと同一形式で出力する。
     */
    private void exportStatistics(long elapsedTimeMs, int maxDepth, ConvergenceChecker convergenceChecker) {
        try (PrintWriter pw = new PrintWriter(new OutputStreamWriter(
                new FileOutputStream("statistics_summary.txt", false), StandardCharsets.UTF_8))) {
            pw.println("=== 検証サマリ ===");
            pw.println();
            pw.println("実行したファイル: " + vdmPath);
            pw.println("総遷移ステップ数: " + totalSteps);
            pw.println("不変条件違反検出数: " + (violationDetected ? 1 : 0));
            pw.println("探索の深さ: " + maxDepth);
            pw.println("探索時間: " + elapsedTimeMs + " ms");
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    /**
     * 遷移ログをIDDFSのGraphExporterと同一形式（step,operation,result）で出力する。
     */
    private void exportTransitionLog() {
        try (PrintWriter pw = new PrintWriter(new OutputStreamWriter(
                new FileOutputStream("transition_log.csv", false), StandardCharsets.UTF_8))) {
            pw.println("step,operation,result");
            for (TransitionEntry entry : transitionEntries) {
                pw.println(entry.step + "," + escapeCSV(entry.operationName) + "," + entry.result);
            }
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    /**
     * 変数履歴をIDDFSのGraphExporterと同一形式（step,operation,result,各変数名）で出力する。
     */
    private void exportVariableHistory() {
        if (transitionEntries.isEmpty()) {
            return;
        }

        // 全変数名を順序を保持して収集
        Set<String> allVars = new LinkedHashSet<>();
        for (TransitionEntry entry : transitionEntries) {
            if (entry.stateAfter != null) {
                allVars.addAll(entry.stateAfter.keySet());
            }
        }

        try (PrintWriter pw = new PrintWriter(new OutputStreamWriter(
                new FileOutputStream("variable_history.csv", false), StandardCharsets.UTF_8))) {
            // ヘッダー出力
            StringBuilder header = new StringBuilder("step,operation,result");
            for (String var : allVars) {
                header.append(",").append(escapeCSV(var));
            }
            pw.println(header.toString());

            // 各ステップの変数値出力（IDDFSと同様に100文字超は省略）
            for (TransitionEntry entry : transitionEntries) {
                StringBuilder row = new StringBuilder();
                row.append(entry.step)
                        .append(",")
                        .append(escapeCSV(entry.operationName))
                        .append(",")
                        .append(entry.result);
                for (String var : allVars) {
                    String valStr = (entry.stateAfter != null && entry.stateAfter.get(var) != null)
                            ? entry.stateAfter.get(var)
                            : "";
                    if (valStr.length() > 100) {
                        valStr = valStr.substring(0, 97) + "...";
                    }
                    row.append(",").append(escapeCSV(valStr));
                }
                pw.println(row.toString());
            }
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    /**
     * 探索中に一度も実行されなかった操作（Dead Operations）の一覧を取得する。
     */
    private List<String> getDeadOperations() {
        List<String> deadOps = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : operationExecutionCounts.entrySet()) {
            if (entry.getValue() == null || entry.getValue() == 0) {
                deadOps.add(entry.getKey());
            }
        }
        return deadOps;
    }

    /**
     * 違反および未実行トランジション（Dead Operations）レポートを
     * IDDFSのGraphExporterと同一形式で error_report.txt に出力する。
     */
    private void exportErrorReport(List<String> deadOperations) {
        try (PrintWriter pw = new PrintWriter(new OutputStreamWriter(
                new FileOutputStream("error_report.txt", false), StandardCharsets.UTF_8))) {
            pw.println("違反レポート");
            pw.println();

            // 1. Dead Operations (Never Executed)
            if (deadOperations != null && !deadOperations.isEmpty()) {
                pw.println("--- Dead Operations (Never Executed) ---");
                pw.println("[WARNING] 以下の操作は探索中に一度も実行されませんでした:");
                for (String op : deadOperations) {
                    pw.println("  - " + op);
                }
                pw.println("  (これらは到達不能コード、または活性違反の可能性があります)");
                pw.println();
            }

            // 2. 遷移ログからの検出
            pw.println("--- 遷移ログからの検出 ---");
            int count = 0;
            for (TransitionEntry entry : transitionEntries) {
                if (entry.result != null && entry.result.startsWith("Violation")) {
                    count++;
                    pw.println("[VIOLATION #" + count + "]");
                    pw.println("  Operation: " + entry.operationName);
                    pw.println("  Result: " + entry.result);
                    pw.println("  State: " + entry.stateAfter);
                    pw.println();
                }
            }
            if (count == 0 && (deadOperations == null || deadOperations.isEmpty())) {
                pw.println("違反は検出されませんでした。");
            }
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    @Override
    public void close() {
        if (controller instanceof AutoCloseable) {
            try {
                ((AutoCloseable) controller).close();
            } catch (Exception e) {
                // Ignore
            }
        }
    }
}
