package com.jundaodsj.insightops.server.chat;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Conservative cross-check for closed, numbered upgrade briefs. The user material stays untrusted. */
record UpgradeEvidenceScope(Set<String> labels, Map<String, Evidence> testSources,
                            Set<String> excludedBackports, String target) {
    private static final Pattern SOURCE = Pattern.compile("^\\[([a-zA-Z][a-zA-Z0-9_-]{0,31})]\\s*(.+)$");
    private static final Pattern REFERENCE = Pattern.compile("\\[([a-zA-Z][a-zA-Z0-9_-]{0,31})]");
    private static final Pattern VERSION = Pattern.compile("(?<![\\d.])\\d+(?:\\.\\d+){1,4}(?![\\d.])");
    private static final Pattern TARGET = Pattern.compile("(?:升级(?:到|至)|目标版(?:本)?[为是]?|到|至|→|->)\\s*[vV]?(" + VERSION + ")");
    private static final Pattern CLOSED = Pattern.compile(
            "(?:仅限|只限|仅|只|限于|严格|请限定在|请限定为)(?:可|能|允许)?(?:使用|采用|采纳|利用|用|按|依据|根据|基于|参考|依照|结合|考虑|采信|看|从|以下|下列|给定|所给|本文|这些|材料)"
            + "|(?:不|禁止|勿|不要)(?:联网|外查|检索外部|查询外部|使用外部|引入外部)|(?:以下|所给|给定|上述)(?:资料|材料|证据)为限");
    private static final Pattern TEST = Pattern.compile("测试|验证|实测|回归|验收|用例");
    private static final Pattern BUSINESS = Pattern.compile("业务(?:测试|验证|实测|回归|验收|用例)");
    private static final Pattern MISSING = Pattern.compile(
            "(?:无执行记录|没有执行记录|未提供|没有提供|未给出|未说明|未交代|未记录|缺少|缺失|未披露|无从|无法确认|不清楚|未知|未见|没有记录|无记录|无测试记录|缺记录|未有记录|是否执行|没有.*证据)");
    private static final Pattern NOT_RUN = Pattern.compile(
            "(?:未曾|未|没有|没|从未|不曾)(?:在[^，。；]{1,20})?(?:执行|开展|进行|跑|运行|做|测过|测试)|未测|没测|未做");
    private static final Pattern FAIL = Pattern.compile("未通过|不通过|没有通过|没通过|未成功|失败|报错|全败");
    private static final Pattern RAN = Pattern.compile(
            "(?:已|实际|曾|完成)(?:经)?(?:执行|运行|测|开展|进行|跑|做)|(?:执行|跑|运行)了|通过|成功|全过|实测|执行的|均过");
    private static final Pattern EXCLUDED = Pattern.compile("(?:明确排除|未曾|不会|不予|没有|未|不)(?:将.{1,30})?(?:回移|回迁|移植|向后移植)");
    private static final Pattern ABSENCE = Pattern.compile("不包含|不具备|没有该|缺少该|不存在该|不含该");
    private static final Pattern ACTION = Pattern.compile("建议|应当|需要|复现|排查|定位|观察|复测|重跑|再验|核查|核对|本次研究|本次分析");
    private static final Pattern HEADING = Pattern.compile("(?:项目)?(?:已|未)执行业务测试[。.]?");
    private static final Pattern OTHER_CHECK = Pattern.compile("编译|构建|单测|单元测试|静态检查");
    private static final Pattern[] STEPS = {
            Pattern.compile("复现"), Pattern.compile("定位|排查|根因"), Pattern.compile("修复|修正|修补"),
            Pattern.compile("复测|重测|重跑|重验|再验|重新验证"), Pattern.compile("回归")
    };

    private static boolean coversSteps(String text) {
        int offset = 0;
        for (Pattern step : STEPS) {
            var match = step.matcher(text);
            if (!match.find(offset)) return false;
            offset = match.end();
        }
        return true;
    }

    enum Execution { NO_RECORD, NOT_RUN, RAN }
    record Evidence(Execution execution, Set<String> versions, boolean failed, boolean business) {
        boolean applies(String version) {
            return version.isEmpty() || versions.isEmpty() || versions.contains(version);
        }
    }

    private static Evidence evidence(String text) {
        var versions = new LinkedHashSet<String>();
        VERSION.matcher(text).results().forEach(m -> versions.add(m.group()));
        boolean failed = false;
        boolean business = BUSINESS.matcher(text).find();
        Execution state = Execution.NO_RECORD;
        for (String clause : text.split("[，。；、,;]")) {
            if (business && OTHER_CHECK.matcher(clause).find() && !BUSINESS.matcher(clause).find()) continue;
            clause = clause.replaceAll("(?:并无|没有|无|零|未见|未出现|未发生|0[项个例]?)(?:任何)?失败", "");
            if (MISSING.matcher(clause).find() || clause.matches(".*(?:计划|拟于|尚待|将要|建议|打算|如果).*")) continue;
            if (NOT_RUN.matcher(clause).find()) {
                if (state != Execution.RAN) state = Execution.NOT_RUN;
            } else if (FAIL.matcher(clause).find() || RAN.matcher(clause).find()) {
                state = Execution.RAN;
                failed |= FAIL.matcher(clause).find();
            }
        }
        // Multiple versions in one line cannot safely share one execution state.
        if (versions.size() > 1) return new Evidence(Execution.NO_RECORD, versions, false, business);
        return new Evidence(state, versions, failed, business);
    }

    static UpgradeEvidenceScope parse(String prompt) {
        var labels = new LinkedHashSet<String>();
        var tests = new LinkedHashMap<String, Evidence>();
        var exclusions = new LinkedHashSet<String>();
        String header = prompt == null ? "" : prompt.lines().filter(line -> !SOURCE.matcher(line.strip()).matches())
                .collect(Collectors.joining("\n"));
        String target = "";
        if (header.contains("升级") && CLOSED.matcher(header).find() && !header.contains("不限于")) {
            var version = TARGET.matcher(header);
            if (version.find()) target = version.group(1);
            for (String raw : prompt.lines().toList()) {
                var source = SOURCE.matcher(raw.strip());
                if (!source.matches()) continue;
                String label = "[" + source.group(1) + "]";
                boolean duplicate = !labels.add(label);
                String fact = source.group(2);
                if (duplicate) tests.remove(label);
                else if (TEST.matcher(fact).find()) tests.put(label, evidence(fact));
                if (EXCLUDED.matcher(fact).find()) exclusions.add(label);
            }
        }
        return new UpgradeEvidenceScope(labels, tests, exclusions, target);
    }

    String guidance() {
        if (labels.isEmpty()) return "";
        return "\n本题为限定资料的升级评估。项目历史仅据用户明示事实。"
                + (testSources.isEmpty() ? "编号材料未识别到测试记录，若正文也无明示，项目业务测试情况未知。"
                : "可能涉及测试的编号为 " + String.join("、", testSources.keySet()) + "，须核实原文、逐项引用，编号本身不证明执行。")
                + "逐个核对版本。未通过说明执行过，未提供记录不能证明未执行。本次研究的动作另列，不能作为历史依据。\n";
    }

    String review(String answer) {
        if (labels.isEmpty()) return "";
        var warnings = new LinkedHashSet<String>();
        var lines = answer.lines().map(s -> s.replace("*", "").strip().replaceFirst("^[-#•]+\\s*", ""))
                .filter(s -> !s.isEmpty()).toList();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            var refs = REFERENCE.matcher(line);
            while (refs.find()) {
                String ref = refs.group();
                if (!labels.contains(ref)) warnings.add(ref + " 不在本题编号中。");
                if (excludedBackports.contains(ref) && ABSENCE.matcher(line).find()
                        && !line.matches(".*(?:无法|不能|不可|并不|不代表|不等于).*")) {
                    warnings.add(ref + " 未回移不代表目标版本缺少相应功能或其他实现。");
                }
            }
            if (!BUSINESS.matcher(line).find() || ACTION.matcher(line).find()) continue;
            Evidence claim = evidence(line);
            if (claim.execution() == Execution.NO_RECORD) continue;
            String cited = HEADING.matcher(line).matches() && i + 1 < lines.size() ? lines.get(i + 1) : line;
            var ref = REFERENCE.matcher(cited);
            String key = ref.find() ? ref.group() : "";
            Evidence fact = testSources.get(key);
            if (fact == null || fact.execution() == Execution.NO_RECORD || !fact.business()) {
                warnings.add("该项目测试判断缺少同句编号支持，请核对业务测试原始记录。没有明确记录时，业务测试情况未知。");
                continue;
            }
            var detail = evidence(cited);
            if (!claim.versions().stream().allMatch(fact::applies) || !detail.versions().stream().allMatch(fact::applies)
                    || claim.versions().isEmpty() && !fact.applies(target)) {
                warnings.add(key + " 版本不符，请核对适用范围，不能用其他版本的记录确认目标版本结果。");
            } else if (fact.execution() != claim.execution()
                    || detail.execution() != Execution.NO_RECORD && fact.execution() != detail.execution()) {
                warnings.add(key + " 执行状态冲突，请核对原文。已测但未通过与未执行含义不同。");
            }
        }
        return warnings.isEmpty() ? "" : "\n\n**来源复核提示**\n" + String.join("\n", warnings);
    }

    String followUp(String answer) {
        if (labels.isEmpty()) return "";
        var steps = new StringBuilder();
        testSources.forEach((ref, fact) -> {
            if (!fact.business() || !fact.failed() || !fact.applies(target)) return;
            String advice = answer.lines().filter(line -> line.contains(ref))
                    .collect(Collectors.joining("\n"));
            if (coversSteps(advice)) return;
            steps.append("\n\n").append(ref).append(" 建议按记录中的版本、环境和输入复现失败项，保留预期、实际结果及日志。")
                    .append("\n\n").append(ref).append(" 对照基线和失败链路定位根因，区分代码、配置与测试环境差异。")
                    .append("\n\n").append(ref).append(" 确认根因后实施最小修复并补充覆盖该问题的用例。")
                    .append("\n\n").append(ref).append(" 修复后在相同条件下逐项复测原失败场景，核对实际结果。")
                    .append("\n\n").append(ref).append(" 对已通过场景和受影响的关联流程做回归测试，记录新结果后再评估兼容性。");
        });
        return steps.isEmpty() ? "" : "\n\n**失败项处置建议（待执行）**" + steps;
    }
}
