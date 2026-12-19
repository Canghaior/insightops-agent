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
            + "|曾|已经|此前|之前|(?:上一?|前一?)(?:次|轮)|历史|上周|昨日|昨天|以往|上个月|过去|当时|原先|仍然?失败|仍未通过|未能解决|无效|都做过|过但|已(?:在|经|尝试|做|完成|进行|执行|复现|定位|修复|复测|回归)|(?:复现|定位|修复|复测|回归)(?:了|过)");
    private static final Pattern NEXT_ACTION = Pattern.compile("[，,](?:后续|下一步|接下来|建议|请|仍需|需要)");
    private static final Pattern RETEST = Pattern.compile("(?:建议|请|应当|需要|务必|直接|后续|安排).{0,24}(?:复测|重测|重新执行|复验|重跑)");
    private static final Pattern HEADING = Pattern.compile("(?:业务(?:测试|验证|回归|验收)(?:执行)?(?:状态|情况|结论|结果)?[：:]\\s*)?(?:项目)?(?:已|未)执行业务测试[。.]?");
    private static final Pattern OTHER_CHECK = Pattern.compile("编译|构建|单测|单元测试|静态检查");
    private static final Pattern[] STEPS = {
            Pattern.compile("复现"), Pattern.compile("定位|排查|根因"), Pattern.compile("修复|修正|修补"),
            Pattern.compile("复测|重测|重跑|重验|再验|重新验证"), Pattern.compile("回归")
    };

    private static final Pattern ROUND = Pattern.compile("(上一?|前一?|本|这|当前|最新)(?:轮|次)(?!研究|分析)");
    private static final Pattern ITEM = Pattern.compile(
            "(?<subject>.*?)(?<outcome>未通过|不通过|没有通过|失败|报错|未执行|没有执行|未运行|未测|通过|成功|合格)$");
    private static final Pattern COUNT = Pattern.compile(
            "(?<!第)([0-9]{1,6}|[零一二两三四五六七八九十]{1,3})(?:个|项|例|条)(?:业务测试|用例)?(?:已|均|全部)?$");
    private static final Pattern SCOPE_WORD = Pattern.compile(
            "^(?:已|全部|其他|其余|剩余|每项|另|其中|均|都|全|全数|仅|只有|部分|本轮|当前|项目|一共|总计|验证|功能|业务|测试|结果|未|没有|尚|已执行|均已|现已|实际|全部已|全部都|已经|并未|全都|已全部|成功|全部均){0,4}$");

    enum ItemStatus { PASSED, FAILED, PENDING }

    /** Preserve individually named checks and explicit quantities; never infer the unreported remainder. */
    record Detail(Map<String, ItemStatus> items, Map<ItemStatus, Integer> counts, boolean incomplete, boolean ambiguous) {
        boolean conflicts(Detail claim) {
            if (ambiguous || claim.ambiguous) return true;
            for (var entry : claim.items.entrySet()) {
                if (!items.isEmpty() && items.get(entry.getKey()) != entry.getValue()) return true;
            }
            for (var entry : claim.counts.entrySet()) {
                var known = counts.get(entry.getKey());
                if (known != null && !known.equals(entry.getValue())) return true;
            }
            return false;
        }

        String describe() {
            var entries = new java.util.ArrayList<String>();
            for (var status : ItemStatus.values()) {
                String outcome = switch (status) {
                    case PASSED -> "通过";
                    case FAILED -> "失败";
                    case PENDING -> "未执行";
                };
                if (counts.containsKey(status)) entries.add(counts.get(status) + " 项" + outcome);
                items.forEach((name, value) -> {
                    if (value == status) entries.add(name + outcome);
                });
            }
            if (incomplete) entries.add("存在未执行项，不能判定全部通过");
            return entries.isEmpty() ? "" : "（" + String.join("、", entries) + "）";
        }
    }

    private static int quantity(String number) {
        if (Character.isDigit(number.charAt(0))) return Integer.parseInt(number);
        String digits = "零一二三四五六七八九";
        int value = 0;
        for (char c : number.replace('两', '二').toCharArray()) {
            if (c == '十') value = Math.max(value, 1) * 10;
            else value += digits.indexOf(c);
        }
        return value;
    }

    private static boolean addItem(String clause, Map<String, ItemStatus> items, Map<ItemStatus, Integer> counts) {
        var match = ITEM.matcher(clause.replaceAll("\\s+", ""));
        if (!match.matches()) return false;
        String subject = REFERENCE.matcher(match.group("subject")).replaceAll("");
        subject = VERSION.matcher(subject).replaceAll("").strip();
        String result = match.group("outcome");
        ItemStatus state = NOT_RUN.matcher(result).find() ? ItemStatus.PENDING
                : FAIL.matcher(result).find() ? ItemStatus.FAILED : ItemStatus.PASSED;
        var number = COUNT.matcher(subject);
        if (number.find() && !subject.contains("第")) {
            int value = quantity(number.group(1));
            Integer old = counts.putIfAbsent(state, value);
            return old != null && old != value;
        }
        subject = BUSINESS.matcher(subject).replaceAll("")
                .replaceFirst("^(?:记录|情况|结果|状态|结论)[：:]", "")
                .replaceFirst("^(?:其中|中|仅|只有|的|本轮|当前|本次|上轮|上次|此外|另有|[：:])+", "")
                .replaceFirst("(?:已|已经|均|全部|都|的|用例|场景|检查|测试|流程|项的结果|结果为)+$", "");
        if (subject.length() > 20 || SCOPE_WORD.matcher(subject).matches() || subject.contains("修复") || subject.contains("执行")
                || subject.matches(".*[数量个项例条].*") && !subject.startsWith("第")) return false;
        if (!subject.matches("[\\p{IsHan}A-Za-z0-9_、-]{2,20}")) return false;
        boolean conflict = false;
        for (String name : subject.split(ITEM_SEPARATOR)) {
            if (name.isBlank()) continue;
            ItemStatus old = items.putIfAbsent(name, state);
            conflict |= old != null && old != state;
        }
        return conflict;
    }

    private static final Pattern WAIVED = Pattern.compile(
            "(?:可|可以|允许|能够|应|直接|建议)?(?:省略|省去|略过|免除|豁免|跳过|取消)|可选|非必需|不强制|视情况|不需要|不必|无需");
    private static final Pattern WRONG_TIME = Pattern.compile(
            "(?:修复|修正|修补)(?:之|以)?前.{0,15}(?:复测|重测|重跑)|(?:复测|重测|重跑).{0,16}(?:修复|修正|修补)(?:之|以)?前"
            + "|(?:先|优先)(?:做|进行)?回归.{0,16}(?:复测|重测)");
    private static final Pattern WRONG_OBJECT = Pattern.compile(
            "无关|不相关|不受影响|其他项目|其[他它]版本|已通过项|成功项|通过的?用例|仅通过|跳过失败");
    private static final Pattern STEP = Pattern.compile("复现|定位|排查|根因|修复|修正|修补|复测|重测|重跑|重验|再验|重新验证|回归");

    private static final String ITEM_SEPARATOR = "、|和|以及|与|及";
    private static final Pattern ALL_FAILURES = Pattern.compile(
            "(?:全部|所有|每个|每一项|各|全部的|所有的)?(?:原有?|本轮|当前)?(?:全部|所有)?"
            + "(?:失败|未通过)(?:的)?(?:项目|项|用例|检查项|场景|流程|测试|案例|问题)?");
    private static final Pattern FRONT_OBJECT = Pattern.compile("(?:针对|对|将|把)(.+?)(?:进行|做|逐项|逐个|分别)*$");

    // Per source, version and current round. Only retest verbs can add coverage;
    // mentions in a later regression or elsewhere in the answer cannot fill gaps.
    private static boolean coversRetests(Detail detail, Set<String> covered, String before, String after) {
        String target = after.split("并|随后|然后|再做|再对|之后|后做|后再|再复测|再重测|回归", 2)[0]
                .replaceAll("\\s+", "").replaceFirst("(?:与|和|及|、)$", "");
        var front = FRONT_OBJECT.matcher(before);
        if (front.find()) {
            String focus = front.group(1);
            // “仅对 X 复测原失败项” limits a collective object to X.
            if (target.isBlank() || ALL_FAILURES.matcher(target).matches()) target = focus;
        }
        target = target.replaceFirst("^(?:只|仅|针对|逐项|逐一|逐个|分别|在相同条件下)+", "");
        if (ALL_FAILURES.matcher(target).matches()) return true;
        var items = detail.items;
        if (!items.containsValue(ItemStatus.FAILED)) {
            // A bare retest can refer to an undifferentiated failure, never a named subset.
            return target.isEmpty() && items.isEmpty() && detail.counts.getOrDefault(ItemStatus.FAILED, 1) == 1;
        }
        var batch = new LinkedHashSet<String>();
        for (String item : target.split(ITEM_SEPARATOR)) {
            if (!items.containsKey(item)) {
                // A qualifier after a named check does not extend it to all failures.
                boolean originalFailure = item.startsWith("原") && item.matches(".+失败(?:项|用例|场景|流程)");
                item = item.replaceFirst("(?:原?失败(?:项|用例|场景|流程)|项|用例|场景|流程|测试)$", "");
                if (originalFailure && !items.containsKey(item)) {
                    item = item.substring(1);
                }
            }
            if (items.get(item) != ItemStatus.FAILED) return false;
            batch.add(item);
        }
        covered.addAll(batch);
        return covered.size() >= detail.counts.getOrDefault(ItemStatus.FAILED, 0)
                && items.entrySet().stream().allMatch(e -> e.getValue() != ItemStatus.FAILED || covered.contains(e.getKey()));
    }

    private static boolean coversSteps(String text, Evidence fact) {
        int next = 0;
        var covered = new LinkedHashSet<String>();
        for (String sentence : text.split("[。；;\\n]")) {
            // A new recommendation can follow an account of an earlier attempt.
            var restart = NEXT_ACTION.matcher(sentence);
            if (restart.find() && HISTORY.matcher(sentence.substring(0, restart.start())).find()) {
                sentence = sentence.substring(restart.start() + 1);
            }
            // A completed check used as a regression object is not a past-tense recommendation.
            String actions = sentence.replaceAll("(?:已经|已)(?:经验证)?通过的?(?=关联|相关|既有|其他|场景|流程)", "");
            if (HISTORY.matcher(actions).find() || WAIVED.matcher(actions).find()
                    || WRONG_TIME.matcher(actions).find()) continue;
            var token = STEP.matcher(actions);
            while (token.find() && next < STEPS.length) {
                if (!STEPS[next].matcher(token.group()).matches()) continue;
                if (next >= 3) {
                    int start = Math.max(actions.lastIndexOf('，', token.start()), actions.lastIndexOf(',', token.start())) + 1;
                    int end = token.end();
                    while (end < actions.length() && "，,".indexOf(actions.charAt(end)) == -1) end++;
                    if (WRONG_OBJECT.matcher(actions.substring(start, end)).find()) continue;
                    if (next == 3 && !coversRetests(fact.detail, covered,
                            actions.substring(start, token.start()), actions.substring(token.end(), end))) continue;
                }
                next++;
            }
        }
        return next == STEPS.length;
    }


    enum Execution { NO_RECORD, NOT_RUN, RAN }
    enum Outcome { UNSPECIFIED, SOME_PASSED, SOME_FAILED, ALL_PASSED, ALL_FAILED, MIXED }

    record Evidence(Execution execution, Set<String> versions, boolean business, Outcome outcome, Detail detail, Evidence previous) {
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
            return detail.conflicts(claim.detail)
                    || detail.incomplete && (claim.outcome == Outcome.ALL_PASSED || claim.outcome == Outcome.ALL_FAILED)
                    || claim.failed() && !failed() || claim.passed() && !passed()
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
        // Partition explicit historical/current statements before computing the outcome.
        StringBuilder previous = new StringBuilder(), current = new StringBuilder();
        boolean past = false;
        for (String segment : text.split("(?=(?:上轮|上一轮|前一轮|上次|本轮|本次|这轮|当前轮|最新轮))")) {
            var when = ROUND.matcher(segment);
            if (when.find()) past = when.group(1).matches("上一?|前一?");
            (past ? previous : current).append(segment);
        }
        boolean business = BUSINESS.matcher(text).find();
        var versions = new LinkedHashSet<String>();
        VERSION.matcher(text).results().forEach(m -> versions.add(m.group()));
        Evidence old = previous.isEmpty() ? null : summarize(previous.toString(), versions, business, null);
        if (old != null && current.toString().matches(".*(?:本轮|这轮|本次|当前轮|最新轮).*")) {
            return summarize(current.toString(), versions, business, old);
        }
        return summarize(text, versions, business, null);
    }

    private static Evidence summarize(String text, Set<String> versions, boolean business, Evidence previous) {
        var items = new LinkedHashMap<String, ItemStatus>();
        var counts = new LinkedHashMap<ItemStatus, Integer>();
        boolean incomplete = false, ambiguous = false;
        boolean failed = false, passed = false, allPassed = false, allFailed = false;
        Execution state = Execution.NO_RECORD;
        for (String clause : text.split("[，。；,;]|(?<=失败|通过|成功|合格|未测|报错|未执行|未运行)、")) {
            if (business && OTHER_CHECK.matcher(clause).find() && !BUSINESS.matcher(clause).find()) continue;
            var action = ACTION.matcher(clause);
            if (action.find()) clause = clause.substring(0, action.start());
            if (clause.isBlank() || MISSING.matcher(clause).find()) continue;
            clause = NO_FAILURE.matcher(clause).replaceAll("");
            ambiguous |= addItem(clause, items, counts);
            if (NOT_RUN.matcher(clause).find()) {
                if (!clause.matches(".*(?:修复|复测|回归验证).*")) incomplete = true;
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
        Detail detail = new Detail(items, counts, incomplete && state == Execution.RAN, ambiguous);
        if (versions.size() > 1 || ambiguous) {
            return new Evidence(Execution.NO_RECORD, versions, business, Outcome.UNSPECIFIED, detail, previous);
        }
        Outcome result = Outcome.UNSPECIFIED;
        if (failed && passed) result = Outcome.MIXED;
        else if (failed) result = allFailed ? Outcome.ALL_FAILED : Outcome.SOME_FAILED;
        else if (passed) result = allPassed ? Outcome.ALL_PASSED : Outcome.SOME_PASSED;
        return new Evidence(state, versions, business, result, detail, previous);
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
                + "未测项目应安排首次测试，缺记录时先索取记录。针对明确失败再复现、定位、修复、复测并做关联回归。逐个核对版本。未通过说明执行过，未提供记录不能证明未执行。"
                + "业务验证状态写项目在材料中已有的执行结果并附编号。本次研究的动作另列，主语写明本次研究，不要单独写未执行业务测试。\n";
    }

    // Preserve adjacent headings, but never let a second source borrow the first source's outcome.
    private static java.util.List<String> statements(String answer) {
        var statements = new java.util.ArrayList<String>();
        String active = "";
        for (String raw : answer.lines().toList()) {
            String line = raw.replace("*", "").strip().replaceFirst("^[-#•]+\\s*", "");
            if (line.isEmpty()) {
                active = "";
                continue;
            }
            var refs = REFERENCE.matcher(line);
            int start = 0;
            boolean first = true;
            boolean suffix = false;
            while (refs.find()) {
                if (first) {
                    String prefix = line.substring(0, refs.start());
                    suffix = BUSINESS.matcher(prefix).find() && (RAN.matcher(prefix).find()
                            || FAIL.matcher(prefix).find() || NOT_RUN.matcher(prefix).find());
                }
                if (suffix) {
                    statements.add(line.substring(start, refs.end()).strip());
                    start = refs.end();
                    first = false;
                    continue;
                }
                if (!first && !line.substring(start, refs.start()).matches("\\[[^]]+]\\s*")) {
                    statements.add(line.substring(start, refs.start()).strip());
                    start = refs.start();
                }
                first = false;
            }
            String tail = line.substring(start).strip();
            if (first && !active.isEmpty() && (RETEST.matcher(tail).find() || ACTION.matcher(tail).lookingAt())) {
                tail = active + " " + tail;
            }
            if (!tail.isBlank() && !tail.matches("[。；,，;]+")) statements.add(tail);
            var sources = REFERENCE.matcher(line).results().map(m -> m.group()).distinct().toList();
            active = sources.size() == 1 ? sources.getFirst() : "";
        }
        return statements;
    }

    private static boolean deniesFeature(String line) {
        for (String clause : line.split("[，,。；;]")) {
            var absence = ABSENCE.matcher(clause);
            if (!absence.find() || clause.matches(".*(?:无法|不能|不可|并不|不代表|不等于|不能说明|尚不确定).*")) continue;
            String object = clause.substring(absence.end());
            if (object.matches(".*(?:回移|回迁|移植|补丁|变更集|提交|路径).*")
                    && !object.matches(".*(?:功能|能力|特性|所有实现).*")) continue;
            return true;
        }
        return false;
    }

    String review(String answer) {
        if (labels.isEmpty()) return "";
        var warnings = new LinkedHashSet<String>();
        var lines = statements(answer);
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
                if (excludedBackports.contains(ref) && deniesFeature(line)) {
                    warnings.add(ref + " 未回移不代表目标版本缺少相应功能或其他实现。");
                }
            }
            // Check the factual prefix even when the sentence continues with a recommendation.
            // Separate the observation from an explicit non-inference or a proposed
            // verification criterion. Keep any factual result before the qualifier.
            line = line.replaceAll("[，,；;。](?:不能据此(?:证明|推断|认定|确认|说明)|不证明)[^，,；;。]*", "");
            line = line.replaceAll("((?:复测|重测|重跑|重新执行)[^，,；;。]*)[，,]确认(?:结果转为|[^，,；;。]{0,20}是否)[^，,；;。]*", "$1");
            if (!HISTORY.matcher(line).find()) {
                line = line.replaceAll("((?:修复|修正|修补)后(?:复测|重测|重跑|重新执行)[^，,；;。]*)[，,]确认(?:仍然?(?:全部|均|都)?|全部|均|都)通过(?=[。；;]|$)", "$1");
            }
            var marker = ACTION.matcher(line);
            String assertion = marker.find() ? line.substring(0, marker.start()).strip() : line;
            boolean statusOnly = assertion.matches("(?:\\[[^]]+]\\s*)?(?:业务(?:测试|验证)(?:状态|情况)?[：:]\\s*)?"
                    + "(?:已执行|未执行|尚未开始|全部通过|全通过|部分通过|部分失败|全部失败|均失败|均通过|全部未通过)[。.]?");
            boolean statusHeading = statusOnly && i > 0 && lines.get(i - 1).matches("业务(?:验证|测试)(?:执行)?(?:状态|情况|结果)?[：:]?");
            boolean namedCheck = REFERENCE.matcher(assertion).results().map(m -> testSources.get(m.group()))
                    .filter(java.util.Objects::nonNull).anyMatch(source -> source.detail.items.keySet()
                            .stream().anyMatch(assertion::contains));
            if (!BUSINESS.matcher(assertion).find() && !statusHeading && !namedCheck) continue;
            if (assertion.matches(".*(?:复现|排查|定位|观察|复测|重跑|再验)[^，。]*业务测试.*")
                    && !HISTORY.matcher(assertion).find()) continue;
            // A section title is a status, not the name of an additional test case.
            Evidence claim = evidence(statusOnly ? assertion.replaceFirst("业务(?:测试|验证)(?:状态|情况)?[：:]\\s*", "") : assertion);
            if (claim.execution() == Execution.NO_RECORD) continue;
            String cited = (HEADING.matcher(assertion.strip()).matches() || statusOnly && !REFERENCE.matcher(assertion).find())
                    && i + 1 < lines.size()
                    ? lines.get(i + 1) : assertion;
            var ref = REFERENCE.matcher(cited);
            String key = ref.find() ? ref.group() : "";
            if (key.isEmpty() && assertion.matches("未执行业务测试[。.]?")
                    && cited.matches("本次(?:研究|分析)(?:仅|只)[^。]*未执行(?:任何)?业务测试(?:或回归测试)?[。.]?")) {
                // Clarify a heading about this analysis without overwriting project history.
                warnings.add("“未执行业务测试”指本次研究未运行测试。项目的实际测试结果应按各版本的材料分别核对。");
                continue;
            }
            Evidence fact = testSources.get(key);
            if (fact != null && !fact.business() && namedCheck && !BUSINESS.matcher(assertion).find()) {
                // A version mentioned only as a gap does not describe the cited check.
                String factual = java.util.Arrays.stream(assertion.split("[，。；,;]"))
                        .filter(part -> !MISSING.matcher(part).find()).collect(Collectors.joining("，"));
                if (fact.execution() == claim.execution() && fact.versions().equals(evidence(factual).versions())
                        && !fact.unsupportedResult(claim) && !fact.detail.ambiguous()) continue;
            }
            if (fact != null && fact.previous != null && claim.previous != null
                    && (fact.previous.execution() != claim.previous.execution()
                    || fact.previous.unsupportedResult(claim.previous))) {
                warnings.add(key + " 历史轮次的测试结果与材料不符，请分别核查各轮记录。");
            }
            if (fact != null && fact.previous != null && assertion.matches(".*(?:上轮|上一轮|上次|前一轮).*")
                    && !assertion.matches(".*(?:本轮|本次|这轮|当前轮|最新轮).*")) fact = fact.previous;
            if (fact != null && fact.detail.ambiguous()) {
                warnings.add(key + " 同一测试对象或计数有矛盾，结果待核查。");
                continue;
            }
            if (fact == null || fact.execution() == Execution.NO_RECORD || !fact.business()) {
                String reason = testSources.values().stream().anyMatch(f -> f.business()
                        && f.applies(target) && f.execution() != Execution.NO_RECORD)
                        ? "请使用对应版本已有的业务测试记录标注来源。"
                        : "没有明确记录时，业务测试情况未知。";
                warnings.add("第 " + (i + 1) + " 个非空行" + (key.isEmpty() ? "" : " " + key + " ")
                        + "的测试判断缺少同句编号支持。" + reason);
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
                warnings.add(key + " 业务测试结果与原材料冲突或超出记录。请核查对象、分项数和测试轮次。材料记录为"
                        + fact.description() + fact.detail.describe() + "。");
            }
        }
        return warnings.isEmpty() ? "" : "\n\n**来源复核提示**\n" + String.join("\n", warnings);
    }

    String followUp(String answer) {
        if (labels.isEmpty()) return "";
        var steps = new StringBuilder();
        var statements = statements(answer);
        testSources.forEach((ref, fact) -> {
            if (!fact.business() || !fact.failed() || !fact.applies(target)) return;
            String advice = statements.stream().filter(line -> line.contains(ref))
                    .filter(line -> VERSION.matcher(line).results().allMatch(version ->
                            fact.applies(version.group()) && (target.isEmpty() || target.equals(version.group()))))
                    .collect(Collectors.joining("\n"));
            if (coversSteps(advice, fact)) return;
            steps.append("\n\n").append(ref).append(" 建议按记录中的版本、环境和输入复现失败项，保留预期、实际结果及日志。")
                    .append("\n\n").append(ref).append(" 对照基线和失败链路定位根因，区分代码、配置与测试环境差异。")
                    .append("\n\n").append(ref).append(" 确认根因后实施最小修复并补充覆盖该问题的用例。")
                    .append("\n\n").append(ref).append(" 修复后在相同条件下逐项复测原失败场景，核对实际结果。")
                    .append("\n\n").append(ref).append(" 对已通过场景和受影响的关联流程做回归测试，记录新结果后再评估兼容性。");
        });
        return steps.isEmpty() ? "" : "\n\n**失败项处置建议（待执行）**" + steps;
    }
}
