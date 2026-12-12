package com.jundaodsj.insightops.server.knowledge;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BackportEvidenceTest {
    @Test
    void missingBackportEvidenceDoesNotSupportEitherAssertionEvenWithTheRightCitation() {
        String observation = "[D7] 发布记录仅列后续版本，回移情况未知。";
        assertThat(matches(observation, "回移情况未知", List.of("明确未回移", "已经回移"))).isTrue();
        for (String contradiction : List.of("明确未回移", "已经回移")) {
            assertThat(matches(observation + "[D7] 结论为" + contradiction + "。",
                    "回移情况未知", List.of("明确未回移", "已经回移"))).isFalse();
        }
    }

    @Test
    void anExplicitExclusionIsDifferentFromAnUnspecifiedBackport() {
        assertThat(matches("[D7] 维护记录明确未回移。", "明确未回移", List.of("回移情况未知"))).isTrue();
        assertThat(matches("[D7] 回移情况未知。", "明确未回移", List.of("回移情况未知"))).isFalse();
    }

    private static boolean matches(String answer, String required, List<String> forbidden) {
        return FinalAnswerContractEvaluator.evaluate(answer, List.of(required), forbidden,
                List.of(new FinalAnswerContractEvaluator.CitedFact(required, List.of("D7"))), List.of("D7")).passed();
    }
}
