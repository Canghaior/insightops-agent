package com.jundaodsj.insightops.server.chat;

import com.jundaodsj.insightops.server.repository.RepositoryAnalysisTools;
import com.jundaodsj.insightops.tool.application.registry.AgentToolNames;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** A single attempt's immutable source boundary and its concurrent dispatch record. */
public final class ResearchScope {
    private enum Mode { PROVIDED, LOCAL, OPEN }

    // Parse the source of an instruction separately from its operator. In particular,
    // 「不局限」 is not a prohibition, and 「只输出三行」 describes formatting.
    private static final Pattern NEGATED_LIMIT = Pattern.compile(
            "(?:并非|不是|不必|无需|不要|不)(?:仅限|只限|仅仅?|只|局限|限制|限定|限用|限|禁止使用|禁止|必局限)(?:能|可|于)?"
            + "|(?:不受|解除)(?:资料|来源|材料)?限制|not(?:limitedto|only)|不要求离线|无需离线|不必离线");
    private static final Pattern LIMIT = Pattern.compile(
            "(?:仅|只(?!有)|限于|限用|限定|局限|严格(?:按|依|以|根据|基于)|唯一(?:来源|依据)|"
            + "(?:不得|不要|不能|别|禁止|勿)(?:超出|越过|偏离|超越|跳出|脱离)|only|exclusively|solely)"
            + "(?!输出|返回|回答.{0,5}(?:字|行|句)|列出|展示|生成|保留|写出|禁止)");
    private static final Pattern INPUT = Pattern.compile(
            "材料|资料|证据|素材|数据|来源|文档|附件|原文|本文|文本|上下文|消息|输入|提供|随附|摘要|段落|片段|截图|题干|本题|题中|清单|引文|本条|这段|原话|范围|贴出|粘贴|粘帖|"
            + "所给|给定|所附|所列|给的|给出|给你|以下|上述|如下|下列|这些|以上|上面|下面|内容|信息|记录|文件|"
            + "supplied|provided|given|attached|following|document|input|context|material|source");
    private static final Pattern BAN = Pattern.compile(
            "禁止|不允许|不许可|不得|不能|不许|不要|无需|勿|别|严禁|不准|不可|不必|杜绝|避免|拒绝|切勿|"
            + "不(?=发起|发送|发出|向外|进行|再|联网|连网|上网|外|调|查|搜|检索|访问|使用|接入|连接|走|用|通过|向)|"
            + "donot|don't|never|without|no(?=web|external|network|internet|brows|online)");
    private static final Pattern REMOTE = Pattern.compile(
            "联网|连网|上网|外查|外搜|外网|互联网|网络|在线|外部|站外|远程|云端|外链|对外|外发|出网|出站|外联|远端|http|api请求|"
            + "github|mcp|web|internet|online|external|network|brows");
    private static final Pattern EXTRA = Pattern.compile(
            "知识库|记忆|补充资料|(?:其他|其它|额外|更多|别的|外部|之外的?|以外的?)(?:任何)?(?:材料|资料|证据|来源|信息|数据|内容|文档)"
            + "|(?:再|额外|自行)?(?:搜索|检索|查询|查找|搜集)(?:任何)?(?:材料|资料|来源)?$");
    private static final Pattern LOCAL = Pattern.compile("本地|本机|离线|内置|库内|local|offline");
    private static final Pattern BOUND = Pattern.compile("为限|为唯一|是唯一(?:依据|来源)|之外不得|以外不得|范围内|only$");

    private final Mode mode;
    private final String requested;
    private final TreeSet<String> blocked = new TreeSet<>();
    private final List<String> actions = new ArrayList<>();

    private ResearchScope(Mode mode, String requested) {
        this.mode = mode;
        this.requested = requested;
    }

    public static ResearchScope from(String prompt) { return resolve(prompt, null, null); }

    /** A selector or a checkpoint may narrow the user's instructions, never relax them. */
    public static ResearchScope resolve(String prompt, String selector, String ceiling) {
        String choice = selector == null ? "AUTO" : selector;
        Mode effective = infer(prompt);
        if (!"AUTO".equals(choice)) effective = stricter(effective, Mode.valueOf(choice));
        if (ceiling != null) effective = stricter(effective, Mode.valueOf(ceiling));
        return new ResearchScope(effective, choice);
    }

    private static Mode stricter(Mode first, Mode second) {
        return first.compareTo(second) <= 0 ? first : second;
    }

