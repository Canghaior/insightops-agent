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

    private static final Pattern MATERIAL = Pattern.compile(
            "(?:仅限|只限|仅|只|限于|限定|严格|限用)(?:可|能|允许|以|在|于|为)?"
            + "(?:使用|采用|采纳|利用|用|按|依据|根据|基于|参考|依照|结合|考虑|采信|看|从|分析|阅读|查阅)?"
            + "(?:我|用户|题目|题中|本题|本轮|当前|已经|已|的|这份|这批|这段|本次|所|输入|现有|随附|本条|你|收到的){0,5}"
            + "(?:材料|资料|证据|原文|附件|上下文|所给|所列|以下|如下|下列|给定|本文|这些|上述|上面|下面|以上|提供|贴出|给出|输入内容|给的|给你|内容)"
            + "|(?:材料|资料|证据|附件|原文|本文|所给内容)(?:为限|是唯一(?:依据|来源))"
            + "|(?:禁止|不得|不要|勿|不允许)(?:额外|再)?(?:搜索|检索|查询|查找)(?:任何|其他|其它|额外|更多)?(?:材料|资料|知识库|来源)"
            + "|(?:only(?:use|relyon|consider|basedon)|(?:use|basedon)only)(?:the)?(?:provided|supplied|given|attached|following)"
            + "|(?:provided|supplied|given|attached)(?:materials?|sources?|evidence|documents?)only");
    private static final Pattern OFFLINE = Pattern.compile(
            "(?:禁止|不得|不能|不许|不要|无需|勿|别|严禁|不准|不可|不必|不允许|不)(?:再|进行|使用|访问|调用|查询|检索|搜索|查阅|连接|通过|查|搜|任何|向|连接到|去){0,3}"
            + "(?:联网|上网|外查|外搜|外网|互联网|网络|在线检索|外部|站外|github|mcp|web)"
            + "|离线(?:分析|回答|评估|处理|模式|完成|检索|查询)|仅(?:限|使用|用|查)?本地|只(?:能|允许)?(?:用|查|使用)?本地"
            + "|(?:donot|don't|no|without)(?:use|access|search|browse|query)?(?:the)?(?:internet|web|online|external|network|browsing)|offlineonly");

    private final Mode mode;
    private final TreeSet<String> blocked = new TreeSet<>();
    private final List<String> actions = new ArrayList<>();

    private ResearchScope(Mode mode) { this.mode = mode; }

    public static ResearchScope from(String prompt) {
        if (prompt == null) return new ResearchScope(Mode.OPEN);
        String input = prompt.toLowerCase(java.util.Locale.ROOT).replaceAll("[\\p{Z}\\t*]+", "")
                .replaceAll("不(?:仅限于|限于|仅限|只限于|仅|只)|(?:并非|不是)只能", "");
        return new ResearchScope(MATERIAL.matcher(input).find() ? Mode.PROVIDED :
                OFFLINE.matcher(input).find() ? Mode.LOCAL : Mode.OPEN);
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

    public String guidance() {
        return switch (mode) {
            case PROVIDED -> "\n严格限于本次所给材料。不得查询知识库、项目、外部来源或调用其他数据工具。缺证请说明。";
            case LOCAL -> "\n禁止联网检索。只可使用用户输入和获准的本地资料，不能把存量记录称作在线结果。";
            case OPEN -> "";
        };
    }

    public synchronized String receipt() {
        if (!restricted() && actions.isEmpty()) return "";
        var note = new StringBuilder("\n\n**本次工具记录**（若正文对取证过程的描述不同，以此记录为准）\n\n");
        if (restricted()) note.append(providedOnly() ? "仅限所给材料，未检索其他来源。" : "禁止联网，未执行外部检索。");
        if (!blocked.isEmpty()) note.append("已拒绝 ").append(String.join("、", blocked)).append("，未执行这些操作。");
        if (!actions.isEmpty()) note.append(String.join("。", actions)).append("。");
        return note.toString();
    }
}
