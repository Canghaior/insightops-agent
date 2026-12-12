package com.jundaodsj.insightops.server.localexecution;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Re-evaluate locally pinned observations on read and before either write. A model message is never an observation. */
record LocalVerification(Stage required, State status, String reason, String evidenceSha256,
                         String resultTree, List<Row> rows) {
    enum State { NOT_RUN, BLOCKED, FAILED, PASSED }
    enum Stage { TESTS, STARTUP, HTTP, BUSINESS }
    record Pin(Stage required, String digest, String document) {}
    record Spec(UUID reportId, UUID taskVersionId, Stage required, String fixtureSha256,
                int repetitions, int businessChecks, List<Trial> trials) {}
    record Trial(String label, String sampleId, boolean candidate, String sourceRevision, String patchSha256,
                 String resultTree, String buildSha256, Build build, Runtime runtime) {}
    record Build(Integer exitCode, Boolean compiled, Integer xmlFiles, Integer passed,
                 Integer failures, Integer errors, Integer skipped) {}
    record Runtime(String fixtureSha256, String artifactSha256, String logSha256, Boolean started,
                   Integer httpCode, Map<String, Boolean> checks, Map<String, String> measurements) {}
    record Row(Trial observation, State compile, State tests, State startup, State http, State business,
               State status, String reason) {}

    static Row evaluate(Trial trial, Stage required, int expected) {
        Build b = trial.build();
        State compile = State.NOT_RUN;
        State tests = State.NOT_RUN;
        String note = "";
        if (b != null) {
            compile = measured(b.compiled());
            if (compile == State.FAILED) note = "编译失败";
            else if (b.xmlFiles() == null || b.xmlFiles() <= 0) {
                tests = State.BLOCKED;
                note = "未取得测试 XML";
            } else if (invalid(b.passed()) || invalid(b.skipped()) || invalid(b.errors()) || invalid(b.failures())) {
                tests = State.BLOCKED;
                note = "测试计数不完整";
            } else if (b.errors() > 0 || b.failures() > 0) {
                tests = State.FAILED;
                note = "测试失败或出错";
            } else if (b.passed() == 0) {
                tests = State.BLOCKED;
                note = b.skipped() == 0 ? "零用例" : "全部跳过";
            } else if (b.exitCode() == null || b.exitCode() != 0) {
                tests = State.BLOCKED;
                note = "构建未正常结束";
            } else tests = State.PASSED;
        }
        Runtime runtime = trial.runtime();
        State startup = runtime == null ? State.NOT_RUN : measured(runtime.started());
        State http = runtime == null || runtime.httpCode() == null ? State.NOT_RUN : measured(runtime.httpCode() == 200);
        State business = State.NOT_RUN;
        if (runtime != null && runtime.checks() != null && !runtime.checks().isEmpty()) {
            var checks = runtime.checks();
            business = checks.containsValue(false) ? State.FAILED :
                    checks.size() == expected && checks.values().stream().allMatch(Boolean.TRUE::equals)
                            ? State.PASSED : State.BLOCKED;
        }
        var stages = List.of(compile, tests, startup, http, business);
        State result = stages.contains(State.FAILED) ? State.FAILED :
                stages.subList(0, required.ordinal() + 2).stream().allMatch(State.PASSED::equals) ? State.PASSED :
                stages.stream().allMatch(State.NOT_RUN::equals) ? State.NOT_RUN : State.BLOCKED;
        if (note.isEmpty() && result == State.BLOCKED) note = "缺少必需的验证结果";
        return new Row(trial, compile, tests, startup, http, business, result, note);
    }

    static LocalVerification inspect(LocalRunStore.Run run, Pin pin, ObjectMapper json) {
        if (pin == null) return null;
        try {
            if (!LocalWorkspaces.sha(pin.document().getBytes(StandardCharsets.UTF_8)).equals(pin.digest())) {
                return blocked(pin, "验证原件摘要不符");
            }
            var spec = json.readerFor(Spec.class).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS).<Spec>readValue(pin.document());
            if (!run.taskVersionId().equals(spec.taskVersionId()) || !run.reportId().equals(spec.reportId())
                    || spec.required() != pin.required() || spec.repetitions() < 1
                    || !sha(spec.fixtureSha256()) || (spec.required() == Stage.BUSINESS && spec.businessChecks() < 1)) {
                return blocked(pin, "任务、快照或验证要求不符");
            }
            var rows = spec.trials().stream().map(t -> evaluate(t, pin.required(), spec.businessChecks())).toList();
            var selected = rows.stream().filter(row -> row.observation().candidate()).toList();
            if (selected.size() != spec.repetitions()
                    || selected.stream().map(r -> r.observation().sampleId()).distinct().count() != selected.size()) {
                return blocked(pin, "缺少独立回放记录");
            }
            var first = selected.getFirst().observation();
            for (Row row : selected) {
                Trial trial = row.observation();
                Runtime rt = trial.runtime();
                if (trial.sampleId().isBlank() || !sha(trial.buildSha256()) || !sha(trial.patchSha256())
                        || !first.sourceRevision().equals(trial.sourceRevision()) || !first.patchSha256().equals(trial.patchSha256())
                        || !first.resultTree().equals(trial.resultTree()) || !trial.resultTree().matches("[a-f0-9]{40}")
                        || rt != null && (!sha(rt.artifactSha256()) || !sha(rt.logSha256())
                        || !spec.fixtureSha256().equals(rt.fixtureSha256()))) return blocked(pin, "回放起点、补丁、结果树或原件不一致");
            }
            if (!first.sourceRevision().equals(run.input().sourceRevision()) || !first.patchSha256().equals(run.patchSha256())) {
                return new LocalVerification(pin.required(), State.BLOCKED, "本轮起点或补丁与固定候选不同，不能沿用回放结论", pin.digest(), null, rows);
            }
            State state = selected.stream().map(Row::status).allMatch(State.PASSED::equals) ? State.PASSED :
                    selected.stream().anyMatch(r -> r.status() == State.FAILED) ? State.FAILED : State.BLOCKED;
            return new LocalVerification(pin.required(), state, state == State.PASSED ? "固定候选满足验证要求" : "固定候选未满足验证要求",
                    pin.digest(), first.resultTree(), rows);
        } catch (IOException | RuntimeException badEvidence) {
            return blocked(pin, "验证原件不完整或无法解析");
        }
    }

    private static boolean invalid(Integer value) { return value == null || value < 0; }
    private static boolean sha(String value) { return value != null && value.matches("[a-f0-9]{64}"); }
    private static State measured(Boolean value) { return value == null ? State.NOT_RUN : value ? State.PASSED : State.FAILED; }
    private static LocalVerification blocked(Pin pin, String reason) {
        return new LocalVerification(pin.required(), State.BLOCKED, reason, pin.digest(), null, List.of());
    }
}
