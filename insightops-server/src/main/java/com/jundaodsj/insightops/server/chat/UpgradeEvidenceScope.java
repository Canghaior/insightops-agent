package com.jundaodsj.insightops.server.chat;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** Narrow cross-check for closed, numbered upgrade briefs. Never infer a result from a keyword. */
record UpgradeEvidenceScope(Set<String> labels, Set<String> testSources, Set<String> excludedBackports) {
    private static final Pattern SOURCE = Pattern.compile("^\\[([a-zA-Z][a-zA-Z0-9_-]{0,31})]\\s*(.+)$");
    private static final Pattern REFERENCE = Pattern.compile("\\[([a-zA-Z][a-zA-Z0-9_-]{0,31})]");
    private static final Pattern TEST = Pattern.compile("测试|验证|实测|回归|验收|用例");
    private static final Pattern CLAIM = Pattern.compile("未执行|未运行|未测|没[有做跑]|已执行|通过|失败|成功|全[过败]");
    private static final Pattern ABSENCE = Pattern.compile("不包含|不具备|没有该|缺少该|不存在该");
    private static final Pattern CLOSED = Pattern.compile("仅(按|依据|根据|使用|基于)");

    static UpgradeEvidenceScope parse(String prompt) {
        var labels = new LinkedHashSet<String>();
        var tests = new LinkedHashSet<String>();
        var exclusions = new LinkedHashSet<String>();
        if (prompt != null && prompt.contains("升级") && CLOSED.matcher(prompt).find()) {
            for (String raw : prompt.lines().toList()) {
                var source = SOURCE.matcher(raw.strip());
                if (!source.matches()) continue;
                String label = "[" + source.group(1) + "]";
                labels.add(label);
                String fact = source.group(2);
                if (TEST.matcher(fact).find()) tests.add(label);
                if (fact.contains("未回移")) exclusions.add(label);
            }
        }
        return new UpgradeEvidenceScope(labels, tests, exclusions);
    }

    String guidance() {
        if (labels.isEmpty()) return "";
        return "\n本题为限定资料的升级评估。项目历史仅据用户明示事实。"
                + (testSources.isEmpty() ? "编号材料未识别到测试记录，若正文也无明示，项目业务测试情况未知。"
                : "可能涉及测试的编号为 " + String.join("、", testSources) + "，须核实原文、逐项引用，编号本身不证明执行。")
                + "本次研究的动作另列，不能作为历史依据。\n";
    }

    String review(String answer) {
        if (labels.isEmpty()) return "";
        var warnings = new LinkedHashSet<String>();
        var lines = answer.lines().map(s -> s.replace("*", "").strip()).filter(s -> !s.isEmpty()).toList();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            var refs = REFERENCE.matcher(line);
            boolean citesTest = false;
            while (refs.find()) {
                String ref = refs.group();
                if (!labels.contains(ref)) warnings.add(ref + " 不在本题编号中。");
                if (testSources.contains(ref)) citesTest = true;
                if (excludedBackports.contains(ref) && ABSENCE.matcher(line).find()) {
                    warnings.add(ref + " 未回移不代表目标版本缺少相应功能或其他实现。");
                }
            }
            // A standalone status heading can introduce the immediately following cited result.
            if (line.matches("[- ]*[已未]执行业务测试[。]?") && i + 1 < lines.size()) {
                String next = lines.get(i + 1).replaceFirst("^- *", "");
                citesTest = testSources.stream().anyMatch(next::startsWith)
                        && (line.contains("未执行") == (next.contains("未") || next.contains("没有")));
            }
            if (line.contains("业务测试") && CLAIM.matcher(line).find() && !line.contains("本次")
                    && !line.contains("建议") && !line.contains("未知") && !citesTest) {
                warnings.add("该项目测试判断缺少同句编号支持，请核对用户原文。没有明确记录时，业务测试情况未知。");
            }
        }
        return warnings.isEmpty() ? "" : "\n\n**来源复核提示**\n" + String.join("\n", warnings);
    }
}