    private static Mode infer(String prompt) {
        if (prompt == null) return Mode.OPEN;
        String input = java.text.Normalizer.normalize(prompt, java.text.Normalizer.Form.NFKC)
                .toLowerCase(java.util.Locale.ROOT).replaceAll("[\\p{Z}\\t*]+", "");
        Mode result = Mode.OPEN;
        for (String part : input.split("[,。;!？?\\r\\n]+")) {
            String clause = NEGATED_LIMIT.matcher(part).replaceAll("");
            if (clause.contains("唯一依据") || clause.contains("唯一来源")) return Mode.PROVIDED;
            var ban = BAN.matcher(clause);
            while (ban.find()) {
                String target = clause.substring(ban.end());
                if (target.matches(".*(?:知识库|任何其他|任何额外|资料之外|材料之外).*")
                        || EXTRA.matcher(target).find() && !REMOTE.matcher(target).find()) return Mode.PROVIDED;
                if (REMOTE.matcher(target).find() || target.matches(".*(?:请求|调用|服务|接口|访问).*")) {
                    result = Mode.LOCAL;
                }
                else if (INPUT.matcher(target).find() && target.matches(".*(?:范围|额外|以外|之外|其他|其它|越|超).*")) {
                    return Mode.PROVIDED;
                }
            }
            if (clause.matches(".*(?:离线|offline).*") || REMOTE.matcher(clause).find()
                    && clause.matches(".*(?:禁止|禁用|关闭|不可用|不允许|不准|被禁)$")) result = Mode.LOCAL;
            var limit = LIMIT.matcher(clause);
            while (limit.find()) {
                String target = clause.substring(limit.end());
                if (LOCAL.matcher(target).find() && !target.matches(".*(?:本条|所给|题中|给定|随附|提供|附件|粘贴).*")) {
                    result = Mode.LOCAL;
                }
                else if (INPUT.matcher(target).find() || target.matches(".*(?:依据|依靠|根据|凭|参考|采信|取材|为准|限定|范围|限于|以此|上述|前述|参照|取自).*")) {
                    return Mode.PROVIDED;
                }
            }
            if (INPUT.matcher(clause).find() && BOUND.matcher(clause).find() && !LOCAL.matcher(clause).find()) {
                return Mode.PROVIDED;
            }
        }
        return result;
    }

    public String requested() { return requested; }
    public String effective() { return mode.name(); }

    public boolean permitsReuse(String toolName, String riskLevel) {
        return !providedOnly() && "READ_ONLY".equals(riskLevel)
                && (allows(toolName) || AgentToolNames.GITHUB_RELEASE_LIST.equals(toolName)
                || AgentToolNames.GITHUB_ISSUE_READ.equals(toolName));
    }

    public synchronized void recordReuse(boolean allowed) {
        String action = allowed ? "复用已授权历史记录，非本次实时查询" : "已隔离范围外或来源未核实的历史记录";
        if (!actions.contains(action)) actions.add(action);
    }

    public boolean providedOnly() { return mode == Mode.PROVIDED; }
    public boolean restricted() { return mode != Mode.OPEN; }

    boolean allows(String name) {
        if (!restricted() || AgentToolNames.DECISION_INPUT_REVIEW.equals(name)) return true;
        return mode == Mode.LOCAL && (AgentToolNames.PROJECT_INTELLIGENCE_EVENT_SEARCH.equals(name)
                || AgentToolNames.KNOWLEDGE_HYBRID_SEARCH.equals(name) || RepositoryAnalysisTools.isRepositoryTool(name));
    }

    void requireAllowed(String name) {
        if (allows(name)) return;
        synchronized (this) {
            blocked.add(label(name));
        }
        throw new AgentToolDispatcher.DispatchException(
                providedOnly() ? "SCOPE_PROVIDED_ONLY" : "SCOPE_NETWORK_FORBIDDEN");
    }

    private static String label(String name) {
        return switch (name) {
            case AgentToolNames.GITHUB_RELEASE_LIST -> "GitHub Release";
            case AgentToolNames.GITHUB_ISSUE_READ -> "GitHub Issue";
            case AgentToolNames.MCP_READ_CALL -> "MCP";
            case AgentToolNames.KNOWLEDGE_HYBRID_SEARCH -> "知识库";
            case AgentToolNames.PROJECT_INTELLIGENCE_EVENT_SEARCH -> "项目事件";
            case AgentToolNames.USER_MEMORY_UPSERT -> "记忆写入";
            default -> "范围外工具";
        };
    }

    synchronized void record(String name, Integer count) {
        if (AgentToolNames.DECISION_INPUT_REVIEW.equals(name) || RepositoryAnalysisTools.isRepositoryTool(name)
                || AgentToolNames.USER_MEMORY_UPSERT.equals(name)) return;
        actions.add(label(name) + " " + (count == null ? "工具未成功，未取得可用结果" : "工具成功，可用结果 " + count + " 条"));
    }

    synchronized void recordPlanningStop(int rounds) {
        actions.add("连续 " + rounds + " 轮重复规划，没有新增工具执行或证据，已停止继续规划。结论仅限已取得的材料");
    }

    public String guidance() {
        return switch (mode) {
            case PROVIDED -> "\n严格限于本次所给材料。不得查询知识库、项目、外部来源或调用其他数据工具。缺证请说明。";
            case LOCAL -> "\n禁止联网检索。只可使用用户输入和获准的本地资料，不能把存量记录称作在线结果。";
            case OPEN -> "";
        };
    }

    public synchronized String receipt() {
        if (!restricted() && actions.isEmpty() && "AUTO".equals(requested)) return "";
        var note = new StringBuilder("\n\n**本次工具记录**（若正文对取证过程的描述不同，以此记录为准）\n\n");
        note.append("资料范围 ").append(requested).append(" → ").append(mode).append("。");
        if (restricted()) note.append(providedOnly() ? "仅限所给材料，未检索其他来源。" : "禁止联网，未执行外部检索。");
        if (!blocked.isEmpty()) note.append("已拒绝 ").append(String.join("、", blocked)).append("，未执行这些操作。");
        if (!actions.isEmpty()) note.append(String.join("。", actions)).append("。");
        return note.toString();
    }
}
