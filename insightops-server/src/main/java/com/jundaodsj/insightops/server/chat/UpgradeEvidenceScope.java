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
    private static final Pattern BUSINESS = Pattern.compile("业务(?:功能|流程|场景|端到端)?(?:测试|验证|实测|回归|验收|用例)");
    private static final Pattern MISSING = Pattern.compile(
            "(?:无执行记录|没有执行记录|未提供|没有提供|未给出|未说明|未交代|未记录|缺少|缺失|未披露|无从|无法确认|不清楚|未知|未见|没有记录|无记录|无测试记录|缺记录|未有记录|是否.{0,8}(?:执行|测试|开展)|没有.*证据)");
    private static final Pattern NOT_RUN = Pattern.compile(
            "(?:未曾|未|没有|没|从未|不曾)(?:在[^，。；]{1,20})?(?:开始|启动|执行|开展|进行|跑|运行|做|测过|测试)|未测|没测|未做");
    private static final Pattern FAIL = Pattern.compile("未通过|不通过|没有通过|没通过|没有成功|未成功|失败|报错|全败|[一二三四五六七八九1-9]败");
    private static final Pattern RAN = Pattern.compile(
            "(?:已|实际|曾|完成)(?:经)?(?:执行|运行|测|开展|进行|跑|做)|(?:执行|跑|运行)了|通过|成功|全过|实测|执行的|均过");
    private static final Pattern EXCLUDED = Pattern.compile("(?:明确排除(?:了)?|未曾|不会|不予|没有|未|不)(?:将.{1,30})?(?:回移|回迁|移植|向后移植)");
    private static final Pattern ABSENCE = Pattern.compile("不包含|不具备|没有该|缺少该|不存在该|不含该");
    private static final Pattern ACTION = Pattern.compile(
            "建议|应当|需要|应先|请先|后续应|务必|拟于|尚待|将要|打算|如果|计划|索取|核查|核对|确认是否|观察是否|本次研究|本次分析");
    private static final Pattern NO_FAILURE = Pattern.compile(
            "(?:并无|没有|无|零|未见|未出现|未发生|未发现|未新增|0[项个例]?)(?:任何|新的?|新增的?|其他|更多|发生|出现|再|额外的?){0,4}失败");
    private static final Pattern PASS = Pattern.compile("通过|成功|全过|均过|[一二三四五六七八九1-9]过|全绿|全部合格");
    private static final Pattern UNIVERSAL = Pattern.compile("全部|全数|全都|全过|全败|全通过|全绿|均|都|无一例外");
    private static final Pattern HISTORY = Pattern.compile(
            "无需|无须|不必|不需要|不用|不要|不应|禁止|取消|免做|无意|并未|未曾|不再|不需|免于|不复现|不定位|不修复|不复测|不回归|跳过|不做|未做|没有做|未进行|未执行|不建议|不能|不予"
            + "|曾|已经|此前|之前|上次|历史|上轮|上一轮|上周|昨日|昨天|以往|上个月|过去|当时|原先|仍然?失败|仍未通过|未能解决|无效|都做过|过但|已(?:在|经|尝试|做|完成|进行|执行|复现|定位|修复|复测|回归)|(?:复现|定位|修复|复测|回归)(?:了|过)");
    private static final Pattern NEXT_ACTION = Pattern.compile("[，,](?:后续|下一步|接下来|建议|请|仍需|需要)");
    private static final Pattern RETEST = Pattern.compile("(?:建议|请|应当|需要|务必|直接|后续|安排).{0,24}(?:复测|重测|重新执行|复验|重跑)");
    private static final Pattern HEADING = Pattern.compile("(?:业务(?:测试|验证|回归|验收)(?:执行)?(?:状态|情况|结论|结果)?[：:]\\s*)?(?:项目)?(?:已|未)执行业务测试[。.]?");
    private static final Pattern OTHER_CHECK = Pattern.compile("编译|构建|单测|单元测试|静态检查");
    private static final Pattern[] STEPS = {
            Pattern.compile("复现"), Pattern.compile("定位|排查|根因"), Pattern.compile("修复|修正|修补"),
            Pattern.compile("复测|重测|重跑|重验|再验|重新验证"), Pattern.compile("回归")
    };

    private static boolean coversSteps(String text) {
        // A past attempt or a negated sequence cannot discharge work still to do.
        var pending = new StringBuilder();
        for (String sentence : text.split("[。；;\\n]")) {
            if (HISTORY.matcher(sentence).find()) {
                var restart = NEXT_ACTION.matcher(sentence);
                if (!restart.find()) continue;
                sentence = sentence.substring(restart.start() + 1);
                if (HISTORY.matcher(sentence).find()) continue;
            }
            pending.append(sentence).append('\n');
        }
        text = pending.toString();
        int offset = 0;
        for (Pattern step : STEPS) {
            var match = step.matcher(text);
            if (!match.find(offset)) return false;
            offset = match.end();
        }
        return true;
    }

    enum Execution { NO_RECORD, NOT_RUN, RAN }
    enum Outcome { UNSPECIFIED, SOME_PASSED, SOME_FAILED, ALL_PASSED, ALL_FAILED, MIXED }

    record Evidence(Execution execution, Set<String> versions, boolean business, Outcome outcome) {
        boolean failed() {
            return outcome == Outcome.SOME_FAILED || outcome == Outcome.ALL_FAILED || outcome == Outcome.MIXED;
        }

        boolean passed() {
            return outcome == Outcome.SOME_PASSED || outcome == Outcome.ALL_PASSED || outcome == Outcome.MIXED;
        }

        boolean applies(String version) {
            return version.isEmpty() || versions.isEmpty() || versions.contains(version);
        }

        boolean unsupportedResult(Evidence claim) {
            return claim.failed() && !failed() || claim.passed() && !passed()
                    || claim.outcome == Outcome.ALL_PASSED && failed()
                    || claim.outcome == Outcome.ALL_FAILED && passed();
        }

        String description() {
            if (execution == Execution.NOT_RUN) return "业务测试尚未执行";
            if (outcome == Outcome.MIXED) return "业务测试既有通过也有失败";
            if (failed()) return "业务测试已执行，有失败记录";
            if (passed()) return "业务测试已执行，有通过记录";
            return "业务测试已执行，具体结果未注明";
        }
    }

    private static Evidence evidence(String text) {
        var versions = new LinkedHashSet<String>();
        boolean failed = false, passed = false, allPassed = false, allFailed = false;
        boolean business = BUSINESS.matcher(text).find();
        Execution state = Execution.NO_RECORD;
        for (String clause : text.split("[，。；、,;]")) {
            if (business && OTHER_CHECK.matcher(clause).find() && !BUSINESS.matcher(clause).find()) continue;
            var action = ACTION.matcher(clause);
            if (action.find()) clause = clause.substring(0, action.start());
            if (clause.isBlank() || MISSING.matcher(clause).find()) continue;
            clause = NO_FAILURE.matcher(clause).replaceAll("");
            if (NOT_RUN.matcher(clause).find()) {
                if (state != Execution.RAN) state = Execution.NOT_RUN;
            } else {
                boolean negative = FAIL.matcher(clause).find() || clause.contains("部分通过");
                boolean positive = PASS.matcher(FAIL.matcher(clause).replaceAll("")).find();
                if (negative || positive || RAN.matcher(clause).find()) state = Execution.RAN;
                failed |= negative;
                passed |= positive;
                allFailed |= negative && UNIVERSAL.matcher(clause).find();
                allPassed |= positive && UNIVERSAL.matcher(clause).find();
            }
        }
        // Never transfer outcomes to another version, including a version with no test record.
        VERSION.matcher(text).results().forEach(m -> versions.add(m.group()));
        if (versions.size() > 1) return new Evidence(Execution.NO_RECORD, versions, business, Outcome.UNSPECIFIED);
        Outcome result = Outcome.UNSPECIFIED;
        if (failed && passed) result = Outcome.MIXED;
        else if (failed) result = allFailed ? Outcome.ALL_FAILED : Outcome.SOME_FAILED;
        else if (passed) result = allPassed ? Outcome.ALL_PASSED : Outcome.SOME_PASSED;
        return new Evidence(state, versions, business, result);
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
                + "未测项目应安排首次测试，缺记录时先索取记录。针对明确失败再复现、定位、修复、复测并做关联回归。逐个核对版本。未通过说明执行过，未提供记录不能证明未执行。本次研究的动作另列，不能作为历史依据。\n";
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
                var source = testSources.get(ref);
                if (source != null && source.business() && source.applies(target) && RETEST.matcher(line).find()
                        && !line.matches(".*(?:若|如已|如果|不应|无需|不必|不要|不能|并非|而非|不宜|不是|并未).*")) {
                    if (source.execution() == Execution.NOT_RUN) {
                        warnings.add(ref + " 记录为尚未执行，请安排首次测试，不应预设已有结果可复测。");
                    } else if (source.execution() == Execution.NO_RECORD) {
                        warnings.add(ref + " 执行情况未知，请先索取业务测试记录，再判断是否需要复测。");
                    }
                }
                if (excludedBackports.contains(ref) && ABSENCE.matcher(line).find()
                        && !line.matches(".*(?:无法|不能|不可|并不|不代表|不等于).*")) {
                    warnings.add(ref + " 未回移不代表目标版本缺少相应功能或其他实现。");
                }
            }
            // Check the factual prefix even when the sentence continues with a recommendation.
            var marker = ACTION.matcher(line);
            String assertion = marker.find() ? line.substring(0, marker.start()).strip() : line;
            boolean statusOnly = assertion.matches("(?:\\[[^]]+]\\s*)?(?:业务(?:测试|验证)(?:状态|情况)?[：:]\\s*)?"
                    + "(?:已执行|未执行|尚未开始|全部通过|全通过|部分通过|全部失败|均失败|均通过|全部未通过)[。.]?");
            boolean statusHeading = statusOnly && i > 0 && lines.get(i - 1).matches("业务(?:验证|测试)(?:执行)?(?:状态|情况|结果)?[：:]?");
            if (!BUSINESS.matcher(assertion).find() && !statusHeading) continue;
            if (assertion.matches(".*(?:复现|排查|定位|观察|复测|重跑|再验)[^，。]*业务测试.*")) continue;
            Evidence claim = evidence(assertion);
            if (claim.execution() == Execution.NO_RECORD) continue;
            String cited = (HEADING.matcher(assertion.strip()).matches() || statusOnly && !REFERENCE.matcher(assertion).find())
                    && i + 1 < lines.size()
                    ? lines.get(i + 1) : assertion;
            var ref = REFERENCE.matcher(cited);
            String key = ref.find() ? ref.group() : "";
            Evidence fact = testSources.get(key);
            if (fact == null || fact.execution() == Execution.NO_RECORD || !fact.business()) {
                String reason = testSources.values().stream().anyMatch(f -> f.business()
                        && f.applies(target) && f.execution() != Execution.NO_RECORD)
                        ? "请使用对应版本已有的业务测试记录标注来源。"
                        : "没有明确记录时，业务测试情况未知。";
                warnings.add("第 " + (i + 1) + " 个非空行 " + key + " 的测试判断缺少同句编号支持。" + reason);
                continue;
            }
            var detail = evidence(cited);
            if (!claim.versions().stream().allMatch(fact::applies) || !detail.versions().stream().allMatch(fact::applies)
                    || claim.versions().isEmpty() && !fact.applies(target)) {
                warnings.add(key + " 版本不符，请核对适用范围，不能用其他版本的记录确认目标版本结果。");
            } else if (fact.execution() != claim.execution()
                    || detail.execution() != Execution.NO_RECORD && fact.execution() != detail.execution()) {
                warnings.add(key + " 执行状态冲突，请核对原文。材料记录为" + fact.description() + "。");
            } else if (fact.unsupportedResult(claim) || fact.unsupportedResult(detail)) {
                warnings.add(key + " 业务测试结果与原材料冲突或超出记录。材料记录为" + fact.description() + "。");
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
                    .filter(line -> VERSION.matcher(line).results().allMatch(version -> fact.applies(version.group())))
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
