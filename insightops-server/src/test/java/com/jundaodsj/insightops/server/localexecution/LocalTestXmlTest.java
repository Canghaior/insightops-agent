package com.jundaodsj.insightops.server.localexecution;

import com.jundaodsj.insightops.report.application.BuildEvidence;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalTestXmlTest {
    @TempDir Path directory;

    @Test
    void readsPytestWrapperAndCountsSkippedCases() throws IOException {
        var file = Files.writeString(directory.resolve("pytest.xml"), """
                <testsuites>
                  <testsuite name="pytest" tests="2" failures="0" errors="0" skipped="1">
                    <testcase classname="test_sample" name="test_stays_enabled" time="0.1"/>
                    <testcase classname="test_sample" name="test_skipped"><skipped message="unsupported"/></testcase>
                  </testsuite>
                </testsuites>
                """);
        var cases = LocalTestXml.read(file);
        assertThat(BuildEvidence.Counts.from(cases)).isEqualTo(new BuildEvidence.Counts(1, 0, 0, 1));
        assertThat(cases.getFirst().className()).isEqualTo("test_sample");
    }

    @Test
    void readsCtestCasesAndKeepsZeroCasesSeparateFromSuccess() throws IOException {
        var file = Files.writeString(directory.resolve("ctest.xml"), """
                <testsuite name="(empty)" tests="2" failures="1" disabled="0" skipped="0">
                  <testcase name="stays_enabled" classname="stays_enabled" status="run"><system-out/></testcase>
                  <testcase name="boundary" classname="boundary" status="fail"><failure message=""/></testcase>
                </testsuite>
                """);
        assertThat(BuildEvidence.Counts.from(LocalTestXml.read(file))).isEqualTo(new BuildEvidence.Counts(1, 1, 0, 0));
        Files.writeString(file, "<testsuite name=\"(empty)\" tests=\"0\" failures=\"0\" skipped=\"0\"/>");
        assertThat(LocalTestXml.read(file)).isEmpty();
    }

    @Test
    void refusesInconsistentEvidenceAndDocumentTypeDeclarations() throws IOException {
        var file = Files.writeString(directory.resolve("invalid.xml"),
                "<testsuite name=\"suite\" tests=\"1\"><testcase name=\"boundary\" status=\"fail\"/></testsuite>");
        assertThatThrownBy(() -> LocalTestXml.read(file)).isInstanceOf(IOException.class).hasMessageContaining("标记失败");
        Files.writeString(file, "<testsuite name=\"suite\" tests=\"2\"><testcase name=\"boundary\"/></testsuite>");
        assertThatThrownBy(() -> LocalTestXml.read(file)).isInstanceOf(IOException.class).hasMessageContaining("计数");
        Files.writeString(file, "<!DOCTYPE testsuite [<!ENTITY value 'unsupported'>]><testsuite name=\"suite\" tests=\"0\"/>");
        assertThatThrownBy(() -> LocalTestXml.read(file)).isInstanceOf(IOException.class).hasMessageContaining("安全解析");
    }
}
