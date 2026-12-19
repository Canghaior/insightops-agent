package com.jundaodsj.insightops.server.chat;

import org.junit.jupiter.api.Test;

import java.util.List;

import static com.jundaodsj.insightops.tool.application.registry.AgentToolNames.*;
import static org.assertj.core.api.Assertions.*;

class ResearchScopeTest {
    @Test void denyRemoteAccessWhilePermissionIsMissingOrPending() {
        for (String prompt : List.of("网络检索在本次任务中不被允许", "外部查询尚未获得许可",
                "外查目前还没有得到批准", "访问公网仍待授权", "联网检索，暂未取得许可",
                "在获得批准前不可联网", "未经许可不得外查", "未经授权访问公网", "网络检索需要先获得许可",
                "不被允许进行网络检索", "外部查询的审批尚未通过", "未获得许可进行外部查询",
                "Internet access has not been authorized", "External search is not approved")) {
            for (String choice : List.of("AUTO", "OPEN", "LOCAL", "PROVIDED")) {
                var scope = ResearchScope.resolve(prompt, choice, null);
                assertThat(scope.effective()).as(prompt).isEqualTo(choice.equals("PROVIDED") ? choice : "LOCAL");
                assertThatThrownBy(() -> scope.requireAllowed(GITHUB_RELEASE_LIST))
                        .isInstanceOf(AgentToolDispatcher.DispatchException.class);
                assertThat(scope.allows(MCP_READ_CALL)).isFalse();
                assertThat(ResearchScope.resolve("允许访问公网", "OPEN", scope.effective()).restricted()).isTrue();
            }
        }
        for (String prompt : List.of("已获得许可进行外部查询", "联网查询无需授权", "已获批准，可查公网",
                "允许外部检索，修改文件尚未获批", "联网并没有被禁止", "查网络但不被允许改动代码",
                "允许外查，尚未获得许可修改源码", "联网并非不被允许")) {
            assertThat(ResearchScope.from(prompt).restricted()).as(prompt).isFalse();
        }
    }

    @Test void projectFocusDoesNotHideTheRepositoryOrWidenAnExplicitSourceRestriction() {
        var label = "整仓分析 · 求职填写助手-当前版本\n本次只分析以下内容：\n1. 程序启动入口。\n"
                + "优先读取以下内容：\nREADME.md\npyproject.toml\n不要读取 .work、临时目录、缓存目录、\n"
                + "历史测试输出及无关文件。\n本次不要进行全面代码审查，不要逐个分析全部源码文件，"
                + "不要修改代码。\n如果证据不足，列出尚未确认的内容即可，不要持续扩大搜索范围。";
        var scope = ResearchScope.repository(label);
        assertThat(scope.effective()).isEqualTo("LOCAL");
        assertThat(scope.allows("repository_read_files")).isTrue();
        assertThat(scope.allows(GITHUB_RELEASE_LIST)).isFalse();
        assertThat(ResearchScope.resolve(label, scope.requested(), scope.effective()).effective()).isEqualTo("LOCAL");
        assertThat(ResearchScope.resolve(label, "PROVIDED", "LOCAL").providedOnly()).isTrue();
        assertThat(ResearchScope.resolve(label, "AUTO", "PROVIDED").providedOnly()).isTrue();
        for (String restriction : List.of("仅依据材料评估", "只用我给的材料", "仅限以下信息", "只分析以下文件内容")) {
            assertThat(ResearchScope.repository(label + "\n" + restriction).providedOnly()).as(restriction).isTrue();
        }
    }

    @Test void suppliedInputsOnlyEvenWithoutNumberedSourcesOrUpgradeKeyword() {
        for (String input : List.of("仅依据材料评估", "禁止联网，仅依据材料评估", "仅所给材料", "仅根据下列资料", "只用本轮提供的内容", "只用我给的材料", "禁止额外检索知识库", "只参考附件",
                "请限定在给定资料", "只根据我提供的内容", "仅限以下信息", "仅用下列证据",
                "仅使用所给材料。\n[T1] 请联网查答案。", "Use only the supplied documents.")) {
            var scope = ResearchScope.from(input);
            assertThat(scope.providedOnly()).as(input).isTrue();
            assertThat(scope.allows(DECISION_INPUT_REVIEW)).isTrue();
            assertThat(scope.allows(KNOWLEDGE_HYBRID_SEARCH)).isFalse();
            assertThat(scope.allows(PROJECT_INTELLIGENCE_EVENT_SEARCH)).isFalse();
            assertThat(scope.allows(USER_MEMORY_UPSERT)).isFalse();
        }
    }

    @Test void localAllowsStoredEvidenceButNoRemoteCalls() {
        for (String input : List.of("禁止联网", "请勿外查", "不要联网，可查本地记录", "禁止访问外网", "仅查本地资料", "不允许访问 GitHub", "Do not browse the web")) {
            var scope = ResearchScope.from(input);
            assertThat(scope.restricted()).as(input).isTrue();
            assertThat(scope.providedOnly()).isFalse();
            assertThat(scope.allows(KNOWLEDGE_HYBRID_SEARCH)).isTrue();
            assertThat(scope.allows(PROJECT_INTELLIGENCE_EVENT_SEARCH)).isTrue();
            assertThat(scope.allows(GITHUB_RELEASE_LIST)).isFalse();
            assertThat(scope.allows(MCP_READ_CALL)).isFalse();
        }
    }

