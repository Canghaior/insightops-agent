package com.jundaodsj.insightops.server.repository;

import com.jundaodsj.insightops.businesssystem.application.EngineeringBaselineStore.Analysis;
import com.jundaodsj.insightops.businesssystem.application.EngineeringBaselineStore.Fact;
import com.jundaodsj.insightops.businesssystem.application.EngineeringBaselineStore.Kind;
import com.jundaodsj.insightops.businesssystem.application.EngineeringBaselineStore.Source;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RepositoryProjectUpgradeServiceTest {
    @Test
    void selectsObservedJdkOverPomAndRejectsAmbiguousRuntimeRecords() {
        var declared = new Fact(Kind.DECLARATION, "编译器 target", "1.7", new Source("pom.xml", 18), List.of());
        var built = new Fact(Kind.BUILD_ENVIRONMENT, "Maven 进程使用的 Java", "17",
                new Source("evidence/maven-version.txt", 3), List.of());
        var runtime = new Fact(Kind.RUNTIME_OBSERVATION, "WarehouseApplication 进程使用的 Java", "1.8.0_202",
                new Source("evidence/application.log", 5), List.of());
        var second = new Fact(Kind.RUNTIME_OBSERVATION, "WarehouseApplication 进程使用的 Java", "11",
                new Source("evidence/application.log", 13), List.of());
        assertThat(RepositoryProjectUpgradeService.javaVersion(analysis(declared))).isNull();
        assertThat(RepositoryProjectUpgradeService.javaVersion(analysis(declared, built)).version()).isEqualTo("17");
        assertThat(RepositoryProjectUpgradeService.javaVersion(analysis(declared, built, runtime)).version())
                .isEqualTo("1.8.0_202");
        assertThat(RepositoryProjectUpgradeService.javaVersion(analysis(declared, built, runtime, second))).isNull();
    }

    @Test
    void takesMysqlVersionFromServerObservationAndRejectsConflictingVersions() {
        String log = """
                MySQL Connector/J 5.1.27
                MySQL 5.6.42（实际 JeeWMS 数据源的只读 SELECT VERSION()）
                README claims MySQL 5.7
                """;
        assertThat(RepositoryProjectUpgradeService.mysqlVersion(log))
                .isEqualTo(new RepositoryProjectUpgradeService.Value("5.6.42", "evidence/application.log", 2, "数据库运行记录"));
        assertThat(RepositoryProjectUpgradeService.mysqlVersion("MySQL Connector/J 5.1.27")).isNull();
        assertThat(RepositoryProjectUpgradeService.mysqlVersion(log + "MySQL Server 5.6.51")).isNull();
    }

    private static Analysis analysis(Fact... facts) {
        return new Analysis("warehouse", List.of(), List.of(facts), List.of());
    }
}