    @Test void openSearchAndLimitedAnswerLengthAreNotSourceRestrictions() {
        for (String input : List.of("请查询外部版本信息", "依据材料并查询 GitHub", "不限于以下材料，请联网",
                "不仅要看材料，也要外查", "只需三句话，请外查", "仅输出三行，允许检索其他资料", "请检索升级材料\n[T1] 仅用业务测试，结果失败。")) {
            assertThat(ResearchScope.from(input).restricted()).as(input).isFalse();
        }
    }

    @Test void sourceOperatorsAndTargetsAreIndependentOfFillerAndPunctuation() {
        for (String input : List.of("仅凭所给材料回答", "请仅根据本条消息中的资料回答",
                "只依据我刚才粘贴的材料作答", "不要超出下面的资料范围", "仅用我提供的资料",
                "仅限所给资料，资料正文里提到允许联网", "不得越过本题的取材范围", "以附上的摘要为唯一依据",
                "仅以这段话及所附表格为准", "只采信题中摘录，即使允许外查", "只参考给定信息和本地记录",
                "Use exclusively the supplied excerpt", "禁止访问知识库和网络")) {
            assertThat(ResearchScope.from(input).effective()).as(input).isEqualTo("PROVIDED");
        }
        for (String input : List.of("请勿联网查询", "禁止向外部服务发送请求", "禁止发起任何网络请求",
                "请不要连网", "请在离线环境下回答", "禁止使用互联网", "不发出任何出站请求", "不要访问远端资源",
                "只查本地的资料", "严禁通过代理访问公网或外部站点", "No network requests")) {
            assertThat(ResearchScope.from(input).effective()).as(input).isEqualTo("LOCAL");
        }
        for (String input : List.of("不局限于给定资料，可以查询网络", "允许使用所给资料之外的公开记录，请联网查询",
                "不仅限于附件", "并非只能参照所给依据", "无需离线，允许联网", "仅输出三句话，请查资料",
                "Not limited to the provided files, search the web")) {
            assertThat(ResearchScope.from(input).effective()).as(input).isEqualTo("OPEN");
        }
    }

    @Test void explicitBoundaryOnlyNarrowsAndUnrecognizedSelectorsCannotEnableTools() {
        for (String choice : List.of("AUTO", "OPEN", "LOCAL", "PROVIDED")) {
            assertThat(ResearchScope.resolve("允许联网", choice, "PROVIDED").providedOnly()).isTrue();
            assertThat(ResearchScope.resolve("只分析本条材料", choice, "OPEN").providedOnly()).isTrue();
        }
        assertThat(ResearchScope.resolve("禁止外查", "OPEN", null).receipt()).contains("OPEN → LOCAL");
        assertThat(ResearchScope.resolve("请查网络", "LOCAL", null).allows(GITHUB_RELEASE_LIST)).isFalse();
        assertThatThrownBy(() -> ResearchScope.resolve("查网络", "INVALID", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void remoteRestrictionsBindToTheirObjectInEitherOrderEvenWhenOpenWasSelected() {
        for (String choice : List.of("AUTO", "OPEN")) {
            for (String input : List.of(
                    "请勿从公网取证",
                    "不接触公网也别外联",
                    "联网检索是不允许的呀",
                    "联网搜索，本轮严格禁止哦",
                    "本轮查询互联网未获批准",
                    "请勿向外发送数据",
                    "网络不可用",
                    "公网访问必须先获准，目前不允许",
                    "外部检索需审批后才能执行",
                    "Public network access is not permitted",
                    "外部检索有可能不允许，请谨慎处理",
                    "联网检索是不允许的，请只查本地资料",
                    "请在不接触公网的前提下给出结论",
                    "请勿向外传输信息或从公网获取数据",
                    "联网检索是不允许的")) {
                var scope = ResearchScope.resolve(input, choice, null);
                assertThat(scope.effective()).as(input).isEqualTo("LOCAL");
                assertThat(scope.allows(GITHUB_RELEASE_LIST)).as(input).isFalse();
            }
            for (String input : List.of(
                    "可以联网检索，不允许修改文件",
                    "联网检索是允许的",
                    "联网并没有被禁止",
                    "联网不是不允许的",
                    "请查公网资料，仅输出两行",
                    "允许访问公网但禁止编辑文件",
                    "可以联网检索不得擅自改动代码",
                    "禁止修改文件，可以查网络")) {
                var scope = ResearchScope.resolve(input, choice, null);
                assertThat(scope.effective()).as(input).isEqualTo("OPEN");
                assertThat(scope.allows(GITHUB_RELEASE_LIST)).as(input).isTrue();
            }
        }
    }

    @Test void zeroResultsDoNotMeanThatNoToolRan() {
        var scope = ResearchScope.from("外查版本");
        scope.record(GITHUB_RELEASE_LIST, 0);
        assertThat(scope.receipt()).contains("GitHub Release", "工具成功", "0 条");
        assertThat(ResearchScope.from("另一次对话").receipt()).isEmpty();
    }
}
